use crate::ipc;
use serde::Deserialize;
use std::collections::{BTreeMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

const REPOS: [&str; 3] = ["main", "x11", "gpkg"];
const BASE_URL: &str = "https://sync.termux-pacman.dev";

#[derive(Debug, Clone, Deserialize)]
struct PkgEntry {
    #[serde(rename = "FILENAME")]
    filename: String,
    #[serde(rename = "VERSION", default)]
    version: String,
    #[serde(rename = "DESC", default)]
    desc: String,
    #[serde(rename = "CSIZE", default)]
    csize: String,
    #[serde(rename = "SHA256SUM", default)]
    sha256sum: String,
    #[serde(rename = "DEPENDS", default)]
    depends: DependsField,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(untagged)]
enum DependsField {
    One(String),
    Many(Vec<String>),
}

impl Default for DependsField {
    fn default() -> Self {
        DependsField::Many(Vec::new())
    }
}

impl DependsField {
    fn items(&self) -> Vec<String> {
        match self {
            DependsField::One(s) => s
                .split_whitespace()
                .map(|x| x.to_string())
                .filter(|x| !x.is_empty())
                .collect(),
            DependsField::Many(v) => v.clone(),
        }
    }
}

fn cache_dir(prefix: &Path) -> PathBuf {
    prefix.join("var/cache/yonux-pkg")
}

fn strip_dep_version(dep: &str) -> &str {
    dep.split(&['=', '<', '>', ':'][..]).next().unwrap_or(dep)
}

fn load_indexes(prefix: &Path) -> BTreeMap<String, (String, PkgEntry)> {
    let mut map = BTreeMap::new();
    let dir = cache_dir(prefix);
    for repo in REPOS {
        let p = dir.join(format!("{repo}.json"));
        let Ok(raw) = fs::read_to_string(&p) else {
            continue;
        };
        let Ok(entries) = serde_json::from_str::<BTreeMap<String, PkgEntry>>(&raw) else {
            continue;
        };
        for (name, entry) in entries {
            map.entry(name).or_insert((repo.to_string(), entry));
        }
    }
    map
}

fn curl_download(url: &str, dest: &Path) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let status = Command::new("curl")
        .args(["-fsSL", "--retry", "3", "-o"])
        .arg(dest)
        .arg(url)
        .status()
        .map_err(|e| format!("failed to run curl: {e}"))?;
    if !status.success() {
        return Err(format!("curl failed for {url} (status={status})"));
    }
    Ok(())
}

fn update_indexes(prefix: &Path) -> i32 {
    let dir = cache_dir(prefix);
    for repo in REPOS {
        let url = format!("{BASE_URL}/{repo}/aarch64/{repo}.json");
        let dest = dir.join(format!("{repo}.json"));
        print!("Syncing {repo} ... ");
        match curl_download(&url, &dest) {
            Ok(()) => println!("OK"),
            Err(e) => {
                println!("FAILED ({e})");
                return 1;
            }
        }
    }
    0
}

fn resolve_deps(
    roots: &[String],
    index: &BTreeMap<String, (String, PkgEntry)>,
) -> Result<Vec<(String, String, PkgEntry)>, String> {
    let mut visited = HashSet::new();
    let mut ordered = Vec::new();
    let mut stack: Vec<String> = roots.iter().rev().cloned().collect();

    while let Some(name) = stack.pop() {
        if visited.contains(&name) {
            continue;
        }
        let Some((repo, entry)) = index.get(&name) else {
            continue;
        };
        visited.insert(name.clone());
        for dep in entry.depends.items() {
            let clean = strip_dep_version(&dep);
            if !visited.contains(clean) {
                stack.push(clean.to_string());
            }
        }
        ordered.push((repo.clone(), name, entry.clone()));
    }
    if ordered.is_empty() {
        return Err(format!("package(s) not found in index: {roots:?}"));
    }
    Ok(ordered)
}

pub fn run_yonux_pkg(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: yonux-pkg <update|search|info|install> [packages...]");
        return 2;
    }
    let prefix = ipc::default_prefix();
    match args[0].as_str() {
        "update" => update_indexes(&prefix),
        "search" => {
            if args.len() < 2 {
                eprintln!("Usage: yonux-pkg search <query>");
                return 2;
            }
            let q = args[1].to_ascii_lowercase();
            let index = load_indexes(&prefix);
            if index.is_empty() {
                eprintln!("No indexes cached. Run `yonux-pkg update` first.");
                return 1;
            }
            for (name, (repo, entry)) in index {
                if name.to_ascii_lowercase().contains(&q)
                    || entry.desc.to_ascii_lowercase().contains(&q)
                {
                    println!("{repo}/{name} {} — {}", entry.version, entry.desc);
                }
            }
            0
        }
        "info" => {
            if args.len() < 2 {
                eprintln!("Usage: yonux-pkg info <package>");
                return 2;
            }
            let index = load_indexes(&prefix);
            match index.get(&args[1]) {
                Some((repo, entry)) => {
                    println!("Repo    : {repo}");
                    println!("Name    : {}", args[1]);
                    println!("Version : {}", entry.version);
                    println!("Size    : {} bytes", entry.csize);
                    println!("SHA256  : {}", entry.sha256sum);
                    println!("Desc    : {}", entry.desc);
                    println!("Depends : {}", entry.depends.items().join(", "));
                    0
                }
                None => {
                    eprintln!("Package not found: {}", args[1]);
                    1
                }
            }
        }
        "install" => {
            if args.len() < 2 {
                eprintln!("Usage: yonux-pkg install <package> [packages...]");
                return 2;
            }
            let mut index = load_indexes(&prefix);
            if index.is_empty() {
                if update_indexes(&prefix) != 0 {
                    return 1;
                }
                index = load_indexes(&prefix);
            }
            let targets: Vec<String> = args[1..].to_vec();
            let plan = match resolve_deps(&targets, &index) {
                Ok(p) => p,
                Err(e) => {
                    eprintln!("[yonux-pkg] {e}");
                    return 1;
                }
            };
            let pkg_cache = cache_dir(&prefix).join("pkgs");
            for (repo, name, entry) in plan {
                let url = format!("{BASE_URL}/{repo}/aarch64/{}", entry.filename);
                let dest = pkg_cache.join(&entry.filename);
                println!("Fetching {repo}/{name} ({}) ...", entry.version);
                if !dest.exists() {
                    if let Err(e) = curl_download(&url, &dest) {
                        eprintln!("[yonux-pkg] {e}");
                        return 1;
                    }
                }
                if !entry.sha256sum.is_empty() {
                    let (actual, _) = match packmgr::crypto::sha256_file(&dest) {
                        Ok(v) => v,
                        Err(e) => {
                            eprintln!("[yonux-pkg] hash error: {e}");
                            return 1;
                        }
                    };
                    if !actual.eq_ignore_ascii_case(&entry.sha256sum) {
                        let _ = fs::remove_file(&dest);
                        eprintln!(
                            "[yonux-pkg] SHA256 mismatch for {}: expected {}, got {}",
                            name, entry.sha256sum, actual
                        );
                        return 1;
                    }
                }
                match packmgr::extract_pacman_pkg_relocated(&dest, &prefix, true) {
                    Ok(rep) => {
                        println!(
                            "Installed {name} ({} files, {} relocated, {} ELFs checked)",
                            rep.files_extracted, rep.replacements, rep.elfs_checked
                        );
                    }
                    Err(e) => {
                        eprintln!("[yonux-pkg] install error for {name}: {e}");
                        return 1;
                    }
                }
            }
            0
        }
        other => {
            eprintln!("unknown yonux-pkg subcommand: {other}");
            2
        }
    }
}
