pub mod archive;
pub mod crypto;
pub mod driver_router;
pub mod elf_validator;
pub mod relocator;

pub use archive::{extract_verified_pack, ArchiveError, ExtractReport};
pub use crypto::{
    generate_keypair, read_manifest, sign_file, verify_file, write_manifest, CryptoError,
    KeypairHex, PackSignatureManifest,
};
pub use driver_router::{install_gpu_driver_pack, DriverError, DriverInstallReport, DriverSlot};
pub use elf_validator::{inspect_elf_bytes, inspect_elf_file, ElfAbi, ElfError, ElfReport};
pub use relocator::{
    count_stale_termux_refs, extract_pacman_pkg_relocated, relocate_bytes_in_place, relocate_tree,
    RelocateReport, NEW_PREFIX, OLD_PREFIX,
};

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::{self, File};
    use tempfile::tempdir;
    use zstd::stream::write::Encoder as ZstdEncoder;

    /// Builds a minimal valid ELF64 shared object in memory with controllable machine,
    /// `PT_LOAD` alignment, and a single `DT_NEEDED` soname (for ABI classification tests).
    fn build_synthetic_elf64(machine: u16, pt_load_align: u64, needed_soname: &str) -> Vec<u8> {
        let mut buf = vec![0u8; 0x500];
        // ELF header (64 bytes)
        buf[0..4].copy_from_slice(b"\x7fELF");
        buf[4] = 2; // ELFCLASS64
        buf[5] = 1; // ELFDATA2LSB
        buf[6] = 1; // EV_CURRENT
        buf[16..18].copy_from_slice(&3u16.to_le_bytes()); // ET_DYN
        buf[18..20].copy_from_slice(&machine.to_le_bytes());
        buf[20..24].copy_from_slice(&1u32.to_le_bytes()); // e_version
        buf[32..40].copy_from_slice(&64u64.to_le_bytes()); // e_phoff
        buf[52..54].copy_from_slice(&64u16.to_le_bytes()); // e_ehsize
        buf[54..56].copy_from_slice(&56u16.to_le_bytes()); // e_phentsize
        buf[56..58].copy_from_slice(&2u16.to_le_bytes()); // e_phnum (PT_LOAD + PT_DYNAMIC)

        // Program header 0: PT_LOAD at offset 64
        let ph0 = 64;
        buf[ph0..ph0 + 4].copy_from_slice(&1u32.to_le_bytes()); // PT_LOAD
        buf[ph0 + 4..ph0 + 8].copy_from_slice(&5u32.to_le_bytes()); // PF_R | PF_X
        buf[ph0 + 8..ph0 + 16].copy_from_slice(&0u64.to_le_bytes()); // p_offset
        buf[ph0 + 16..ph0 + 24].copy_from_slice(&0u64.to_le_bytes()); // p_vaddr
        buf[ph0 + 24..ph0 + 32].copy_from_slice(&0u64.to_le_bytes()); // p_paddr
        buf[ph0 + 32..ph0 + 40].copy_from_slice(&0x500u64.to_le_bytes()); // p_filesz
        buf[ph0 + 40..ph0 + 48].copy_from_slice(&0x500u64.to_le_bytes()); // p_memsz
        buf[ph0 + 48..ph0 + 56].copy_from_slice(&pt_load_align.to_le_bytes());

        // Dynamic table at 0x200, dynstr at 0x300
        let dyn_off = 0x200usize;
        let dynstr_off = 0x300usize;
        let mut str_bytes = vec![0u8];
        str_bytes.extend_from_slice(needed_soname.as_bytes());
        str_bytes.push(0u8);
        buf[dynstr_off..dynstr_off + str_bytes.len()].copy_from_slice(&str_bytes);

        let entries: [(i64, u64); 4] = [
            (1, 1),                      // DT_NEEDED -> offset 1 in dynstr
            (5, dynstr_off as u64),      // DT_STRTAB
            (10, str_bytes.len() as u64), // DT_STRSZ
            (0, 0),                      // DT_NULL
        ];
        for (i, (tag, val)) in entries.iter().enumerate() {
            let off = dyn_off + i * 16;
            buf[off..off + 8].copy_from_slice(&tag.to_le_bytes());
            buf[off + 8..off + 16].copy_from_slice(&val.to_le_bytes());
        }

        // Program header 1: PT_DYNAMIC at offset 120
        let ph1 = 64 + 56;
        let dyn_size = (entries.len() * 16) as u64;
        buf[ph1..ph1 + 4].copy_from_slice(&2u32.to_le_bytes()); // PT_DYNAMIC
        buf[ph1 + 4..ph1 + 8].copy_from_slice(&6u32.to_le_bytes()); // PF_R | PF_W
        buf[ph1 + 8..ph1 + 16].copy_from_slice(&(dyn_off as u64).to_le_bytes());
        buf[ph1 + 16..ph1 + 24].copy_from_slice(&(dyn_off as u64).to_le_bytes());
        buf[ph1 + 24..ph1 + 32].copy_from_slice(&(dyn_off as u64).to_le_bytes());
        buf[ph1 + 32..ph1 + 40].copy_from_slice(&dyn_size.to_le_bytes());
        buf[ph1 + 40..ph1 + 48].copy_from_slice(&dyn_size.to_le_bytes());
        buf[ph1 + 48..ph1 + 56].copy_from_slice(&8u64.to_le_bytes());

        buf
    }

    fn write_tar_zst(path: &std::path::Path, entries: &[(&str, Vec<u8>)]) {
        let f = File::create(path).unwrap();
        let enc = ZstdEncoder::new(f, 3).unwrap();
        let mut builder = tar::Builder::new(enc);
        for (name, data) in entries {
            let mut header = tar::Header::new_gnu();
            header.set_size(data.len() as u64);
            header.set_mode(0o755);
            if name.contains("..") {
                // Bypass tar crate's builder check to craft a real malicious ZipSlip fixture.
                let raw = header.as_mut_bytes();
                let nb = name.as_bytes();
                raw[..nb.len()].copy_from_slice(nb);
                header.set_cksum();
                builder.append(&header, data.as_slice()).unwrap();
            } else {
                header.set_cksum();
                builder
                    .append_data(&mut header, *name, data.as_slice())
                    .unwrap();
            }
        }
        let enc = builder.into_inner().unwrap();
        enc.finish().unwrap();
    }

    #[test]
    fn ed25519_sign_and_tamper_detection() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("pack.tar.zst");
        fs::write(&archive, b"hello verified pack").unwrap();
        let sig_path = dir.path().join("pack.sig");

        let kp = generate_keypair();
        let manifest = sign_file(&archive, "glibc", "2.40", &kp.secret_key_hex).unwrap();
        write_manifest(&sig_path, &manifest).unwrap();

        verify_file(&archive, &read_manifest(&sig_path).unwrap(), &kp.public_key_hex).unwrap();

        // Tamper file content
        fs::write(&archive, b"hello corrupted pac").unwrap();
        assert!(verify_file(&archive, &manifest, &kp.public_key_hex).is_err());

        // Wrong public key
        let kp2 = generate_keypair();
        fs::write(&archive, b"hello verified pack").unwrap();
        assert!(verify_file(&archive, &manifest, &kp2.public_key_hex).is_err());
    }

    #[test]
    fn elf_validator_checks_16kb_and_abi() {
        let glibc_16k = build_synthetic_elf64(183, 0x4000, "libc.so.6");
        let r1 = inspect_elf_bytes(&glibc_16k).unwrap();
        assert!(r1.is_16kb_aligned);
        assert_eq!(r1.abi, ElfAbi::GlibcArm64);

        let bionic_4k = build_synthetic_elf64(183, 0x1000, "libandroid.so");
        let r2 = inspect_elf_bytes(&bionic_4k).unwrap();
        assert!(!r2.is_16kb_aligned);
        assert_eq!(r2.abi, ElfAbi::BionicArm64);

        let x64_elf = build_synthetic_elf64(62, 0x4000, "libc.so.6");
        let r3 = inspect_elf_bytes(&x64_elf).unwrap();
        assert!(r3.is_16kb_aligned);
        assert_eq!(r3.abi, ElfAbi::LinuxX86_64);
    }

    #[test]
    fn zipslip_and_symlink_escape_are_blocked() {
        let dir = tempdir().unwrap();
        let bad_zipslip = dir.path().join("bad_path.tar.zst");
        write_tar_zst(&bad_zipslip, &[("../evil.txt", b"pwned".to_vec())]);
        let kp = generate_keypair();
        let sig = dir.path().join("bad_path.sig");
        write_manifest(&sig, &sign_file(&bad_zipslip, "bad", "1.0", &kp.secret_key_hex).unwrap())
            .unwrap();

        let target = dir.path().join("target");
        let err = extract_verified_pack(&bad_zipslip, &sig, &kp.public_key_hex, &target, true);
        assert!(matches!(err, Err(ArchiveError::UnsafePath(_))));
        assert!(!dir.path().join("evil.txt").exists());

        // Symlink escape
        let bad_link = dir.path().join("bad_link.tar.zst");
        {
            let f = File::create(&bad_link).unwrap();
            let enc = ZstdEncoder::new(f, 3).unwrap();
            let mut builder = tar::Builder::new(enc);
            let mut header = tar::Header::new_gnu();
            header.set_entry_type(tar::EntryType::Symlink);
            header.set_size(0);
            header.set_cksum();
            builder
                .append_link(&mut header, "bin/escape", "../../etc/passwd")
                .unwrap();
            builder.into_inner().unwrap().finish().unwrap();
        }
        let sig2 = dir.path().join("bad_link.sig");
        write_manifest(&sig2, &sign_file(&bad_link, "bad2", "1.0", &kp.secret_key_hex).unwrap())
            .unwrap();
        let err2 = extract_verified_pack(&bad_link, &sig2, &kp.public_key_hex, &target, true);
        assert!(matches!(err2, Err(ArchiveError::UnsafeLink(_))));
    }

    #[test]
    fn atomic_rollback_preserves_existing_dir_on_4kb_elf() {
        let dir = tempdir().unwrap();
        let target = dir.path().join("glibc");
        fs::create_dir_all(&target).unwrap();
        fs::write(target.join("sentinel.txt"), b"keep-me").unwrap();

        let bad_4kb = dir.path().join("glibc_4kb.tar.zst");
        write_tar_zst(
            &bad_4kb,
            &[("lib/bad.so", build_synthetic_elf64(183, 0x1000, "libc.so.6"))],
        );
        let kp = generate_keypair();
        let sig = dir.path().join("glibc_4kb.sig");
        write_manifest(&sig, &sign_file(&bad_4kb, "glibc", "2.40", &kp.secret_key_hex).unwrap())
            .unwrap();

        let err = extract_verified_pack(&bad_4kb, &sig, &kp.public_key_hex, &target, true);
        assert!(matches!(err, Err(ArchiveError::Not16KbAligned { .. })));
        assert_eq!(fs::read(target.join("sentinel.txt")).unwrap(), b"keep-me");
    }

    #[test]
    fn driver_router_separates_bionic_and_glibc_slots() {
        let dir = tempdir().unwrap();
        let prefix = dir.path().join("usr");
        let kp = generate_keypair();

        let glibc_so = build_synthetic_elf64(183, 0x4000, "libc.so.6");
        let glibc_pack = dir.path().join("turnip_glibc.tar.zst");
        write_tar_zst(&glibc_pack, &[("libvulkan_freedreno.so", glibc_so)]);
        let g_sig = dir.path().join("turnip_glibc.sig");
        write_manifest(&g_sig, &sign_file(&glibc_pack, "turnip", "27", &kp.secret_key_hex).unwrap())
            .unwrap();
        let r_glibc = install_gpu_driver_pack(
            &glibc_pack,
            Some(&g_sig),
            Some(&kp.public_key_hex),
            &prefix,
            "turnip-a8xx",
        )
        .unwrap();
        assert_eq!(r_glibc.slot, DriverSlot::GlibcTurnipKgsl);
        assert!(r_glibc.icd_json_path.is_some());
        assert!(std::path::Path::new(&r_glibc.icd_json_path.unwrap()).exists());

        let bionic_so = build_synthetic_elf64(183, 0x4000, "libandroid.so");
        let bionic_pack = dir.path().join("turnip_bionic.tar.zst");
        write_tar_zst(&bionic_pack, &[("vulkan.adreno.so", bionic_so)]);
        let b_sig = dir.path().join("turnip_bionic.sig");
        write_manifest(&b_sig, &sign_file(&bionic_pack, "turnip-b", "27", &kp.secret_key_hex).unwrap())
            .unwrap();
        let r_bionic = install_gpu_driver_pack(
            &bionic_pack,
            Some(&b_sig),
            Some(&kp.public_key_hex),
            &prefix,
            "turnip-adreno-bionic",
        )
        .unwrap();
        assert_eq!(r_bionic.slot, DriverSlot::BionicAdrenoTools);
        assert!(r_bionic.icd_json_path.is_none());
    }

    #[test]
    fn mixed_arm64_16kb_and_x64_4kb_guest_elf_pack_passes() {
        let dir = tempdir().unwrap();
        let pack = dir.path().join("box64_mixed.tar.zst");
        write_tar_zst(
            &pack,
            &[
                ("bin/box64", build_synthetic_elf64(183, 0x4000, "libc.so.6")),
                ("bin/box64-bash", build_synthetic_elf64(62, 0x1000, "libc.so.6")),
            ],
        );
        let kp = generate_keypair();
        let sig = dir.path().join("box64_mixed.sig");
        write_manifest(&sig, &sign_file(&pack, "box64", "0.4.4", &kp.secret_key_hex).unwrap())
            .unwrap();
        let target = dir.path().join("out");
        let rep = extract_verified_pack(&pack, &sig, &kp.public_key_hex, &target, true).unwrap();
        assert_eq!(rep.elf_files_checked, 2);
    }

    #[test]
    fn exact_length_elf_relocation_preserves_alignment_and_zero_stale_refs() {
        let dir = tempdir().unwrap();
        let root = dir.path().join("usr");
        fs::create_dir_all(root.join("lib")).unwrap();
        fs::create_dir_all(root.join("bin")).unwrap();

        // Embed "/data/data/com.termux/files/usr/lib" inside an ELF payload after the headers.
        let mut elf = build_synthetic_elf64(183, 0x4000, "libc.so.6");
        let marker = b"/data/data/com.termux/files/usr/lib\0";
        elf[0x400..0x400 + marker.len()].copy_from_slice(marker);
        let orig_len = elf.len();
        fs::write(root.join("bin/demo"), &elf).unwrap();
        #[cfg(unix)]
        std::os::unix::fs::symlink("/data/data/com.termux/files/usr/bin/demo", root.join("bin/link")).unwrap();

        let rep = relocate_tree(&root).unwrap();
        assert_eq!(rep.files_modified, 1);
        assert_eq!(rep.symlinks_modified, 1);
        assert_eq!(count_stale_termux_refs(&root).unwrap(), 0);

        let after = fs::read(root.join("bin/demo")).unwrap();
        assert_eq!(after.len(), orig_len);
        assert!(after.windows(NEW_PREFIX.len()).any(|w| w == NEW_PREFIX));
        let elf_rep = inspect_elf_bytes(&after).unwrap();
        assert!(elf_rep.is_16kb_aligned);
        assert_eq!(elf_rep.abi, ElfAbi::GlibcArm64);
    }
}
