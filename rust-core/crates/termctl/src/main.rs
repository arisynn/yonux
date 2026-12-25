mod gpu_driver;
mod ipc;
mod launchers;
mod pack_ctl;
mod perf_run;
mod yonux_pkg;

use std::path::Path;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let invoked = Path::new(args.first().map(String::as_str).unwrap_or("termctl"))
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| "termctl".to_string());

    let (cmd, rest): (&str, &[String]) = match invoked.as_str() {
        "x11-start" | "x11-stop" | "pack-ctl" | "gpu-driver" | "perf-run" | "grun"
        | "run-x64" | "as-shell" | "fix-phantom-killer" | "yonux-pkg" | "fake-root" | "sudo"
        | "yonuxos" => (invoked.as_str(), &args[1..]),
        _ => {
            if args.len() < 2 {
                print_help();
                std::process::exit(0);
            }
            (args[1].as_str(), &args[2..])
        }
    };

    let code = match cmd {
        "x11-start" => launchers::run_x11_start(rest),
        "x11-stop" => launchers::run_x11_stop(),
        "pack-ctl" => pack_ctl::run_pack_ctl(rest),
        "gpu-driver" => gpu_driver::run_gpu_driver(rest),
        "perf-run" => perf_run::run_perf_run(rest),
        "grun" => launchers::run_grun(rest),
        "run-x64" => launchers::run_x64(rest),
        "fake-root" => launchers::run_fake_root(rest),
        "sudo" => launchers::run_sudo(rest),
        "yonuxos" => launchers::run_yonuxos(rest),
        "as-shell" => launchers::run_as_shell(rest),
        "fix-phantom-killer" => launchers::run_fix_phantom_killer(),
        "yonux-pkg" => yonux_pkg::run_yonux_pkg(rest),
        "relocate" => run_relocate(rest),
        "extract-pkg" => run_extract_pkg(rest),
        "--help" | "-h" | "help" => {
            print_help();
            0
        }
        other => {
            eprintln!("Unknown command: {other}");
            print_help();
            2
        }
    };

    std::process::exit(code);
}

fn run_relocate(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: termctl relocate <dir>");
        return 2;
    }
    match packmgr::relocate_tree(Path::new(&args[0])) {
        Ok(rep) => {
            println!("{}", serde_json::to_string_pretty(&rep).unwrap());
            0
        }
        Err(e) => {
            eprintln!("relocate FAILED: {e}");
            1
        }
    }
}

fn run_extract_pkg(args: &[String]) -> i32 {
    if args.len() < 2 {
        eprintln!("Usage: termctl extract-pkg <pkg.tar.xz|zst> <prefix_dir> [--no-16kb]");
        return 2;
    }
    let require_16kb = !args.iter().any(|a| a == "--no-16kb");
    match packmgr::extract_pacman_pkg_relocated(
        Path::new(&args[0]),
        Path::new(&args[1]),
        require_16kb,
    ) {
        Ok(rep) => {
            println!("{}", serde_json::to_string_pretty(&rep).unwrap());
            0
        }
        Err(e) => {
            eprintln!("extract-pkg FAILED: {e}");
            1
        }
    }
}

fn print_help() {
    println!(
        "Yonux Control CLI (yonuxctl / termctl v0.2.1)\n\
         Subcommands / symlinks:\n\
         \x20 yonux-pkg <update|search|info|install> [pkg...]\n\
         \x20 yonuxos [--root] [-c <cmd>]\n\
         \x20 sudo [-E] [-u root] [-s|-i] [--] <command> [args...]\n\
         \x20 fake-root <glibc-command> [args...]\n\
         \x20 grun <glibc-binary-or-script> [args...]\n\
         \x20 run-x64 [--profile=fast|compat] <x86_64-binary> [args...]\n\
         \x20 pack-ctl <fetch|keygen|sign|verify|install|status> ...\n\
         \x20 x11-start [--gpu=auto|turnip|vkproxy|virgl|software] [--dpi=N] [wm/app]\n\
         \x20 x11-stop\n\
         \x20 gpu-driver <inspect|install|list> ...\n\
         \x20 perf-run <command> [args...]\n\
         \x20 as-shell [--pair <host:port> <code> | --bootstrap <host:port> | <cmd>]\n\
         \x20 fix-phantom-killer\n\
         \x20 relocate <dir>\n\
         \x20 extract-pkg <pkg.tar.xz|zst> <prefix_dir> [--no-16kb]"
    );
}
