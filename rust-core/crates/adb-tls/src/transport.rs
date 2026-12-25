use crate::pairing::Spake2Session;
use crate::protocol::{AdbPacket, ADB_HEADER_LEN, A_CLSE, A_OKAY, A_OPEN, A_WRTE};
use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes128Gcm, Nonce};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct, ServerConfig, ServerConnection, SignatureScheme, StreamOwned};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::Arc;
use thiserror::Error;

pub const PAIR_PACKET_VERSION: u8 = 1;
pub const PAIR_TYPE_SPAKE2_MSG: u8 = 0;
pub const PAIR_TYPE_PEER_INFO: u8 = 1;
pub const PAIR_HEADER_LEN: usize = 6;

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("TLS error: {0}")]
    Tls(#[from] rustls::Error),
    #[error("pairing error: {0}")]
    Pairing(#[from] crate::pairing::PairingError),
    #[error("protocol error: {0}")]
    Protocol(#[from] crate::protocol::ProtocolError),
    #[error("AES-128-GCM error")]
    Cipher,
    #[error("invalid pairing packet type {0} or version {1}")]
    BadPairHeader(u8, u8),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PairPacket {
    pub version: u8,
    pub packet_type: u8,
    pub payload: Vec<u8>,
}

impl PairPacket {
    pub fn new(packet_type: u8, payload: Vec<u8>) -> Self {
        Self {
            version: PAIR_PACKET_VERSION,
            packet_type,
            payload,
        }
    }

    pub fn write_to<W: Write>(&self, w: &mut W) -> Result<(), TransportError> {
        let mut hdr = [0u8; PAIR_HEADER_LEN];
        hdr[0] = self.version;
        hdr[1] = self.packet_type;
        hdr[2..6].copy_from_slice(&(self.payload.len() as u32).to_be_bytes());
        w.write_all(&hdr)?;
        w.write_all(&self.payload)?;
        w.flush()?;
        Ok(())
    }

    pub fn read_from<R: Read>(r: &mut R) -> Result<Self, TransportError> {
        let mut hdr = [0u8; PAIR_HEADER_LEN];
        r.read_exact(&mut hdr)?;
        let version = hdr[0];
        let packet_type = hdr[1];
        if version != PAIR_PACKET_VERSION
            || (packet_type != PAIR_TYPE_SPAKE2_MSG && packet_type != PAIR_TYPE_PEER_INFO)
        {
            return Err(TransportError::BadPairHeader(packet_type, version));
        }
        let len = u32::from_be_bytes([hdr[2], hdr[3], hdr[4], hdr[5]]) as usize;
        let mut payload = vec![0u8; len];
        r.read_exact(&mut payload)?;
        Ok(Self {
            version,
            packet_type,
            payload,
        })
    }
}

pub fn encrypt_peer_info(key32: &[u8; 32], counter: u64, plaintext: &[u8]) -> Result<Vec<u8>, TransportError> {
    let cipher = Aes128Gcm::new_from_slice(&key32[..16]).map_err(|_| TransportError::Cipher)?;
    let mut nonce_bytes = [0u8; 12];
    nonce_bytes[..8].copy_from_slice(&counter.to_le_bytes());
    cipher
        .encrypt(Nonce::from_slice(&nonce_bytes), plaintext)
        .map_err(|_| TransportError::Cipher)
}

pub fn decrypt_peer_info(key32: &[u8; 32], counter: u64, ciphertext: &[u8]) -> Result<Vec<u8>, TransportError> {
    let cipher = Aes128Gcm::new_from_slice(&key32[..16]).map_err(|_| TransportError::Cipher)?;
    let mut nonce_bytes = [0u8; 12];
    nonce_bytes[..8].copy_from_slice(&counter.to_le_bytes());
    cipher
        .decrypt(Nonce::from_slice(&nonce_bytes), ciphertext)
        .map_err(|_| TransportError::Cipher)
}

/// Custom verifier for Android Wireless Debugging self-signed TLS 1.3 certificates.
/// Peer authenticity is bound out-of-band by the SPAKE2+ 6-digit pairing code.
#[derive(Debug)]
struct AdbSelfSignedVerifier;

impl ServerCertVerifier for AdbSelfSignedVerifier {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::ED25519,
        ]
    }
}

pub fn build_client_tls_config(
    client_cert_der: Option<CertificateDer<'static>>,
    client_key_der: Option<PrivateKeyDer<'static>>,
) -> Result<Arc<ClientConfig>, TransportError> {
    let builder = ClientConfig::builder_with_protocol_versions(&[&rustls::version::TLS13])
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AdbSelfSignedVerifier));

    let cfg = match (client_cert_der, client_key_der) {
        (Some(cert), Some(key)) => builder.with_client_auth_cert(vec![cert], key)?,
        _ => builder.with_no_client_auth(),
    };
    Ok(Arc::new(cfg))
}

pub fn build_server_tls_config(
    cert_der: CertificateDer<'static>,
    key_der: PrivateKeyDer<'static>,
) -> Result<Arc<ServerConfig>, TransportError> {
    let cfg = ServerConfig::builder_with_protocol_versions(&[&rustls::version::TLS13])
        .with_no_client_auth()
        .with_single_cert(vec![cert_der], key_der)?;
    Ok(Arc::new(cfg))
}

pub fn write_adb_packet<W: Write>(w: &mut W, pkt: &AdbPacket) -> Result<(), TransportError> {
    let raw = pkt.encode()?;
    w.write_all(&raw)?;
    w.flush()?;
    Ok(())
}

pub fn read_adb_packet<R: Read>(r: &mut R) -> Result<AdbPacket, TransportError> {
    let mut hdr = [0u8; ADB_HEADER_LEN];
    r.read_exact(&mut hdr)?;
    let data_len = u32::from_le_bytes([hdr[12], hdr[13], hdr[14], hdr[15]]) as usize;
    let mut full = Vec::with_capacity(ADB_HEADER_LEN + data_len);
    full.extend_from_slice(&hdr);
    let mut payload = vec![0u8; data_len];
    r.read_exact(&mut payload)?;
    full.extend_from_slice(&payload);
    Ok(AdbPacket::decode(&full)?)
}

pub struct AdbTlsClient;

impl AdbTlsClient {
    /// Performs real TCP + TLS 1.3 + SPAKE2+ + AES-128-GCM Wireless Debugging pairing.
    pub fn pair_over_tls(
        addr: SocketAddr,
        pairing_code: &str,
        client_peer_info: &[u8],
    ) -> Result<Vec<u8>, TransportError> {
        let tcp = TcpStream::connect(addr)?;
        let cfg = build_client_tls_config(None, None)?;
        let server_name = ServerName::try_from("localhost").unwrap().to_owned();
        let conn = ClientConnection::new(cfg, server_name)?;
        let mut tls = StreamOwned::new(conn, tcp);

        let session = Spake2Session::start_client(pairing_code)?;
        PairPacket::new(PAIR_TYPE_SPAKE2_MSG, session.outbound_msg.clone()).write_to(&mut tls)?;
        let peer_msg = PairPacket::read_from(&mut tls)?;
        let key = session.finish_derive_key(&peer_msg.payload)?;

        let enc_peer = encrypt_peer_info(&key, 0, client_peer_info)?;
        PairPacket::new(PAIR_TYPE_PEER_INFO, enc_peer).write_to(&mut tls)?;

        let server_peer_pkt = PairPacket::read_from(&mut tls)?;
        let server_peer_info = decrypt_peer_info(&key, 0, &server_peer_pkt.payload)?;
        Ok(server_peer_info)
    }

    /// Connects over TLS 1.3, negotiates `CNXN`, executes `OPEN("shell:<cmd>")`, and reads output until `CLSE`.
    pub fn connect_and_exec_shell(addr: SocketAddr, command: &str) -> Result<String, TransportError> {
        let tcp = TcpStream::connect(addr)?;
        let cfg = build_client_tls_config(None, None)?;
        let server_name = ServerName::try_from("localhost").unwrap().to_owned();
        let conn = ClientConnection::new(cfg, server_name)?;
        let mut tls = StreamOwned::new(conn, tcp);

        write_adb_packet(&mut tls, &AdbPacket::cnxn("host::yonux-adb-tls"))?;
        let _server_cnxn = read_adb_packet(&mut tls)?;

        let local_id = 7u32;
        write_adb_packet(&mut tls, &AdbPacket::open_shell(local_id, command))?;

        let mut output = Vec::new();
        loop {
            let pkt = read_adb_packet(&mut tls)?;
            match pkt.command {
                A_OKAY => {}
                A_WRTE => {
                    output.extend_from_slice(&pkt.payload);
                    write_adb_packet(&mut tls, &AdbPacket::new(A_OKAY, local_id, pkt.arg0, Vec::new()))?;
                }
                A_CLSE => {
                    write_adb_packet(&mut tls, &AdbPacket::new(A_CLSE, local_id, pkt.arg0, Vec::new()))?;
                    break;
                }
                _ => break,
            }
        }
        Ok(String::from_utf8_lossy(&output).into_owned())
    }
}

pub fn accept_tls_server_stream(
    tcp: TcpStream,
    server_cfg: Arc<ServerConfig>,
) -> Result<StreamOwned<ServerConnection, TcpStream>, TransportError> {
    let conn = ServerConnection::new(server_cfg)?;
    Ok(StreamOwned::new(conn, tcp))
}

#[allow(dead_code)]
fn _check_open_const() -> u32 {
    A_OPEN
}
