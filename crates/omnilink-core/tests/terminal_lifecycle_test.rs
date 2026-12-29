#![cfg(windows)]

use std::{
    collections::HashMap,
    sync::{atomic::AtomicBool, Arc, Mutex},
    time::{Duration, Instant},
};

use omnilink_core::{mirror::full_text, spawn_terminal_with_command, SharedBroadcaster, SharedTerminalRegistry};
use omnilink_proto::Frame;
use tokio::sync::mpsc;

fn wait_until(timeout: Duration, mut cond: impl FnMut() -> bool) -> bool {
    let start = Instant::now();
    while start.elapsed() < timeout {
        if cond() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    false
}

#[test]
fn exited_shell_is_unregistered_and_reported() {
    let terminals: SharedTerminalRegistry = Arc::new(Mutex::new(HashMap::new()));
    let (tx, mut rx) = mpsc::unbounded_channel();
    let broadcaster: SharedBroadcaster = Arc::new(Mutex::new(Some(tx)));
    let killswitch = Arc::new(AtomicBool::new(false));

    let term = spawn_terminal_with_command(7, "cmd.exe".into(), None, &terminals, &broadcaster, &killswitch)
        .expect("spawn cmd");
    std::thread::sleep(Duration::from_millis(500));
    term.write_input(b"exit\r").unwrap();
    drop(term);

    assert!(
        wait_until(Duration::from_secs(10), || terminals.lock().unwrap().is_empty()),
        "exited terminal should be removed from the registry"
    );

    let mut saw_close = false;
    while let Ok(raw) = rx.try_recv() {
        if Frame::decode(&raw).ok() == Some(Frame::CloseTerminal { term_id: 7 }) {
            saw_close = true;
        }
    }
    assert!(saw_close, "phone should be told the terminal closed");
}

#[test]
fn startup_command_runs_in_new_shell() {
    let terminals: SharedTerminalRegistry = Arc::new(Mutex::new(HashMap::new()));
    let broadcaster: SharedBroadcaster = Arc::new(Mutex::new(None));
    let killswitch = Arc::new(AtomicBool::new(false));

    let term = spawn_terminal_with_command(
        1,
        "cmd.exe".into(),
        Some("echo OMNILINK_%OS%"),
        &terminals,
        &broadcaster,
        &killswitch,
    )
    .expect("spawn cmd");

    assert!(wait_until(Duration::from_secs(10), || {
        full_text(term.parser.lock().unwrap().screen()).contains("OMNILINK_Windows_NT")
    }));
    drop(term);
    terminals.lock().unwrap().clear();
}

/// ConPTY repaints its own screen after a resize; nothing already in scrollback may be lost.
#[test]
fn resizing_a_live_terminal_keeps_history() {
    let terminals: SharedTerminalRegistry = Arc::new(Mutex::new(HashMap::new()));
    let broadcaster: SharedBroadcaster = Arc::new(Mutex::new(None));
    let killswitch = Arc::new(AtomicBool::new(false));
    let term = spawn_terminal_with_command(
        2,
        "cmd.exe".into(),
        Some("for /L %i in (1,1,60) do @echo row %i ______________________________________________________________________end"),
        &terminals,
        &broadcaster,
        &killswitch,
    )
    .expect("spawn cmd");
    let text = || full_text(term.parser.lock().unwrap().screen());
    assert!(wait_until(Duration::from_secs(10), || text().contains("row 60 ")));

    for (cols, rows) in [(55, 45), (120, 20), (55, 45), (100, 60)] {
        term.resize(cols, rows).unwrap();
        std::thread::sleep(Duration::from_millis(700));
        let text = text();
        for i in 1..=60 {
            let hits = text.lines().filter(|l| l.starts_with(&format!("row {i} "))).count();
            assert_eq!(hits, 1, "row {i} appears {hits} times at {cols}x{rows}:\n{text}");
        }
    }
    terminals.lock().unwrap().clear();
}

#[test]
fn clear_input_empties_a_shell_line() {
    let terminals: SharedTerminalRegistry = Arc::new(Mutex::new(HashMap::new()));
    let broadcaster: SharedBroadcaster = Arc::new(Mutex::new(None));
    let killswitch = Arc::new(AtomicBool::new(false));
    let term = spawn_terminal_with_command(3, "cmd.exe".into(), None, &terminals, &broadcaster, &killswitch)
        .expect("spawn cmd");
    let text = || full_text(term.parser.lock().unwrap().screen());
    assert!(wait_until(Duration::from_secs(10), || text().ends_with('>')));
    term.write_input(b"leftover").unwrap();
    assert!(wait_until(Duration::from_secs(5), || text().ends_with(">leftover")));
    term.clear_input().unwrap();
    assert!(wait_until(Duration::from_secs(5), || text().ends_with('>')), "{}", text());
    terminals.lock().unwrap().clear();
}
