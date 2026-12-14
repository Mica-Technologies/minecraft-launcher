// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Cleaning text that comes from outside the launcher (a pack, a settings file, an MCP client)
//! before it is shown in a dialog or a title, the same way the Java launcher's `UntrustedText`
//! does.
//!
//! Removed: C0 controls other than line breaks and tabs, DEL, C1 controls other than NEL, the
//! bidirectional embedding, override and isolate controls (U+202A to U+202E, U+2066 to
//! U+2069), U+FEFF and the interlinear annotation characters (U+FFF9 to U+FFFB). Kept: the
//! left-to-right, right-to-left and Arabic letter marks, which translations use.

/// Cap for a window title.
pub const TITLE_CAP: usize = 120;
/// Cap for a dialog header.
pub const HEADER_CAP: usize = 300;
/// Cap for one value inside a message.
pub const VALUE_CAP: usize = 200;

const ELLIPSIS: char = '\u{2026}';

fn is_removed(c: char) -> bool {
    matches!(c,
        '\u{0}'..='\u{8}' | '\u{e}'..='\u{1f}' | '\u{7f}'
        | '\u{80}'..='\u{84}' | '\u{86}'..='\u{9f}'
        | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'
        | '\u{feff}' | '\u{fff9}'..='\u{fffb}')
}

fn is_line_break(c: char) -> bool {
    matches!(
        c,
        '\n' | '\r' | '\u{85}' | '\u{b}' | '\u{c}' | '\u{2028}' | '\u{2029}'
    )
}

/// One line: every line break, tab and other white space becomes one space, runs collapse,
/// the ends are trimmed, and the result is cut to `cap` characters (an ellipsis marks a cut).
pub fn single_line(s: &str, cap: usize) -> String {
    let mut out = String::with_capacity(s.len().min(cap.saturating_mul(4)));
    let mut space = false;
    for c in s.chars() {
        if is_removed(c) {
            continue;
        }
        if c.is_whitespace() || is_line_break(c) {
            space = !out.is_empty();
            continue;
        }
        if space {
            out.push(' ');
            space = false;
        }
        out.push(c);
    }
    cut(out, cap)
}

/// Several lines: CRLF, CR, NEL and the Unicode line and paragraph separators become LF, a
/// tab becomes a space, and the result is cut to `cap` characters.
pub fn multi_line(s: &str, cap: usize) -> String {
    let mut out = String::with_capacity(s.len().min(cap.saturating_mul(4)));
    let mut chars = s.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '\r' => {
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                out.push('\n');
            }
            '\u{85}' | '\u{2028}' | '\u{2029}' => out.push('\n'),
            '\t' => out.push(' '),
            '\u{b}' | '\u{c}' => out.push(' '),
            c if is_removed(c) => {}
            c => out.push(c),
        }
    }
    cut(out.trim().to_string(), cap)
}

/// [`single_line`] with [`VALUE_CAP`].
pub fn value(s: &str) -> String {
    single_line(s, VALUE_CAP)
}

/// Cuts `s` to at most `cap` characters on a character boundary, trailing white space
/// removed and an ellipsis appended when anything was cut.
fn cut(s: String, cap: usize) -> String {
    if s.chars().count() <= cap {
        return s;
    }
    if cap == 0 {
        return String::new();
    }
    let kept: String = s.chars().take(cap - 1).collect();
    let mut out = kept.trim_end().to_string();
    out.push(ELLIPSIS);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn controls_and_direction_overrides_are_removed_and_marks_kept() {
        assert_eq!(
            single_line("a\u{202e}b\u{2066}c\u{feff}d\u{7}e\u{9b}f\u{fffa}g", 50),
            "abcdefg"
        );
        assert_eq!(
            single_line("a\u{200f}b\u{61c}c\u{200e}", 50),
            "a\u{200f}b\u{61c}c\u{200e}"
        );
    }

    #[test]
    fn single_line_collapses_breaks_and_white_space() {
        assert_eq!(
            single_line("  one\r\ntwo\u{85}three\u{2028}four\tfive \u{b} six  ", 80),
            "one two three four five six"
        );
    }

    #[test]
    fn multi_line_keeps_lines_as_lf() {
        assert_eq!(
            multi_line("a\r\nb\rc\u{85}d\u{2029}e\tf\u{1b}[0m", 80),
            "a\nb\nc\nd\ne f[0m"
        );
    }

    #[test]
    fn a_cut_stays_within_the_cap() {
        assert_eq!(single_line("abcdef", 6), "abcdef");
        assert_eq!(single_line("abc defg", 5), "abc\u{2026}");
        assert_eq!(
            single_line("\u{1f600}\u{1f600}\u{1f600}", 2),
            "\u{1f600}\u{2026}"
        );
        assert_eq!(single_line("abc", 0), "");
        assert_eq!(value(&"x".repeat(500)).chars().count(), VALUE_CAP);
    }
}
