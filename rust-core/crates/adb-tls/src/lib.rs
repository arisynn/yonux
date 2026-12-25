pub mod pairing;
pub mod protocol;
pub mod transport;

pub use pairing::{
    generate_adb_tls_identity, generate_adb_tls_identity_der, PairingError, Spake2Session,
};
pub use protocol::{
    AdbPacket, ProtocolError, ADB_MAX_DATA, ADB_PROTOCOL_VERSION, A_AUTH, A_CLSE, A_CNXN, A_OKAY,
    A_OPEN, A_WRTE,
};
pub use transport::{
    accept_tls_server_stream, build_client_tls_config, build_server_tls_config, decrypt_peer_info,
    encrypt_peer_info, load_or_create_client_identity, read_adb_packet, write_adb_packet,
    AdbTlsClient, PairPacket, TransportError, PAIR_TYPE_PEER_INFO, PAIR_TYPE_SPAKE2_MSG,
};

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::pki_types::PrivatePkcs8KeyDer;
    use std::net::TcpListener;
    use std::thread;

    fn test_server_tls_config() -> std::sync::Arc<rustls::ServerConfig> {
        let ck = rcgen::generate_simple_self_signed(vec!["localhost".to_string()]).unwrap();
        let cert_der = ck.cert.der().clone();
        let key_der = rustls::pki_types::PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
            ck.key_pair.serialize_der(),
        ));
        build_server_tls_config(cert_der, key_der).unwrap()
    }

    #[test]
    fn spake2_client_and_server_derive_matching_keys() {
        let client = Spake2Session::start_client("482913").unwrap();
        let server = Spake2Session::start_server("482913").unwrap();
        let client_msg = client.outbound_msg.clone();
        let server_msg = server.outbound_msg.clone();
        assert_eq!(
            client.finish_derive_key(&server_msg).unwrap(),
            server.finish_derive_key(&client_msg).unwrap()
        );
    }

    #[test]
    fn adb_packet_roundtrip_cnxn_and_open_shell() {
        let cnxn = AdbPacket::cnxn("host::features=shell_v2");
        let encoded = cnxn.encode().unwrap();
        assert_eq!(AdbPacket::decode(&encoded).unwrap(), cnxn);

        let open = AdbPacket::open_shell(42, "id");
        let enc_open = open.encode().unwrap();
        let dec_open = AdbPacket::decode(&enc_open).unwrap();
        assert_eq!(dec_open.payload, b"shell:id\0");

        let mut corrupted = enc_open;
        corrupted[24] ^= 0x01;
        assert!(matches!(
            AdbPacket::decode(&corrupted),
            Err(ProtocolError::BadChecksum { .. })
        ));
    }

    #[test]
    fn real_localhost_tls13_spake2_pairing_and_shell_loopback() {
        let server_cfg = test_server_tls_config();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let srv_cfg_pair = server_cfg.clone();
        let handle = thread::spawn(move || {
            let (tcp, _) = listener.accept().unwrap();
            let mut tls = accept_tls_server_stream(tcp, srv_cfg_pair).unwrap();
            let cli_spake = PairPacket::read_from(&mut tls).unwrap();
            let srv = Spake2Session::start_server("654321").unwrap();
            PairPacket::new(PAIR_TYPE_SPAKE2_MSG, srv.outbound_msg.clone())
                .write_to(&mut tls)
                .unwrap();
            let key = srv.finish_derive_key(&cli_spake.payload).unwrap();
            let cli_info_pkt = PairPacket::read_from(&mut tls).unwrap();
            let cli_info = decrypt_peer_info(&key, 0, &cli_info_pkt.payload).unwrap();
            assert_eq!(cli_info, b"yonux-client-pubkey");
            let srv_enc = encrypt_peer_info(&key, 0, b"adbd-device-guid").unwrap();
            PairPacket::new(PAIR_TYPE_PEER_INFO, srv_enc)
                .write_to(&mut tls)
                .unwrap();

            let (tcp2, _) = listener.accept().unwrap();
            let mut tls2 = accept_tls_server_stream(tcp2, server_cfg).unwrap();
            let cnxn = read_adb_packet(&mut tls2).unwrap();
            assert_eq!(cnxn.command, A_CNXN);
            write_adb_packet(&mut tls2, &AdbPacket::cnxn("device::yonux-test")).unwrap();
            let open = read_adb_packet(&mut tls2).unwrap();
            assert_eq!(open.command, A_OPEN);
            assert_eq!(open.payload, b"shell:id\0");
            write_adb_packet(&mut tls2, &AdbPacket::new(A_OKAY, 99, open.arg0, Vec::new())).unwrap();
            write_adb_packet(
                &mut tls2,
                &AdbPacket::new(A_WRTE, 99, open.arg0, b"uid=2000(shell)\n".to_vec()),
            )
            .unwrap();
            let _okay = read_adb_packet(&mut tls2).unwrap();
            write_adb_packet(&mut tls2, &AdbPacket::new(A_CLSE, 99, open.arg0, Vec::new())).unwrap();
            let _clse = read_adb_packet(&mut tls2).unwrap();
        });

        let srv_info =
            AdbTlsClient::pair_over_tls(addr, "654321", b"yonux-client-pubkey").unwrap();
        assert_eq!(srv_info, b"adbd-device-guid");

        let out = AdbTlsClient::connect_and_exec_shell(addr, "id").unwrap();
        assert_eq!(out, "uid=2000(shell)\n");
        handle.join().unwrap();
    }

    #[test]
    fn persistent_der_identity_roundtrip_over_tls13() {
        let dir = std::env::temp_dir().join(format!("yonux_adb_id_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let cert_path = dir.join("client_cert.der");
        let key_path = dir.join("client_key.der");

        let server_cfg = test_server_tls_config();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let srv_cfg_pair = server_cfg.clone();
        let handle = thread::spawn(move || {
            let (tcp, _) = listener.accept().unwrap();
            let mut tls = accept_tls_server_stream(tcp, srv_cfg_pair).unwrap();
            let cli_spake = PairPacket::read_from(&mut tls).unwrap();
            let srv = Spake2Session::start_server("112233").unwrap();
            PairPacket::new(PAIR_TYPE_SPAKE2_MSG, srv.outbound_msg.clone())
                .write_to(&mut tls)
                .unwrap();
            let key = srv.finish_derive_key(&cli_spake.payload).unwrap();
            let cli_info_pkt = PairPacket::read_from(&mut tls).unwrap();
            let cli_info = decrypt_peer_info(&key, 0, &cli_info_pkt.payload).unwrap();
            assert!(!cli_info.is_empty() && cli_info[0] == 0x00);
            let srv_enc = encrypt_peer_info(&key, 0, b"paired-ok").unwrap();
            PairPacket::new(PAIR_TYPE_PEER_INFO, srv_enc)
                .write_to(&mut tls)
                .unwrap();

            let (tcp2, _) = listener.accept().unwrap();
            let mut tls2 = accept_tls_server_stream(tcp2, server_cfg).unwrap();
            let _ = read_adb_packet(&mut tls2).unwrap();
            write_adb_packet(&mut tls2, &AdbPacket::cnxn("device::yonux")).unwrap();
            let open = read_adb_packet(&mut tls2).unwrap();
            write_adb_packet(&mut tls2, &AdbPacket::new(A_OKAY, 5, open.arg0, Vec::new())).unwrap();
            write_adb_packet(&mut tls2, &AdbPacket::new(A_WRTE, 5, open.arg0, b"ok\n".to_vec())).unwrap();
            let _ = read_adb_packet(&mut tls2).unwrap();
            write_adb_packet(&mut tls2, &AdbPacket::new(A_CLSE, 5, open.arg0, Vec::new())).unwrap();
            let _ = read_adb_packet(&mut tls2).unwrap();
        });

        let srv_peer = AdbTlsClient::pair_with_identity(addr, "112233", &cert_path, &key_path).unwrap();
        assert_eq!(srv_peer, b"paired-ok");
        assert!(cert_path.exists() && key_path.exists());

        let out = AdbTlsClient::connect_with_identity_and_exec(addr, &cert_path, &key_path, "echo ok").unwrap();
        assert_eq!(out, "ok\n");
        handle.join().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
