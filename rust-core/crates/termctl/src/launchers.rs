use crate::ipc::{self, ControlRequest};
use packmgr::elf_validator::{self, ElfAbi};
use std::fs::File;
use std::io::Read;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::Command;

const ANDROID_ENV_VARS: [&str; 12] = [
    "ANDROID_ROOT",
    "ANDROID_DATA",
    "ANDROID_STORAGE",
    "ANDROID_ART_ROOT",
    "ANDROID_I18N_ROOT",
    "ANDROID_TZDATA_ROOT",
    "ANDROID_ASSETS",
    "ANDROID_BOOTLOGO",
    "BOOTCLASSPATH",
    "DEX2OATBOOTCLASSPATH",
    "SYSTEMSERVERCLASSPATH",
    "EXTERNAL_STORAGE",
];

#[derive(Debug, Clone, PartialEq, Eq)]
enum TargetKind {
    Elf(ElfAbi),
    Script { interp: String, opt_arg: Option<String> },
    NonElfPlain,
}

fn inspect_target_kind(path: &Path) -> Result<TargetKind, String> {
    let mut f = File::open(path).map_err(|e| format!("cannot open '{}': {e}", path.display()))?;
    let mut buf = [0u8; 256];
    let n = f
        .read(&mut buf)
        .map_err(|e| format!("cannot read '{}': {e}", path.display()))?;
    if n >= 4 && &buf[..4] == b"\x7fELF" {
        let rep = elf_validator::inspect_elf_file(path)
            .map_err(|e| format!("invalid ELF '{}': {e}", path.display()))?;
        return Ok(TargetKind::Elf(rep.abi));
    }
    if n >= 2 && &buf[..2] == b"#!" {
        let line = String::from_utf8_lossy(&buf[2..n]);
        let first_line = line.lines().next().unwrap_or("").trim();
        let mut parts = first_line.splitn(2, char::is_whitespace);
        let interp = parts.next().unwrap_or("").trim().to_string();
        let opt_arg = parts
            .next()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(String::from);
        if !interp.is_empty() {
            return Ok(TargetKind::Script { interp, opt_arg });
        }
    }
    Ok(TargetKind::NonElfPlain)
}

fn resolve_command_path(cmd: &str, prefix: &Path, prefer_glibc: bool) -> Option<PathBuf> {
    if cmd.contains('/') {
        let p = PathBuf::from(cmd);
        return if p.exists() { Some(p) } else { None };
    }
    let glibc_bin = prefix.join("glibc/bin").join(cmd);
    let bionic_bin = prefix.join("bin").join(cmd);
    if prefer_glibc && glibc_bin.exists() {
        return Some(glibc_bin);
    }
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in path_var.split(':').filter(|d| !d.is_empty()) {
            let cand = Path::new(dir).join(cmd);
            if cand.exists() {
                return Some(cand);
            }
        }
    }
    if glibc_bin.exists() {
        return Some(glibc_bin);
    }
    if bionic_bin.exists() {
        return Some(bionic_bin);
    }
    None
}

fn find_glibc_shell(prefix: &Path) -> Option<PathBuf> {
    let sh = prefix.join("glibc/bin/sh");
    if sh.exists() {
        return Some(sh);
    }
    let bash = prefix.join("glibc/bin/bash");
    if bash.exists() {
        return Some(bash);
    }
    None
}

/// Maps a `#!` script interpreter into `$PREFIX/glibc/bin` whenever possible so Glibc scripts
/// (like `$PREFIX/glibc/bin/ldd`) never fail trying to exec `/bin/sh` or passing a script to `ld.so`.
fn resolve_glibc_script_exec(
    script_path: &Path,
    interp: &str,
    opt_arg: Option<&str>,
    prefix: &Path,
) -> (PathBuf, Vec<String>) {
    let glibc_bin_dir = prefix.join("glibc/bin");
    let mut extra_args = Vec::new();

    // Handle `#!/usr/bin/env <prog>`
    if interp == "/usr/bin/env" || interp == "/bin/env" || interp.ends_with("/env") {
        if let Some(arg_str) = opt_arg {
            let mut toks = arg_str.split_whitespace();
            if let Some(prog) = toks.next() {
                let resolved_prog = glibc_bin_dir.join(prog);
                let chosen = if resolved_prog.exists() {
                    resolved_prog
                } else {
                    resolve_command_path(prog, prefix, true)
                        .or_else(|| find_glibc_shell(prefix))
                        .unwrap_or_else(|| prefix.join("bin/sh"))
                };
                for rest in toks {
                    extra_args.push(rest.to_string());
                }
                extra_args.push(script_path.to_string_lossy().into_owned());
                return (chosen, extra_args);
            }
        }
    }

    let base = Path::new(interp)
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default();

    let is_sys_interp = interp.starts_with("/bin/")
        || interp.starts_with("/usr/bin/")
        || interp.starts_with("/system/bin/");

    let resolved_interp = if !is_sys_interp && Path::new(interp).exists() {
        PathBuf::from(interp)
    } else if !base.is_empty() && glibc_bin_dir.join(&base).exists() {
        glibc_bin_dir.join(&base)
    } else if matches!(base.as_str(), "sh" | "bash" | "dash") {
        find_glibc_shell(prefix).unwrap_or_else(|| prefix.join("bin/sh"))
    } else if !base.is_empty() && prefix.join("bin").join(&base).exists() {
        prefix.join("bin").join(&base)
    } else if Path::new(interp).exists() {
        PathBuf::from(interp)
    } else {
        find_glibc_shell(prefix).unwrap_or_else(|| prefix.join("bin/sh"))
    };

    if let Some(arg) = opt_arg {
        extra_args.push(arg.to_string());
    }
    extra_args.push(script_path.to_string_lossy().into_owned());
    (resolved_interp, extra_args)
}

fn configure_glibc_env(cmd: &mut Command, prefix: &Path, enable_fake_root: bool) {
    let glibc_prefix = prefix.join("glibc");
    let tmp = prefix.join("tmp");
    let state_file = tmp.join("fakeroot.state");
    let ca_bundle = prefix.join("etc/tls/cert.pem");
    let want_fake_root = enable_fake_root
        || std::env::var("YONUX_FAKE_ROOT")
            .map(|v| v == "1")
            .unwrap_or(false);

    // Strictly remove LD_PRELOAD & LD_LIBRARY_PATH: Glibc loads `libglibc_compat.so`,
    // `libandroid-shmem.so`, and `libfakeroot_state.so` via `$GLIBC_PREFIX/etc/ld.so.preload`,
    // keeping Bionic child binaries (curl, tar, pacman, yonux-pkg, agy) 100% isolated.
    cmd.env_remove("LD_PRELOAD")
        .env_remove("LD_LIBRARY_PATH")
        .env("PREFIX", prefix)
        .env("GLIBC_PREFIX", &glibc_prefix)
        .env("TMPDIR", &tmp)
        .env("XDG_RUNTIME_DIR", tmp.join("runtime"))
        .env("SSL_CERT_FILE", &ca_bundle)
        .env("CURL_CA_BUNDLE", &ca_bundle)
        .env("REQUESTS_CA_BUNDLE", &ca_bundle)
        .env("GIT_SSL_CAINFO", &ca_bundle);

    if want_fake_root {
        cmd.env("YONUX_FAKE_ROOT", "1")
            .env("FAKEROOT_STATE_FILE", state_file);
    }
}

fn build_glibc_elf_command(
    elf_path: &Path,
    elf_args: &[String],
    prefix: &Path,
    enable_fake_root: bool,
) -> Command {
    let glibc_prefix = prefix.join("glibc");
    let loader = glibc_prefix.join("lib/ld-linux-aarch64.so.1");
    let want_fake_root = enable_fake_root
        || std::env::var("YONUX_FAKE_ROOT")
            .map(|v| v == "1")
            .unwrap_or(false);

    let mut cmd = if loader.exists() {
        let mut c = Command::new(&loader);
        c.arg(elf_path).args(elf_args);
        c
    } else {
        let mut c = Command::new(elf_path);
        c.args(elf_args);
        c
    };
    configure_glibc_env(&mut cmd, prefix, want_fake_root);
    cmd
}

pub fn run_x11_start(args: &[String]) -> i32 {
    let mut gpu = String::from("auto");
    let mut dpi: Option<u32> = None;
    let mut cmd_parts = Vec::new();
    let mut i = 0;
    while i < args.len() {
        let a = &args[i];
        if let Some(val) = a.strip_prefix("--gpu=") {
            gpu = val.to_string();
        } else if let Some(val) = a.strip_prefix("--dpi=") {
            dpi = val.parse::<u32>().ok();
        } else {
            cmd_parts.push(a.clone());
        }
        i += 1;
    }

    let req = ControlRequest {
        action: "START_X11".to_string(),
        cmd: if cmd_parts.is_empty() {
            Some("openbox".to_string())
        } else {
            Some(cmd_parts.join(" "))
        },
        gpu: Some(gpu),
        dpi,
        extra: None,
    };
    dispatch_ipc(&req)
}

pub fn run_x11_stop() -> i32 {
    let req = ControlRequest {
        action: "STOP_X11".to_string(),
        cmd: None,
        gpu: None,
        dpi: None,
        extra: None,
    };
    dispatch_ipc(&req)
}

pub fn run_as_shell(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage:\n  as-shell <command> [args...]\n  as-shell --pair <host:port> <6-digit-code>\n  as-shell --bootstrap <host:port>");
        return 2;
    }
    if args[0] == "--pair" {
        if args.len() < 3 {
            eprintln!("Usage: as-shell --pair <host:port> <6-digit-code>");
            return 2;
        }
        let req = ControlRequest {
            action: "PAIR_SHELL2000".to_string(),
            cmd: Some(args[1].clone()),
            gpu: None,
            dpi: None,
            extra: Some(args[2].clone()),
        };
        return dispatch_ipc(&req);
    }
    if args[0] == "--bootstrap" {
        if args.len() < 2 {
            eprintln!("Usage: as-shell --bootstrap <host:port>");
            return 2;
        }
        let req = ControlRequest {
            action: "BOOTSTRAP_SHELL2000".to_string(),
            cmd: Some(args[1].clone()),
            gpu: None,
            dpi: None,
            extra: None,
        };
        return dispatch_ipc(&req);
    }
    let req = ControlRequest {
        action: "EXEC_SHELL2000".to_string(),
        cmd: Some(args.join(" ")),
        gpu: None,
        dpi: None,
        extra: None,
    };
    dispatch_ipc(&req)
}

pub fn run_fix_phantom_killer() -> i32 {
    let req = ControlRequest {
        action: "FIX_PHANTOM_KILLER".to_string(),
        cmd: None,
        gpu: None,
        dpi: None,
        extra: None,
    };
    dispatch_ipc(&req)
}

pub fn run_grun(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: grun <glibc-binary-or-script> [args...]");
        return 2;
    }
    let prefix = ipc::default_prefix();
    let Some(resolved) = resolve_command_path(&args[0], &prefix, true) else {
        eprintln!("[grun] command not found: {}", args[0]);
        return 127;
    };
    let rest = &args[1..];

    let kind = match inspect_target_kind(&resolved) {
        Ok(k) => k,
        Err(e) => {
            eprintln!("[grun] {e}");
            return 127;
        }
    };

    let mut cmd = match kind {
        TargetKind::Elf(_) => build_glibc_elf_command(&resolved, rest, &prefix, false),
        TargetKind::Script { interp, opt_arg } => {
            let (interp_path, mut script_args) =
                resolve_glibc_script_exec(&resolved, &interp, opt_arg.as_deref(), &prefix);
            script_args.extend(rest.iter().cloned());
            if elf_validator::has_elf_magic(&interp_path)
                && matches!(
                    elf_validator::inspect_elf_file(&interp_path).map(|r| r.abi),
                    Ok(ElfAbi::GlibcArm64)
                )
            {
                build_glibc_elf_command(&interp_path, &script_args, &prefix, false)
            } else {
                let mut c = Command::new(&interp_path);
                c.args(&script_args);
                configure_glibc_env(&mut c, &prefix, false);
                c
            }
        }
        TargetKind::NonElfPlain => {
            let sh = find_glibc_shell(&prefix).unwrap_or_else(|| prefix.join("bin/sh"));
            let mut script_args = vec![resolved.to_string_lossy().into_owned()];
            script_args.extend(rest.iter().cloned());
            if elf_validator::has_elf_magic(&sh)
                && matches!(
                    elf_validator::inspect_elf_file(&sh).map(|r| r.abi),
                    Ok(ElfAbi::GlibcArm64)
                )
            {
                build_glibc_elf_command(&sh, &script_args, &prefix, false)
            } else {
                let mut c = Command::new(&sh);
                c.args(&script_args);
                configure_glibc_env(&mut c, &prefix, false);
                c
            }
        }
    };

    // Ensure `$PREFIX/glibc/bin` precedes `$PREFIX/bin` inside `grun` scripts (like `ldd`)
    let glibc_bin = prefix.join("glibc/bin");
    if let Ok(cur_path) = std::env::var("PATH") {
        let g = glibc_bin.to_string_lossy();
        if !cur_path.starts_with(g.as_ref()) {
            cmd.env("PATH", format!("{g}:{cur_path}"));
        }
    } else {
        cmd.env(
            "PATH",
            format!("{}:{}:/system/bin", glibc_bin.display(), prefix.join("bin").display()),
        );
    }

    let err = cmd.exec();
    eprintln!("[grun] exec failed for '{}': {err}", resolved.display());
    127
}

pub fn run_x64(args: &[String]) -> i32 {
    let mut profile = "fast";
    let mut start = 0usize;
    if let Some(first) = args.first() {
        if let Some(p) = first.strip_prefix("--profile=") {
            profile = p;
            start = 1;
        }
    }
    if start >= args.len() {
        eprintln!("Usage: run-x64 [--profile=fast|compat] <x86_64-binary> [args...]");
        return 2;
    }

    let prefix = ipc::default_prefix();
    let glibc_prefix = prefix.join("glibc");
    let box64_bin = glibc_prefix.join("bin/box64");
    let mut cmd = Command::new(&box64_bin);
    cmd.args(&args[start..])
        .env_remove("LD_PRELOAD")
        .env("GLIBC_PREFIX", &glibc_prefix)
        .env("BOX64_LOG", "0");

    if profile == "compat" {
        cmd.env("BOX64_DYNAREC_STRONGMEM", "1")
            .env("BOX64_DYNAREC_BIGBLOCK", "1");
    } else {
        cmd.env("BOX64_DYNAREC_STRONGMEM", "0")
            .env("BOX64_DYNAREC_BIGBLOCK", "2")
            .env("BOX64_DYNAREC_FASTNAN", "1");
    }

    let err = cmd.exec();
    eprintln!("[run-x64] failed to launch {}: {err}", box64_bin.display());
    127
}

pub fn run_fake_root(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: fake-root <glibc-command> [args...]");
        return 2;
    }
    let prefix = ipc::default_prefix();
    let glibc_shim = prefix.join("glibc/lib/libfakeroot_state.so");
    if !glibc_shim.exists() {
        eprintln!(
            "[fake-root] Glibc virtual-root shim not installed ({}). Run: pack-ctl fetch glibc",
            glibc_shim.display()
        );
        return 1;
    }

    let Some(mut resolved) = resolve_command_path(&args[0], &prefix, true) else {
        eprintln!("[fake-root] command not found: {}", args[0]);
        return 127;
    };
    let rest = &args[1..];

    let mut kind = match inspect_target_kind(&resolved) {
        Ok(k) => k,
        Err(e) => {
            eprintln!("[fake-root] {e}");
            return 127;
        }
    };

    // Never inject Glibc `libfakeroot_state.so` into a Bionic binary (`library "libc.so.6" not found`).
    // Redirect to the matching `$PREFIX/glibc/bin/<name>` binary if installed, otherwise fail cleanly.
    if let TargetKind::Elf(ElfAbi::BionicArm64) = kind {
        let base = resolved
            .file_name()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_default();
        let glibc_alt = prefix.join("glibc/bin").join(&base);
        if !base.is_empty() && glibc_alt.exists() && glibc_alt != resolved {
            resolved = glibc_alt;
            kind = match inspect_target_kind(&resolved) {
                Ok(k) => k,
                Err(e) => {
                    eprintln!("[fake-root] {e}");
                    return 127;
                }
            };
        } else {
            eprintln!(
                "[fake-root] '{}' is an Android/Bionic binary and cannot load Glibc libfakeroot_state.so.\n\
                 Install or invoke a Glibc binary under $PREFIX/glibc/bin (e.g. `pack-ctl fetch glibc`), or run inside `yonuxos --root`.",
                resolved.display()
            );
            return 1;
        }
    }

    let mut cmd = match kind {
        TargetKind::Elf(ElfAbi::BionicArm64) => {
            eprintln!(
                "[fake-root] refusing to preload Glibc shim into Bionic binary '{}'",
                resolved.display()
            );
            return 1;
        }
        TargetKind::Elf(_) => build_glibc_elf_command(&resolved, rest, &prefix, true),
        TargetKind::Script { interp, opt_arg } => {
            let (interp_path, mut script_args) =
                resolve_glibc_script_exec(&resolved, &interp, opt_arg.as_deref(), &prefix);
            script_args.extend(rest.iter().cloned());
            if let Ok(rep) = elf_validator::inspect_elf_file(&interp_path) {
                if rep.abi == ElfAbi::BionicArm64 {
                    eprintln!(
                        "[fake-root] script '{}' uses Bionic interpreter '{}'; install Glibc bash (`pack-ctl fetch glibc`)",
                        resolved.display(),
                        interp_path.display()
                    );
                    return 1;
                }
            }
            build_glibc_elf_command(&interp_path, &script_args, &prefix, true)
        }
        TargetKind::NonElfPlain => {
            let Some(sh) = find_glibc_shell(&prefix) else {
                eprintln!("[fake-root] Glibc shell not found in $PREFIX/glibc/bin. Run: pack-ctl fetch glibc");
                return 1;
            };
            let mut script_args = vec![resolved.to_string_lossy().into_owned()];
            script_args.extend(rest.iter().cloned());
            build_glibc_elf_command(&sh, &script_args, &prefix, true)
        }
    };

    let err = cmd.exec();
    eprintln!("[fake-root] exec failed for '{}': {err}", resolved.display());
    127
}

pub fn run_sudo(args: &[String]) -> i32 {
    let prefix = ipc::default_prefix();
    let mut i = 0usize;
    let mut shell_mode = false;
    let mut login_shell = false;
    let mut target_user: Option<String> = None;

    while i < args.len() {
        let a = args[i].as_str();
        match a {
            "--" => {
                i += 1;
                break;
            }
            "-E" | "--preserve-env" | "-H" | "--set-home" | "-n" | "--non-interactive"
            | "-k" | "--reset-timestamp" | "-v" | "--validate" => {
                i += 1;
            }
            "-s" | "--shell" => {
                shell_mode = true;
                i += 1;
            }
            "-i" | "--login" => {
                shell_mode = true;
                login_shell = true;
                i += 1;
            }
            "-u" | "--user" => {
                if i + 1 >= args.len() {
                    eprintln!("[sudo] option '{a}' requires a username");
                    return 2;
                }
                target_user = Some(args[i + 1].clone());
                i += 2;
            }
            "-h" | "--help" => {
                println!(
                    "Yonux virtual-root sudo shim (forwards to fake-root)\n\
                     Usage: sudo [-E] [-u root] [-s|-i] [--] <command> [args...]"
                );
                return 0;
            }
            other if other.starts_with("--user=") => {
                target_user = Some(other["--user=".len()..].to_string());
                i += 1;
            }
            other if other.starts_with('-') && other.len() > 1 => {
                eprintln!("[sudo] unsupported flag '{other}'");
                return 2;
            }
            _ => break,
        }
    }

    if let Some(ref u) = target_user {
        if u != "root" && u != "0" {
            eprintln!("[sudo] only virtual user 'root' (0) is supported in non-root Yonux (got '{u}')");
            return 1;
        }
    }

    let rest = &args[i..];
    if shell_mode {
        let Some(bash) = find_glibc_shell(&prefix) else {
            eprintln!("[sudo] Glibc bash not installed. Run: pack-ctl fetch glibc");
            return 1;
        };
        let mut forward = vec![bash.to_string_lossy().into_owned()];
        if login_shell {
            forward.push("--login".to_string());
        }
        if !rest.is_empty() {
            forward.push("-c".to_string());
            forward.push(rest.join(" "));
        }
        return run_fake_root(&forward);
    }

    if rest.is_empty() {
        eprintln!("Usage: sudo [-E] [-u root] [-s|-i] [--] <command> [args...]");
        return 2;
    }

    run_fake_root(rest)
}

pub fn run_yonuxos(args: &[String]) -> i32 {
    let mut root_mode = false;
    let mut i = 0usize;
    while i < args.len() {
        match args[i].as_str() {
            "--root" | "-r" => {
                root_mode = true;
                i += 1;
            }
            "-h" | "--help" => {
                println!(
                    "YonuxOS — Clean Glibc-First Linux PC Environment (0% PRoot overhead)\n\
                     Usage: yonuxos [--root] [-c <command> | <bash-args...>]"
                );
                return 0;
            }
            "--" => {
                i += 1;
                break;
            }
            _ => break,
        }
    }

    let prefix = ipc::default_prefix();
    let glibc_prefix = prefix.join("glibc");
    let glibc_bash = glibc_prefix.join("bin/bash");
    if !glibc_bash.exists() {
        eprintln!(
            "[yonuxos] Glibc userspace not installed ({}). Run: pack-ctl fetch glibc",
            glibc_bash.display()
        );
        return 1;
    }
    if root_mode && !glibc_prefix.join("lib/libfakeroot_state.so").exists() {
        eprintln!("[yonuxos] libfakeroot_state.so missing. Run: pack-ctl fetch glibc");
        return 1;
    }

    let raw_home = std::env::var("HOME")
        .unwrap_or_else(|_| prefix.parent().unwrap_or(&prefix).join("home").to_string_lossy().into_owned());
    let home_str = raw_home.replace("/data/user/0/io.yonuxos", "/data/data/io.yonuxos");
    let home = PathBuf::from(&home_str);
    let local_bin = home.join(".local/bin");
    let clean_path = format!(
        "{}:{}:{}",
        glibc_prefix.join("bin").display(),
        local_bin.display(),
        prefix.join("bin").display()
    );

    let bash_args: Vec<String> = if i < args.len() {
        args[i..].to_vec()
    } else {
        vec!["--login".to_string()]
    };

    let mut cmd = build_glibc_elf_command(&glibc_bash, &bash_args, &prefix, root_mode);
    if let Ok(cwd) = std::env::current_dir() {
        let cwd_str = cwd.to_string_lossy();
        if cwd_str.starts_with("/data/user/0/io.yonuxos") {
            let norm_cwd = cwd_str.replacen("/data/user/0/io.yonuxos", "/data/data/io.yonuxos", 1);
            let norm_path = PathBuf::from(&norm_cwd);
            if norm_path.is_dir() {
                cmd.current_dir(&norm_path).env("PWD", &norm_cwd);
            }
        }
    }
    for var in ANDROID_ENV_VARS {
        cmd.env_remove(var);
    }
    cmd.env("YONUXOS_MODE", "1")
        .env("HOME", &home)
        .env("PATH", clean_path)
        .env("SHELL", &glibc_bash)
        .env("TERM", std::env::var("TERM").unwrap_or_else(|_| "xterm-256color".to_string()))
        .env("COLORTERM", "truecolor")
        .env("LANG", "en_US.UTF-8");

    if root_mode {
        cmd.env("USER", "root")
            .env("LOGNAME", "root")
            .env("PS1", "\\[\\033[1;32m\\]root@yonuxos\\[\\033[0m\\] \\[\\033[1;34m\\]\\W\\[\\033[0m\\] \\[\\033[1;32m\\]#\\[\\033[0m\\] ");
    } else {
        cmd.env("USER", "yonux")
            .env("LOGNAME", "yonux")
            .env("PS1", "\\[\\033[1;36m\\]yonuxos\\[\\033[0m\\] \\[\\033[1;34m\\]\\W\\[\\033[0m\\] \\[\\033[1;36m\\]$\\[\\033[0m\\] ");
    }

    let err = cmd.exec();
    eprintln!("[yonuxos] failed to launch {}: {err}", glibc_bash.display());
    127
}

fn dispatch_ipc(req: &ControlRequest) -> i32 {
    match ipc::send_control_command(req) {
        Ok(resp) => {
            if !resp.message.is_empty() {
                if resp.ok {
                    println!("{}", resp.message);
                } else {
                    eprintln!("{}", resp.message);
                }
            }
            if resp.ok {
                resp.exit_code
            } else if resp.exit_code != 0 {
                resp.exit_code
            } else {
                1
            }
        }
        Err(e) => {
            eprintln!("[termctl] {e}");
            1
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use tempfile::TempDir;

    #[test]
    fn detects_shebang_script_and_maps_to_glibc_shell() {
        let dir = TempDir::new().unwrap();
        let prefix = dir.path();
        fs::create_dir_all(prefix.join("glibc/bin")).unwrap();
        fs::write(prefix.join("glibc/bin/bash"), b"dummy").unwrap();
        let script = prefix.join("glibc/bin/ldd");
        fs::write(&script, b"#!/bin/bash\necho ldd 2.44\n").unwrap();

        let kind = inspect_target_kind(&script).unwrap();
        assert_eq!(
            kind,
            TargetKind::Script {
                interp: "/bin/bash".to_string(),
                opt_arg: None
            }
        );

        let (interp, args) = resolve_glibc_script_exec(&script, "/bin/bash", None, prefix);
        assert_eq!(interp, prefix.join("glibc/bin/bash"));
        assert_eq!(args, vec![script.to_string_lossy().into_owned()]);
    }
}
