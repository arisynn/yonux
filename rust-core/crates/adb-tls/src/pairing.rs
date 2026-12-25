use hkdf::Hkdf;
use sha2::Sha256;
use spake2::{Ed25519Group, Identity, Password, Spake2};
use thiserror::Error;

pub const ADB_PAIRING_CLIENT_ID: &[u8] = b"adb pair client\0";
pub const ADB_PAIRING_SERVER_ID: &[u8] = b"adb pair server\0";
const HKDF_INFO_KEY: &[u8] = b"adb pairing_auth aes-128-gcm key";

#[derive(Debug, Error)]
pub enum PairingError {
    #[error("SPAKE2 error: {0}")]
    Spake2(String),
    #[error("HKDF expansion failed")]
    Hkdf,
    #[error("pairing code must be non-empty")]
    EmptyCode,
}

pub struct Spake2Session {
    state: Spake2<Ed25519Group>,
    pub outbound_msg: Vec<u8>,
}

impl Spake2Session {
    /// Initiates client side (Side A) of Android Wireless Debugging SPAKE2+ pairing.
    pub fn start_client(pairing_code: &str) -> Result<Self, PairingError> {
        let code = pairing_code.trim();
        if code.is_empty() {
            return Err(PairingError::EmptyCode);
        }
        let (state, msg) = Spake2::<Ed25519Group>::start_a(
            &Password::new(code.as_bytes()),
            &Identity::new(ADB_PAIRING_CLIENT_ID),
            &Identity::new(ADB_PAIRING_SERVER_ID),
        );
        Ok(Self {
            state,
            outbound_msg: msg,
        })
    }

    /// Initiates daemon side (Side B) for unit testing and protocol verification.
    pub fn start_server(pairing_code: &str) -> Result<Self, PairingError> {
        let code = pairing_code.trim();
        if code.is_empty() {
            return Err(PairingError::EmptyCode);
        }
        let (state, msg) = Spake2::<Ed25519Group>::start_b(
            &Password::new(code.as_bytes()),
            &Identity::new(ADB_PAIRING_CLIENT_ID),
            &Identity::new(ADB_PAIRING_SERVER_ID),
        );
        Ok(Self {
            state,
            outbound_msg: msg,
        })
    }

    /// Completes SPAKE2 exchange with the peer public message and derives a 32-byte session key.
    pub fn finish_derive_key(self, peer_msg: &[u8]) -> Result<[u8; 32], PairingError> {
        let shared = self
            .state
            .finish(peer_msg)
            .map_err(|e| PairingError::Spake2(format!("{e:?}")))?;
        let hk = Hkdf::<Sha256>::new(None, &shared);
        let mut okm = [0u8; 32];
        hk.expand(HKDF_INFO_KEY, &mut okm)
            .map_err(|_| PairingError::Hkdf)?;
        Ok(okm)
    }
}

/// Generates a fresh self-signed X.509 client identity PEM pair for ADB-over-TLS 1.3.
pub fn generate_adb_tls_identity() -> Result<(String, String), String> {
    let ck = rcgen::generate_simple_self_signed(vec!["io.yonuxos.adb".to_string()])
        .map_err(|e| e.to_string())?;
    Ok((ck.cert.pem(), ck.key_pair.serialize_pem()))
}

/// Generates a fresh self-signed X.509 client identity DER pair (`cert.der`, `key.pkcs8.der`).
pub fn generate_adb_tls_identity_der() -> Result<(Vec<u8>, Vec<u8>), String> {
    let ck = rcgen::generate_simple_self_signed(vec!["io.yonuxos.adb".to_string()])
        .map_err(|e| e.to_string())?;
    Ok((ck.cert.der().to_vec(), ck.key_pair.serialize_der()))
}
