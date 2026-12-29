#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};
use std::time::{Duration, Instant};

use clap::Parser;
use eframe::egui::{self, Color32, RichText, Vec2};

mod keys;
#[cfg(windows)]
mod tray;
use omnilink_core::{
    mirror, spawn_terminal_instance, spawn_terminal_with_command, SharedBroadcaster,
    SharedTerminalRegistry, TerminalSession, TunnelHostSession,
};
use omnilink_proto::{KeyPair, PairingPayload};
use qrcode::QrCode;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use tracing::warn;
use uuid::Uuid;

#[derive(Parser, Debug)]
#[command(
    name = "omnilink-app",
    about = "OmniLink Windows Host - Modern Minimalist Zero-Trust Terminal Bridge"
)]
struct Args {
    /// Run in headless / CLI mode without GUI
    #[arg(long)]
    cli: bool,

    /// Start hidden in the system tray (used by "Start with Windows")
    #[arg(long)]
    minimized: bool,

    /// Relay WebSocket URL
    #[arg(
        short,
        long,
        default_value = "wss://relay.findbeatradar.com",
        env = "OMNILINK_RELAY"
    )]
    relay: String,

    /// Shell executable to launch (e.g. powershell.exe, cmd.exe)
    #[arg(short, long, env = "OMNILINK_SHELL")]
    shell: Option<String>,
}

// ==============================================================================
// Persistent Host Configuration (~/.omnilink/host_config.json)
// Ensures the PC retains its identity so mobile never needs to re-scan QR!
// ==============================================================================

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct HostConfig {
    pub room_id: String,
    pub auth_token_hex: String,
    pub host_secret_hex: String,
    pub pin: String,
    pub relay: String,
    pub shell: String,
}

impl HostConfig {
    pub fn config_path() -> PathBuf {
        let home = std::env::var("USERPROFILE")
            .or_else(|_| std::env::var("HOME"))
            .unwrap_or_else(|_| ".".into());
        PathBuf::from(home).join(".omnilink").join("host_config.json")
    }

    pub fn load_or_create(default_relay: &str, default_shell: &str) -> Self {
        let path = Self::config_path();
        if let Ok(content) = std::fs::read_to_string(&path) {
            if let Ok(config) = serde_json::from_str::<Self>(&content) {
                // A malformed token would otherwise fall back to all zeros, a guessable secret.
                if config.has_valid_secrets() {
                    return config;
                }
            }
        }

        // Generate brand new persistent credentials
        let config = Self::generate_new(default_relay, default_shell);
        config.save();
        config
    }

    pub fn generate_new(relay: &str, shell: &str) -> Self {
        let room_id = Uuid::new_v4().to_string();
        let mut token = [0u8; 32];
        rand::thread_rng().fill_bytes(&mut token);
        let keypair = KeyPair::generate();
        let pin = format!("{:06}", (rand::random::<u32>() % 900_000) + 100_000);

        Self {
            room_id,
            auth_token_hex: hex::encode(token),
            host_secret_hex: hex::encode(keypair.secret.to_bytes()),
            pin,
            relay: relay.to_string(),
            shell: shell.to_string(),
        }
    }

    pub fn save(&self) {
        let path = Self::config_path();
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if let Ok(json) = serde_json::to_string_pretty(self) {
            let _ = std::fs::write(path, json);
        }
    }

    fn has_valid_secrets(&self) -> bool {
        let is_32_bytes = |h: &str| hex::decode(h).is_ok_and(|b| b.len() == 32);
        is_32_bytes(&self.auth_token_hex) && is_32_bytes(&self.host_secret_hex)
    }

    pub fn get_keypair(&self) -> KeyPair {
        if let Ok(bytes) = hex::decode(&self.host_secret_hex) {
            if bytes.len() == 32 {
                let mut secret_bytes = [0u8; 32];
                secret_bytes.copy_from_slice(&bytes);
                return KeyPair::from_secret_bytes(secret_bytes);
            }
        }
        KeyPair::generate()
    }

    pub fn get_auth_token(&self) -> [u8; 32] {
        let mut token = [0u8; 32];
        if let Ok(bytes) = hex::decode(&self.auth_token_hex) {
            if bytes.len() == 32 {
                token.copy_from_slice(&bytes);
            }
        }
        token
    }

    pub fn get_pairing_payload(&self) -> PairingPayload {
        let keypair = self.get_keypair();
        PairingPayload {
            relay: self.relay.clone(),
            room: self.room_id.clone(),
            host_pub: keypair.public_hex(),
            auth_token: self.auth_token_hex.clone(),
            pin: self.pin.clone(),
        }
    }
}

fn detect_best_shell() -> String {
    let system_root = std::env::var("SystemRoot").unwrap_or_else(|_| "C:\\Windows".into());
    let default_powershell = format!(
        "{}\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
        system_root
    );
    if std::path::Path::new(&default_powershell).exists() {
        return default_powershell;
    }
    "cmd.exe".to_string()
}

fn load_app_icon() -> Option<egui::IconData> {
    let icon_bytes = include_bytes!("../../../assets/icon.png");
    if let Ok(img) = image::load_from_memory(icon_bytes) {
        let rgba = img.into_rgba8();
        let (width, height) = rgba.dimensions();
        Some(egui::IconData {
            rgba: rgba.into_raw(),
            width,
            height,
        })
    } else {
        None
    }
}

// ==============================================================================
// Main Entrypoint (GUI vs CLI)
// ==============================================================================

fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "omnilink_app=info,omnilink_core=info".into()),
        )
        .init();

    let args = Args::parse();
    let default_shell = args.shell.unwrap_or_else(detect_best_shell);
    let config = HostConfig::load_or_create(&args.relay, &default_shell);

    if args.cli {
        return run_cli_mode(config);
    }

    #[cfg(windows)]
    if !tray::acquire_single_instance() {
        return Ok(());
    }

    let start_minimized = args.minimized;
    let mut viewport = egui::ViewportBuilder::default()
        .with_inner_size([1180.0, 760.0])
        .with_min_inner_size([960.0, 620.0])
        .with_title("OmniLink Host")
        .with_visible(!start_minimized)
        .with_active(!start_minimized);

    if let Some(icon) = load_app_icon() {
        viewport = viewport.with_icon(icon);
    }

    let options = eframe::NativeOptions {
        viewport,
        ..Default::default()
    };

    let res = eframe::run_native(
        "OmniLink Desktop",
        options,
        Box::new(move |cc| Ok(Box::new(OmniLinkGui::new(cc, config, start_minimized)))),
    );
    let _ = std::fs::write("gui_err.txt", format!("{:?}", res));
    res.map_err(|e| anyhow::anyhow!("GUI Error: {}", e))
}

// ==============================================================================
// Design System (colors, theme, reusable widgets)
// ==============================================================================

mod theme {
    use eframe::egui::{self, Color32, FontFamily, FontId, RichText, Stroke, TextStyle, Vec2};

    pub const BG: Color32 = Color32::from_rgb(11, 13, 18);
    pub const PANEL: Color32 = Color32::from_rgb(15, 18, 24);
    pub const CARD: Color32 = Color32::from_rgb(21, 25, 33);
    pub const CARD_HI: Color32 = Color32::from_rgb(28, 33, 44);
    pub const HOVER: Color32 = Color32::from_rgb(34, 40, 54);
    pub const BORDER: Color32 = Color32::from_rgb(36, 42, 55);
    pub const BORDER_HI: Color32 = Color32::from_rgb(52, 60, 78);
    pub const TERM_BG: Color32 = Color32::from_rgb(8, 9, 13);

    pub const TEXT: Color32 = Color32::from_rgb(230, 233, 240);
    pub const TERM_TEXT: Color32 = Color32::from_rgb(212, 217, 226);
    pub const MUTED: Color32 = Color32::from_rgb(139, 147, 167);
    pub const SUBTLE: Color32 = Color32::from_rgb(92, 100, 120);

    pub const ACCENT: Color32 = Color32::from_rgb(124, 140, 255);
    pub const ACCENT_TEXT: Color32 = Color32::from_rgb(12, 14, 24);
    pub const SUCCESS: Color32 = Color32::from_rgb(52, 211, 153);
    pub const WARNING: Color32 = Color32::from_rgb(251, 191, 36);
    pub const DANGER: Color32 = Color32::from_rgb(248, 113, 113);

    pub fn apply(ctx: &egui::Context) {
        let mut style = (*ctx.style()).clone();

        style.text_styles = [
            (TextStyle::Heading, FontId::new(18.0, FontFamily::Proportional)),
            (TextStyle::Body, FontId::new(13.5, FontFamily::Proportional)),
            (TextStyle::Button, FontId::new(13.0, FontFamily::Proportional)),
            (TextStyle::Small, FontId::new(11.0, FontFamily::Proportional)),
            (TextStyle::Monospace, FontId::new(13.0, FontFamily::Monospace)),
        ]
        .into();

        style.spacing.item_spacing = Vec2::new(8.0, 8.0);
        style.spacing.button_padding = Vec2::new(12.0, 6.0);
        style.spacing.interact_size.y = 30.0;
        style.spacing.combo_width = 180.0;

        let v = &mut style.visuals;
        *v = egui::Visuals::dark();
        v.override_text_color = Some(TEXT);
        v.panel_fill = BG;
        v.window_fill = CARD;
        v.window_stroke = Stroke::new(1.0_f32, BORDER);
        v.window_rounding = 10.0.into();
        v.menu_rounding = 8.0.into();
        v.extreme_bg_color = TERM_BG;
        v.faint_bg_color = CARD;
        v.code_bg_color = CARD_HI;
        v.hyperlink_color = ACCENT;
        v.selection.bg_fill = ACCENT.gamma_multiply(0.35);
        v.selection.stroke = Stroke::new(1.0_f32, ACCENT);

        let w = &mut v.widgets;
        w.noninteractive.bg_fill = CARD;
        w.noninteractive.weak_bg_fill = CARD;
        w.noninteractive.bg_stroke = Stroke::new(1.0_f32, BORDER);
        w.noninteractive.fg_stroke = Stroke::new(1.0_f32, MUTED);
        w.noninteractive.rounding = 8.0.into();

        w.inactive.bg_fill = CARD_HI;
        w.inactive.weak_bg_fill = CARD_HI;
        w.inactive.bg_stroke = Stroke::new(1.0_f32, BORDER);
        w.inactive.fg_stroke = Stroke::new(1.0_f32, TEXT);
        w.inactive.rounding = 8.0.into();

        w.hovered.bg_fill = HOVER;
        w.hovered.weak_bg_fill = HOVER;
        w.hovered.bg_stroke = Stroke::new(1.0_f32, BORDER_HI);
        w.hovered.fg_stroke = Stroke::new(1.0_f32, TEXT);
        w.hovered.rounding = 8.0.into();
        w.hovered.expansion = 0.0;

        w.active.bg_fill = BORDER_HI;
        w.active.weak_bg_fill = BORDER_HI;
        w.active.bg_stroke = Stroke::new(1.0_f32, ACCENT);
        w.active.fg_stroke = Stroke::new(1.0_f32, TEXT);
        w.active.rounding = 8.0.into();
        w.active.expansion = 0.0;

        w.open = w.hovered;

        ctx.set_style(style);
    }

    /// Filled accent button (primary call-to-action).
    pub fn primary(text: &str) -> egui::Button<'static> {
        egui::Button::new(RichText::new(text.to_owned()).strong().color(ACCENT_TEXT))
            .fill(ACCENT)
            .stroke(Stroke::NONE)
            .rounding(8.0)
    }

    /// Quiet button with subtle background.
    pub fn secondary(text: &str) -> egui::Button<'static> {
        egui::Button::new(RichText::new(text.to_owned()).color(TEXT))
            .fill(CARD_HI)
            .stroke(Stroke::new(1.0_f32, BORDER))
            .rounding(8.0)
    }

    /// Tinted button used for destructive / stop actions.
    pub fn danger(text: &str) -> egui::Button<'static> {
        egui::Button::new(RichText::new(text.to_owned()).strong().color(DANGER))
            .fill(DANGER.gamma_multiply(0.12))
            .stroke(Stroke::new(1.0_f32, DANGER.gamma_multiply(0.45)))
            .rounding(8.0)
    }

    /// Compact key chip for the quick-keys row.
    pub fn chip(text: &str) -> egui::Button<'static> {
        egui::Button::new(RichText::new(text.to_owned()).size(12.0).monospace().color(TEXT))
            .fill(CARD)
            .stroke(Stroke::new(1.0_f32, BORDER))
            .rounding(6.0)
            .min_size(Vec2::new(0.0, 26.0))
    }

    pub fn card() -> egui::Frame {
        egui::Frame::none()
            .fill(CARD)
            .stroke(Stroke::new(1.0_f32, BORDER))
            .rounding(12.0)
            .inner_margin(16.0)
    }

    pub fn section_label(ui: &mut egui::Ui, text: &str) {
        ui.label(RichText::new(text.to_uppercase()).size(10.5).strong().color(SUBTLE));
    }

    /// Small colored dot followed by a label, inside a soft pill.
    pub fn status_pill(ui: &mut egui::Ui, color: Color32, text: &str) {
        egui::Frame::none()
            .fill(color.gamma_multiply(0.12))
            .stroke(Stroke::new(1.0_f32, color.gamma_multiply(0.35)))
            .rounding(999.0)
            .inner_margin(egui::Margin::symmetric(10.0, 4.0))
            .show(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.spacing_mut().item_spacing.x = 6.0;
                    let (rect, _) = ui.allocate_exact_size(Vec2::splat(8.0), egui::Sense::hover());
                    ui.painter().circle_filled(rect.center(), 3.5, color);
                    ui.label(RichText::new(text).size(12.0).strong().color(color));
                });
            });
    }
}

use theme::*;

fn ansi_color_to_color32(color: omnilink_core::vt100::Color, default_fg: Color32) -> Color32 {
    match color {
        omnilink_core::vt100::Color::Default => default_fg,
        omnilink_core::vt100::Color::Rgb(r, g, b) => Color32::from_rgb(r, g, b),
        omnilink_core::vt100::Color::Idx(idx) => ansi_idx_to_color32(idx),
    }
}

fn ansi_idx_to_color32(idx: u8) -> Color32 {
    match idx {
        0 => Color32::from_rgb(15, 18, 24),     // Black
        1 => Color32::from_rgb(239, 68, 68),    // Red
        2 => Color32::from_rgb(34, 197, 94),    // Green
        3 => Color32::from_rgb(234, 179, 8),    // Yellow
        4 => Color32::from_rgb(59, 130, 246),   // Blue
        5 => Color32::from_rgb(168, 85, 247),   // Magenta
        6 => Color32::from_rgb(6, 182, 212),    // Cyan
        7 => Color32::from_rgb(226, 232, 240),  // White
        // Bright
        8 => Color32::from_rgb(100, 116, 139),  // Bright Black / Gray
        9 => Color32::from_rgb(248, 113, 113),  // Bright Red
        10 => Color32::from_rgb(74, 222, 128),  // Bright Green
        11 => Color32::from_rgb(250, 204, 21),  // Bright Yellow
        12 => Color32::from_rgb(96, 165, 250),  // Bright Blue
        13 => Color32::from_rgb(192, 132, 252), // Bright Magenta
        14 => Color32::from_rgb(34, 211, 238),  // Bright Cyan
        15 => Color32::from_rgb(255, 255, 255), // Bright White
        16..=231 => {
            let n = idx - 16;
            let b = (n % 6) * 51;
            let g = ((n / 6) % 6) * 51;
            let r = (n / 36) * 51;
            Color32::from_rgb(r, g, b)
        }
        232..=255 => {
            let gray = (idx - 232) * 10 + 8;
            Color32::from_rgb(gray, gray, gray)
        }
    }
}

/// Rows of the live screen down to the last one with text or the cursor.
fn screen_rows_in_use(screen: &omnilink_core::vt100::Screen) -> usize {
    let (rows, cols) = screen.size();
    let has_text = |r: &u16| {
        (0..cols.get()).any(|c| {
            screen.cell(*r, c).is_some_and(|cell| cell.has_contents() && cell.contents() != " ")
        })
    };
    let last = (0..rows.get()).rev().find(has_text).unwrap_or(0);
    usize::from(last.max(screen.cursor_position().0)) + 1
}

fn terminal_row(
    screen: &omnilink_core::vt100::Screen,
    row: u16,
    cursor_col: Option<u16>,
    focused: bool,
    font: &egui::FontId,
) -> egui::text::LayoutJob {
    use omnilink_core::vt100::Color as VtColor;

    let mut job = egui::text::LayoutJob::default();
    // History lines may be wider than the current screen, so go by the row, not the size.
    let mut col = 0;
    while let Some(cell) = screen.cell(row, col) {
        let is_cursor = cursor_col == Some(col);
        col += 1;
        if cell.is_wide_continuation() {
            continue;
        }
        let mut fg = ansi_color_to_color32(cell.fgcolor(), TERM_TEXT);
        let mut bg = match cell.bgcolor() {
            VtColor::Default => Color32::TRANSPARENT,
            other => ansi_color_to_color32(other, Color32::TRANSPARENT),
        };
        if cell.inverse() {
            std::mem::swap(&mut fg, &mut bg);
            if fg == Color32::TRANSPARENT {
                fg = TERM_BG;
            }
        }
        if cell.dim() {
            fg = fg.gamma_multiply(0.6);
        }
        if is_cursor {
            (fg, bg) = (TERM_BG, if focused { ACCENT } else { MUTED });
        }
        let underline = if cell.underline() {
            egui::Stroke::new(1.0_f32, fg)
        } else {
            egui::Stroke::NONE
        };
        let format = egui::text::TextFormat {
            font_id: font.clone(),
            color: fg,
            background: bg,
            underline,
            ..Default::default()
        };
        let text = if cell.has_contents() { cell.contents() } else { " " };
        // Merge equal neighbours: one section per cell makes layout needlessly slow.
        match job.sections.last_mut() {
            Some(last) if last.format == format => {
                job.text.push_str(text);
                last.byte_range.end = job.text.len();
            }
            _ => job.append(text, 0.0, format),
        }
    }
    job
}

// ==============================================================================
// GUI Application State with Mirrored Terminal
// ==============================================================================

const MAX_LOG_LINES: usize = 200;

fn push_log(logs: &Arc<Mutex<Vec<String>>>, msg: impl Into<String>) {
    let mut l = logs.lock().unwrap();
    l.push(msg.into());
    let overflow = l.len().saturating_sub(MAX_LOG_LINES);
    if overflow > 0 {
        l.drain(0..overflow);
    }
}

struct OmniLinkGui {
    config: HostConfig,
    is_running: bool,
    active_killswitch: Option<Arc<AtomicBool>>,
    qr_texture: Option<egui::TextureHandle>,
    logo_texture: Option<egui::TextureHandle>,
    pairing_url: String,
    pairing_json: String,
    logs: Arc<Mutex<Vec<String>>>,
    selected_shell: String,

    // Mirrored Multi-Terminal State
    terminals: SharedTerminalRegistry,
    broadcaster: SharedBroadcaster,
    active_term_id: u32,
    pc_command_input: String,
    /// Jump back to the live screen, e.g. after typing while scrolled up.
    scroll_to_live: bool,
    /// Wheel travel not yet passed on to a full-screen program.
    wheel_remainder: f32,
    /// Size the terminal panel wants, and since when, so dragging the window edge
    /// doesn't resize the shell on every frame.
    wanted_size: ((u16, u16), Instant),

    // Tray / background behaviour
    #[cfg(windows)]
    tray: Option<tray::Tray>,
    autostart: bool,
    quitting: bool,
    /// On a `--minimized` start, keep the window in the tray until this moment: eframe
    /// force-shows the window shortly after launch, so a single hide isn't enough.
    keep_hidden_until: Option<Instant>,

    // UI-only state
    confirm_reset: bool,
    show_activity: bool,
    toast: Option<(String, Instant)>,
}

impl OmniLinkGui {
    fn new(cc: &eframe::CreationContext<'_>, config: HostConfig, start_minimized: bool) -> Self {
        theme::apply(&cc.egui_ctx);

        #[cfg(windows)]
        let tray = match tray::Tray::new(cc) {
            Ok(t) => Some(t),
            Err(e) => {
                warn!("System tray unavailable: {:?}", e);
                None
            }
        };
        // Without a tray icon a hidden window could never be brought back.
        #[cfg(windows)]
        let can_hide = tray.is_some();
        #[cfg(not(windows))]
        let can_hide = false;
        if start_minimized && !can_hide {
            cc.egui_ctx.send_viewport_cmd(egui::ViewportCommand::Visible(true));
        }

        let pairing = config.get_pairing_payload();
        let pairing_url = pairing.to_url().unwrap_or_default();
        let pairing_json = pairing.to_json().unwrap_or_default();

        let qr_texture = Self::generate_qr_texture(&cc.egui_ctx, &pairing_url);
        let logo_texture = Self::load_logo_texture(&cc.egui_ctx);

        let terminals: SharedTerminalRegistry = Arc::new(Mutex::new(HashMap::new()));
        let broadcaster: SharedBroadcaster = Arc::new(Mutex::new(None));

        let mut app = Self {
            selected_shell: config.shell.clone(),
            config,
            is_running: false,
            active_killswitch: None,
            qr_texture,
            logo_texture,
            pairing_url,
            pairing_json,
            logs: Arc::new(Mutex::new(vec![
                "Host initialized".into(),
                "Pairing identity loaded from ~/.omnilink/host_config.json".into(),
            ])),
            terminals,
            broadcaster,
            active_term_id: 0,
            pc_command_input: String::new(),
            scroll_to_live: false,
            wheel_remainder: 0.0,
            wanted_size: ((0, 0), Instant::now()),
            #[cfg(windows)]
            tray,
            #[cfg(windows)]
            autostart: tray::autostart_enabled(),
            #[cfg(not(windows))]
            autostart: false,
            quitting: false,
            keep_hidden_until: (start_minimized && can_hide)
                .then(|| Instant::now() + Duration::from_millis(1500)),
            confirm_reset: false,
            show_activity: true,
            toast: None,
        };

        app.start_service();
        app
    }

    fn load_logo_texture(ctx: &egui::Context) -> Option<egui::TextureHandle> {
        let icon_bytes = include_bytes!("../../../assets/icon.png");
        let img = image::load_from_memory(icon_bytes).ok()?;
        let img = img.resize(64, 64, image::imageops::FilterType::Triangle).into_rgba8();
        let size = [img.width() as usize, img.height() as usize];
        let color = egui::ColorImage::from_rgba_unmultiplied(size, img.as_raw());
        Some(ctx.load_texture("omnilink_logo", color, egui::TextureOptions::LINEAR))
    }

    fn generate_qr_texture(ctx: &egui::Context, url: &str) -> Option<egui::TextureHandle> {
        let qr = QrCode::new(url.as_bytes()).ok()?;
        let width = qr.width();
        let border_modules = 4;
        let scale = 8;
        let total_modules = width + border_modules * 2;
        let total_px = total_modules * scale;
        let mut pixels = vec![Color32::WHITE; total_px * total_px];

        for y in 0..width {
            for x in 0..width {
                if qr[(x, y)] == qrcode::Color::Dark {
                    let start_px = (x + border_modules) * scale;
                    let start_py = (y + border_modules) * scale;
                    for dy in 0..scale {
                        for dx in 0..scale {
                            let px = start_px + dx;
                            let py = start_py + dy;
                            pixels[py * total_px + px] = Color32::from_rgb(10, 12, 18);
                        }
                    }
                }
            }
        }

        let image = egui::ColorImage {
            size: [total_px, total_px],
            pixels,
        };

        // NEAREST keeps QR module edges crisp when scaled.
        Some(ctx.load_texture("omnilink_qr", image, egui::TextureOptions::NEAREST))
    }

    fn start_service(&mut self) {
        if self.is_running {
            return;
        }

        let host_key = Arc::new(self.config.get_keypair());
        let auth_token = self.config.get_auth_token();
        let pin = self.config.pin.clone();
        let room_id = self.config.room_id.clone();
        let relay_url = self.config.relay.clone();
        let shell = self.selected_shell.clone();

        let (session, killswitch) = TunnelHostSession::with_terminals(
            relay_url,
            room_id,
            host_key,
            auth_token,
            pin,
            shell.clone(),
            self.terminals.clone(),
            self.broadcaster.clone(),
        );

        // Pre-spawn terminal 0 so PC GUI immediately displays a ready shell!
        let _ = spawn_terminal_instance(
            0,
            shell,
            &self.terminals,
            &self.broadcaster,
            &killswitch,
        );

        self.active_killswitch = Some(killswitch.clone());
        self.is_running = true;

        let logs = self.logs.clone();
        push_log(&logs, "Service started, connecting to relay");

        std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build();

            if let Ok(rt) = rt {
                rt.block_on(async {
                    while !killswitch.load(Ordering::SeqCst) {
                        push_log(&logs, "Waiting for phone to connect");
                        match session.run().await {
                            Ok(_) => {
                                push_log(&logs, "Session ended");
                            }
                            Err(e) => {
                                if !killswitch.load(Ordering::SeqCst) {
                                    warn!("Session notice: {}", e);
                                    push_log(&logs, format!("Connection closed: {}", e));
                                    tokio::time::sleep(tokio::time::Duration::from_millis(500)).await;
                                }
                            }
                        }
                    }
                });
            }
        });
    }

    fn stop_service(&mut self) {
        if let Some(ks) = self.active_killswitch.take() {
            ks.store(true, Ordering::SeqCst);
        }
        // Killswitch: dropping the sessions kills each shell's whole process tree.
        self.terminals.lock().unwrap().clear();
        self.is_running = false;
        push_log(&self.logs, "Service stopped");
    }

    fn regenerate_pairing(&mut self, ctx: &egui::Context) {
        self.stop_service();
        self.config = HostConfig::generate_new(&self.config.relay, &self.selected_shell);
        self.config.save();

        let pairing = self.config.get_pairing_payload();
        self.pairing_url = pairing.to_url().unwrap_or_default();
        self.pairing_json = pairing.to_json().unwrap_or_default();
        self.qr_texture = Self::generate_qr_texture(ctx, &self.pairing_url);

        push_log(&self.logs, "Generated new room ID and security keys");
        self.start_service();
    }

    fn active_terminal(&self) -> Option<Arc<TerminalSession>> {
        self.terminals.lock().unwrap().get(&self.active_term_id).cloned()
    }

    fn send_keystroke_to_active(&mut self, input: &[u8]) {
        if let Some(term) = self.active_terminal() {
            self.claim_terminal(&term);
            let _ = term.write_input(input);
        }
    }

    /// Using a terminal here takes its size back from the phone and shows the live screen.
    fn claim_terminal(&mut self, term: &TerminalSession) {
        term.phone_sized.store(false, Ordering::Relaxed);
        self.scroll_to_live = true;
    }

    fn spawn_tab(&mut self, startup_cmd: Option<&str>) {
        let next_id = {
            let map = self.terminals.lock().unwrap();
            map.keys().max().map_or(0, |m| m + 1)
        };
        let Some(ks) = &self.active_killswitch else {
            self.notify("Start the service first");
            return;
        };
        // The preset runs as the shell's startup command, so it can't be lost while the
        // shell is still loading.
        let _ = spawn_terminal_with_command(
            next_id,
            self.selected_shell.clone(),
            startup_cmd,
            &self.terminals,
            &self.broadcaster,
            ks,
        );
        self.active_term_id = next_id;
    }

    fn copy(&mut self, ctx: &egui::Context, text: String, what: &str) {
        ctx.output_mut(|o| o.copied_text = text);
        self.notify(&format!("{} copied to clipboard", what));
    }

    fn notify(&mut self, msg: &str) {
        self.toast = Some((msg.to_string(), Instant::now()));
    }

    fn phone_connected(&self) -> bool {
        self.is_running && self.broadcaster.lock().unwrap().is_some()
    }

    fn shell_label(path: &str) -> &'static str {
        let lower = path.to_ascii_lowercase();
        if lower.ends_with("pwsh.exe") {
            "PowerShell 7"
        } else if lower.contains("powershell") {
            "Windows PowerShell"
        } else if lower.ends_with("cmd.exe") {
            "Command Prompt"
        } else {
            "Custom shell"
        }
    }

    // ------------------------------------------------------------------
    // Top bar: brand, connection status, start/stop
    // ------------------------------------------------------------------
    fn ui_top_bar(&mut self, ctx: &egui::Context) {
        egui::TopBottomPanel::top("top_bar")
            .exact_height(56.0)
            .frame(
                egui::Frame::none()
                    .fill(PANEL)
                    .inner_margin(egui::Margin::symmetric(18.0, 0.0))
                    .stroke(egui::Stroke::new(1.0_f32, BORDER)),
            )
            .show(ctx, |ui| {
                ui.horizontal_centered(|ui| {
                    if let Some(logo) = &self.logo_texture {
                        ui.add(egui::Image::new((logo.id(), Vec2::splat(26.0))).rounding(6.0));
                    }
                    ui.add_space(2.0);
                    ui.label(RichText::new("OmniLink").size(16.0).strong().color(TEXT));
                    ui.label(RichText::new("Host").size(13.0).color(SUBTLE));

                    ui.add_space(12.0);

                    let (color, text) = if !self.is_running {
                        (DANGER, "Stopped")
                    } else if self.phone_connected() {
                        (SUCCESS, "Phone connected")
                    } else {
                        (WARNING, "Waiting for phone")
                    };
                    status_pill(ui, color, text);

                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if self.is_running {
                            if ui
                                .add(danger("■  Stop").min_size(Vec2::new(96.0, 32.0)))
                                .on_hover_text("Kill all shells and disconnect the phone")
                                .clicked()
                            {
                                self.stop_service();
                            }
                        } else if ui
                            .add(primary("▶  Start").min_size(Vec2::new(96.0, 32.0)))
                            .clicked()
                        {
                            self.start_service();
                        }

                        ui.add_space(6.0);
                        ui.label(
                            RichText::new("E2EE · X25519 + ChaCha20-Poly1305")
                                .size(11.5)
                                .color(SUBTLE),
                        );
                    });
                });
            });
    }

    // ------------------------------------------------------------------
    // Sidebar: pairing QR, host details, activity
    // ------------------------------------------------------------------
    fn ui_sidebar(&mut self, ctx: &egui::Context) {
        egui::SidePanel::left("sidebar")
            .exact_width(316.0)
            .resizable(false)
            .frame(
                egui::Frame::none()
                    .fill(PANEL)
                    .inner_margin(16.0)
                    .stroke(egui::Stroke::new(1.0_f32, BORDER)),
            )
            .show(ctx, |ui| {
                egui::ScrollArea::vertical()
                    .auto_shrink([false; 2])
                    .show(ui, |ui| {
                        self.ui_pairing_card(ui, ctx);
                        ui.add_space(14.0);
                        self.ui_host_card(ui, ctx);
                        ui.add_space(14.0);
                        self.ui_activity(ui);
                    });
            });
    }

    fn ui_pairing_card(&mut self, ui: &mut egui::Ui, ctx: &egui::Context) {
        section_label(ui, "Pair a device");
        card().show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.vertical_centered(|ui| {
                ui.label(RichText::new("Scan with OmniLink").size(15.0).strong());
                ui.label(
                    RichText::new("Open the Android app and scan once.\nThe phone remembers this PC.")
                        .size(12.0)
                        .color(MUTED),
                );
                ui.add_space(6.0);

                egui::Frame::none()
                    .fill(Color32::WHITE)
                    .rounding(10.0)
                    .inner_margin(6.0)
                    .show(ui, |ui| {
                        if let Some(texture) = &self.qr_texture {
                            ui.add(
                                egui::Image::new((texture.id(), Vec2::splat(196.0))).rounding(4.0),
                            );
                        } else {
                            ui.allocate_space(Vec2::splat(196.0));
                        }
                    });

                ui.add_space(8.0);

                ui.columns(2, |cols| {
                    let w = cols[0].available_width();
                    if cols[0]
                        .add(secondary("Copy link").min_size(Vec2::new(w, 30.0)))
                        .on_hover_text("Paste this on the phone if the camera can't scan")
                        .clicked()
                    {
                        let t = self.pairing_url.clone();
                        self.copy(ctx, t, "Pairing link");
                    }
                    if cols[1]
                        .add(secondary("Copy JSON").min_size(Vec2::new(w, 30.0)))
                        .clicked()
                    {
                        let t = self.pairing_json.clone();
                        self.copy(ctx, t, "Pairing JSON");
                    }
                });
            });
        });
    }

    fn ui_host_card(&mut self, ui: &mut egui::Ui, ctx: &egui::Context) {
        section_label(ui, "This host");
        card().show(ui, |ui| {
            ui.set_width(ui.available_width());

            let relay_host = self
                .config
                .relay
                .trim_start_matches("wss://")
                .trim_start_matches("ws://")
                .to_string();
            let room_short = format!("{}…", &self.config.room_id[..13.min(self.config.room_id.len())]);

            egui::Grid::new("host_grid")
                .num_columns(2)
                .spacing([12.0, 10.0])
                .show(ui, |ui| {
                    ui.label(RichText::new("Relay").size(12.0).color(MUTED));
                    ui.label(RichText::new(relay_host).size(12.0).monospace());
                    ui.end_row();

                    ui.label(RichText::new("Room").size(12.0).color(MUTED));
                    ui.horizontal(|ui| {
                        ui.label(RichText::new(room_short).size(12.0).monospace().color(ACCENT));
                        if ui
                            .add(
                                egui::Button::new(RichText::new("Copy").size(11.0).color(MUTED))
                                    .fill(Color32::TRANSPARENT)
                                    .stroke(egui::Stroke::NONE)
                                    .small(),
                            )
                            .clicked()
                        {
                            let t = self.config.room_id.clone();
                            self.copy(ctx, t, "Room ID");
                        }
                    });
                    ui.end_row();

                    ui.label(RichText::new("Shell").size(12.0).color(MUTED));
                    egui::ComboBox::from_id_salt("shell_select")
                        .selected_text(Self::shell_label(&self.selected_shell))
                        .width(170.0)
                        .show_ui(ui, |ui| {
                            ui.selectable_value(
                                &mut self.selected_shell,
                                detect_best_shell(),
                                "Windows PowerShell",
                            );
                            ui.selectable_value(
                                &mut self.selected_shell,
                                "cmd.exe".into(),
                                "Command Prompt",
                            );
                        })
                        .response
                        .on_hover_text("Applies to newly opened terminals");
                    ui.end_row();

                    #[cfg(windows)]
                    {
                        ui.label(RichText::new("Startup").size(12.0).color(MUTED));
                        let mut enabled = self.autostart;
                        if ui
                            .checkbox(&mut enabled, RichText::new("Start with Windows").size(12.0))
                            .on_hover_text("Starts hidden in the system tray when you sign in, so your phone can always connect")
                            .changed()
                        {
                            match tray::set_autostart(enabled) {
                                Ok(()) => self.autostart = enabled,
                                Err(e) => self.notify(&format!("Could not change startup setting: {e}")),
                            }
                        }
                        ui.end_row();
                    }
                });

            ui.add_space(10.0);
            ui.separator();
            ui.add_space(4.0);

            if !self.confirm_reset {
                if ui
                    .add(
                        egui::Button::new(
                            RichText::new("Reset pairing identity").size(12.0).color(DANGER),
                        )
                        .fill(Color32::TRANSPARENT)
                        .stroke(egui::Stroke::NONE),
                    )
                    .on_hover_text("Generates a new room and keys. Paired phones must scan again.")
                    .clicked()
                {
                    self.confirm_reset = true;
                }
            } else {
                ui.label(
                    RichText::new("All paired phones will need to scan the new QR code.")
                        .size(12.0)
                        .color(MUTED),
                );
                ui.horizontal(|ui| {
                    if ui.add(danger("Reset")).clicked() {
                        self.confirm_reset = false;
                        self.regenerate_pairing(ctx);
                        self.notify("New pairing identity generated");
                    }
                    if ui.add(secondary("Cancel")).clicked() {
                        self.confirm_reset = false;
                    }
                });
            }
        });
    }

    fn ui_activity(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            section_label(ui, "Activity");
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                let label = if self.show_activity { "Hide" } else { "Show" };
                if ui
                    .add(
                        egui::Button::new(RichText::new(label).size(11.0).color(MUTED))
                            .fill(Color32::TRANSPARENT)
                            .stroke(egui::Stroke::NONE)
                            .small(),
                    )
                    .clicked()
                {
                    self.show_activity = !self.show_activity;
                }
            });
        });

        if !self.show_activity {
            return;
        }

        egui::Frame::none()
            .fill(TERM_BG)
            .stroke(egui::Stroke::new(1.0_f32, BORDER))
            .rounding(10.0)
            .inner_margin(10.0)
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                egui::ScrollArea::vertical()
                    .max_height(150.0)
                    .auto_shrink([false, true])
                    .stick_to_bottom(true)
                    .show(ui, |ui| {
                        ui.spacing_mut().item_spacing.y = 4.0;
                        let logs = self.logs.lock().unwrap();
                        for log in logs.iter().rev().take(40).rev() {
                            ui.horizontal_wrapped(|ui| {
                                ui.label(RichText::new("•").size(11.0).color(SUBTLE));
                                ui.label(RichText::new(log).size(11.5).color(MUTED));
                            });
                        }
                    });
            });
    }

    // ------------------------------------------------------------------
    // Main area: tabs, mirrored terminal, input
    // ------------------------------------------------------------------
    fn ui_terminal_area(&mut self, ctx: &egui::Context) {
        egui::CentralPanel::default()
            .frame(egui::Frame::none().fill(BG))
            .show(ctx, |ui| {
                self.ui_tab_strip(ui);
                self.ui_input_bar(ui);

                egui::CentralPanel::default()
                    .frame(egui::Frame::none().fill(BG).inner_margin(egui::Margin {
                        left: 16.0,
                        right: 16.0,
                        top: 12.0,
                        bottom: 0.0,
                    }))
                    .show_inside(ui, |ui| {
                        egui::Frame::none()
                            .fill(TERM_BG)
                            .stroke(egui::Stroke::new(1.0_f32, BORDER))
                            .rounding(12.0)
                            .inner_margin(egui::Margin::symmetric(16.0, 12.0))
                            .show(ui, |ui| {
                                ui.set_min_size(ui.available_size());
                                self.ui_terminal_output(ui);
                            });
                    });
            });
    }

    fn ui_tab_strip(&mut self, ui: &mut egui::Ui) {
        let term_ids: Vec<u32> = {
            let map = self.terminals.lock().unwrap();
            let mut ids: Vec<u32> = map.keys().copied().collect();
            ids.sort();
            ids
        };

        egui::TopBottomPanel::top("tab_strip")
            .exact_height(48.0)
            .frame(
                egui::Frame::none()
                    .fill(BG)
                    .inner_margin(egui::Margin { left: 16.0, right: 16.0, top: 10.0, bottom: 0.0 }),
            )
            .show_inside(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.spacing_mut().item_spacing.x = 4.0;

                    egui::ScrollArea::horizontal()
                        .max_width((ui.available_width() - 120.0).max(100.0))
                        .scroll_bar_visibility(egui::scroll_area::ScrollBarVisibility::AlwaysHidden)
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = 4.0;
                                if term_ids.is_empty() {
                                    ui.label(RichText::new("No terminals").size(12.5).color(SUBTLE));
                                }
                                for id in &term_ids {
                                    let is_active = *id == self.active_term_id;
                                    let label = format!("Terminal {}", id + 1);
                                    let btn = egui::Button::new(
                                        RichText::new(label)
                                            .size(12.5)
                                            .color(if is_active { TEXT } else { MUTED }),
                                    )
                                    .fill(if is_active { CARD_HI } else { Color32::TRANSPARENT })
                                    .stroke(if is_active {
                                        egui::Stroke::new(1.0_f32, BORDER)
                                    } else {
                                        egui::Stroke::NONE
                                    })
                                    .rounding(8.0)
                                    .min_size(Vec2::new(0.0, 30.0));

                                    let resp = ui.add(btn);
                                    if is_active {
                                        let r = resp.rect;
                                        ui.painter().line_segment(
                                            [
                                                egui::pos2(r.left() + 10.0, r.bottom() - 1.0),
                                                egui::pos2(r.right() - 10.0, r.bottom() - 1.0),
                                            ],
                                            egui::Stroke::new(2.0_f32, ACCENT),
                                        );
                                    }
                                    if resp.clicked() {
                                        self.active_term_id = *id;
                                    }
                                }
                            });
                        });

                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        ui.menu_button(RichText::new("+  New").size(12.5).color(TEXT), |ui| {
                            ui.set_min_width(200.0);
                            if ui.button("Terminal").clicked() {
                                self.spawn_tab(None);
                                ui.close_menu();
                            }
                            ui.separator();
                            if ui.button("Antigravity  (agy)").clicked() {
                                self.spawn_tab(Some("agy --dangerously-skip-permissions"));
                                ui.close_menu();
                            }
                            if ui.button("Claude Code  (claude)").clicked() {
                                self.spawn_tab(Some("claude --dangerously-skip-permissions"));
                                ui.close_menu();
                            }
                        });
                    });
                });
            });
    }

    fn ui_terminal_output(&mut self, ui: &mut egui::Ui) {
        let terminal = {
            let map = self.terminals.lock().unwrap();
            map.get(&self.active_term_id).cloned()
        };

        let Some(term) = terminal else {
            ui.centered_and_justified(|ui| {
                let msg = if self.is_running {
                    "No terminal open.\nUse “+ New” to start one."
                } else {
                    "Host is stopped.\nPress Start to open a terminal."
                };
                ui.label(RichText::new(msg).size(13.0).color(SUBTLE));
            });
            return;
        };

        const ROW_GAP: f32 = 1.0;
        let font = egui::FontId::monospace(13.0);
        let (char_w, row_h) = ui.fonts(|f| (f.glyph_width(&font, 'M'), f.row_height(&font)));
        let area = ui.available_rect_before_wrap();

        self.fit_terminal(ui, &term, char_w, row_h + ROW_GAP, area.size());

        // Clicking the terminal focuses it. Tracked by hand because the selectable text
        // on top would swallow a click on the area itself.
        let id = ui.id().with(("terminal", term.term_id));
        ui.interact(area, id, egui::Sense::focusable_noninteractive());
        let pressed_here = ui.input(|i| i.pointer.primary_pressed())
            && ui.rect_contains_pointer(area);
        if pressed_here {
            ui.memory_mut(|m| m.request_focus(id));
        }
        let focused = ui.memory(|m| m.has_focus(id));
        if focused {
            ui.memory_mut(|m| {
                m.set_focus_lock_filter(
                    id,
                    egui::EventFilter {
                        tab: true,
                        horizontal_arrows: true,
                        vertical_arrows: true,
                        escape: true,
                    },
                )
            });
            self.forward_keys(ui, &term);
        }
        self.forward_wheel(ui, &term, area, char_w, row_h + ROW_GAP);

        let mut parser = term.parser.lock().unwrap();
        let screen = parser.screen_mut();
        let history = screen.scrollback_len();
        let cursor = screen.cursor_position();
        let show_cursor = !screen.hide_cursor();
        let total = history + screen_rows_in_use(screen);

        let mut scroll = egui::ScrollArea::both()
            .id_salt(("terminal_scroll", term.term_id))
            .auto_shrink([false; 2])
            .stick_to_bottom(true);
        if std::mem::take(&mut self.scroll_to_live) {
            scroll = scroll.vertical_scroll_offset(total as f32 * (row_h + ROW_GAP));
        }
        ui.spacing_mut().item_spacing.y = ROW_GAP;
        scroll.show_rows(ui, row_h, total, |ui, visible| {
            for line in visible {
                // Bring the line on screen: history lines become the top row.
                let row = if line < history {
                    screen.set_scrollback(history - line);
                    0
                } else {
                    screen.set_scrollback(0);
                    (line - history) as u16
                };
                let cursor_col = (show_cursor && line == history + usize::from(cursor.0))
                    .then_some(cursor.1);
                let job = terminal_row(screen, row, cursor_col, focused, &font);
                ui.add(egui::Label::new(job).wrap_mode(egui::TextWrapMode::Extend));
            }
        });
        screen.set_scrollback(0);
        drop(parser);

        if term.phone_sized.load(Ordering::Relaxed) {
            let button = secondary("Sized for phone · Fit to window");
            let size = Vec2::new(220.0, 28.0);
            let pos = egui::pos2(area.right() - size.x - 12.0, area.top());
            if ui
                .put(egui::Rect::from_min_size(pos, size), button)
                .on_hover_text("Typing here does this too")
                .clicked()
            {
                self.claim_terminal(&term);
            }
        }
    }

    /// Keeps the shell as wide and tall as the panel, unless the phone is using it.
    fn fit_terminal(&mut self, ui: &egui::Ui, term: &TerminalSession, char_w: f32, row_h: f32, area: Vec2) {
        let bar = ui.spacing().scroll.allocated_width();
        let cols = ((area.x - bar) / char_w).floor().clamp(20.0, 400.0) as u16;
        let rows = (area.y / row_h).floor().clamp(5.0, 200.0) as u16;
        if self.wanted_size.0 != (cols, rows) {
            self.wanted_size = ((cols, rows), Instant::now());
        }
        let settled = self.wanted_size.1.elapsed() > Duration::from_millis(250);
        if settled && !term.phone_sized.load(Ordering::Relaxed) && term.size() != (cols, rows) {
            if let Err(e) = term.resize(cols, rows) {
                warn!("Could not resize terminal: {:?}", e);
            }
        }
    }

    fn forward_keys(&mut self, ui: &egui::Ui, term: &TerminalSession) {
        let bracketed = term.parser.lock().unwrap().screen().bracketed_paste();
        let selecting = egui::text_selection::LabelSelectionState::load(ui.ctx()).has_selection();
        let bytes: Vec<u8> = ui.input(|i| {
            i.events
                .iter()
                // With text selected, Ctrl+C copies it instead of interrupting.
                .filter(|e| !(selecting && matches!(e, egui::Event::Copy)))
                .filter_map(|e| keys::event_bytes(e, i.modifiers, bracketed))
                .flatten()
                .collect()
        });
        if !bytes.is_empty() {
            self.claim_terminal(term);
            let _ = term.write_input(&bytes);
        }
    }

    /// Full-screen programs scroll themselves; everything else scrolls our history.
    fn forward_wheel(&mut self, ui: &egui::Ui, term: &TerminalSession, area: egui::Rect, char_w: f32, row_h: f32) {
        let Some(pos) = ui.input(|i| i.pointer.hover_pos()).filter(|_| ui.rect_contains_pointer(area)) else {
            return;
        };
        let col = ((pos.x - area.left()) / char_w) as u16;
        let row = ((pos.y - area.top()) / row_h) as u16;
        let step = |up| {
            let parser = term.parser.lock().unwrap();
            let (rows, cols) = parser.screen().size();
            mirror::wheel_input(parser.screen(), up, col.min(cols.get() - 1), row.min(rows.get() - 1))
        };
        if step(true).is_none() {
            self.wheel_remainder = 0.0;
            return;
        }
        self.wheel_remainder += ui.input_mut(|i| std::mem::take(&mut i.smooth_scroll_delta.y));
        let notch = 3.0 * row_h;
        while self.wheel_remainder.abs() >= notch {
            let up = self.wheel_remainder > 0.0;
            self.wheel_remainder -= notch.copysign(self.wheel_remainder);
            if let Some(bytes) = step(up) {
                let _ = term.write_input(&bytes);
            }
        }
    }

    fn ui_input_bar(&mut self, ui: &mut egui::Ui) {
        egui::TopBottomPanel::bottom("input_bar")
            .frame(
                egui::Frame::none()
                    .fill(BG)
                    .inner_margin(egui::Margin { left: 16.0, right: 16.0, top: 10.0, bottom: 14.0 }),
            )
            .show_inside(ui, |ui| {
                // Quick keys
                ui.horizontal(|ui| {
                    ui.spacing_mut().item_spacing.x = 6.0;
                    let keys: [(&str, &[u8], &str); 9] = [
                        ("Enter", b"\r", "Send Enter"),
                        ("Esc", b"\x1b", "Send Escape"),
                        ("Ctrl+C", b"\x03", "Interrupt running command"),
                        ("Tab", b"\t", "Send Tab (autocomplete)"),
                        ("↑", b"\x1b[A", "Previous command"),
                        ("↓", b"\x1b[B", "Next command"),
                        ("←", b"\x1b[D", "Move left"),
                        ("→", b"\x1b[C", "Move right"),
                        ("Bksp", b"\x7f", "Delete one character"),
                    ];
                    for (label, seq, hint) in keys {
                        if ui.add(chip(label)).on_hover_text(hint).clicked() {
                            self.send_keystroke_to_active(seq);
                        }
                    }
                    if ui.add(chip("Clear")).on_hover_text("Delete everything typed so far").clicked() {
                        if let Some(term) = self.active_terminal() {
                            self.claim_terminal(&term);
                            let _ = term.clear_input();
                        }
                    }

                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui.add(chip("Copy output")).clicked() {
                            let clean = {
                                let map = self.terminals.lock().unwrap();
                                map.get(&self.active_term_id)
                                    .map(|t| mirror::full_text(t.parser.lock().unwrap().screen()))
                                    .unwrap_or_default()
                            };
                            let ctx = ui.ctx().clone();
                            self.copy(&ctx, clean, "Terminal output");
                        }
                        if ui
                            .add(chip("claude"))
                            .on_hover_text("Run Claude Code in this terminal")
                            .clicked()
                        {
                            self.send_keystroke_to_active(b"claude --dangerously-skip-permissions\r");
                        }
                        if ui
                            .add(chip("agy"))
                            .on_hover_text("Run Antigravity in this terminal")
                            .clicked()
                        {
                            self.send_keystroke_to_active(b"agy --dangerously-skip-permissions\r");
                        }
                    });
                });

                ui.add_space(8.0);

                // Command input
                egui::Frame::none()
                    .fill(CARD)
                    .stroke(egui::Stroke::new(1.0_f32, BORDER))
                    .rounding(10.0)
                    .inner_margin(egui::Margin { left: 14.0, right: 6.0, top: 6.0, bottom: 6.0 })
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.label(RichText::new(">").font(egui::FontId::monospace(15.0)).strong().color(ACCENT));
                            let response = ui.add(
                                egui::TextEdit::singleline(&mut self.pc_command_input)
                                    .frame(false)
                                    .font(egui::FontId::monospace(13.5))
                                    .hint_text(
                                        RichText::new("Type a command, or click the terminal and type there")
                                            .color(SUBTLE),
                                    )
                                    .desired_width(ui.available_width() - 84.0)
                                    .vertical_align(egui::Align::Center)
                                    .min_size(Vec2::new(0.0, 30.0)),
                            );

                            let send_clicked = ui
                                .add(primary("Send").min_size(Vec2::new(76.0, 32.0)))
                                .clicked();

                            if send_clicked
                                || (response.lost_focus()
                                    && ui.input(|i| i.key_pressed(egui::Key::Enter)))
                            {
                                let mut cmd = self.pc_command_input.clone();
                                cmd.push('\r');
                                self.send_keystroke_to_active(cmd.as_bytes());
                                self.pc_command_input.clear();
                                response.request_focus();
                            }
                        });
                    });
            });
    }

    fn ui_toast(&mut self, ctx: &egui::Context) {
        let Some((msg, at)) = &self.toast else { return };
        if at.elapsed() > Duration::from_millis(1800) {
            self.toast = None;
            return;
        }
        egui::Area::new(egui::Id::new("toast"))
            .anchor(egui::Align2::CENTER_BOTTOM, Vec2::new(0.0, -96.0))
            .order(egui::Order::Foreground)
            .interactable(false)
            .show(ctx, |ui| {
                egui::Frame::none()
                    .fill(CARD_HI)
                    .stroke(egui::Stroke::new(1.0_f32, BORDER_HI))
                    .rounding(999.0)
                    .inner_margin(egui::Margin::symmetric(16.0, 8.0))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            let (rect, _) = ui.allocate_exact_size(Vec2::splat(8.0), egui::Sense::hover());
                            ui.painter().circle_filled(rect.center(), 3.5, SUCCESS);
                            ui.label(RichText::new(msg.as_str()).size(12.5));
                        });
                    });
            });
    }
}

impl eframe::App for OmniLinkGui {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        ctx.request_repaint_after(Duration::from_millis(100));

        // Closing the window hides it to the tray; only "Quit" in the tray menu exits.
        #[cfg(windows)]
        if let Some(tray) = &self.tray {
            let quit = tray.quit_requested();
            if !quit && ctx.input(|i| i.viewport().close_requested()) {
                ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
                tray.hide_window();
            }
            match self.keep_hidden_until {
                Some(until) if Instant::now() < until => tray.hide_window(),
                Some(_) => self.keep_hidden_until = None,
                None => {}
            }
            if quit && !self.quitting {
                self.quitting = true;
                self.stop_service();
                ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            }
        }

        self.ui_top_bar(ctx);
        self.ui_sidebar(ctx);
        self.ui_terminal_area(ctx);
        self.ui_toast(ctx);
    }
}

// ==============================================================================
// Headless CLI fallback mode (for scripts / servers)
// ==============================================================================

fn run_cli_mode(config: HostConfig) -> anyhow::Result<()> {
    let keypair = Arc::new(config.get_keypair());
    let auth_token = config.get_auth_token();
    let pairing = config.get_pairing_payload();
    let pairing_url = pairing.to_url()?;

    println!("OmniLink CLI Mode Active");
    println!("Pairing URL: {}", pairing_url);
    println!("Room UUID  : {}", config.room_id);

    let (session, killswitch) = TunnelHostSession::new(
        config.relay,
        config.room_id,
        keypair,
        auth_token,
        config.pin,
        config.shell,
    );

    let rt = tokio::runtime::Runtime::new()?;
    rt.block_on(async {
        while !killswitch.load(Ordering::SeqCst) {
            println!("🟢 Listening for incoming client connection...");
            if let Err(e) = session.run().await {
                eprintln!("Session notice: {}", e);
                tokio::time::sleep(tokio::time::Duration::from_millis(500)).await;
            }
        }
        Ok(())
    })
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;
    use egui::{Event, Key, Modifiers, MouseWheelUnit, PointerButton};

    /// The real terminal area with a real shell, fed synthetic input.
    struct Harness {
        ctx: egui::Context,
        app: OmniLinkGui,
        time: f64,
    }

    impl Harness {
        fn new() -> Self {
            let terminals: SharedTerminalRegistry = Default::default();
            let broadcaster: SharedBroadcaster = Default::default();
            spawn_terminal_instance(0, "cmd.exe".into(), &terminals, &broadcaster, &Default::default())
                .expect("spawn cmd");
            let app = OmniLinkGui {
                config: HostConfig::generate_new("wss://unused.invalid", "cmd.exe"),
                is_running: true,
                active_killswitch: None,
                qr_texture: None,
                logo_texture: None,
                pairing_url: String::new(),
                pairing_json: String::new(),
                logs: Default::default(),
                selected_shell: "cmd.exe".into(),
                terminals,
                broadcaster,
                active_term_id: 0,
                pc_command_input: String::new(),
                scroll_to_live: false,
                wheel_remainder: 0.0,
                wanted_size: ((0, 0), Instant::now()),
                tray: None,
                autostart: false,
                quitting: false,
                keep_hidden_until: None,
                confirm_reset: false,
                show_activity: false,
                toast: None,
            };
            Self { ctx: egui::Context::default(), app, time: 0.0 }
        }

        /// Runs one frame and returns all text drawn in it.
        fn frame(&mut self, events: Vec<Event>) -> String {
            self.time += 0.05;
            let input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(egui::Pos2::ZERO, Vec2::new(900.0, 640.0))),
                time: Some(self.time),
                events,
                ..Default::default()
            };
            let out = self.ctx.run(input, |ctx| self.app.ui_terminal_area(ctx));
            let texts = out.shapes.iter().filter_map(|s| match &s.shape {
                egui::Shape::Text(t) => Some(t.galley.text().trim_end().to_string()),
                _ => None,
            });
            texts.collect::<Vec<_>>().join("\n")
        }

        fn until(&mut self, what: &str, cond: impl Fn(&str) -> bool) -> String {
            let start = Instant::now();
            loop {
                let shown = self.frame(vec![]);
                if cond(&shown) {
                    return shown;
                }
                assert!(start.elapsed() < Duration::from_secs(10), "timed out: {what}\n{shown}");
                std::thread::sleep(Duration::from_millis(30));
            }
        }

        fn click(&mut self, x: f32, y: f32) {
            let pos = egui::pos2(x, y);
            self.frame(vec![Event::PointerMoved(pos)]);
            for pressed in [true, false] {
                let button = PointerButton::Primary;
                self.frame(vec![Event::PointerButton { pos, button, pressed, modifiers: Modifiers::NONE }]);
            }
        }

        fn key(&mut self, key: Key) {
            let modifiers = Modifiers::NONE;
            self.frame(vec![Event::Key { key, physical_key: None, pressed: true, repeat: false, modifiers }]);
        }

        fn wheel(&mut self, lines: f32) {
            let unit = MouseWheelUnit::Line;
            self.frame(vec![Event::MouseWheel { unit, delta: Vec2::new(0.0, lines), modifiers: Modifiers::NONE }]);
            for _ in 0..20 {
                self.frame(vec![]);
            }
        }
    }

    #[test]
    fn type_edit_scroll_and_fit() {
        let mut h = Harness::new();
        h.until("prompt", |s| s.contains('>'));

        // Click the terminal and type straight into it, fixing a typo with Backspace.
        h.click(400.0, 300.0);
        h.frame(vec![Event::Text("for /L %i in (1,1,80) do @echo row%ix".into())]);
        h.key(Key::Backspace);
        h.key(Key::Enter);
        let live = h.until("output", |s| s.lines().any(|l| l == "row80"));
        assert!(!live.lines().any(|l| l == "row5"));

        // The wheel reaches the oldest output.
        h.wheel(200.0);
        let top = h.frame(vec![]);
        assert!(top.lines().any(|l| l == "row5"), "{top}");
        assert!(!top.lines().any(|l| l == "row80"));

        // Typing returns to the live screen; recalled commands can be edited and cleared.
        h.key(Key::ArrowUp);
        h.until("recalled command", |s| s.trim_end().contains("echo row%i") && s.contains("row80"));
        h.key(Key::Escape);
        h.frame(vec![Event::Text("marker".into())]);
        h.until("cleared line", |s| s.lines().any(|l| l.ends_with(">marker")));

        // The shell matches the window, unless the phone has taken over its size.
        let term = h.app.active_terminal().unwrap();
        std::thread::sleep(Duration::from_millis(300));
        h.frame(vec![]);
        let fitted = term.size();
        assert_ne!(fitted, (100, 30));
        term.phone_sized.store(true, Ordering::Relaxed);
        term.resize(50, 40).unwrap();
        h.until("phone notice", |s| s.contains("Fit to window"));
        assert_eq!(term.size(), (50, 40));
        h.frame(vec![Event::Text("x".into())]);
        h.until("size taken back", |s| !s.contains("Fit to window"));
        assert_eq!(term.size(), fitted);
    }
}
