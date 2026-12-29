//! System tray, "start with Windows" and single-instance support.
//!
//! Closing the window hides it to the tray so the host keeps serving the phone. The window is
//! shown and hidden with Win32 directly: egui stops running `update()` while its window is
//! hidden, so the tray's event handlers can't rely on the egui loop to bring it back.

use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};

use raw_window_handle::{HasWindowHandle, RawWindowHandle};
use tray_icon::{
    menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem},
    MouseButton, MouseButtonState, TrayIcon, TrayIconBuilder, TrayIconEvent,
};
use windows::{
    core::w,
    Win32::{
        Foundation::{GetLastError, ERROR_ALREADY_EXISTS, HWND},
        System::Threading::CreateMutexW,
        UI::WindowsAndMessaging::{
            FindWindowW, SetForegroundWindow, ShowWindow, SW_HIDE, SW_RESTORE, SW_SHOW,
        },
    },
};

pub struct Tray {
    _icon: TrayIcon,
    hwnd: isize,
    quit_requested: Arc<AtomicBool>,
}

impl Tray {
    pub fn new(cc: &eframe::CreationContext<'_>) -> anyhow::Result<Self> {
        let hwnd = match cc.window_handle()?.as_raw() {
            RawWindowHandle::Win32(h) => h.hwnd.get(),
            _ => anyhow::bail!("not a Win32 window"),
        };

        let open = MenuItem::new("Open OmniLink", true, None);
        let quit = MenuItem::new("Quit OmniLink", true, None);
        let menu = Menu::new();
        menu.append_items(&[&open, &PredefinedMenuItem::separator(), &quit])?;

        let icon = TrayIconBuilder::new()
            .with_tooltip("OmniLink Host is running. Your phone can still connect.")
            .with_icon(tray_icon_image()?)
            .with_menu(Box::new(menu))
            .with_menu_on_left_click(false)
            .build()?;

        let quit_requested = Arc::new(AtomicBool::new(false));

        TrayIconEvent::set_event_handler(Some(move |event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_window(hwnd);
            }
        }));

        let (open_id, quit_id) = (open.id().clone(), quit.id().clone());
        let quit_flag = quit_requested.clone();
        let ctx = cc.egui_ctx.clone();
        MenuEvent::set_event_handler(Some(move |event: MenuEvent| {
            if event.id == quit_id {
                quit_flag.store(true, Ordering::SeqCst);
            } else if event.id != open_id {
                return;
            }
            // Showing the window resumes egui's loop, which then handles a pending quit.
            show_window(hwnd);
            ctx.request_repaint();
        }));

        Ok(Self { _icon: icon, hwnd, quit_requested })
    }

    pub fn hide_window(&self) {
        unsafe {
            let _ = ShowWindow(HWND(self.hwnd as *mut _), SW_HIDE);
        }
    }

    pub fn quit_requested(&self) -> bool {
        self.quit_requested.load(Ordering::SeqCst)
    }
}

fn show_window(hwnd: isize) {
    let hwnd = HWND(hwnd as *mut _);
    unsafe {
        let _ = ShowWindow(hwnd, SW_SHOW);
        let _ = ShowWindow(hwnd, SW_RESTORE);
        let _ = SetForegroundWindow(hwnd);
    }
}

fn tray_icon_image() -> anyhow::Result<tray_icon::Icon> {
    let img = image::load_from_memory(include_bytes!("../../../assets/icon.png"))?;
    let small = image::imageops::resize(&img.into_rgba8(), 64, 64, image::imageops::FilterType::Triangle);
    Ok(tray_icon::Icon::from_rgba(small.into_raw(), 64, 64)?)
}

/// Returns false if another OmniLink host is already running, after bringing its window
/// (possibly hidden in the tray) to the front. Two hosts would fight over the same relay room.
pub fn acquire_single_instance() -> bool {
    unsafe {
        // The handle is intentionally leaked: the mutex must live as long as the process.
        let _mutex = CreateMutexW(None, true, w!("Local\\OmniLinkHostSingleInstance"));
        if GetLastError() != ERROR_ALREADY_EXISTS {
            return true;
        }
        if let Ok(existing) = FindWindowW(None, w!("OmniLink Host")) {
            show_window(existing.0 as isize);
        }
        false
    }
}

const RUN_KEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
const RUN_VALUE: &str = "OmniLink";

pub fn autostart_enabled() -> bool {
    winreg::RegKey::predef(winreg::enums::HKEY_CURRENT_USER)
        .open_subkey(RUN_KEY)
        .and_then(|k| k.get_value::<String, _>(RUN_VALUE))
        .is_ok()
}

/// Registers (or removes) the host in the per-user Run key. It starts hidden in the tray.
pub fn set_autostart(enabled: bool) -> anyhow::Result<()> {
    let (key, _) = winreg::RegKey::predef(winreg::enums::HKEY_CURRENT_USER).create_subkey(RUN_KEY)?;
    if enabled {
        let exe = std::env::current_exe()?;
        key.set_value(RUN_VALUE, &format!("\"{}\" --minimized", exe.display()))?;
    } else {
        match key.delete_value(RUN_VALUE) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e.into()),
            _ => {}
        }
    }
    Ok(())
}
