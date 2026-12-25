use crate::ipc;
use serde::Deserialize;
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

const REPOS: [&str; 3] = ["main", "x11", "gpkg"];

/// Ordered fallback mirrors for `termux-pacman` (`ftp.agdsn.de` & `mirror.clarkson.edu` first,
/// `sync.termux-pacman.dev` last) so ISP blocks/throttling never hang `yonux-pkg`.
pub const MIRRORS: [&str; 3] = [
    "https://ftp.agdsn.de/termux-pacman",
    "https://mirror.clarkson.edu/termux-pacman",
    "https://sync.termux-pacman.dev",
];

const CONNECT_TIMEOUT_SECS: &str = "5";
const INDEX_MAX_TIME_SECS: &str = "8";
const PKG_CONNECT_TIMEOUT_SECS: &str = "8";
const PKG_STALL_TIME_SECS: &str = "8";
const PKG_STALL_SPEED_BPS: &str = "1024";

/// Core bootstrap-managed packages that Yonux ships natively; skip transitive pulls so upstream
/// `termux-tools` / `termux-exec` / `resolv-conf` never clobber Yonux's prefix config.
const YONUX_BOOTSTRAP_SKIP: [&str; 3] = ["termux-tools", "termux-exec", "resolv-conf"];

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
    #[serde(rename = "PROVIDES", default)]
    provides: DependsField,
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

fn installed_db_path(prefix: &Path) -> PathBuf {
    prefix.join("var/lib/yonux-pkg/installed.json")
}

fn load_installed(prefix: &Path) -> BTreeMap<String, String> {
    let p = installed_db_path(prefix);
    fs::read_to_string(p)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_installed(prefix: &Path, db: &BTreeMap<String, String>) {
    let p = installed_db_path(prefix);
    if let Some(parent) = p.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(json) = serde_json::to_string_pretty(db) {
        let _ = fs::write(p, format!("{json}\n"));
    }
}

fn strip_dep_version(dep: &str) -> &str {
    dep.split(&['=', '<', '>', ':'][..]).next().unwrap_or(dep)
}

fn mirror_list(preferred: Option<&str>) -> Vec<String> {
    let mut out = Vec::new();
    if let Some(pref) = preferred {
        let p = pref.trim_end_matches('/').to_string();
        if !p.is_empty() {
            out.push(p);
        }
    }
    if let Ok(override_url) = std::env::var("YONUX_PKG_MIRROR") {
        let trimmed = override_url.trim().trim_end_matches('/');
        if !trimmed.is_empty() && !out.contains(&trimmed.to_string()) {
            out.push(trimmed.to_string());
        }
    }
    for m in MIRRORS {
        let s = m.to_string();
        if !out.contains(&s) {
            out.push(s);
        }
    }
    out
}

/// Maps common Linux/X11 package aliases absent from `termux-pacman` (e.g., `xterm` -> `aterm`).
fn resolve_package_alias<'a>(
    name: &'a str,
    index: &BTreeMap<String, (String, PkgEntry)>,
) -> (&'a str, Option<(&'static str, &'static str)>) {
    if index.contains_key(name) {
        return (name, None);
    }
    match name {
        "xterm" if index.contains_key("aterm") => ("aterm", Some(("xterm", "aterm"))),
        _ => (name, None),
    }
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

fn build_provides_map(index: &BTreeMap<String, (String, PkgEntry)>) -> BTreeMap<String, String> {
    let mut map = BTreeMap::new();
    for (name, (_, entry)) in index {
        for p in entry.provides.items() {
            let clean = strip_dep_version(&p);
            if !clean.is_empty() && !index.contains_key(clean) {
                map.entry(clean.to_string()).or_insert_with(|| name.clone());
            }
        }
    }
    map
}

fn curl_download_once(url: &str, dest: &Path, is_index: bool) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = dest.with_extension("part");
    let _ = fs::remove_file(&tmp);

    let mut cmd = Command::new("curl");
    cmd.args(["-fsSL", "--retry", "0"]);
    if is_index {
        cmd.args([
            "--connect-timeout",
            CONNECT_TIMEOUT_SECS,
            "--max-time",
            INDEX_MAX_TIME_SECS,
        ]);
    } else {
        cmd.args([
            "--connect-timeout",
            PKG_CONNECT_TIMEOUT_SECS,
            "--speed-time",
            PKG_STALL_TIME_SECS,
            "--speed-limit",
            PKG_STALL_SPEED_BPS,
        ]);
    }
    let status = cmd
        .arg("-o")
        .arg(&tmp)
        .arg(url)
        .status()
        .map_err(|e| format!("failed to run curl: {e}"))?;
    if !status.success() {
        let _ = fs::remove_file(&tmp);
        return Err(format!("curl failed for {url} (status={status})"));
    }
    fs::rename(&tmp, dest).map_err(|e| format!("failed moving download into place: {e}"))?;
    Ok(())
}

fn download_with_fallback(
    rel_path: &str,
    dest: &Path,
    preferred_mirror: Option<&str>,
    is_index: bool,
) -> Result<String, String> {
    let mirrors = mirror_list(preferred_mirror);
    let mut errors = Vec::new();
    for mirror in mirrors {
        let url = format!("{}/{}", mirror.trim_end_matches('/'), rel_path.trim_start_matches('/'));
        match curl_download_once(&url, dest, is_index) {
            Ok(()) => return Ok(mirror),
            Err(e) => {
                eprintln!("  mirror {} unavailable ({e}), trying next...", mirror);
                errors.push(format!("{mirror}: {e}"));
            }
        }
    }
    Err(format!("all mirrors failed for {rel_path}: {}", errors.join(" | ")))
}

fn update_indexes(prefix: &Path) -> i32 {
    let dir = cache_dir(prefix);
    let mut active_mirror: Option<String> = None;
    for repo in REPOS {
        let rel = format!("{repo}/aarch64/{repo}.json");
        let dest = dir.join(format!("{repo}.json"));
        print!("Syncing {repo} ... ");
        match download_with_fallback(&rel, &dest, active_mirror.as_deref(), true) {
            Ok(used) => {
                println!("OK ({used})");
                active_mirror = Some(used);
            }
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
) -> Result<(Vec<(String, String, PkgEntry)>, Vec<(&'static str, &'static str)>), String> {
    let provides = build_provides_map(index);
    let mut resolved_roots = Vec::new();
    let mut aliases_used = Vec::new();
    let mut missing = Vec::new();

    for r in roots {
        let clean = strip_dep_version(r);
        let (mapped, alias) = resolve_package_alias(clean, index);
        if let Some((from_a, to_a)) = alias {
            println!(
                "[yonux-pkg] alias: '{from_a}' -> '{to_a}' (termux-pacman x11; provides $PREFIX/bin/{from_a})"
            );
            aliases_used.push((from_a, to_a));
        }
        if index.contains_key(mapped) {
            resolved_roots.push(mapped.to_string());
        } else if let Some(provider) = provides.get(mapped) {
            resolved_roots.push(provider.clone());
        } else {
            missing.push(r.clone());
        }
    }

    if !missing.is_empty() {
        return Err(format!("package(s) not found in index: {}", missing.join(", ")));
    }

    let root_set: BTreeSet<String> = resolved_roots.iter().cloned().collect();
    let mut visited = HashSet::new();
    let mut ordered = Vec::new();
    let mut stack: Vec<String> = resolved_roots.into_iter().rev().collect();

    while let Some(name) = stack.pop() {
        if visited.contains(&name) {
            continue;
        }
        if !root_set.contains(&name) && YONUX_BOOTSTRAP_SKIP.contains(&name.as_str()) {
            visited.insert(name);
            continue;
        }
        let resolved_name = if index.contains_key(&name) {
            name.clone()
        } else if let Some(prov) = provides.get(&name) {
            prov.clone()
        } else {
            continue;
        };
        if visited.contains(&resolved_name) {
            continue;
        }
        let Some((repo, entry)) = index.get(&resolved_name) else {
            continue;
        };
        visited.insert(resolved_name.clone());
        for dep in entry.depends.items() {
            let clean = strip_dep_version(&dep);
            if !visited.contains(clean) {
                stack.push(clean.to_string());
            }
        }
        ordered.push((repo.clone(), resolved_name, entry.clone()));
    }
    if ordered.is_empty() {
        return Err(format!("package(s) not found in index: {roots:?}"));
    }
    Ok((ordered, aliases_used))
}

pub fn run_yonux_pkg(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: yonux-pkg <update|search|info|install> [--reinstall] [packages...]");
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
            let (mapped, _) = resolve_package_alias(&args[1], &index);
            match index.get(mapped) {
                Some((repo, entry)) => {
                    println!("Repo    : {repo}");
                    println!("Name    : {mapped}");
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
            let mut reinstall = false;
            let mut targets = Vec::new();
            for a in &args[1..] {
                if a == "--reinstall" || a == "--force" {
                    reinstall = true;
                } else {
                    targets.push(a.clone());
                }
            }
            if targets.is_empty() {
                eprintln!("Usage: yonux-pkg install [--reinstall] <package> [packages...]");
                return 2;
            }
            let mut index = load_indexes(&prefix);
            if index.is_empty() {
                if update_indexes(&prefix) != 0 {
                    return 1;
                }
                index = load_indexes(&prefix);
            }
            let (plan, aliases_used) = match resolve_deps(&targets, &index) {
                Ok(p) => p,
                Err(e) => {
                    eprintln!("[yonux-pkg] {e}");
                    return 1;
                }
            };
            let explicit_set: HashSet<String> = targets
                .iter()
                .map(|t| resolve_package_alias(strip_dep_version(t), &index).0.to_string())
                .collect();
            let mut installed_db = load_installed(&prefix);
            let pkg_cache = cache_dir(&prefix).join("pkgs");
            let mut active_mirror: Option<String> = None;

            for (repo, name, entry) in plan {
                if !reinstall
                    && !explicit_set.contains(&name)
                    && installed_db.get(&name).map(String::as_str) == Some(entry.version.as_str())
                {
                    continue;
                }
                let rel = format!("{repo}/aarch64/{}", entry.filename);
                let dest = pkg_cache.join(&entry.filename);
                println!("Fetching {repo}/{name} ({}) ...", entry.version);
                if !dest.exists() {
                    match download_with_fallback(&rel, &dest, active_mirror.as_deref(), false) {
                        Ok(used) => active_mirror = Some(used),
                        Err(e) => {
                            eprintln!("[yonux-pkg] {e}");
                            return 1;
                        }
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
                        installed_db.insert(name, entry.version);
                    }
                    Err(e) => {
                        eprintln!("[yonux-pkg] install error for {name}: {e}");
                        return 1;
                    }
                }
            }
            save_installed(&prefix, &installed_db);

            // Create compatibility symlinks for aliased packages (e.g. $PREFIX/bin/xterm -> aterm)
            for (alias_bin, target_bin) in aliases_used {
                let target_path = prefix.join("bin").join(target_bin);
                let alias_path = prefix.join("bin").join(alias_bin);
                if target_path.exists() && alias_path.symlink_metadata().is_err() {
                    #[cfg(unix)]
                    let _ = std::os::unix::fs::symlink(target_bin, &alias_path);
                    println!("Linked {} -> {}", alias_path.display(), target_bin);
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mirrors_have_agdsn_and_clarkson_before_sync() {
        assert_eq!(
            MIRRORS,
            [
                "https://ftp.agdsn.de/termux-pacman",
                "https://mirror.clarkson.edu/termux-pacman",
                "https://sync.termux-pacman.dev",
            ]
        );
        let ordered = mirror_list(Some("https://mirror.clarkson.edu/termux-pacman"));
        assert_eq!(ordered[0], "https://mirror.clarkson.edu/termux-pacman");
        assert!(ordered.contains(&"https://ftp.agdsn.de/termux-pacman".to_string()));
        assert!(ordered.contains(&"https://sync.termux-pacman.dev".to_string()));
    }

    #[test]
    fn resolves_xterm_alias_to_aterm_when_missing() {
        let mut idx = BTreeMap::new();
        idx.insert(
            "aterm".to_string(),
            (
                "x11".to_string(),
                PkgEntry {
                    filename: "aterm-1.0.1-aarch64.pkg.tar.xz".to_string(),
                    version: "1.0.1".to_string(),
                    desc: "AfterStep terminal".to_string(),
                    csize: "100".to_string(),
                    sha256sum: String::new(),
                    depends: DependsField::default(),
                    provides: DependsField::default(),
                },
            ),
        );
        let (plan, aliases) = resolve_deps(&["xterm".to_string()], &idx).unwrap();
        assert_eq!(plan.len(), 1);
        assert_eq!(plan[0].1, "aterm");
        assert_eq!(aliases, vec![("xterm", "aterm")]);
    }
}
