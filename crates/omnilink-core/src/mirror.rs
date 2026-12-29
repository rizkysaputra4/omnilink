//! Helpers that keep the PC's terminal model, its scrollback and the phone's copy in step.

use std::num::NonZeroU16;

use vt100::{
    capture::{basic_formatted_to_plain, basic_formatted_to_plain_indexed, BasicFormattedCaptureRange},
    MouseProtocolEncoding, MouseProtocolMode, Parser, Screen,
};

pub const SCROLLBACK_LINES: usize = 1000;

pub fn new_parser(cols: u16, rows: u16) -> Parser {
    let nz = |v: u16| NonZeroU16::new(v).unwrap_or(NonZeroU16::MIN);
    Parser::new(nz(rows), nz(cols), SCROLLBACK_LINES)
}

/// Scrollback plus screen, one `\n` per logical line, with only colour escapes.
fn full_formatted(screen: &Screen) -> String {
    let mut out = String::new();
    let _ = screen.write_contents_formatted_basic(
        &mut out,
        BasicFormattedCaptureRange::Full(&mut Default::default()),
    );
    out
}

/// Everything the terminal remembers, as plain text.
pub fn full_text(screen: &Screen) -> String {
    let full = full_formatted(screen);
    let plain: String = basic_formatted_to_plain(&full).collect();
    let lines: Vec<&str> = plain.lines().map(str::trim_end).collect();
    lines.join("\n").trim_end().to_string()
}

/// The part of [`full_formatted`] that has scrolled off the screen.
fn scrollback_formatted(screen: &Screen) -> String {
    let mut full = full_formatted(screen);
    let visible = screen.contents_formatted_basic();
    let plain_len = |s: &str| basic_formatted_to_plain(s).map(str::len).sum::<usize>();
    let keep = plain_len(&full).saturating_sub(plain_len(&visible));

    let mut seen = 0;
    let mut cut = 0;
    for (index, text) in basic_formatted_to_plain_indexed(&full) {
        if seen + text.len() >= keep {
            cut = index + (keep - seen);
            break;
        }
        seen += text.len();
    }
    full.truncate(cut);
    // The line break between scrollback and screen; absent if a long line spans both.
    if full.ends_with('\n') {
        full.pop();
    }
    full
}

/// Escape sequences that recreate this terminal, scrollback included, on a blank or stale
/// terminal of the same size.
pub fn snapshot(screen: &Screen) -> Vec<u8> {
    let mut out = String::from("\x1bc");
    if screen.alternate_screen() {
        out.push_str("\x1b[?1049h");
    }
    out.push_str(&full_formatted(screen).replace('\n', "\r\n"));
    let (row, col) = screen.cursor_position();
    out.push_str(&format!("\x1b[m\x1b[{};{}H", row + 1, col + 1));
    out.push_str(&screen.attributes_formatted());
    out.push_str(&screen.input_mode_formatted());
    if screen.hide_cursor() {
        out.push_str("\x1b[?25l");
    }
    out.into_bytes()
}

/// Resizes the model the way ConPTY does: it reflows its own screen and repaints it, but
/// knows nothing about our scrollback. A plain `set_size` pulls scrollback lines onto the
/// screen when growing, where that repaint then overwrites them.
pub fn resize(parser: &mut Parser, cols: u16, rows: u16) {
    let screen = parser.screen();
    if screen.alternate_screen() {
        let nz = |v: u16| NonZeroU16::new(v).unwrap_or(NonZeroU16::MIN);
        parser.set_size(nz(rows), nz(cols));
        return;
    }

    let mut next = new_parser(cols, rows);
    let scrolled = scrollback_formatted(screen);
    if !scrolled.is_empty() {
        next.process(scrolled.replace('\n', "\r\n").as_bytes());
        next.process(b"\x1b[m\r\n");
        // Push exactly those lines off the screen, leaving it blank.
        next.process("\n".repeat(rows.saturating_sub(1).into()).as_bytes());
        next.process(b"\x1b[H");
    }

    // Blank rows below the cursor aren't content; keeping them would scroll real lines away.
    let mut visible = screen.contents_formatted_basic();
    let below_cursor = screen.size().0.get() - 1 - screen.cursor_position().0;
    for _ in 0..below_cursor {
        if !visible.ends_with('\n') {
            break;
        }
        visible.pop();
    }
    next.process(visible.replace('\n', "\r\n").as_bytes());
    next.process(b"\x1b[m");
    next.process(screen.attributes_formatted().as_bytes());
    next.process(screen.input_mode_formatted().as_bytes());
    if screen.hide_cursor() {
        next.process(b"\x1b[?25l");
    }
    *parser = next;
}

/// What a wheel step should send to the running program, or `None` if the terminal itself
/// should scroll its history.
pub fn wheel_input(screen: &Screen, up: bool, col: u16, row: u16) -> Option<Vec<u8>> {
    if screen.mouse_protocol_mode() != MouseProtocolMode::None {
        let button = if up { 64 } else { 65 };
        return Some(match screen.mouse_protocol_encoding() {
            MouseProtocolEncoding::Sgr => {
                format!("\x1b[<{};{};{}M", button, col + 1, row + 1).into_bytes()
            }
            _ => vec![
                0x1b, b'[', b'M', 32 + button as u8,
                (33 + col.min(222)) as u8,
                (33 + row.min(222)) as u8,
            ],
        });
    }
    if screen.alternate_screen() {
        let key: &[u8] = if up { b"\x1b[A" } else { b"\x1b[B" };
        return Some(key.repeat(3));
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn numbered(cols: u16, rows: u16, n: usize, width: usize) -> Parser {
        let mut p = new_parser(cols, rows);
        for i in 1..=n {
            p.process(format!("line {i} {}\r\n", "x".repeat(width)).as_bytes());
        }
        p.process(b"prompt>");
        p
    }

    fn assert_all_lines_once(p: &Parser, n: usize) {
        let text = full_text(p.screen());
        for i in 1..=n {
            let hits = text.lines().filter(|l| l.starts_with(&format!("line {i} "))).count();
            assert_eq!(hits, 1, "line {i} appears {hits} times in:\n{text}");
        }
    }

    #[test]
    fn resizing_keeps_every_line_once() {
        for (cols, rows) in [(55, 45), (55, 12), (130, 60), (100, 5), (40, 30)] {
            let mut p = numbered(100, 30, 60, 70);
            resize(&mut p, cols, rows);
            assert_all_lines_once(&p, 60);
            resize(&mut p, 100, 30);
            assert_all_lines_once(&p, 60);
            assert!(full_text(p.screen()).ends_with("prompt>"));
        }
    }

    #[test]
    fn growing_leaves_scrollback_off_screen() {
        let mut p = numbered(100, 10, 30, 5);
        let before = p.screen().scrollback_len();
        resize(&mut p, 100, 25);
        assert_eq!(p.screen().scrollback_len(), before);
    }

    #[test]
    fn line_wrapped_across_the_screen_edge_is_not_lost() {
        let mut p = new_parser(10, 3);
        p.process(b"abcdefghijklmnopqrst\r\none\r\ntwo");
        assert_eq!(p.screen().scrollback_len(), 1);
        assert_eq!(scrollback_formatted(p.screen()), "abcdefghij");
    }

    #[test]
    fn snapshot_recreates_screen_scrollback_and_modes() {
        let mut p = numbered(60, 12, 40, 10);
        p.process(b"\x1b[31mred\x1b[?2004h\x1b[?25l\x1b[5;3H");
        let mut copy = new_parser(60, 12);
        copy.process(b"stale");
        copy.process(&snapshot(p.screen()));
        assert_eq!(copy.screen().contents_formatted(), p.screen().contents_formatted());
        assert_eq!(full_text(copy.screen()), full_text(p.screen()));
        assert!(copy.screen().bracketed_paste());
        assert_eq!(copy.screen().cursor_position(), (4, 2));
    }

    #[test]
    fn wheel_goes_to_full_screen_programs_only() {
        let mut p = new_parser(80, 24);
        assert_eq!(wheel_input(p.screen(), true, 0, 0), None);
        p.process(b"\x1b[?1049h");
        assert_eq!(wheel_input(p.screen(), true, 0, 0).unwrap(), b"\x1b[A\x1b[A\x1b[A");
        p.process(b"\x1b[?1000h\x1b[?1006h");
        assert_eq!(wheel_input(p.screen(), false, 4, 2).unwrap(), b"\x1b[<65;5;3M");
    }
}
