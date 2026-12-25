use crate::ipc;
use std::fs;
use std::path::Path;

pub fn run_gpu_driver(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: gpu-driver <inspect|install|list> ...");
        return 2;
    }
    let prefix = ipc::default_prefix();

    match args[0].as_str() {
        "inspect" => {
            if args.len() < 2 {
                eprintln!("Usage: gpu-driver inspect <driver.so>");
                return 2;
            }
            match packmgr::inspect_elf_file(Path::new(&args[1])) {
                Ok(report) => {
                    println!("{}", serde_json::to_string_pretty(&report).unwrap());
                    0
                }
                Err(e) => {
                    eprintln!("inspect failed: {e}");
                    1
                }
            }
        }
        "install" => {
            if args.len() < 3 {
                eprintln!("Usage: gpu-driver install <name> <driver.so|pack.adpkg|pack.tar.zst> [sig] [pubkey.hex]");
                return 2;
            }
            let sig = args.get(3).map(|s| Path::new(s.as_str()));
            let pubkey_buf = args
                .get(4)
                .and_then(|p| fs::read_to_string(p).ok());
            match packmgr::install_gpu_driver_pack(
                Path::new(&args[2]),
                sig,
                pubkey_buf.as_deref().map(str::trim),
                &prefix,
                &args[1],
            ) {
                Ok(report) => {
                    println!("{}", serde_json::to_string_pretty(&report).unwrap());
                    0
                }
                Err(e) => {
                    eprintln!("driver install rejected: {e}");
                    1
                }
            }
        }
        "list" => {
            let bionic_dir = prefix.join("drivers/bionic-adrenotools");
            let glibc_dir = prefix.join("glibc/drivers/turnip-kgsl");
            println!("=== Bionic AdrenoTools (:x11) ===");
            list_dir(&bionic_dir);
            println!("=== Glibc Turnip KGSL (Direct) ===");
            list_dir(&glibc_dir);
            0
        }
        other => {
            eprintln!("unknown gpu-driver subcommand: {other}");
            2
        }
    }
}

fn list_dir(path: &Path) {
    match fs::read_dir(path) {
        Ok(rd) => {
            let mut found = false;
            for e in rd.flatten() {
                found = true;
                println!("  - {}", e.file_name().to_string_lossy());
            }
            if !found {
                println!("  (empty)");
            }
        }
        Err(_) => println!("  (not initialized)"),
    }
}
