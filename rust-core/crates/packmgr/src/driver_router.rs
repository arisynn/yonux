use crate::archive::{self, ArchiveError};
use crate::elf_validator::{self, ElfAbi};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum DriverError {
    #[error("archive error: {0}")]
    Archive(#[from] ArchiveError),
    #[error("ELF error: {0}")]
    Elf(#[from] elf_validator::ElfError),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("no shared library (.so) found inside driver pack")]
    NoDriverLibrary,
    #[error("driver ELF {path} is not 16KB aligned (min=0x{min_align:x}, max=0x{max_align:x})")]
    Not16KbAligned {
        path: String,
        min_align: u64,
        max_align: u64,
    },
    #[error("unsupported driver ABI in {path}: {abi:?}")]
    UnsupportedAbi { path: String, abi: ElfAbi },
    #[error("mixed ABIs inside single driver pack (cannot mix Bionic and Glibc)")]
    MixedAbi,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
pub enum DriverSlot {
    BionicAdrenoTools,
    GlibcTurnipKgsl,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DriverInstallReport {
    pub slot: DriverSlot,
    pub driver_so_path: String,
    pub icd_json_path: Option<String>,
    pub abi: ElfAbi,
    pub files_installed: usize,
}

/// Inspects a driver `.so` or `.tar.zst`/`.adpkg` pack and routes it strictly by ABI:
/// - `BionicArm64` -> `$PREFIX/drivers/bionic-adrenotools/<name>/`
/// - `GlibcArm64`  -> `$PREFIX/glibc/drivers/turnip-kgsl/<name>/` + `freedreno_icd.aarch64.json`
pub fn install_gpu_driver_pack(
    pack_path: &Path,
    sig_path: Option<&Path>,
    trusted_pubkey_hex: Option<&str>,
    prefix_dir: &Path,
    driver_name: &str,
) -> Result<DriverInstallReport, DriverError> {
    let staging_root = prefix_dir.join("tmp").join(format!(
        ".driver_staging_{}_{}",
        driver_name,
        std::process::id()
    ));
    if staging_root.exists() {
        fs::remove_dir_all(&staging_root)?;
    }
    fs::create_dir_all(&staging_root)?;

    let res = (|| -> Result<DriverInstallReport, DriverError> {
        let files_count = if pack_path
            .extension()
            .and_then(|s| s.to_str())
            .map(|s| s.eq_ignore_ascii_case("so"))
            .unwrap_or(false)
        {
            let file_name = pack_path
                .file_name()
                .ok_or(DriverError::NoDriverLibrary)?;
            fs::copy(pack_path, staging_root.join(file_name))?;
            1usize
        } else {
            if let (Some(sig), Some(pk)) = (sig_path, trusted_pubkey_hex) {
                let manifest = crate::crypto::read_manifest(sig).map_err(ArchiveError::Crypto)?;
                crate::crypto::verify_file(pack_path, &manifest, pk)
                    .map_err(ArchiveError::Crypto)?;
            }
            archive::extract_tar_zst_safe(pack_path, &staging_root)?
        };

        let so_files = find_so_files(&staging_root)?;
        if so_files.is_empty() {
            return Err(DriverError::NoDriverLibrary);
        }

        let mut detected_abi: Option<ElfAbi> = None;
        let mut primary_so: Option<PathBuf> = None;

        for so in &so_files {
            let report = elf_validator::inspect_elf_file(so)?;
            if !report.is_16kb_aligned {
                return Err(DriverError::Not16KbAligned {
                    path: so.display().to_string(),
                    min_align: report.min_load_align,
                    max_align: report.max_load_align,
                });
            }
            match report.abi {
                ElfAbi::BionicArm64 | ElfAbi::GlibcArm64 => {
                    if let Some(prev) = detected_abi {
                        if prev != report.abi {
                            return Err(DriverError::MixedAbi);
                        }
                    } else {
                        detected_abi = Some(report.abi);
                    }
                    let name = so.file_name().unwrap_or_default().to_string_lossy();
                    if primary_so.is_none() || name.contains("vulkan") || name.contains("freedreno")
                    {
                        primary_so = Some(so.clone());
                    }
                }
                other => {
                    return Err(DriverError::UnsupportedAbi {
                        path: so.display().to_string(),
                        abi: other,
                    });
                }
            }
        }

        let abi = detected_abi.ok_or(DriverError::NoDriverLibrary)?;
        let primary_rel = primary_so
            .as_ref()
            .ok_or(DriverError::NoDriverLibrary)?
            .strip_prefix(&staging_root)
            .unwrap_or_else(|_| Path::new(""))
            .to_path_buf();

        let (slot, dest_dir) = match abi {
            ElfAbi::BionicArm64 => (
                DriverSlot::BionicAdrenoTools,
                prefix_dir
                    .join("drivers")
                    .join("bionic-adrenotools")
                    .join(driver_name),
            ),
            ElfAbi::GlibcArm64 => (
                DriverSlot::GlibcTurnipKgsl,
                prefix_dir
                    .join("glibc")
                    .join("drivers")
                    .join("turnip-kgsl")
                    .join(driver_name),
            ),
            _ => unreachable!(),
        };

        if let Some(parent) = dest_dir.parent() {
            fs::create_dir_all(parent)?;
        }
        if dest_dir.exists() {
            fs::remove_dir_all(&dest_dir)?;
        }
        fs::rename(&staging_root, &dest_dir)?;

        let final_so = dest_dir.join(&primary_rel);
        let icd_json_path = if slot == DriverSlot::GlibcTurnipKgsl {
            let icd_dir = prefix_dir
                .join("glibc")
                .join("share")
                .join("vulkan")
                .join("icd.d");
            fs::create_dir_all(&icd_dir)?;
            let icd_file = icd_dir.join("freedreno_icd.aarch64.json");
            let icd_json = serde_json::json!({
                "file_format_version": "1.0.0",
                "ICD": {
                    "library_path": final_so.display().to_string(),
                    "api_version": "1.3.0"
                }
            });
            fs::write(&icd_file, serde_json::to_string_pretty(&icd_json)?)?;
            Some(icd_file.display().to_string())
        } else {
            None
        };

        Ok(DriverInstallReport {
            slot,
            driver_so_path: final_so.display().to_string(),
            icd_json_path,
            abi,
            files_installed: files_count,
        })
    })();

    if staging_root.exists() {
        let _ = fs::remove_dir_all(&staging_root);
    }
    res
}

fn find_so_files(root: &Path) -> Result<Vec<PathBuf>, std::io::Error> {
    let mut out = Vec::new();
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let path = entry.path();
            let meta = fs::symlink_metadata(&path)?;
            if meta.file_type().is_symlink() {
                continue;
            }
            if meta.is_dir() {
                stack.push(path);
            } else if meta.is_file() {
                let name = path.file_name().unwrap_or_default().to_string_lossy();
                if name.ends_with(".so") || name.contains(".so.") {
                    out.push(path);
                }
            }
        }
    }
    Ok(out)
}
