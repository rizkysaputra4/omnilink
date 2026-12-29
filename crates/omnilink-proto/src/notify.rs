//! End-to-end sealing for push notifications.
//!
//! Notifications travel through the relay's `/v1/notify` hub, which has no authentication.
//! Sealing them with a key derived from the pairing token means the relay can't read them,
//! and the phone can drop anything not produced by the paired PC.

use anyhow::{bail, Result};
use base64::{engine::general_purpose::STANDARD, Engine as _};
use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    ChaCha20Poly1305, Nonce,
};
use rand::RngCore;
use sha2::{Digest, Sha256};

fn notify_cipher(auth_token: &[u8; 32]) -> ChaCha20Poly1305 {
    let mut hasher = Sha256::new();
    hasher.update(b"OMNILINK_NOTIFY_V1");
    hasher.update(auth_token);
    ChaCha20Poly1305::new_from_slice(&hasher.finalize()).expect("32 bytes key")
}

/// Encrypts `plaintext` for `channel`, returning base64(nonce[12] || ciphertext).
/// The channel is bound as associated data so a sealed message can't be replayed to another room.
pub fn seal_notification(auth_token: &[u8; 32], channel: &str, plaintext: &[u8]) -> Result<String> {
    let mut nonce = [0u8; 12];
    rand::thread_rng().fill_bytes(&mut nonce);
    let ciphertext = notify_cipher(auth_token)
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload { msg: plaintext, aad: channel.as_bytes() },
        )
        .map_err(|e| anyhow::anyhow!("Notification encryption error: {:?}", e))?;
    let mut out = Vec::with_capacity(12 + ciphertext.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&ciphertext);
    Ok(STANDARD.encode(out))
}

pub fn open_notification(auth_token: &[u8; 32], channel: &str, sealed: &str) -> Result<Vec<u8>> {
    let raw = STANDARD.decode(sealed)?;
    if raw.len() < 12 + 16 {
        bail!("Sealed notification too short");
    }
    notify_cipher(auth_token)
        .decrypt(
            Nonce::from_slice(&raw[..12]),
            Payload { msg: &raw[12..], aad: channel.as_bytes() },
        )
        .map_err(|e| anyhow::anyhow!("Notification authentication failed: {:?}", e))
}
