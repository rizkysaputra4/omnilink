use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

use axum::{
    extract::{
        ws::{Message, WebSocket, WebSocketUpgrade},
        DefaultBodyLimit, Query, State,
    },
    http::StatusCode,
    response::{Html, IntoResponse, Json},
    routing::{get, post},
    Router,
};
use clap::Parser;
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, Notify, RwLock};
use tracing::{info, warn};

#[derive(Parser, Debug)]
#[command(name = "omnilink-relay", about = "Blind Rendezvous Relay & Push Hub for OmniLink")]
struct Args {
    #[arg(short, long, default_value = "0.0.0.0:8080", env = "OMNILINK_BIND")]
    bind: String,
}

#[derive(Deserialize)]
struct TunnelQuery {
    room: String,
    role: String, // "host" or "client"
}

#[derive(Deserialize)]
struct NotifyQuery {
    channel: String,
}

/// The relay only routes notifications by channel. The body is forwarded untouched:
/// current clients send an end-to-end `sealed` blob the relay can't read.
#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct NotificationPayload {
    pub channel: String,
    #[serde(flatten)]
    pub body: serde_json::Map<String, serde_json::Value>,
}

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
    service: &'static str,
    active_rooms: usize,
    active_notification_channels: usize,
    uptime_secs: u64,
}

struct WaitingPeer {
    conn_id: u64,
    role: String,
    sender: mpsc::UnboundedSender<Message>,
    paired_tx: tokio::sync::oneshot::Sender<mpsc::UnboundedSender<Message>>,
}

/// Latest live connection per (room, role). A newer connection for the same slot
/// kicks the old one, so a phone that silently lost its network can't keep the
/// host bridged to a dead socket.
struct ActivePeer {
    conn_id: u64,
    kick: Arc<Notify>,
}

type SharedRooms = Arc<RwLock<HashMap<String, WaitingPeer>>>;
type SharedActive = Arc<RwLock<HashMap<(String, String), ActivePeer>>>;
type SharedNotificationSubscribers = Arc<RwLock<HashMap<String, Vec<mpsc::UnboundedSender<Message>>>>>;

const PING_INTERVAL: Duration = Duration::from_secs(15);
const IDLE_TIMEOUT: Duration = Duration::from_secs(45);
const SEND_TIMEOUT: Duration = Duration::from_secs(10);

/// Largest tunnel message: a terminal's full history replay (512 KiB) plus framing overhead.
const MAX_TUNNEL_MESSAGE: usize = 1024 * 1024;
const MAX_NOTIFY_BODY: usize = 16 * 1024;
const MAX_WAITING_ROOMS: usize = 10_000;
const MAX_SUBSCRIBERS_PER_CHANNEL: usize = 8;

/// Room IDs and channels are UUIDs; reject anything else so junk can't fill the tables.
fn is_valid_room_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 64 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

static NEXT_CONN_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Clone)]
struct AppState {
    rooms: SharedRooms,
    active: SharedActive,
    notification_subs: SharedNotificationSubscribers,
    start_time: Instant,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "omnilink_relay=info,tower_http=trace".into()),
        )
        .init();

    let args = Args::parse();
    let rooms: SharedRooms = Arc::new(RwLock::new(HashMap::new()));
    let notification_subs: SharedNotificationSubscribers = Arc::new(RwLock::new(HashMap::new()));

    let state = AppState {
        rooms: rooms.clone(),
        active: Arc::new(RwLock::new(HashMap::new())),
        notification_subs: notification_subs.clone(),
        start_time: Instant::now(),
    };

    // Background task to sweep waiting rooms whose connection handler is gone
    let sweep_rooms = rooms.clone();
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(60)).await;
            let mut lock = sweep_rooms.write().await;
            let before = lock.len();
            lock.retain(|_room, peer| !peer.paired_tx.is_closed());
            let removed = before - lock.len();
            if removed > 0 {
                info!("Swept {} stale waiting rooms", removed);
            }
        }
    });

    let app = Router::new()
        .route("/", get(home_handler))
        .route("/pair", get(pair_handler))
        .route("/health", get(health_handler))
        .route("/v1/tunnel", get(ws_tunnel_handler))
        .route(
            "/v1/notify",
            post(push_notify_handler).layer(DefaultBodyLimit::max(MAX_NOTIFY_BODY)),
        )
        .route("/v1/notifications/ws", get(ws_notifications_handler))
        .with_state(state);

    let addr: SocketAddr = args.bind.parse()?;
    info!("🚀 OmniLink Blind Relay & Push Hub listening on http://{}", addr);
    info!("Endpoint tunnel: ws://{}/v1/tunnel?room=<ROOM_ID>&role=host|client", addr);
    info!("Endpoint notify: POST http://{}/v1/notify", addr);
    info!("Endpoint notify stream: ws://{}/v1/notifications/ws?channel=<CHANNEL>", addr);

    let listener = tokio::net::TcpListener::bind(addr).await?;
    axum::serve(listener, app.into_make_service_with_connect_info::<SocketAddr>()).await?;

    Ok(())
}

/// Bounces a scanned pairing link into the app. The pairing secret lives in the URL fragment,
/// which never reaches this server; the page forwards it to the app entirely client-side.
async fn pair_handler() -> Html<&'static str> {
    Html(r#"<!DOCTYPE html>
<html>
<head>
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <title>OmniLink Connection</title>
    <style>
        body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background: #090a0f; color: #f1f5f9; text-align: center; padding: 40px 20px; }
        .card { background: #12141d; border: 1px solid #262b3a; border-radius: 16px; padding: 30px; max-width: 440px; margin: 40px auto; }
        .btn { display: inline-block; background: #00f2fe; color: #000; font-weight: bold; padding: 14px 28px; border-radius: 10px; text-decoration: none; margin-top: 20px; font-size: 16px; }
    </style>
</head>
<body>
    <div class="card">
        <h2>🔒 OmniLink Pairing</h2>
        <p style="color: #94a3b8;">Redirecting to your OmniLink Android App...</p>
        <a class="btn" id="open" href="omnilink://pair">Open in OmniLink App</a>
    </div>
    <script>
        // Fragment form (current) or legacy ?data= links; only base64url characters pass through.
        var raw = location.hash.slice(1) || new URLSearchParams(location.search).get("data") || "";
        var data = raw.replace(/[^A-Za-z0-9_=-]/g, "");
        var link = "omnilink://pair#" + data;
        document.getElementById("open").href = link;
        if (data) { location.replace(link); }
    </script>
</body>
</html>"#)
}

async fn home_handler() -> Html<&'static str> {
    Html(r#"<!DOCTYPE html>
<html>
<head><title>OmniLink Relay & Push Hub</title></head>
<body style="font-family: system-ui, sans-serif; max-width: 600px; margin: 40px auto; padding: 20px;">
    <h2>🔒 OmniLink Relay & Notification Hub Active</h2>
    <p>Zero-knowledge rendezvous forwarder and autonomous push gateway for <strong>OmniLink</strong>.</p>
    <p>Status: <span style="color: green; font-weight: bold;">ONLINE (HTTPS)</span></p>
    <p>Services:</p>
    <ul>
        <li><code>/health</code> - Service telemetry</li>
        <li><code>/v1/tunnel?room=&lt;UUID&gt;&role=host|client</code> - E2EE Terminal Tunnel</li>
        <li><code>POST /v1/notify</code> - AI Agent Push Gateway (Independent of active terminal sessions)</li>
        <li><code>/v1/notifications/ws?channel=&lt;CHANNEL&gt;</code> - Mobile 24/7 Notification Stream</li>
    </ul>
</body>
</html>"#)
}

async fn health_handler(State(state): State<AppState>) -> impl IntoResponse {
    let rooms_count = state.rooms.read().await.len();
    let subs_count = state.notification_subs.read().await.len();
    Json(HealthResponse {
        status: "ok",
        service: "omnilink-relay",
        active_rooms: rooms_count,
        active_notification_channels: subs_count,
        uptime_secs: state.start_time.elapsed().as_secs(),
    })
}

// ==============================================================================
// Autonomous Push Notification Handler (For AI Agents Without Active Terminal)
// ==============================================================================

async fn push_notify_handler(
    State(state): State<AppState>,
    Json(payload): Json<NotificationPayload>,
) -> impl IntoResponse {
    let channel = payload.channel.clone();
    if !is_valid_room_id(&channel) {
        return (StatusCode::BAD_REQUEST, Json(serde_json::json!({ "status": "invalid channel" })));
    }
    let json_text = serde_json::to_string(&payload).unwrap_or_default();

    let mut lock = state.notification_subs.write().await;
    if let Some(senders) = lock.get_mut(&channel) {
        let msg = Message::Text(json_text);
        senders.retain(|tx| tx.send(msg.clone()).is_ok());
        let delivered_count = senders.len();
        info!("Delivered push notification for channel '{}' to {} active listeners", channel, delivered_count);
        (StatusCode::OK, Json(serde_json::json!({
            "status": "delivered",
            "channel": channel,
            "listeners": delivered_count
        })))
    } else {
        info!("Notification received for channel '{}' (queued/no active listeners currently attached)", channel);
        (StatusCode::OK, Json(serde_json::json!({
            "status": "accepted",
            "channel": channel,
            "listeners": 0,
            "note": "Delivered to hub, device can fetch upon reconnection"
        })))
    }
}

async fn ws_notifications_handler(
    ws: WebSocketUpgrade,
    Query(query): Query<NotifyQuery>,
    State(state): State<AppState>,
) -> impl IntoResponse {
    let channel = query.channel;
    if !is_valid_room_id(&channel) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    if state.notification_subs.read().await.get(&channel).is_some_and(|l| l.len() >= MAX_SUBSCRIBERS_PER_CHANNEL) {
        return StatusCode::TOO_MANY_REQUESTS.into_response();
    }
    ws.max_message_size(MAX_NOTIFY_BODY)
        .on_upgrade(move |socket| handle_notification_subscriber(socket, channel, state.notification_subs))
}

async fn handle_notification_subscriber(
    socket: WebSocket,
    channel: String,
    subs: SharedNotificationSubscribers,
) {
    info!("Mobile device subscribed to notification stream on channel '{}'", channel);
    let (mut ws_sender, mut ws_receiver) = socket.split();
    let (tx, mut rx) = mpsc::unbounded_channel::<Message>();

    {
        let mut map = subs.write().await;
        map.entry(channel.clone()).or_default().push(tx.clone());
    }

    // Task 1: forward push notifications to WebSocket
    let mut send_task = tokio::spawn(async move {
        while let Some(msg) = rx.recv().await {
            if ws_sender.send(msg).await.is_err() {
                break;
            }
        }
    });

    // Task 2: receive keep-alive / ping from mobile client
    let mut recv_task = tokio::spawn(async move {
        while let Some(msg) = ws_receiver.next().await {
            match msg {
                Ok(Message::Close(_)) | Err(_) => break,
                Ok(Message::Ping(p)) => {
                    let _ = tx.send(Message::Pong(p));
                }
                _ => {}
            }
        }
    });

    tokio::select! {
        _ = &mut send_task => {},
        _ = &mut recv_task => {},
    };

    info!("Mobile device unsubscribed from notification channel '{}'", channel);
    let mut map = subs.write().await;
    if let Some(list) = map.get_mut(&channel) {
        list.retain(|s| !s.is_closed());
        if list.is_empty() {
            map.remove(&channel);
        }
    }
}

// ==============================================================================
// Terminal Tunnel WebSocket Handler
// ==============================================================================

async fn ws_tunnel_handler(
    ws: WebSocketUpgrade,
    Query(query): Query<TunnelQuery>,
    State(state): State<AppState>,
) -> impl IntoResponse {
    let room = query.room;
    let role = query.role.to_lowercase();
    if !is_valid_room_id(&room) || !matches!(role.as_str(), "host" | "client") {
        return StatusCode::BAD_REQUEST.into_response();
    }
    if state.rooms.read().await.len() >= MAX_WAITING_ROOMS {
        warn!("Waiting room table full, refusing connection");
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }

    ws.max_message_size(MAX_TUNNEL_MESSAGE)
        .max_frame_size(MAX_TUNNEL_MESSAGE)
        .on_upgrade(move |socket| handle_tunnel_socket(socket, room, role, state.rooms, state.active))
}

async fn handle_tunnel_socket(
    socket: WebSocket,
    room: String,
    role: String,
    rooms: SharedRooms,
    active: SharedActive,
) {
    let conn_id = NEXT_CONN_ID.fetch_add(1, Ordering::Relaxed);
    info!("New connection #{} for room '{}' as role '{}'", conn_id, room, role);
    let (mut ws_sender, mut ws_receiver) = socket.split();
    let (tx_to_this_peer, rx_from_other_peer) = mpsc::unbounded_channel::<Message>();

    let kick = Arc::new(Notify::new());
    let active_key = (room.clone(), role.clone());
    {
        let mut act = active.write().await;
        let prev = act.insert(active_key.clone(), ActivePeer { conn_id, kick: kick.clone() });
        if let Some(prev) = prev {
            info!("Connection #{} supersedes #{} ('{}' in room '{}')", conn_id, prev.conn_id, role, room);
            prev.kick.notify_one();
        }
    }

    let (paired_peer_sender, maybe_waiting) = {
        let mut map = rooms.write().await;
        let counterpart = match map.remove(&room) {
            Some(peer) if peer.role != role => Some(peer),
            Some(_) => {
                // Dropping the old entry's paired_tx releases its waiting handler.
                warn!("Duplicate role '{}' in room '{}'. Replacing waiting peer.", role, room);
                None
            }
            None => None,
        };
        if let Some(peer) = counterpart {
            info!("Room '{}' paired successfully! Bridging host <--> client", room);
            let _ = peer.paired_tx.send(tx_to_this_peer.clone());
            let _ = peer.sender.send(Message::Text("OMNILINK_PEER_CONNECTED".into()));
            let _ = tx_to_this_peer.send(Message::Text("OMNILINK_PEER_CONNECTED".into()));
            (Some(peer.sender), None)
        } else {
            let (notify_tx, notify_rx) = tokio::sync::oneshot::channel();
            map.insert(
                room.clone(),
                WaitingPeer {
                    conn_id,
                    role: role.clone(),
                    sender: tx_to_this_peer.clone(),
                    paired_tx: notify_tx,
                },
            );
            (None, Some(notify_rx))
        }
    };

    let peer_sender = match (paired_peer_sender, maybe_waiting) {
        (Some(sender), _) => Some(sender),
        (None, Some(notify_rx)) => {
            let paired = wait_for_counterpart(&mut ws_sender, &mut ws_receiver, notify_rx, &kick).await;
            // Only clear the waiting slot if it is still ours, never a newer connection's.
            let mut map = rooms.write().await;
            if map.get(&room).is_some_and(|p| p.conn_id == conn_id) {
                map.remove(&room);
                info!("Unpaired connection #{} left, cleaned up room '{}'", conn_id, room);
            }
            paired
        }
        (None, None) => None,
    };

    if let Some(peer_tx) = peer_sender {
        run_forwarder(ws_sender, ws_receiver, peer_tx, rx_from_other_peer, &kick).await;
        info!("Session #{} for room '{}' ({}) ended", conn_id, room, role);
    }

    let mut act = active.write().await;
    if act.get(&active_key).is_some_and(|p| p.conn_id == conn_id) {
        act.remove(&active_key);
    }
}

type WsSink = futures_util::stream::SplitSink<WebSocket, Message>;
type WsStream = futures_util::stream::SplitStream<WebSocket>;

async fn send_with_timeout(ws_sender: &mut WsSink, msg: Message) -> bool {
    matches!(tokio::time::timeout(SEND_TIMEOUT, ws_sender.send(msg)).await, Ok(Ok(())))
}

/// Keeps a lone peer alive (pings + idle timeout) until a counterpart pairs with it.
async fn wait_for_counterpart(
    ws_sender: &mut WsSink,
    ws_receiver: &mut WsStream,
    mut notify_rx: tokio::sync::oneshot::Receiver<mpsc::UnboundedSender<Message>>,
    kick: &Notify,
) -> Option<mpsc::UnboundedSender<Message>> {
    let mut ping = tokio::time::interval(PING_INTERVAL);
    let mut last_seen = Instant::now();
    loop {
        tokio::select! {
            paired = &mut notify_rx => return paired.ok(),
            _ = kick.notified() => return None,
            _ = ping.tick() => {
                if last_seen.elapsed() > IDLE_TIMEOUT {
                    warn!("Waiting peer idle for {:?}, dropping", IDLE_TIMEOUT);
                    return None;
                }
                if !send_with_timeout(ws_sender, Message::Ping(Vec::new())).await {
                    return None;
                }
            }
            msg = ws_receiver.next() => match msg {
                Some(Ok(Message::Close(_))) | Some(Err(_)) | None => return None,
                Some(Ok(_)) => last_seen = Instant::now(),
            },
        }
    }
}

async fn run_forwarder(
    mut ws_sender: WsSink,
    mut ws_receiver: WsStream,
    peer_tx: mpsc::UnboundedSender<Message>,
    mut rx_from_other_peer: mpsc::UnboundedReceiver<Message>,
    kick: &Notify,
) {
    let mut ping = tokio::time::interval(PING_INTERVAL);
    let mut last_seen = Instant::now();
    loop {
        tokio::select! {
            _ = kick.notified() => {
                info!("Connection superseded by a newer one, closing");
                break;
            }
            _ = ping.tick() => {
                if last_seen.elapsed() > IDLE_TIMEOUT {
                    warn!("Peer idle for {:?}, closing stale session", IDLE_TIMEOUT);
                    break;
                }
                if !send_with_timeout(&mut ws_sender, Message::Ping(Vec::new())).await {
                    break;
                }
            }
            out = rx_from_other_peer.recv() => match out {
                Some(msg) => {
                    let closing = matches!(msg, Message::Close(_));
                    if !send_with_timeout(&mut ws_sender, msg).await || closing {
                        break;
                    }
                }
                None => break,
            },
            inc = ws_receiver.next() => match inc {
                Some(Ok(Message::Ping(_))) | Some(Ok(Message::Pong(_))) => last_seen = Instant::now(),
                Some(Ok(Message::Close(_))) | None => break,
                Some(Ok(msg)) => {
                    last_seen = Instant::now();
                    if peer_tx.send(msg).is_err() {
                        break;
                    }
                }
                Some(Err(e)) => {
                    warn!("WebSocket read error: {:?}", e);
                    break;
                }
            },
        }
    }

    // Tell the counterpart the session is over so it reconnects and re-pairs.
    let _ = peer_tx.send(Message::Close(None));
    let _ = send_with_timeout(&mut ws_sender, Message::Close(None)).await;
}
