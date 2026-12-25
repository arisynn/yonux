use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use rand_core::OsRng;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::Path;
use thiserror::Error;

pub const MANIFEST_SCHEMA_VERSION: u32 = 1;

#[derive(Debug, Error)]
pub enum CryptoError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid hex encoding: {0}")]
    Hex(#[from] hex::FromHexError),
    #[error("invalid key length: expected {expected}, got {got}")]
    InvalidKeyLength { expected: usize, got: usize },
    #[error("invalid signature length: expected {expected}, got {got}")]
    InvalidSignatureLength { expected: usize, got: usize },
    #[error("ed25519 error: {0}")]
    Ed25519(#[from] ed25519_dalek::SignatureError),
    #[error("sha256 mismatch: expected {expected}, got {got}")]
    HashMismatch { expected: String, got: String },
    #[error("manifest JSON error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct KeypairHex {
    pub public_key_hex: String,
    pub secret_key_hex: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PackSignatureManifest {
    pub schema_version: u32,
    pub pack_name: String,
    pub version: String,
    pub file_size: u64,
    pub sha256_hex: String,
    pub ed25519_sig_hex: String,
}

pub fn generate_keypair() -> KeypairHex {
    let signing_key = SigningKey::generate(&mut OsRng);
    let verifying_key = signing_key.verifying_key();
    KeypairHex {
        public_key_hex: hex::encode(verifying_key.to_bytes()),
        secret_key_hex: hex::encode(signing_key.to_bytes()),
    }
}

pub fn sha256_file(path: &Path) -> Result<(String, u64), CryptoError> {
    let file = File::open(path)?;
    let mut reader = BufReader::new(file);
    let mut hasher = Sha256::new();
    let mut total: u64 = 0;
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total += n as u64;
    }
    Ok((hex::encode(hasher.finalize()), total))
}

/// Canonical message signed by Ed25519 so pack metadata cannot be swapped across packs.
fn canonical_signing_bytes(
    pack_name: &str,
    version: &str,
    file_size: u64,
    sha256_hex: &str,
) -> Vec<u8> {
    format!(
        "yonux-pack-v1\nname={}\nversion={}\nsize={}\nsha256={}\n",
        pack_name,
        version,
        file_size,
        sha256_hex.to_ascii_lowercase()
    )
    .into_bytes()
}

pub fn sign_file(
    path: &Path,
    pack_name: &str,
    version: &str,
    secret_key_hex: &str,
) -> Result<PackSignatureManifest, CryptoError> {
    let raw_sk = hex::decode(secret_key_hex.trim())?;
    let sk_bytes: [u8; 32] = raw_sk
        .try_into()
        .map_err(|v: Vec<u8>| CryptoError::InvalidKeyLength {
            expected: 32,
            got: v.len(),
        })?;
    let signing_key = SigningKey::from_bytes(&sk_bytes);

    let (sha256_hex, file_size) = sha256_file(path)?;
    let msg = canonical_signing_bytes(pack_name, version, file_size, &sha256_hex);
    let sig = signing_key.sign(&msg);

    Ok(PackSignatureManifest {
        schema_version: MANIFEST_SCHEMA_VERSION,
        pack_name: pack_name.to_string(),
        version: version.to_string(),
        file_size,
        sha256_hex,
        ed25519_sig_hex: hex::encode(sig.to_bytes()),
    })
}

pub fn verify_file(
    path: &Path,
    manifest: &PackSignatureManifest,
    trusted_pubkey_hex: &str,
) -> Result<(), CryptoError> {
    let raw_pk = hex::decode(trusted_pubkey_hex.trim())?;
    let pk_bytes: [u8; 32] = raw_pk
        .try_into()
        .map_err(|v: Vec<u8>| CryptoError::InvalidKeyLength {
            expected: 32,
            got: v.len(),
        })?;
    let verifying_key = VerifyingKey::from_bytes(&pk_bytes)?;

    let raw_sig = hex::decode(manifest.ed25519_sig_hex.trim())?;
    let sig_bytes: [u8; 64] = raw_sig
        .try_into()
        .map_err(|v: Vec<u8>| CryptoError::InvalidSignatureLength {
            expected: 64,
            got: v.len(),
        })?;
    let sig = Signature::from_bytes(&sig_bytes);

    // Verify signature on canonical metadata before trusting hash or size.
    let msg = canonical_signing_bytes(
        &manifest.pack_name,
        &manifest.version,
        manifest.file_size,
        &manifest.sha256_hex,
    );
    verifying_key.verify(&msg, &sig)?;

    let (actual_hash, actual_size) = sha256_file(path)?;
    if actual_size != manifest.file_size {
        return Err(CryptoError::HashMismatch {
            expected: format!("size={}", manifest.file_size),
            got: format!("size={}", actual_size),
        });
    }
    if !actual_hash.eq_ignore_ascii_case(&manifest.sha256_hex) {
        return Err(CryptoError::HashMismatch {
            expected: manifest.sha256_hex.clone(),
            got: actual_hash,
        });
    }
    Ok(())
}

pub fn read_manifest(sig_path: &Path) -> Result<PackSignatureManifest, CryptoError> {
    let content = std::fs::read_to_string(sig_path)?;
    Ok(serde_json::from_str(&content)?)
}

pub fn write_manifest(sig_path: &Path, manifest: &PackSignatureManifest) -> Result<(), CryptoError> {
    let content = serde_json::to_string_pretty(manifest)?;
    std::fs::write(sig_path, content)?;
    Ok(())
}
