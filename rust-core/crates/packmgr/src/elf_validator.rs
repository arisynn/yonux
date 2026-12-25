use goblin::elf::{header, program_header, Elf};
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::Read;
use std::path::Path;
use thiserror::Error;

pub const PAGE_SIZE_16K: u64 = 0x4000;
const ELF_MAGIC: &[u8; 4] = b"\x7fELF";

#[derive(Debug, Error)]
pub enum ElfError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("not an ELF binary")]
    NotElf,
    #[error("ELF parse error: {0}")]
    Parse(#[from] goblin::error::Error),
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
pub enum ElfAbi {
    BionicArm64,
    GlibcArm64,
    LinuxX86_64,
    Other(u16),
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ElfReport {
    pub machine: u16,
    pub abi: ElfAbi,
    pub interpreter: Option<String>,
    pub needed_libs: Vec<String>,
    pub min_load_align: u64,
    pub max_load_align: u64,
    pub pt_load_count: usize,
    pub is_16kb_aligned: bool,
}

pub fn has_elf_magic(path: &Path) -> bool {
    let Ok(mut f) = File::open(path) else {
        return false;
    };
    let mut magic = [0u8; 4];
    matches!(f.read_exact(&mut magic), Ok(()) if &magic == ELF_MAGIC)
}

pub fn inspect_elf_file(path: &Path) -> Result<ElfReport, ElfError> {
    let bytes = std::fs::read(path)?;
    inspect_elf_bytes(&bytes)
}

pub fn inspect_elf_bytes(bytes: &[u8]) -> Result<ElfReport, ElfError> {
    if bytes.len() < 16 || &bytes[..4] != ELF_MAGIC {
        return Err(ElfError::NotElf);
    }
    let elf = Elf::parse(bytes)?;
    let machine = elf.header.e_machine;
    let interpreter = elf.interpreter.map(|s| s.to_string());
    let needed_libs: Vec<String> = elf.libraries.iter().map(|s| (*s).to_string()).collect();

    let mut min_align = u64::MAX;
    let mut max_align = 0u64;
    let mut pt_load_count = 0usize;
    let mut all_congruent = true;
    let mut all_p_align_16k = true;

    for ph in &elf.program_headers {
        if ph.p_type == program_header::PT_LOAD {
            pt_load_count += 1;
            min_align = min_align.min(ph.p_align);
            max_align = max_align.max(ph.p_align);
            if ph.p_align < PAGE_SIZE_16K {
                all_p_align_16k = false;
            }
            if (ph.p_vaddr % PAGE_SIZE_16K) != (ph.p_offset % PAGE_SIZE_16K) {
                all_congruent = false;
            }
        }
    }

    if pt_load_count == 0 {
        min_align = 0;
    }

    // Android 15/16 requires PT_LOAD segments to be 16KB aligned (p_align >= 0x4000)
    // or all segments 16KB-congruent with at least one PT_LOAD carrying p_align >= 0x4000.
    let is_16kb_aligned =
        pt_load_count > 0 && (all_p_align_16k || (all_congruent && max_align >= PAGE_SIZE_16K));

    let abi = classify_abi(machine, interpreter.as_deref(), &needed_libs);

    Ok(ElfReport {
        machine,
        abi,
        interpreter,
        needed_libs,
        min_load_align: min_align,
        max_load_align: max_align,
        pt_load_count,
        is_16kb_aligned,
    })
}

fn classify_abi(machine: u16, interpreter: Option<&str>, needed: &[String]) -> ElfAbi {
    if machine == header::EM_X86_64 {
        return ElfAbi::LinuxX86_64;
    }
    if machine != header::EM_AARCH64 {
        return ElfAbi::Other(machine);
    }

    if let Some(interp) = interpreter {
        if interp.contains("ld-linux-aarch64.so") {
            return ElfAbi::GlibcArm64;
        }
        if interp.contains("/system/bin/linker64") {
            return ElfAbi::BionicArm64;
        }
    }

    let has_glibc_soname = needed
        .iter()
        .any(|lib| lib == "libc.so.6" || lib == "libpthread.so.0" || lib == "ld-linux-aarch64.so.1");
    if has_glibc_soname {
        return ElfAbi::GlibcArm64;
    }

    let has_bionic_soname = needed
        .iter()
        .any(|lib| lib == "libc.so" || lib == "libandroid.so" || lib == "liblog.so");
    if has_bionic_soname {
        return ElfAbi::BionicArm64;
    }

    ElfAbi::Other(machine)
}
