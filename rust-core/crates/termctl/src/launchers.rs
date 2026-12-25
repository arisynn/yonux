use crate::ipc::{self, ControlRequest};
use std::os::unix::process::CommandExt;
use std::process::Command;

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
        eprintln!("Usage: grun <glibc-binary> [args...]");
        return 2;
    }
    let prefix = ipc::default_prefix();
    let glibc_prefix = prefix.join("glibc");
    let tmp = prefix.join("tmp");
    let loader = glibc_prefix.join("lib/ld-linux-aarch64.so.1");

    let mut cmd = if loader.exists() {
        let mut c = Command::new(&loader);
        c.arg(&args[0]).args(&args[1..]);
        c
    } else {
        let mut c = Command::new(&args[0]);
        c.args(&args[1..]);
        c
    };

    // Strip Bionic preload variables strictly so Glibc never loads Android .so files.
    cmd.env_remove("LD_PRELOAD")
        .env_remove("LD_LIBRARY_PATH")
        .env("GLIBC_PREFIX", &glibc_prefix)
        .env("TMPDIR", &tmp)
        .env("XDG_RUNTIME_DIR", tmp.join("runtime"))
        .env("SSL_CERT_FILE", prefix.join("etc/tls/cert.pem"));

    let err = cmd.exec();
    eprintln!("[grun] exec failed: {err}");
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
        eprintln!("Usage: fake-root <command> [args...]");
        return 2;
    }
    let prefix = ipc::default_prefix();
    let glibc_shim = prefix.join("glibc/lib/libfakeroot_state.so");
    let state_file = prefix.join("tmp/fakeroot.state");
    let mut cmd = Command::new(&args[0]);
    cmd.args(&args[1..])
        .env("FAKEROOT_STATE_FILE", state_file);
    if glibc_shim.exists() {
        cmd.env("LD_PRELOAD", glibc_shim);
    }
    let err = cmd.exec();
    eprintln!("[fake-root] exec failed for '{}': {err}", args[0]);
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
            } else {
                if resp.exit_code != 0 {
                    resp.exit_code
                } else {
                    1
                }
            }
        }
        Err(e) => {
            eprintln!("[termctl] {e}");
            1
        }
    }
}
