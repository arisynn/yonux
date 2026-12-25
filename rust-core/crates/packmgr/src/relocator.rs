use crate::archive::{self, ArchiveError};
use serde::{Deserialize, Serialize};
use std::fs::{self, File};
use std::io::Read;
use std::path::Path;
use tar::{Archive, EntryType};
use xz2::read::XzDecoder;
use zstd::stream::read::Decoder as ZstdDecoder;

/// Exact 21-byte prefix strings:
/// `len("/data/data/com.termux") == len("/data/data/io.yonuxos") == 21`
/// Therefore every ELF `.rodata`, `PT_INTERP`, and `DT_RUNPATH` entry stays byte-aligned!
pub const OLD_PREFIX: &[u8] = b"/data/data/com.termux";
pub const NEW_PREFIX: &[u8] = b"/data/data/io.yonuxos";
pub const OLD_PREFIX_STR: &str = "/data/data/com.termux";
pub const NEW_PREFIX_STR: &str = "/data/data/io.yonuxos";
pub const PACMAN_USR_STRIP: &str = "data/data/com.termux/files/usr/";
pub const PACMAN_YONUX_USR_STRIP: &str = "data/data/io.yonuxos/files/usr/";

/// Yonux-managed runtime files that upstream `com.termux` packages (like `termux-tools` or
/// `resolv-conf`) must not clobber once installed on a live device prefix.
fn is_yonux_protected_rel(rel: &str) -> bool {
    matches!(
        rel,
        "bin/termctl"
            | "bin/yonuxctl"
            | "bin/yonux-pkg"
            | "bin/pkg"
            | "bin/x11-start"
            | "bin/x11-stop"
            | "bin/pack-ctl"
            | "bin/gpu-driver"
            | "bin/perf-run"
            | "bin/grun"
            | "bin/run-x64"
            | "bin/fake-root"
            | "bin/sudo"
            | "bin/yonuxos"
            | "bin/as-shell"
            | "bin/fix-phantom-killer"
            | "lib/libtermux_exec.so"
            | "etc/profile"
            | "etc/bash.bashrc"
            | "etc/motd"
            | "etc/motd-playstore"
            | "etc/motd.sh"
            | "etc/pacman.conf"
            | "etc/pack_pubkey.hex"
            | "etc/resolv.conf"
            | "etc/pacman.d/mirrorlist"
            | "etc/pacman.d/mirrorlist-glibc"
            | "etc/pacman.d/mirrorlist-yonux"
            | "glibc/etc/os-release"
            | "glibc/etc/ld.so.preload"
            | "glibc/etc/passwd"
            | "glibc/etc/group"
            | "glibc/etc/hosts"
            | "glibc/etc/resolv.conf"
            | "glibc/etc/profile"
            | "glibc/etc/bash.bashrc"
            | "glibc/bin/sudo"
            | "glibc/bin/yonuxos"
    )
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct RelocateReport {
    pub files_scanned: usize,
    pub files_modified: usize,
    pub symlinks_modified: usize,
    pub replacements: usize,
    pub files_extracted: usize,
    pub elfs_checked: usize,
}

/// Replaces every occurrence of `OLD_PREFIX` with `NEW_PREFIX` in place without changing length.
pub fn relocate_bytes_in_place(buf: &mut [u8]) -> usize {
    debug_assert_eq!(OLD_PREFIX.len(), NEW_PREFIX.len());
    let pat_len = OLD_PREFIX.len();
    if buf.len() < pat_len {
        return 0;
    }
    let mut count = 0usize;
    let mut i = 0usize;
    while i + pat_len <= buf.len() {
        if &buf[i..i + pat_len] == OLD_PREFIX {
            buf[i..i + pat_len].copy_from_slice(NEW_PREFIX);
            count += 1;
            i += pat_len;
        } else {
            i += 1;
        }
    }
    count
}

/// Relocates an extracted filesystem tree in place, preserving all Unix file permissions
/// and re-targeting symlinks referencing `/data/data/com.termux` to `/data/data/io.yonuxos`.
pub fn relocate_tree(root: &Path) -> Result<RelocateReport, ArchiveError> {
    let mut report = RelocateReport::default();
    let mut stack = vec![root.to_path_buf()];

    while let Some(dir) = stack.pop() {
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            let meta = fs::symlink_metadata(&path)?;

            if meta.file_type().is_symlink() {
                let target = fs::read_link(&path)?;
                let target_str = target.to_string_lossy();
                if target_str.contains(OLD_PREFIX_STR) {
                    let replaced = target_str.replace(OLD_PREFIX_STR, NEW_PREFIX_STR);
                    fs::remove_file(&path)?;
                    #[cfg(unix)]
                    std::os::unix::fs::symlink(&replaced, &path)?;
                    report.symlinks_modified += 1;
                    report.replacements += 1;
                }
                continue;
            }

            if meta.is_dir() {
                stack.push(path);
                continue;
            }

            if meta.is_file() {
                report.files_scanned += 1;
                let mut data = fs::read(&path)?;
                let count = relocate_bytes_in_place(&mut data);
                if count > 0 {
                    #[cfg(unix)]
                    let mode = {
                        use std::os::unix::fs::PermissionsExt;
                        meta.permissions().mode()
                    };
                    // Write to sibling temp file and rename atomically to avoid corrupting running/readonly files.
                    let parent = path.parent().unwrap_or_else(|| Path::new("."));
                    let tmp_path = parent.join(format!(
                        ".reloc_{}_{}",
                        std::process::id(),
                        path.file_name().unwrap_or_default().to_string_lossy()
                    ));
                    // Ensure writable temporarily if upstream file had mode 0444.
                    fs::write(&tmp_path, &data)?;
                    #[cfg(unix)]
                    {
                        use std::os::unix::fs::PermissionsExt;
                        let _ = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(mode));
                    }
                    fs::rename(&tmp_path, &path)?;
                    report.files_modified += 1;
                    report.replacements += count;
                }
            }
        }
    }

    Ok(report)
}

/// Counts remaining occurrences of `/data/data/com.termux` in files and symlinks inside `root`.
pub fn count_stale_termux_refs(root: &Path) -> Result<usize, ArchiveError> {
    let mut stale = 0usize;
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            let meta = fs::symlink_metadata(&path)?;
            if meta.file_type().is_symlink() {
                if fs::read_link(&path)?.to_string_lossy().contains(OLD_PREFIX_STR) {
                    stale += 1;
                }
            } else if meta.is_dir() {
                stack.push(path);
            } else if meta.is_file() {
                let mut data = fs::read(&path)?;
                stale += relocate_bytes_in_place(&mut data);
            }
        }
    }
    Ok(stale)
}

/// Extracts an upstream `termux-pacman` `.pkg.tar.xz` or `.pkg.tar.zst` archive directly into
/// `prefix_dir`, stripping `data/data/com.termux/files/usr/` (or `data/data/io.yonuxos/files/usr/`),
/// skipping pacman metadata files, relocating every file & symlink to `/data/data/io.yonuxos`,
/// and auditing ARM64 16KB ELFs.
pub fn extract_pacman_pkg_relocated(
    pkg_path: &Path,
    prefix_dir: &Path,
    require_16kb_arm64: bool,
) -> Result<RelocateReport, ArchiveError> {
    fs::create_dir_all(prefix_dir)?;
    let ext = pkg_path
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();

    let file = File::open(pkg_path)?;
    let reader: Box<dyn Read> = if ext == "xz" {
        Box::new(XzDecoder::new(file))
    } else if ext == "zst" {
        Box::new(ZstdDecoder::new(file)?)
    } else {
        Box::new(file)
    };

    let mut archive = Archive::new(reader);
    let mut report = RelocateReport::default();

    for entry_res in archive.entries()? {
        let mut entry = entry_res?;
        let raw_path = entry.path()?.into_owned();
        let raw_str = raw_path.to_string_lossy();

        // Skip pacman metadata dotfiles at archive root.
        if raw_str.starts_with('.') && !raw_str.starts_with("./") {
            continue;
        }
        let trimmed = raw_str.strip_prefix("./").unwrap_or(&raw_str);
        if trimmed.is_empty()
            || trimmed == ".BUILDINFO"
            || trimmed == ".MTREE"
            || trimmed == ".PKGINFO"
            || trimmed == ".INSTALL"
        {
            continue;
        }

        let (from_upstream_termux, rel_str) = if let Some(r) = trimmed.strip_prefix(PACMAN_USR_STRIP)
        {
            if r.is_empty() {
                continue;
            }
            (true, r)
        } else if let Some(r) = trimmed.strip_prefix(PACMAN_YONUX_USR_STRIP) {
            if r.is_empty() {
                continue;
            }
            (false, r)
        } else {
            continue;
        };
        let clean_rel = archive::sanitize_relative_path(Path::new(rel_str))?;
        if clean_rel.as_os_str().is_empty() {
            continue;
        }

        let out_path = prefix_dir.join(&clean_rel);
        let entry_type = entry.header().entry_type();

        // Preserve Yonux-owned bootstrap files if already present on disk when extracting upstream packages.
        if from_upstream_termux
            && is_yonux_protected_rel(&clean_rel.to_string_lossy())
            && out_path.symlink_metadata().is_ok()
        {
            continue;
        }

        match entry_type {
            EntryType::Directory => {
                fs::create_dir_all(&out_path)?;
            }
            EntryType::Regular | EntryType::GNUSparse => {
                if let Some(p) = out_path.parent() {
                    fs::create_dir_all(p)?;
                }
                let mut data = Vec::new();
                entry.read_to_end(&mut data)?;
                let reps = relocate_bytes_in_place(&mut data);
                report.files_scanned += 1;
                if reps > 0 {
                    report.files_modified += 1;
                    report.replacements += reps;
                }
                if out_path.symlink_metadata().is_ok() {
                    let _ = fs::remove_file(&out_path);
                }
                fs::write(&out_path, &data)?;
                #[cfg(unix)]
                if let Ok(mode) = entry.header().mode() {
                    use std::os::unix::fs::PermissionsExt;
                    let _ = fs::set_permissions(&out_path, fs::Permissions::from_mode(mode));
                }
                if data.len() >= 16 && &data[..4] == b"\x7fELF" {
                    let elf_rep = crate::elf_validator::inspect_elf_bytes(&data)?;
                    report.elfs_checked += 1;
                    if require_16kb_arm64
                        && elf_rep.machine == goblin::elf::header::EM_AARCH64
                        && elf_rep.pt_load_count > 0
                        && !elf_rep.is_16kb_aligned
                    {
                        return Err(ArchiveError::Not16KbAligned {
                            path: out_path.display().to_string(),
                            min_align: elf_rep.min_load_align,
                            max_align: elf_rep.max_load_align,
                        });
                    }
                }
                report.files_extracted += 1;
            }
            EntryType::Symlink => {
                let raw_link = entry
                    .link_name()?
                    .ok_or_else(|| ArchiveError::UnsafeLink(clean_rel.display().to_string()))?
                    .into_owned();
                let mut link_str = raw_link.to_string_lossy().into_owned();
                if link_str.contains(OLD_PREFIX_STR) {
                    link_str = link_str.replace(OLD_PREFIX_STR, NEW_PREFIX_STR);
                    report.symlinks_modified += 1;
                    report.replacements += 1;
                }
                // Allow internal absolute links strictly inside /data/data/io.yonuxos/files/usr
                if let Some(p) = out_path.parent() {
                    fs::create_dir_all(p)?;
                }
                if out_path.symlink_metadata().is_ok() {
                    let _ = fs::remove_file(&out_path);
                }
                #[cfg(unix)]
                std::os::unix::fs::symlink(&link_str, &out_path)?;
                report.files_extracted += 1;
            }
            EntryType::Link => {
                let raw_link = entry
                    .link_name()?
                    .ok_or_else(|| ArchiveError::UnsafeLink(clean_rel.display().to_string()))?
                    .into_owned();
                let link_s = raw_link.to_string_lossy();
                let target_rel = link_s
                    .strip_prefix("./")
                    .unwrap_or(&link_s)
                    .strip_prefix(PACMAN_USR_STRIP)
                    .unwrap_or(&link_s);
                let safe_target = archive::sanitize_relative_path(Path::new(target_rel))?;
                if let Some(p) = out_path.parent() {
                    fs::create_dir_all(p)?;
                }
                if out_path.symlink_metadata().is_ok() {
                    let _ = fs::remove_file(&out_path);
                }
                fs::hard_link(prefix_dir.join(safe_target), &out_path)?;
                report.files_extracted += 1;
            }
            _ => {}
        }
    }

    Ok(report)
}
