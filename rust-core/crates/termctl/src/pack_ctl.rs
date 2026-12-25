use crate::ipc;
use std::fs;
use std::path::Path;

pub fn run_pack_ctl(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: pack-ctl <keygen|sign|verify|install|status> ...");
        return 2;
    }

    match args[0].as_str() {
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
                .map(std::path::PathBuf::from)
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
            println!("glibc:  {}", if prefix.join("glibc").exists() { "installed" } else { "not installed" });
            println!("box64:  {}", if prefix.join("glibc/bin/box64").exists() { "installed" } else { "not installed" });
            0
        }
        other => {
            eprintln!("unknown pack-ctl subcommand: {other}");
            2
        }
    }
}
