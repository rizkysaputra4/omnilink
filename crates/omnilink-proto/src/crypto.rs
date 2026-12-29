use anyhow::{bail, Result};
use chacha20poly1305::{
    aead::{Aead, KeyInit},
    ChaCha20Poly1305, Nonce,
};
use rand::rngs::OsRng;
use sha2::{Digest, Sha256};
use x25519_dalek::{PublicKey, StaticSecret};

pub struct KeyPair {
    pub secret: StaticSecret,
    pub public: PublicKey,
}

impl KeyPair {
    pub fn generate() -> Self {
        let secret = StaticSecret::random_from_rng(OsRng);
        let public = PublicKey::from(&secret);
        Self { secret, public }
    }

    pub fn public_bytes(&self) -> [u8; 32] {
        *self.public.as_bytes()
    }

    pub fn public_hex(&self) -> String {
        hex::encode(self.public_bytes())
    }

    pub fn from_secret_bytes(bytes: [u8; 32]) -> Self {
        let secret = StaticSecret::from(bytes);
        let public = PublicKey::from(&secret);
        Self { secret, public }
    }
}

pub struct SessionEncryptor {
    cipher_send: ChaCha20Poly1305,
    send_nonce: u64,
}

impl SessionEncryptor {
    fn make_nonce(counter: u64) -> Nonce {
        let mut n = [0u8; 12];
        n[4..12].copy_from_slice(&counter.to_be_bytes());
        *Nonce::from_slice(&n)
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        let nonce = Self::make_nonce(self.send_nonce);
        let ciphertext = self
            .cipher_send
            .encrypt(&nonce, plaintext)
            .map_err(|e| anyhow::anyhow!("Encryption error: {:?}", e))?;

        let mut out = Vec::with_capacity(8 + ciphertext.len());
        out.extend_from_slice(&self.send_nonce.to_be_bytes());
        out.extend_from_slice(&ciphertext);
        self.send_nonce = self
            .send_nonce
            .checked_add(1)
            .ok_or_else(|| anyhow::anyhow!("Send nonce exhausted, session must be re-keyed"))?;
        Ok(out)
    }
}

pub struct SessionDecryptor {
    cipher_recv: ChaCha20Poly1305,
    recv_nonce: u64,
}

impl SessionDecryptor {
    fn make_nonce(counter: u64) -> Nonce {
        let mut n = [0u8; 12];
        n[4..12].copy_from_slice(&counter.to_be_bytes());
        *Nonce::from_slice(&n)
    }

    pub fn decrypt(&mut self, data: &[u8]) -> Result<Vec<u8>> {
        if data.len() < 8 {
            bail!("Ciphertext too short (< 8 bytes nonce)");
        }
        let nonce_val = u64::from_be_bytes(data[0..8].try_into()?);
        if nonce_val < self.recv_nonce || nonce_val == u64::MAX {
            bail!("Replay attack detected: nonce {} < expected {}", nonce_val, self.recv_nonce);
        }

        let nonce = Self::make_nonce(nonce_val);
        let plaintext = self
            .cipher_recv
            .decrypt(&nonce, &data[8..])
            .map_err(|e| anyhow::anyhow!("Decryption / integrity check failed: {:?}", e))?;
        // Only advance the window once the frame is authenticated, so a forged frame with a
        // huge nonce can't push the window forward and make every genuine frame look replayed.
        self.recv_nonce = nonce_val + 1;
        Ok(plaintext)
    }
}

pub struct SessionCrypto {
    pub send: SessionEncryptor,
    pub recv: SessionDecryptor,
}

impl SessionCrypto {
    /// Derives the session keys for handshake v2.
    ///
    /// The key schedule mixes two DH results:
    /// - `dh_static` = DH(client ephemeral, host static key pinned via QR): authenticates the
    ///   host, since only the real PC can compute it.
    /// - `dh_ephemeral` = DH(client ephemeral, host ephemeral): forward secrecy, so a later leak
    ///   of `host_config.json` can't decrypt recorded sessions.
    ///
    /// The pairing token and both ephemeral public keys are bound in as well, so the keys are
    /// tied to this exact handshake transcript.
    pub fn derive(
        dh_static: &[u8; 32],
        dh_ephemeral: &[u8; 32],
        auth_token: &[u8; 32],
        client_ephemeral_pub: &[u8; 32],
        host_ephemeral_pub: &[u8; 32],
        is_host: bool,
    ) -> Self {
        let mut ikm = Sha256::new();
        ikm.update(b"OMNILINK_HANDSHAKE_V2");
        ikm.update(dh_static);
        ikm.update(dh_ephemeral);
        ikm.update(auth_token);
        ikm.update(client_ephemeral_pub);
        ikm.update(host_ephemeral_pub);
        let master = ikm.finalize();

        let mut hasher_hc = Sha256::new();
        hasher_hc.update(master);
        hasher_hc.update(b"OMNILINK_HOST_TO_CLIENT_V2");
        let key_hc = hasher_hc.finalize();

        let mut hasher_ch = Sha256::new();
        hasher_ch.update(master);
        hasher_ch.update(b"OMNILINK_CLIENT_TO_HOST_V2");
        let key_ch = hasher_ch.finalize();

        let (send_key, recv_key) = if is_host {
            (key_hc, key_ch)
        } else {
            (key_ch, key_hc)
        };

        let cipher_send = ChaCha20Poly1305::new_from_slice(&send_key).expect("32 bytes key");
        let cipher_recv = ChaCha20Poly1305::new_from_slice(&recv_key).expect("32 bytes key");

        Self {
            send: SessionEncryptor {
                cipher_send,
                send_nonce: 0,
            },
            recv: SessionDecryptor {
                cipher_recv,
                recv_nonce: 0,
            },
        }
    }

    pub fn split(self) -> (SessionEncryptor, SessionDecryptor) {
        (self.send, self.recv)
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        self.send.encrypt(plaintext)
    }

    pub fn decrypt(&mut self, data: &[u8]) -> Result<Vec<u8>> {
        self.recv.decrypt(data)
    }
}
