use anyhow::Result;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairingPayload {
    /// Relay WebSocket URL, e.g. "wss://relay.findbeatradar.com/v1/tunnel"
    pub relay: String,
    /// Unique room UUID for rendezvous matching
    pub room: String,
    /// Host's X25519 public key in hex
    pub host_pub: String,
    /// 256-bit cryptographically secure one-time authorization token in hex
    pub auth_token: String,
    /// 6-digit one-time PIN for secondary visual confirmation
    pub pin: String,
}

impl PairingPayload {
    pub fn to_json(&self) -> Result<String> {
        Ok(serde_json::to_string(self)?)
    }

    /// Builds the scannable pairing link. The secret payload goes in the URL *fragment*,
    /// which browsers never send to the server, so the relay never sees the auth token
    /// even when the link is opened in a browser instead of the app.
    pub fn to_url(&self) -> Result<String> {
        let json = self.to_json()?;
        let encoded = URL_SAFE_NO_PAD.encode(json.as_bytes());
        Ok(format!("{}/pair#{}", relay_web_origin(&self.relay), encoded))
    }

    pub fn from_json(json: &str) -> Result<Self> {
        Ok(serde_json::from_str(json)?)
    }
}

/// Maps a relay WebSocket URL (`wss://host[:port]/v1/tunnel`) to its web origin (`https://host[:port]`).
pub fn relay_web_origin(relay: &str) -> String {
    let (scheme, rest) = match relay.split_once("://") {
        Some(("wss", rest)) | Some(("https", rest)) => ("https", rest),
        Some((_, rest)) => ("http", rest),
        None => ("https", relay),
    };
    let authority = rest.split('/').next().unwrap_or(rest);
    format!("{}://{}", scheme, authority)
}
