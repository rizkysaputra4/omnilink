pub mod crypto;
pub mod frames;
pub mod notify;
pub mod pairing;

pub use crypto::{KeyPair, SessionCrypto, SessionDecryptor, SessionEncryptor};
pub use frames::{compute_auth_proof, verify_auth_proof, Frame, FrameType};
pub use notify::{open_notification, seal_notification};
pub use pairing::PairingPayload;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_frames_encode_decode() {
        let frame = Frame::Resize { term_id: 0, cols: 120, rows: 40 };
        let encoded = frame.encode();
        let decoded = Frame::decode(&encoded).expect("decode resize");
        assert_eq!(frame, decoded);

        let input_frame = Frame::TerminalInput { term_id: 0, data: b"ls -la\n".to_vec() };
        let encoded = input_frame.encode();
        let decoded = Frame::decode(&encoded).expect("decode terminal input");
        assert_eq!(input_frame, decoded);

        let auth_token = [42u8; 32];
        let client_pub = [7u8; 32];
        let proof = compute_auth_proof(&auth_token, &client_pub, "Pixel 8 Pro");
        assert!(verify_auth_proof(&auth_token, &client_pub, "Pixel 8 Pro", &proof));

        let handshake_frame = Frame::HandshakeInit {
            client_ephemeral_pub: client_pub,
            client_id: "Pixel 8 Pro".into(),
            auth_proof: proof,
        };
        let encoded = handshake_frame.encode();
        let decoded = Frame::decode(&encoded).expect("decode handshake init");
        assert_eq!(handshake_frame, decoded);
    }

    #[test]
    fn test_crypto_end_to_end() {
        let auth_token = [9u8; 32];
        let host_static = KeyPair::generate();
        let host_eph = KeyPair::generate();
        let client_eph = KeyPair::generate();

        // Host side: DH with the client's ephemeral key using both host keys.
        let host_dh_s = host_static.secret.diffie_hellman(&client_eph.public);
        let host_dh_e = host_eph.secret.diffie_hellman(&client_eph.public);
        // Client side: DH against the QR-pinned static key and the received ephemeral key.
        let client_dh_s = client_eph.secret.diffie_hellman(&host_static.public);
        let client_dh_e = client_eph.secret.diffie_hellman(&host_eph.public);

        let mut host_crypto = SessionCrypto::derive(
            host_dh_s.as_bytes(), host_dh_e.as_bytes(), &auth_token,
            &client_eph.public_bytes(), &host_eph.public_bytes(), true,
        );
        let mut client_crypto = SessionCrypto::derive(
            client_dh_s.as_bytes(), client_dh_e.as_bytes(), &auth_token,
            &client_eph.public_bytes(), &host_eph.public_bytes(), false,
        );

        let msg = b"Welcome to PCTunnel PowerShell Session";
        let encrypted = host_crypto.encrypt(msg).expect("encrypt host");
        let decrypted = client_crypto.decrypt(&encrypted).expect("decrypt client");
        assert_eq!(msg.to_vec(), decrypted);

        let keystroke = b"dir\r\n";
        let encrypted = client_crypto.encrypt(keystroke).expect("encrypt client");
        let decrypted = host_crypto.decrypt(&encrypted).expect("decrypt host");
        assert_eq!(keystroke.to_vec(), decrypted);

        // Replaying an already-accepted frame must fail.
        assert!(host_crypto.decrypt(&encrypted).is_err());
    }

    #[test]
    fn test_impostor_host_cannot_derive_keys() {
        // A relay answering with its own ephemeral key still lacks the pinned static secret.
        let auth_token = [9u8; 32];
        let host_static = KeyPair::generate();
        let impostor = KeyPair::generate();
        let client_eph = KeyPair::generate();

        let mut client_crypto = SessionCrypto::derive(
            client_eph.secret.diffie_hellman(&host_static.public).as_bytes(),
            client_eph.secret.diffie_hellman(&impostor.public).as_bytes(),
            &auth_token, &client_eph.public_bytes(), &impostor.public_bytes(), false,
        );
        let mut impostor_crypto = SessionCrypto::derive(
            impostor.secret.diffie_hellman(&client_eph.public).as_bytes(),
            impostor.secret.diffie_hellman(&client_eph.public).as_bytes(),
            &auth_token, &client_eph.public_bytes(), &impostor.public_bytes(), true,
        );
        let forged = impostor_crypto.encrypt(b"fake prompt> ").unwrap();
        assert!(client_crypto.decrypt(&forged).is_err());
    }

    #[test]
    fn test_forged_frame_does_not_advance_nonce_window() {
        let k = [1u8; 32];
        let mut host = SessionCrypto::derive(&k, &k, &k, &k, &k, true);
        let mut client = SessionCrypto::derive(&k, &k, &k, &k, &k, false);

        let mut forged = vec![0xFFu8; 8];
        forged[7] = 0xF0;
        forged.extend_from_slice(&[0u8; 32]);
        assert!(client.decrypt(&forged).is_err());

        let genuine = host.encrypt(b"still works").unwrap();
        assert_eq!(client.decrypt(&genuine).unwrap(), b"still works");
    }

    #[test]
    fn test_notification_seal_roundtrip() {
        let token = [3u8; 32];
        let sealed = seal_notification(&token, "room-a", b"{\"title\":\"hi\"}").unwrap();
        assert_eq!(open_notification(&token, "room-a", &sealed).unwrap(), b"{\"title\":\"hi\"}");
        assert!(open_notification(&token, "room-b", &sealed).is_err());
        assert!(open_notification(&[4u8; 32], "room-a", &sealed).is_err());
    }

    #[test]
    fn test_pairing_url_keeps_secret_out_of_query() {
        let payload = PairingPayload {
            relay: "wss://relay.example.com".into(),
            room: "r".into(),
            host_pub: "00".into(),
            auth_token: "secret".into(),
            pin: "123456".into(),
        };
        let url = payload.to_url().unwrap();
        assert!(!url.contains('?'), "pairing data must not be sent to the server: {url}");
        assert!(url.starts_with("https://relay.example.com/pair#"));
    }
}
