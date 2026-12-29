//! Translates egui input events into the bytes a terminal program expects.

use eframe::egui::{Event, ImeEvent, Key, Modifiers};

pub fn event_bytes(event: &Event, modifiers: Modifiers, bracketed_paste: bool) -> Option<Vec<u8>> {
    match event {
        // Alt combinations are sent from the key press below; don't send the letter twice.
        Event::Text(_) if modifiers.alt && !modifiers.ctrl => None,
        Event::Text(text) | Event::Ime(ImeEvent::Commit(text)) => Some(text.clone().into_bytes()),
        Event::Paste(text) => Some(paste_bytes(text, bracketed_paste)),
        // egui reports Ctrl+C / Ctrl+X as clipboard events instead of key presses.
        Event::Copy => Some(vec![0x03]),
        Event::Cut => Some(vec![0x18]),
        Event::Key { key, pressed: true, modifiers, .. } => key_bytes(*key, *modifiers),
        _ => None,
    }
}

fn paste_bytes(text: &str, bracketed: bool) -> Vec<u8> {
    // Terminals send Enter as CR, and a pasted ESC could end the bracket early.
    let text = text.replace("\r\n", "\r").replace('\n', "\r").replace('\x1b', "");
    if bracketed {
        format!("\x1b[200~{text}\x1b[201~").into_bytes()
    } else {
        text.into_bytes()
    }
}

fn key_bytes(key: Key, m: Modifiers) -> Option<Vec<u8>> {
    // xterm modifier parameter: 1 + shift(1) + alt(2) + ctrl(4)
    let code = 1 + u8::from(m.shift) + 2 * u8::from(m.alt) + 4 * u8::from(m.ctrl);
    let csi = |last: char| match code {
        1 => format!("\x1b[{last}"),
        _ => format!("\x1b[1;{code}{last}"),
    };
    let tilde = |n: u8| match code {
        1 => format!("\x1b[{n}~"),
        _ => format!("\x1b[{n};{code}~"),
    };
    let seq = match key {
        Key::Enter if m.alt => "\x1b\r".into(),
        // What Ctrl+J sends: a new line inside the prompt in Claude Code and Antigravity.
        Key::Enter if m.shift || m.ctrl => "\n".into(),
        Key::Enter => "\r".into(),
        Key::Backspace if m.alt => "\x1b\x7f".into(),
        // ConPTY reads BS as Ctrl+Backspace (delete word) and DEL as plain Backspace.
        Key::Backspace if m.ctrl => "\x08".into(),
        Key::Backspace => "\x7f".into(),
        Key::Tab if m.shift => "\x1b[Z".into(),
        Key::Tab => "\t".into(),
        Key::Escape => "\x1b".into(),
        Key::ArrowUp => csi('A'),
        Key::ArrowDown => csi('B'),
        Key::ArrowRight => csi('C'),
        Key::ArrowLeft => csi('D'),
        Key::Home => csi('H'),
        Key::End => csi('F'),
        Key::Insert => tilde(2),
        Key::Delete => tilde(3),
        Key::PageUp => tilde(5),
        Key::PageDown => tilde(6),
        _ => {
            let name = key.name();
            let letter = (name.len() == 1).then(|| name.as_bytes()[0]).filter(u8::is_ascii_alphabetic);
            return match letter {
                // Ctrl+Alt is AltGr, which types characters.
                Some(c) if m.ctrl && !m.alt => Some(vec![c.to_ascii_uppercase() - 64]),
                Some(c) if m.alt && !m.ctrl => {
                    let c = if m.shift { c.to_ascii_uppercase() } else { c.to_ascii_lowercase() };
                    Some(vec![0x1b, c])
                }
                None if key == Key::Space && m.ctrl => Some(vec![0]),
                _ => None,
            };
        }
    };
    Some(seq.into_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn press(key: Key, modifiers: Modifiers) -> Option<Vec<u8>> {
        let event = Event::Key { key, physical_key: None, pressed: true, repeat: false, modifiers };
        event_bytes(&event, modifiers, false)
    }

    #[test]
    fn editing_keys() {
        assert_eq!(press(Key::Backspace, Modifiers::NONE).unwrap(), b"\x7f");
        assert_eq!(press(Key::ArrowUp, Modifiers::NONE).unwrap(), b"\x1b[A");
        assert_eq!(press(Key::ArrowLeft, Modifiers::CTRL).unwrap(), b"\x1b[1;5D");
        assert_eq!(press(Key::U, Modifiers::CTRL).unwrap(), [0x15]);
        assert_eq!(press(Key::Tab, Modifiers::SHIFT).unwrap(), b"\x1b[Z");
        // Plain letters arrive as text events.
        assert_eq!(press(Key::A, Modifiers::NONE), None);
    }

    #[test]
    fn text_and_paste() {
        let none = Modifiers::NONE;
        assert_eq!(event_bytes(&Event::Text("é".into()), none, false).unwrap(), "é".as_bytes());
        assert_eq!(event_bytes(&Event::Text("b".into()), Modifiers::ALT, false), None);
        assert_eq!(event_bytes(&Event::Paste("a\nb".into()), none, false).unwrap(), b"a\rb");
        assert_eq!(event_bytes(&Event::Paste("a\x1b[201~".into()), none, true).unwrap(), b"\x1b[200~a[201~\x1b[201~");
        assert_eq!(event_bytes(&Event::Copy, none, false).unwrap(), [3]);
    }
}
