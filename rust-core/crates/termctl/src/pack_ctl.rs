use crate::ipc;
use serde::Deserialize;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

const DEFAULT_PACK_BASE_URL: &str =
    "https://github.com/arisynn/yonux/releases/latest/download";

#[derive(Debug, Clone, Deserialize)]
struct PackIndex {
    packs: Vec<PackIndexEntry>,
}

#[derive(Debug, Clone, Deserialize)]
struct PackIndexEntry {
    pack_name: String,
    version: String,
    archive_file: String,
    sig_file: String,
}

fn resolve_pack_alias(name: &str) -> Vec<&'static str> {
    match name {
        "glibc" | "pack-glibc-arm64" => vec!["pack-glibc-arm64"],
        "gpu" | "mesa" | "turnip-zink" | "pack-gpu-turnip-zink-arm64" => {
            vec!["pack-gpu-turnip-zink-arm64"]
        }
        "box64" | "pack-box64-arm64" => vec!["pack-box64-arm64"],
        "turnip" | "adrenotools" | "driver-turnip-adrenotools-bionic" => {
            vec!["driver-turnip-adrenotools-bionic"]
        }
        "audio" | "virgl" | "x11-audio-virgl" | "pack-x11-audio-virgl-bionic" => {
            vec!["pack-x11-audio-virgl-bionic"]
        }
        "all" => vec![
            "pack-glibc-arm64",
            "pack-gpu-turnip-zink-arm64",
            "pack-box64-arm64",
            "driver-turnip-adrenotools-bionic",
            "pack-x11-audio-virgl-bionic",
        ],
        _ => Vec::new(),
    }
}

fn download_file(url: &str, dest: &Path, token: Option<&str>) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let mut cmd = Command::new("curl");
    cmd.args([
        "-fsSL",
        "--connect-timeout",
        "8",
        "--speed-time",
        "15",
        "--speed-limit",
        "1024",
        "--retry",
        "2",
    ]);
    if let Some(tok) = token {
        if !tok.is_empty() {
            cmd.args(["-H", &format!("Authorization: Bearer {tok}")]);
        }
    }
    let status = cmd
        .arg("-o")
        .arg(dest)
        .arg(url)
        .status()
        .map_err(|e| format!("failed to run curl: {e}"))?;
    if !status.success() {
        return Err(format!("curl failed for {url} (status={status})"));
    }
    Ok(())
}

fn run_pack_fetch(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!(
            "Usage: pack-ctl fetch <glibc|gpu|box64|turnip|audio|all> [--base-url=URL] [--token=TOKEN]"
        );
        return 2;
    }
    let mut base_url = std::env::var("YONUX_PACK_BASE_URL")
        .unwrap_or_else(|_| DEFAULT_PACK_BASE_URL.to_string());
    let mut token = std::env::var("GITHUB_TOKEN").ok();
    let mut targets: Vec<&'static str> = Vec::new();

    for a in args {
        if let Some(u) = a.strip_prefix("--base-url=") {
            base_url = u.trim_end_matches('/').to_string();
        } else if let Some(t) = a.strip_prefix("--token=") {
            token = Some(t.to_string());
        } else {
            let resolved = resolve_pack_alias(a);
            if resolved.is_empty() {
                eprintln!(
                    "Unknown pack target '{a}'. Expected: glibc | gpu | box64 | turnip | audio | all"
                );
                return 2;
            }
            for r in resolved {
                if !targets.contains(&r) {
                    targets.push(r);
                }
            }
        }
    }
    if targets.is_empty() {
        eprintln!("No pack specified. Expected: glibc | gpu | box64 | turnip | audio | all");
        return 2;
    }

    let prefix = ipc::default_prefix();
    let cache_dir = prefix.join("var/cache/yonux-packs");
    let pubkey_path = prefix.join("etc/pack_pubkey.hex");
    let pubkey = match fs::read_to_string(&pubkey_path) {
        Ok(s) => s.trim().to_string(),
        Err(e) => {
            eprintln!("failed reading pubkey {}: {e}", pubkey_path.display());
            return 1;
        }
    };

    let idx_path = cache_dir.join("index.json");
    let idx_url = format!("{}/index.json", base_url.trim_end_matches('/'));
    println!("Fetching pack index from {idx_url} ...");
    if let Err(e) = download_file(&idx_url, &idx_path, token.as_deref()) {
        eprintln!("failed fetching index.json: {e}");
        return 1;
    }
    let idx_raw = match fs::read_to_string(&idx_path) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("failed reading index.json: {e}");
            return 1;
        }
    };
    let index: PackIndex = match serde_json::from_str(&idx_raw) {
        Ok(i) => i,
        Err(e) => {
            eprintln!("invalid index.json: {e}");
            return 1;
        }
    };

    for pack_name in targets {
        let Some(entry) = index.packs.iter().find(|p| p.pack_name == pack_name) else {
            eprintln!("pack '{pack_name}' not found in index.json");
            return 1;
        };
        let arch_path = cache_dir.join(&entry.archive_file);
        let sig_path = cache_dir.join(&entry.sig_file);
        let arch_url = format!("{}/{}", base_url.trim_end_matches('/'), entry.archive_file);
        let sig_url = format!("{}/{}", base_url.trim_end_matches('/'), entry.sig_file);

        println!("Downloading {} v{} ...", entry.pack_name, entry.version);
        if let Err(e) = download_file(&sig_url, &sig_path, token.as_deref()) {
            eprintln!("download failed ({sig_url}): {e}");
            return 1;
        }
        if let Err(e) = download_file(&arch_url, &arch_path, token.as_deref()) {
            eprintln!("download failed ({arch_url}): {e}");
            return 1;
        }

        if pack_name == "driver-turnip-adrenotools-bionic" {
            match packmgr::install_gpu_driver_pack(
                &arch_path,
                Some(&sig_path),
                Some(&pubkey),
                &prefix,
                "turnip-bionic",
            ) {
                Ok(rep) => {
                    println!(
                        "Installed driver ({:?}) -> {}",
                        rep.slot, rep.driver_so_path
                    );
                }
                Err(e) => {
                    eprintln!("driver install failed: {e}");
                    return 1;
                }
            }
        } else {
            // Merge into $PREFIX/glibc safely by verifying into staging then copying over.
            let stage_dir = cache_dir.join(format!("stage_{pack_name}"));
            let _ = fs::remove_dir_all(&stage_dir);
            match packmgr::extract_verified_pack(&arch_path, &sig_path, &pubkey, &stage_dir, true) {
                Ok(report) => {
                    let src_glibc = stage_dir.join("glibc");
                    let dst_glibc = prefix.join("glibc");
                    let status = if src_glibc.exists() {
                        let _ = fs::create_dir_all(&dst_glibc);
                        Command::new("cp")
                            .args(["-a"])
                            .arg(format!("{}/.", src_glibc.display()))
                            .arg(&dst_glibc)
                            .status()
                    } else {
                        Command::new("cp")
                            .args(["-a"])
                            .arg(format!("{}/.", stage_dir.display()))
                            .arg(&prefix)
                            .status()
                    };
                    let _ = fs::remove_dir_all(&stage_dir);
                    match status {
                        Ok(st) if st.success() => println!(
                            "Installed {} v{} ({} files, {} ELFs 16KB-aligned)",
                            report.pack_name,
                            report.version,
                            report.files_extracted,
                            report.elf_files_checked
                        ),
                        Ok(st) => {
                            eprintln!("failed merging {} into prefix (status={st})", pack_name);
                            return 1;
                        }
                        Err(e) => {
                            eprintln!("failed invoking cp for {}: {e}", pack_name);
                            return 1;
                        }
                    }
                }
                Err(e) => {
                    let _ = fs::remove_dir_all(&stage_dir);
                    eprintln!("verification/extract failed for {}: {e}", pack_name);
                    return 1;
                }
            }
        }
    }
    0
}

pub fn run_pack_ctl(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: pack-ctl <fetch|keygen|sign|verify|install|status> ...");
        return 2;
    }

    match args[0].as_str() {
        "fetch" => run_pack_fetch(&args[1..]),
        "keygen" => {
            if args.len() < 3 {
                eprintln!("Usage: pack-ctl keygen <pubkey.hex> <secret.key>");
                return 2;
            }
            let kp = packmgr::generate_keypair();
            if let Err(e) = fs::write(&args[1], format!("{}\n", kp.public_key_hex)) {
                eprintln!("failed writing pubkey: {e}");
                return 1;
            }
            if let Err(e) = fs::write(&args[2], format!("{}\n", kp.secret_key_hex)) {
                eprintln!("failed writing secret key: {e}");
                return 1;
            }
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(&args[2], fs::Permissions::from_mode(0o600));
            }
            println!("generated Ed25519 keypair -> pub={}", args[1]);
            0
        }
        "sign" => {
            if args.len() < 6 {
                eprintln!(
                    "Usage: pack-ctl sign <archive.tar.zst> <pack_name> <version> <secret.key> <out.sig>"
                );
                return 2;
            }
            let secret = match fs::read_to_string(&args[4]) {
                Ok(s) => s,
                Err(e) => {
                    eprintln!("failed reading secret key: {e}");
                    return 1;
                }
            };
            match packmgr::sign_file(Path::new(&args[1]), &args[2], &args[3], secret.trim()) {
                Ok(manifest) => match packmgr::write_manifest(Path::new(&args[5]), &manifest) {
                    Ok(()) => {
                        println!(
                            "signed {} v{} sha256={} -> {}",
                            manifest.pack_name, manifest.version, manifest.sha256_hex, args[5]
                        );
                        0
                    }
                    Err(e) => {
                        eprintln!("failed writing manifest: {e}");
                        1
                    }
                },
                Err(e) => {
                    eprintln!("sign error: {e}");
                    1
                }
            }
        }
        "verify" => {
            if args.len() < 4 {
                eprintln!("Usage: pack-ctl verify <archive.tar.zst> <pack.sig> <pubkey.hex> [--check-16kb]");
                return 2;
            }
            let pubkey = match fs::read_to_string(&args[3]) {
                Ok(s) => s,
                Err(e) => {
                    eprintln!("failed reading pubkey: {e}");
                    return 1;
                }
            };
            let manifest = match packmgr::read_manifest(Path::new(&args[2])) {
                Ok(m) => m,
                Err(e) => {
                    eprintln!("failed reading sig manifest: {e}");
                    return 1;
                }
            };
            if let Err(e) = packmgr::verify_file(Path::new(&args[1]), &manifest, pubkey.trim()) {
                eprintln!("verification FAILED: {e}");
                return 1;
            }
            if args.iter().any(|a| a == "--check-16kb") {
                let tmp = std::env::temp_dir().join(format!("pack_verify_{}", std::process::id()));
                let _ = fs::remove_dir_all(&tmp);
                if let Err(e) = fs::create_dir_all(&tmp) {
                    eprintln!("failed creating temp dir: {e}");
                    return 1;
                }
                let audit = packmgr::archive::extract_tar_zst_safe(Path::new(&args[1]), &tmp)
                    .and_then(|files| {
                        packmgr::archive::audit_dir_elfs(&tmp, true).map(|elfs| (files, elfs))
                    });
                let _ = fs::remove_dir_all(&tmp);
                match audit {
                    Ok((files, elfs)) => {
                        println!(
                            "OK: signature valid, {files} files, {elfs} ELF files verified 16KB-aligned"
                        );
                        0
                    }
                    Err(e) => {
                        eprintln!("16KB ELF audit FAILED: {e}");
                        1
                    }
                }
            } else {
                println!(
                    "OK: {} v{} sha256={}",
                    manifest.pack_name, manifest.version, manifest.sha256_hex
                );
                0
            }
        }
        "install" => {
            if args.len() < 4 {
                eprintln!(
                    "Usage: pack-ctl install <archive.tar.zst> <pack.sig> <target_dir> [pubkey.hex]"
                );
                return 2;
            }
            let prefix = ipc::default_prefix();
            let pubkey_path = args
                .get(4)
                .map(PathBuf::from)
                .unwrap_or_else(|| prefix.join("etc").join("pack_pubkey.hex"));
            let pubkey = match fs::read_to_string(&pubkey_path) {
                Ok(s) => s,
                Err(e) => {
                    eprintln!("failed reading pubkey {}: {e}", pubkey_path.display());
                    return 1;
                }
            };
            match packmgr::extract_verified_pack(
                Path::new(&args[1]),
                Path::new(&args[2]),
                pubkey.trim(),
                Path::new(&args[3]),
                true,
            ) {
                Ok(report) => {
                    println!(
                        "Installed {} v{} ({} files, {} ELF checked 16KB) -> {}",
                        report.pack_name,
                        report.version,
                        report.files_extracted,
                        report.elf_files_checked,
                        report.target_dir
                    );
                    0
                }
                Err(e) => {
                    eprintln!("install FAILED (rolled back): {e}");
                    1
                }
            }
        }
        "status" => {
            let prefix = ipc::default_prefix();
            println!("PREFIX: {}", prefix.display());
            println!("glibc:  {}", if prefix.join("glibc/lib/ld-linux-aarch64.so.1").exists() { "installed" } else { "not installed" });
            println!("gpu:    {}", if prefix.join("glibc/share/vulkan/icd.d/freedreno_icd.aarch64.json").exists() { "installed" } else { "not installed" });
            println!("box64:  {}", if prefix.join("glibc/bin/box64").exists() { "installed" } else { "not installed" });
            println!("turnip: {}", if prefix.join("drivers/bionic-adrenotools").exists() { "installed" } else { "not installed" });
            println!("audio:  {}", if prefix.join("bin/pulseaudio").exists() { "installed" } else { "not installed" });
            println!("virgl:  {}", if prefix.join("bin/virgl_test_server_android").exists() { "installed" } else { "not installed" });
            0
        }
        other => {
            eprintln!("unknown pack-ctl subcommand: {other}");
            2
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolves_pack_aliases_and_parses_index_json() {
        assert_eq!(resolve_pack_alias("glibc"), vec!["pack-glibc-arm64"]);
        assert_eq!(resolve_pack_alias("gpu"), vec!["pack-gpu-turnip-zink-arm64"]);
        assert_eq!(resolve_pack_alias("box64"), vec!["pack-box64-arm64"]);
        assert_eq!(
            resolve_pack_alias("turnip"),
            vec!["driver-turnip-adrenotools-bionic"]
        );
        assert_eq!(
            resolve_pack_alias("audio"),
            vec!["pack-x11-audio-virgl-bionic"]
        );
        assert_eq!(
            resolve_pack_alias("virgl"),
            vec!["pack-x11-audio-virgl-bionic"]
        );
        assert_eq!(
            DEFAULT_PACK_BASE_URL,
            "https://github.com/arisynn/yonux/releases/latest/download"
        );
        assert_eq!(resolve_pack_alias("all").len(), 5);
        assert!(resolve_pack_alias("unknown").is_empty());

        let sample = r#"{
            "schema_version": 1,
            "packs": [
                {
                    "pack_name": "pack-glibc-arm64",
                    "version": "2.44-yonux1",
                    "archive_file": "pack-glibc-arm64.tar.zst",
                    "sig_file": "pack-glibc-arm64.sig"
                }
            ]
        }"#;
        let idx: PackIndex = serde_json::from_str(sample).unwrap();
        assert_eq!(idx.packs.len(), 1);
        assert_eq!(idx.packs[0].archive_file, "pack-glibc-arm64.tar.zst");
    }
}
