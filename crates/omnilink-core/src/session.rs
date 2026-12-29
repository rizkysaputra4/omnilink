use std::{
    collections::HashMap,
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

use std::io::{Read, Write};
use anyhow::{bail, Context, Result};
use futures_util::{SinkExt, StreamExt};
use omnilink_proto::{verify_auth_proof, Frame, KeyPair, SessionCrypto};
use portable_pty::{native_pty_system, Child, CommandBuilder, MasterPty, PtySize};
use serde::{Deserialize, Serialize};
use tokio::sync::mpsc;
use tokio_tungstenite::{connect_async, tungstenite::protocol::Message};
use tracing::{error, info, trace, warn};

use crate::{mirror, stats};

const WAITING_RECYCLE: Duration = Duration::from_secs(120);
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);
const LIVENESS_PING_INTERVAL: Duration = Duration::from_secs(10);
const LIVENESS_TIMEOUT: Duration = Duration::from_secs(30);
const SNAPSHOT_CHUNK: usize = 256 * 1024;
const CLEAR_LINES: usize = 40;

pub struct TerminalSession {
    pub term_id: u32,
    pub shell: String,
    pub master: Mutex<Box<dyn MasterPty + Send>>,
    pub writer: Mutex<Box<dyn Write + Send>>,
    pub parser: Mutex<vt100::Parser>,
    /// The phone chose the current size; the PC window leaves it alone until it's used.
    pub phone_sized: AtomicBool,
    /// The phone was last sent a full-screen program's screen, without the shell behind it.
    replayed_alternate: AtomicBool,
    broadcaster: SharedBroadcaster,
    child: Mutex<Box<dyn Child + Send + Sync>>,
    #[cfg(windows)]
    _job: Option<crate::job::KillOnCloseJob>,
}

impl Drop for TerminalSession {
    /// Removing a terminal from the registry must actually stop its shell. The job object
    /// (dropped right after this) takes down any grandchildren the shell spawned.
    fn drop(&mut self) {
        if let Ok(child) = self.child.get_mut() {
            let _ = child.kill();
        }
        info!("Terminal [{}] closed and its process tree terminated", self.term_id);
    }
}

impl TerminalSession {
    pub fn write_input(&self, data: &[u8]) -> Result<()> {
        let mut writer = self.writer.lock().map_err(|_| anyhow::anyhow!("Mutex poisoned"))?;
        writer.write_all(data)?;
        writer.flush()?;
        Ok(())
    }

    pub fn size(&self) -> (u16, u16) {
        let parser = self.parser.lock().unwrap();
        let (rows, cols) = parser.screen().size();
        (cols.get(), rows.get())
    }

    /// Resizes the shell and sends the phone the new size with a matching copy of the screen.
    pub fn resize(&self, cols: u16, rows: u16) -> Result<()> {
        let cols = cols.clamp(10, 500);
        let rows = rows.clamp(3, 300);
        // Held throughout, so the reader can't interleave output with the new size.
        let mut parser = self.parser.lock().map_err(|_| anyhow::anyhow!("Mutex poisoned"))?;
        let (old_rows, old_cols) = parser.screen().size();
        if (old_cols.get(), old_rows.get()) == (cols, rows) {
            return Ok(());
        }
        let master = self.master.lock().map_err(|_| anyhow::anyhow!("Mutex poisoned"))?;
        master.resize(PtySize {
            rows,
            cols,
            pixel_width: 0,
            pixel_height: 0,
        })?;
        mirror::resize(&mut parser, cols, rows);
        self.send_snapshot(parser.screen());
        Ok(())
    }

    /// Sends the phone everything it needs to show this terminal from scratch.
    pub fn replay(&self) {
        let parser = self.parser.lock().unwrap();
        self.send_snapshot(parser.screen());
    }

    fn send_snapshot(&self, screen: &vt100::Screen) {
        let guard = self.broadcaster.lock().unwrap();
        let Some(tx) = guard.as_ref() else { return };
        let term_id = self.term_id;
        self.replayed_alternate.store(screen.alternate_screen(), Ordering::Relaxed);
        let (rows, cols) = screen.size();
        let _ = tx.send(Frame::Resize { term_id, cols: cols.get(), rows: rows.get() }.encode());
        // The relay rejects messages over 1 MiB.
        for chunk in mirror::snapshot(screen).chunks(SNAPSHOT_CHUNK) {
            let _ = tx.send(Frame::TerminalOutput { term_id, data: chunk.to_vec() }.encode());
        }
    }

    /// Whether the shell has started another program that is (presumably) reading the keys.
    fn program_running(&self) -> bool {
        #[cfg(windows)]
        if let Some(job) = &self._job {
            return job.active_processes().is_ok_and(|n| n > 1);
        }
        false
    }

    /// Empties the line being edited. Shells clear it with Esc, but in Claude Code and
    /// Antigravity Esc interrupts the agent, so those get "delete to end / start of line",
    /// repeated to cover multi-line prompts.
    pub fn clear_input(&self) -> Result<()> {
        if self.program_running() {
            self.write_input(&[0x0b; CLEAR_LINES])?;
            self.write_input(&[0x15; CLEAR_LINES])
        } else {
            self.write_input(b"\x1b")
        }
    }
}

pub type SharedTerminalRegistry = Arc<Mutex<HashMap<u32, Arc<TerminalSession>>>>;
pub type SharedBroadcaster = Arc<Mutex<Option<mpsc::UnboundedSender<Vec<u8>>>>>;

#[derive(Serialize, Deserialize, Default)]
pub struct DeviceWhitelist {
    pub authorized_keys: Vec<AuthorizedDevice>,
}

#[derive(Serialize, Deserialize, Clone)]
pub struct AuthorizedDevice {
    pub name: String,
    pub public_key_hex: String,
    pub authorized_at: String,
}

impl DeviceWhitelist {
    pub fn load() -> Self {
        let Some(path) = Self::file_path() else { return Self::default() };
        let Ok(content) = std::fs::read_to_string(&path) else { return Self::default() };
        match serde_json::from_str::<Self>(&content) {
            Ok(data) => data,
            Err(e) => {
                warn!("Ignoring unreadable device list {}: {}", path.display(), e);
                Self::default()
            }
        }
    }

    pub fn save(&self) -> Result<()> {
        if let Some(path) = Self::file_path() {
            if let Some(parent) = path.parent() {
                let _ = std::fs::create_dir_all(parent);
            }
            let data = serde_json::to_string_pretty(self)?;
            std::fs::write(path, data)?;
        }
        Ok(())
    }

    fn file_path() -> Option<PathBuf> {
        let home = std::env::var("USERPROFILE")
            .or_else(|_| std::env::var("HOME"))
            .ok()?;
        Some(PathBuf::from(home).join(".omnilink").join("authorized_devices.json"))
    }
}

pub struct TunnelHostSession {
    pub relay_url: String,
    pub room_id: String,
    pub host_key: Arc<KeyPair>,
    pub auth_token: [u8; 32],
    pub pin: String,
    pub shell: String,
    pub killswitch: Arc<AtomicBool>,
    pub terminals: SharedTerminalRegistry,
    pub broadcaster: SharedBroadcaster,
}

impl TunnelHostSession {
    pub fn new(
        relay_url: String,
        room_id: String,
        host_key: Arc<KeyPair>,
        auth_token: [u8; 32],
        pin: String,
        shell: String,
    ) -> (Self, Arc<AtomicBool>) {
        Self::with_terminals(
            relay_url,
            room_id,
            host_key,
            auth_token,
            pin,
            shell,
            Arc::new(Mutex::new(HashMap::new())),
            Arc::new(Mutex::new(None)),
        )
    }

    pub fn with_terminals(
        relay_url: String,
        room_id: String,
        host_key: Arc<KeyPair>,
        auth_token: [u8; 32],
        pin: String,
        shell: String,
        terminals: SharedTerminalRegistry,
        broadcaster: SharedBroadcaster,
    ) -> (Self, Arc<AtomicBool>) {
        let killswitch = Arc::new(AtomicBool::new(false));
        let session = Self {
            relay_url,
            room_id,
            host_key,
            auth_token,
            pin,
            shell,
            killswitch: killswitch.clone(),
            terminals,
            broadcaster,
        };
        (session, killswitch)
    }

    pub async fn run(&self) -> Result<()> {
        let ws_url = format!("{}/v1/tunnel?room={}&role=host", self.relay_url, self.room_id);
        info!("Connecting to relay: {}", ws_url);

        let (ws_stream, _) = connect_async(&ws_url)
            .await
            .context("Failed to connect to relay WebSocket")?;

        info!("Connected to relay. Waiting for authorized mobile device...");

        let (mut ws_sender, mut ws_receiver) = ws_stream.split();

        // 1. Wait for counterpart connection notification from relay.
        // Periodically recycle the relay connection so a silently dropped PC network
        // (sleep, Wi-Fi switch) can never leave us waiting on a dead socket forever.
        loop {
            if self.killswitch.load(Ordering::Relaxed) {
                bail!("Killswitch activated before pairing");
            }
            let msg_res = match tokio::time::timeout(WAITING_RECYCLE, ws_receiver.next()).await {
                Ok(Some(m)) => m,
                Ok(None) => bail!("Relay closed connection while waiting for mobile peer"),
                Err(_) => bail!("No relay activity, refreshing relay connection"),
            };
            match msg_res {
                Ok(Message::Text(t)) if t == "OMNILINK_PEER_CONNECTED" => {
                    info!("Incoming peer connection to room! Awaiting cryptographic proof of authorization...");
                    break;
                }
                Ok(Message::Ping(p)) => {
                    let _ = ws_sender.send(Message::Pong(p)).await;
                }
                Ok(Message::Close(_)) => {
                    bail!("Relay closed connection while waiting for mobile peer");
                }
                Err(e) => {
                    bail!("WebSocket error: {:?}", e);
                }
                _ => {}
            }
        }

        // 2. Perform E2EE Handshake & Cryptographic Proof Verification
        let raw_bytes = loop {
            let init_msg = tokio::time::timeout(HANDSHAKE_TIMEOUT, ws_receiver.next())
                .await
                .context("Timed out waiting for HandshakeInit")?
                .context("Stream ended before HandshakeInit")??;
            match init_msg {
                Message::Binary(b) => break b,
                Message::Ping(_) | Message::Pong(_) => continue,
                other => bail!("Expected binary frame for HandshakeInit, got {:?}", other),
            }
        };

        let init_frame = Frame::decode(&raw_bytes)?;
        let (client_ephemeral_pub, client_id, auth_proof) = match init_frame {
            Frame::HandshakeInit {
                client_ephemeral_pub,
                client_id,
                auth_proof,
            } => (client_ephemeral_pub, client_id, auth_proof),
            other => bail!("Expected HandshakeInit frame, got {:?}", other),
        };

        // CRITICAL SECURITY CHECK: Verify cryptographic proof of possession of the QR secret
        let is_valid_token = verify_auth_proof(
            &self.auth_token,
            &client_ephemeral_pub,
            &client_id,
            &auth_proof,
        );

        if !is_valid_token {
            warn!("🛑 ROGUE CONNECTION ATTEMPT REJECTED! Client '{}' failed cryptographic authentication proof.", client_id);
            let resp_frame = Frame::HandshakeResponse {
                host_ephemeral_pub: [0u8; 32],
                status: 1, // Status 1 = Authentication Failed
            };
            let _ = ws_sender.send(Message::Binary(resp_frame.encode())).await;
            let _ = ws_sender.send(Message::Close(None)).await;
            bail!("Unauthorized peer connection rejected (invalid auth token proof)");
        }

        info!("🛡️ Cryptographic Auth Proof VERIFIED for device '{}'!", client_id);

        // Handshake v2: mix DH with our static key (authenticates us to the phone, which pinned
        // it from the QR) and DH with a fresh per-session key (forward secrecy).
        let client_pub = x25519_dalek::PublicKey::from(client_ephemeral_pub);
        let host_ephemeral = KeyPair::generate();
        let dh_static = self.host_key.secret.diffie_hellman(&client_pub);
        let dh_ephemeral = host_ephemeral.secret.diffie_hellman(&client_pub);
        let host_ephemeral_pub = host_ephemeral.public_bytes();
        if !dh_static.was_contributory() || !dh_ephemeral.was_contributory() {
            let _ = ws_sender.send(Message::Close(None)).await;
            bail!("Rejected low-order client public key from '{}'", client_id);
        }
        let crypto = SessionCrypto::derive(
            dh_static.as_bytes(),
            dh_ephemeral.as_bytes(),
            &self.auth_token,
            &client_ephemeral_pub,
            &host_ephemeral_pub,
            true,
        );
        drop(host_ephemeral);
        let (mut encryptor, mut decryptor) = crypto.split();

        record_device_seen(&client_id);

        // Send HandshakeResponse (Status 0 = Success)
        let resp_frame = Frame::HandshakeResponse {
            host_ephemeral_pub,
            status: 0,
        };
        ws_sender
            .send(Message::Binary(resp_frame.encode()))
            .await
            .context("Failed to send HandshakeResponse")?;

        info!("🔒 E2EE Session active! Connected device: '{}'", client_id);

        #[cfg(windows)]
        {
            // Channel for encrypted outbound frames
            let (outbound_tx, mut outbound_rx) = mpsc::unbounded_channel::<Vec<u8>>();
            *self.broadcaster.lock().unwrap() = Some(outbound_tx.clone());

            // Ensure default terminal (ID 0) is running
            let _ = spawn_terminal_instance(
                0,
                self.shell.clone(),
                &self.terminals,
                &self.broadcaster,
                &self.killswitch,
            );

            // Replay all active terminals to the client. Anything the readers broadcast before
            // this is superseded: each replay starts with a full reset.
            {
                let term_map = self.terminals.lock().unwrap();
                let mut term_ids: Vec<u32> = term_map.keys().copied().collect();
                term_ids.sort();
                for id in term_ids {
                    if let Some(term) = term_map.get(&id) {
                        if id > 0 {
                            let spawn_frame = Frame::SpawnTerminal {
                                term_id: id,
                                shell: term.shell.clone(),
                            };
                            let _ = outbound_tx.send(spawn_frame.encode());
                        }
                        term.replay();
                    }
                }
            }

            // WebSocket Send Task
            let mut send_task = tokio::spawn(async move {
                while let Some(raw_frame) = outbound_rx.recv().await {
                    match encryptor.encrypt(&raw_frame) {
                        Ok(encrypted) => {
                            if ws_sender.send(Message::Binary(encrypted)).await.is_err() {
                                break;
                            }
                        }
                        Err(e) => {
                            error!("Frame encryption error: {:?}", e);
                            break;
                        }
                    }
                }
            });

            // WebSocket Receive Task
            let terminals_recv = self.terminals.clone();
            let broadcaster_recv = self.broadcaster.clone();
            let killswitch_recv = self.killswitch.clone();
            let default_shell = self.shell.clone();
            let outbound_tx_for_ping = outbound_tx.clone();

            // Liveness probe: the phone answers every encrypted Ping with a Pong, so silence
            // means its connection is dead (e.g. it switched networks) and the relay may not
            // have noticed. Dropping the session lets the phone's reconnect pair again.
            let outbound_tx_for_probe = outbound_tx.clone();
            let probe_task = tokio::spawn(async move {
                let mut tick = tokio::time::interval(LIVENESS_PING_INTERVAL);
                loop {
                    tick.tick().await;
                    let ts = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .unwrap_or_default()
                        .as_millis() as u64;
                    if outbound_tx_for_probe.send(Frame::Ping(ts).encode()).is_err() {
                        break;
                    }
                }
            });

            let stats_on = Arc::new(AtomicBool::new(false));
            let mut stats_started = false;
            let mut recv_task = tokio::spawn(async move {
                loop {
                    let msg_res = match tokio::time::timeout(LIVENESS_TIMEOUT, ws_receiver.next()).await {
                        Ok(Some(m)) => m,
                        Ok(None) => break,
                        Err(_) => {
                            warn!("No traffic from mobile client for {:?}; dropping stale session", LIVENESS_TIMEOUT);
                            break;
                        }
                    };
                    if killswitch_recv.load(Ordering::Relaxed) {
                        break;
                    }
                    match msg_res {
                        Ok(Message::Binary(ciphertext)) => {
                            match decryptor.decrypt(&ciphertext) {
                                Ok(plaintext) => match Frame::decode(&plaintext) {
                                    Ok(Frame::TerminalInput { term_id, data }) => {
                                        trace!("Received TerminalInput for [{}], len={}", term_id, data.len());
                                        if let Some(term) = terminals_recv.lock().unwrap().get(&term_id) {
                                            let _ = term.write_input(&data);
                                        }
                                    }
                                    Ok(Frame::SpawnTerminal { term_id, shell }) => {
                                        // "run:<command>" starts the default shell already running a command
                                        // (e.g. the Claude preset) instead of typing it into a shell that may
                                        // not be ready yet.
                                        let (chosen_shell, startup) = match shell.strip_prefix(SPAWN_RUN_PREFIX) {
                                            Some(cmd) => (default_shell.clone(), Some(cmd.to_string())),
                                            None if shell.is_empty() => (default_shell.clone(), None),
                                            None => (shell, None),
                                        };
                                        let _ = spawn_terminal_with_command(
                                            term_id,
                                            chosen_shell,
                                            startup.as_deref(),
                                            &terminals_recv,
                                            &broadcaster_recv,
                                            &killswitch_recv,
                                        );
                                    }
                                    Ok(Frame::CloseTerminal { term_id }) => {
                                        info!("Closing ConPTY terminal [{}]", term_id);
                                        terminals_recv.lock().unwrap().remove(&term_id);
                                    }
                                    Ok(Frame::Resize { term_id, cols, rows }) => {
                                        if let Some(term) = terminals_recv.lock().unwrap().get(&term_id) {
                                            term.phone_sized.store(true, Ordering::Relaxed);
                                            if let Err(e) = term.resize(cols, rows) {
                                                warn!("Could not resize terminal [{}]: {:?}", term_id, e);
                                            }
                                        }
                                    }
                                    Ok(Frame::ClearInput { term_id }) => {
                                        if let Some(term) = terminals_recv.lock().unwrap().get(&term_id) {
                                            let _ = term.clear_input();
                                        }
                                    }
                                    Ok(Frame::StatsSubscribe(on)) => {
                                        stats_on.store(on, Ordering::Relaxed);
                                        if on && !stats_started {
                                            stats_started = true;
                                            spawn_stats_sender(stats_on.clone(), outbound_tx_for_ping.clone());
                                        }
                                    }
                                    Ok(Frame::Ping(ts)) => {
                                        let pong = Frame::Pong(ts);
                                        let _ = outbound_tx_for_ping.send(pong.encode());
                                    }
                                    Ok(Frame::Disconnect(reason)) => {
                                        info!("Client requested disconnect: {}", reason);
                                        break;
                                    }
                                    Ok(_) => {}
                                    Err(e) => {
                                        warn!("Frame decode error: {:?}", e);
                                    }
                                },
                                Err(e) => {
                                    error!("Frame decrypt failed (tampered / wrong key): {:?}", e);
                                    break;
                                }
                            }
                        }
                        Ok(Message::Close(_)) => {
                            info!("WebSocket closed by peer");
                            break;
                        }
                        Err(e) => {
                            warn!("WebSocket error: {:?}", e);
                            break;
                        }
                        _ => {}
                    }
                }
            });

            tokio::select! {
                _ = &mut send_task => {},
                _ = &mut recv_task => {},
            };
            // Tear down both halves so the relay sees the socket close immediately.
            send_task.abort();
            recv_task.abort();
            probe_task.abort();

            // Unbind outbound broadcaster when client disconnects, but keep persistent terminals alive!
            *self.broadcaster.lock().unwrap() = None;
            for term in self.terminals.lock().unwrap().values() {
                term.phone_sized.store(false, Ordering::Relaxed);
            }
            info!("Mobile client disconnected. Persistent terminals kept running for instant resumption.");

            if self.killswitch.load(Ordering::Relaxed) {
                info!("Killswitch active. Cleaning up all ConPTY processes.");
                self.terminals.lock().unwrap().clear();
            }
        }

        Ok(())
    }
}

/// `SpawnTerminal.shell` prefix asking for the default shell with a startup command.
pub const SPAWN_RUN_PREFIX: &str = "run:";

pub fn spawn_terminal_instance(
    term_id: u32,
    shell: String,
    terminals: &SharedTerminalRegistry,
    broadcaster: &SharedBroadcaster,
    killswitch: &Arc<AtomicBool>,
) -> Result<Arc<TerminalSession>> {
    spawn_terminal_with_command(term_id, shell, None, terminals, broadcaster, killswitch)
}

/// Builds the shell invocation, optionally running `startup` first and then staying interactive.
fn shell_command(shell: &str, startup: Option<&str>) -> CommandBuilder {
    let mut cmd = CommandBuilder::new(shell);
    let Some(startup) = startup else { return cmd };
    let exe = std::path::Path::new(shell)
        .file_stem()
        .map(|s| s.to_string_lossy().to_lowercase())
        .unwrap_or_default();
    match exe.as_str() {
        "pwsh" | "powershell" => cmd.args(["-NoExit", "-Command", startup]),
        "cmd" => cmd.args(["/K", startup]),
        _ => cmd.args(["-c", &format!("{startup}; exec {shell}")]),
    }
    cmd
}

pub fn spawn_terminal_with_command(
    term_id: u32,
    shell: String,
    startup: Option<&str>,
    terminals: &SharedTerminalRegistry,
    broadcaster: &SharedBroadcaster,
    killswitch: &Arc<AtomicBool>,
) -> Result<Arc<TerminalSession>> {
    // If already exists, return existing!
    if let Some(existing) = terminals.lock().unwrap().get(&term_id) {
        return Ok(existing.clone());
    }

    info!("Spawning persistent ConPTY terminal [{}] with shell: {}", term_id, shell);
    let pty_system = native_pty_system();
    let rows = 30;
    let cols = 100;
    let pair = pty_system.openpty(PtySize {
        rows,
        cols,
        pixel_width: 0,
        pixel_height: 0,
    })?;

    let child = pair.slave.spawn_command(shell_command(&shell, startup))?;

    #[cfg(windows)]
    let job = match child.process_id().map(crate::job::KillOnCloseJob::for_process) {
        Some(Ok(job)) => Some(job),
        Some(Err(e)) => {
            warn!("Terminal [{}]: could not attach job object ({:?}); child processes may outlive it", term_id, e);
            None
        }
        None => None,
    };

    let mut reader = pair.master.try_clone_reader()?;
    let writer = pair.master.take_writer()?;

    let session = Arc::new(TerminalSession {
        term_id,
        shell: shell.clone(),
        master: Mutex::new(pair.master),
        writer: Mutex::new(writer),
        parser: Mutex::new(mirror::new_parser(cols, rows)),
        phone_sized: AtomicBool::new(false),
        replayed_alternate: AtomicBool::new(false),
        broadcaster: broadcaster.clone(),
        child: Mutex::new(child),
        #[cfg(windows)]
        _job: job,
    });

    terminals.lock().unwrap().insert(term_id, session.clone());

    // The reader only holds a weak reference: once the terminal is removed from the registry
    // the session (and its pseudo console) is dropped, which unblocks the read with EOF.
    let session_weak = Arc::downgrade(&session);
    let broadcaster_clone = broadcaster.clone();
    let killswitch_clone = killswitch.clone();

    std::thread::spawn(move || {
        info!("Persistent ConPTY [{}] reader thread started", term_id);
        let mut buf = [0u8; 4096];
        while !killswitch_clone.load(Ordering::Relaxed) {
            match reader.read(&mut buf) {
                Ok(n) if n > 0 => {
                    let Some(session_reader) = session_weak.upgrade() else { break };
                    let chunk = &buf[..n];
                    let cursor = {
                        // Broadcast while holding the parser, so replays and resizes sit at
                        // the right place in the stream.
                        let mut p = session_reader.parser.lock().unwrap();
                        p.process(chunk);
                        if let Some(tx) = broadcaster_clone.lock().unwrap().as_ref() {
                            let frame = Frame::TerminalOutput {
                                term_id,
                                data: chunk.to_vec(),
                            };
                            let _ = tx.send(frame.encode());
                        }
                        let screen = p.screen();
                        if !screen.alternate_screen()
                            && session_reader.replayed_alternate.load(Ordering::Relaxed)
                        {
                            session_reader.send_snapshot(screen);
                        }
                        screen.cursor_position()
                    };

                    // Auto-respond to terminal queries from PTY processes (e.g. PowerShell PSReadLine
                    // cursor probe \x1b[6n) with the real cursor position (1-based) from our parser.
                    if chunk.windows(4).any(|w| w == b"\x1b[6n") {
                        let (row, col) = cursor;
                        let reply = format!("\x1b[{};{}R", row + 1, col + 1);
                        let _ = session_reader.write_input(reply.as_bytes());
                    }
                    if chunk.windows(4).any(|w| w == b"\x1b[5n") {
                        let _ = session_reader.write_input(b"\x1b[0n");
                    }
                }
                Ok(_) => {
                    info!("ConPTY [{}] EOF", term_id);
                    break;
                }
                Err(e) => {
                    warn!("ConPTY [{}] read error: {:?}", term_id, e);
                    break;
                }
            }
        }
    });

    spawn_exit_watcher(term_id, Arc::downgrade(&session), terminals.clone(), broadcaster.clone());

    Ok(session)
}

/// When the shell exits (e.g. the user typed `exit`), drop the terminal and tell the phone.
///
/// ConPTY keeps its output pipe open after the child exits, so the reader never sees EOF on
/// its own. Without this the dead session would stay registered, and every later spawn for
/// the same ID would hand back the dead terminal.
fn spawn_exit_watcher(
    term_id: u32,
    session: std::sync::Weak<TerminalSession>,
    terminals: SharedTerminalRegistry,
    broadcaster: SharedBroadcaster,
) {
    std::thread::spawn(move || loop {
        std::thread::sleep(Duration::from_millis(500));
        let Some(term) = session.upgrade() else { return };
        let exited = matches!(term.child.lock().map(|mut c| c.try_wait()), Ok(Ok(Some(_))));
        if !exited {
            continue;
        }
        info!("Terminal [{}] shell exited", term_id);
        {
            let mut map = terminals.lock().unwrap();
            // Only remove it if the slot still holds this session, not a newer one.
            if map.get(&term_id).is_some_and(|t| Arc::ptr_eq(t, &term)) {
                map.remove(&term_id);
            }
        }
        if let Some(tx) = broadcaster.lock().unwrap().as_ref() {
            let _ = tx.send(Frame::CloseTerminal { term_id }.encode());
        }
        return;
    });
}

/// Keeps a small "last seen" log of devices that passed the pairing proof, keyed by device
/// name. It is informational only: access is gated by the pairing token, and the way to
/// revoke every phone is regenerating the pairing in the PC app.
fn record_device_seen(client_id: &str) {
    let mut list = DeviceWhitelist::load();
    let now = chrono_now_string();
    match list.authorized_keys.iter_mut().find(|d| d.name == client_id) {
        Some(device) => device.authorized_at = now,
        None => list.authorized_keys.push(AuthorizedDevice {
            name: client_id.to_string(),
            public_key_hex: String::new(),
            authorized_at: now,
        }),
    }
    if let Err(e) = list.save() {
        warn!("Could not update device list: {:?}", e);
    }
}

/// Samples system usage while the phone is watching. Ends with the session, when the
/// outbound channel closes.
fn spawn_stats_sender(enabled: Arc<AtomicBool>, tx: mpsc::UnboundedSender<Vec<u8>>) {
    std::thread::spawn(move || {
        let mut sampler = stats::Sampler::default();
        while !tx.is_closed() {
            std::thread::sleep(Duration::from_millis(250));
            let due = sampler.last_sample.is_none_or(|t| t.elapsed() >= stats::SAMPLE_INTERVAL);
            if !due || !enabled.load(Ordering::Relaxed) {
                continue;
            }
            let Ok(json) = serde_json::to_string(&sampler.sample()) else { continue };
            if tx.send(Frame::SystemStats(json).encode()).is_err() {
                break;
            }
        }
    });
}

fn chrono_now_string() -> String {
    use std::time::SystemTime;
    let now = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    format!("Unix: {}", now)
}
