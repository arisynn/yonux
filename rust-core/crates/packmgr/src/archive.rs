use crate::crypto::{self, CryptoError};
use crate::elf_validator::{self, ElfError};
use serde::{Deserialize, Serialize};
use std::fs::{self, File};
use std::path::{Component, Path, PathBuf};
use tar::{Archive, EntryType};
use thiserror::Error;
use zstd::stream::read::Decoder as ZstdDecoder;

#[derive(Debug, Error)]
pub enum ArchiveError {
    #[error("crypto verification failed: {0}")]
    Crypto(#[from] CryptoError),
    #[error("ELF validation error: {0}")]
    Elf(#[from] ElfError),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("unsafe archive path (ZipSlip blocked): {0}")]
    UnsafePath(String),
    #[error("unsafe symlink/hardlink target escaping root: {0}")]
    UnsafeLink(String),
    #[error("ELF not 16KB page aligned: {path} (min_align=0x{min_align:x}, max_align=0x{max_align:x})")]
    Not16KbAligned {
        path: String,
        min_align: u64,
        max_align: u64,
    },
    #[error("unsupported archive entry type at {0}")]
    UnsupportedEntry(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExtractReport {
    pub pack_name: String,
    pub version: String,
    pub files_extracted: usize,
    pub elf_files_checked: usize,
    pub target_dir: String,
}

/// Validates that a relative path stays strictly inside the extraction root.
pub fn sanitize_relative_path(path: &Path) -> Result<PathBuf, ArchiveError> {
    if path.is_absolute() {
        return Err(ArchiveError::UnsafePath(path.display().to_string()));
    }
    let mut clean = PathBuf::new();
    for comp in path.components() {
        match comp {
            Component::CurDir => {}
            Component::Normal(part) => clean.push(part),
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(ArchiveError::UnsafePath(path.display().to_string()));
            }
        }
    }
    Ok(clean)
}

/// Checks whether a symlink/hardlink target escapes the root when resolved relative to `entry_rel`.
fn validate_link_target(entry_rel: &Path, link_target: &Path, is_hardlink: bool) -> Result<(), ArchiveError> {
    if is_hardlink {
        let _ = sanitize_relative_path(link_target)?;
        return Ok(());
    }
    if link_target.is_absolute() {
        return Err(ArchiveError::UnsafeLink(format!(
            "{} -> {}",
            entry_rel.display(),
            link_target.display()
        )));
    }
    let mut depth: isize = 0;
    if let Some(parent) = entry_rel.parent() {
        for c in parent.components() {
            if matches!(c, Component::Normal(_)) {
                depth += 1;
            }
        }
    }
    for c in link_target.components() {
        match c {
            Component::CurDir => {}
            Component::Normal(_) => depth += 1,
            Component::ParentDir => {
                depth -= 1;
                if depth < 0 {
                    return Err(ArchiveError::UnsafeLink(format!(
                        "{} -> {}",
                        entry_rel.display(),
                        link_target.display()
                    )));
                }
            }
            Component::RootDir | Component::Prefix(_) => {
                return Err(ArchiveError::UnsafeLink(format!(
                    "{} -> {}",
                    entry_rel.display(),
                    link_target.display()
                )));
            }
        }
    }
    Ok(())
}

/// Verifies Ed25519 + SHA-256 signature, extracts `.tar.zst` to a staging directory with ZipSlip
/// protection, validates ELF 16KB alignment if requested, and atomically swaps into `target_dir`.
pub fn extract_verified_pack(
    archive_path: &Path,
    sig_path: &Path,
    trusted_pubkey_hex: &str,
    target_dir: &Path,
    require_16kb_elf: bool,
) -> Result<ExtractReport, ArchiveError> {
    let manifest = crypto::read_manifest(sig_path)?;
    crypto::verify_file(archive_path, &manifest, trusted_pubkey_hex)?;

    let parent = target_dir
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    fs::create_dir_all(parent)?;

    let base_name = target_dir
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| "pack".to_string());
    let staging = parent.join(format!(".staging_{}_{}", base_name, std::process::id()));
    let backup = parent.join(format!(".backup_{}_{}", base_name, std::process::id()));

    if staging.exists() {
        fs::remove_dir_all(&staging)?;
    }
    fs::create_dir_all(&staging)?;

    let extract_result = (|| -> Result<(usize, usize), ArchiveError> {
        let files_extracted = extract_tar_zst_safe(archive_path, &staging)?;
        let elf_files_checked = audit_dir_elfs(&staging, require_16kb_elf)?;
        Ok((files_extracted, elf_files_checked))
    })();

    let (files_extracted, elf_files_checked) = match extract_result {
        Ok(counts) => counts,
        Err(err) => {
            let _ = fs::remove_dir_all(&staging);
            return Err(err);
        }
    };

    // Atomic directory swap with automatic rollback on failure.
    if backup.exists() {
        let _ = fs::remove_dir_all(&backup);
    }
    let had_existing = target_dir.exists();
    if had_existing {
        if let Err(err) = fs::rename(target_dir, &backup) {
            let _ = fs::remove_dir_all(&staging);
            return Err(ArchiveError::Io(err));
        }
    }
    if let Err(err) = fs::rename(&staging, target_dir) {
        if had_existing {
            let _ = fs::rename(&backup, target_dir);
        }
        let _ = fs::remove_dir_all(&staging);
        return Err(ArchiveError::Io(err));
    }
    if had_existing {
        let _ = fs::remove_dir_all(&backup);
    }

    Ok(ExtractReport {
        pack_name: manifest.pack_name,
        version: manifest.version,
        files_extracted,
        elf_files_checked,
        target_dir: target_dir.display().to_string(),
    })
}

pub fn extract_tar_zst_safe(archive_path: &Path, dest_dir: &Path) -> Result<usize, ArchiveError> {
    let file = File::open(archive_path)?;
    let decoder = ZstdDecoder::new(file)?;
    let mut archive = Archive::new(decoder);
    let mut count = 0usize;

    for entry_res in archive.entries()? {
        let mut entry = entry_res?;
        let raw_path = entry.path()?.into_owned();
        let clean_rel = sanitize_relative_path(&raw_path)?;
        if clean_rel.as_os_str().is_empty() {
            continue;
        }
        let out_path = dest_dir.join(&clean_rel);
        let entry_type = entry.header().entry_type();

        match entry_type {
            EntryType::Directory => {
                fs::create_dir_all(&out_path)?;
            }
            EntryType::Regular | EntryType::GNUSparse => {
                if let Some(p) = out_path.parent() {
                    fs::create_dir_all(p)?;
                }
                entry.unpack(&out_path)?;
                #[cfg(unix)]
                if let Ok(mode) = entry.header().mode() {
                    use std::os::unix::fs::PermissionsExt;
                    let _ = fs::set_permissions(&out_path, fs::Permissions::from_mode(mode));
                }
                count += 1;
            }
            EntryType::Symlink => {
                let link_target = entry
                    .link_name()?
                    .ok_or_else(|| ArchiveError::UnsafeLink(clean_rel.display().to_string()))?
                    .into_owned();
                validate_link_target(&clean_rel, &link_target, false)?;
                if let Some(p) = out_path.parent() {
                    fs::create_dir_all(p)?;
                }
                if out_path.symlink_metadata().is_ok() {
                    let _ = fs::remove_file(&out_path);
                }
                #[cfg(unix)]
                std::os::unix::fs::symlink(&link_target, &out_path)?;
                count += 1;
            }
            EntryType::Link => {
                let link_target = entry
                    .link_name()?
                    .ok_or_else(|| ArchiveError::UnsafeLink(clean_rel.display().to_string()))?
                    .into_owned();
                validate_link_target(&clean_rel, &link_target, true)?;
                let resolved_src = dest_dir.join(sanitize_relative_path(&link_target)?);
                if let Some(p) = out_path.parent() {
                    fs::create_dir_all(p)?;
                }
                if out_path.symlink_metadata().is_ok() {
                    let _ = fs::remove_file(&out_path);
                }
                fs::hard_link(&resolved_src, &out_path)?;
                count += 1;
            }
            _ => {
                return Err(ArchiveError::UnsupportedEntry(clean_rel.display().to_string()));
            }
        }
    }

    Ok(count)
}

pub fn audit_dir_elfs(root: &Path, require_16kb_elf: bool) -> Result<usize, ArchiveError> {
    let mut checked = 0usize;
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        for item in fs::read_dir(&dir)? {
            let item = item?;
            let path = item.path();
            let meta = fs::symlink_metadata(&path)?;
            if meta.file_type().is_symlink() {
                continue;
            }
            if meta.is_dir() {
                stack.push(path);
                continue;
            }
            if meta.is_file() && elf_validator::has_elf_magic(&path) {
                let report = elf_validator::inspect_elf_file(&path)?;
                checked += 1;
                // Only loadable AArch64 host binaries/shared libs (ET_EXEC/ET_DYN with PT_LOAD > 0)
                // are mapped by the Android 16KB kernel. Skip ET_REL (.o) and x86/i386 guest ELFs.
                let is_loadable_arm64 = report.machine == goblin::elf::header::EM_AARCH64
                    && report.pt_load_count > 0;
                if require_16kb_elf && is_loadable_arm64 && !report.is_16kb_aligned {
                    return Err(ArchiveError::Not16KbAligned {
                        path: path.display().to_string(),
                        min_align: report.min_load_align,
                        max_align: report.max_load_align,
                    });
                }
            }
        }
    }
    Ok(checked)
}
