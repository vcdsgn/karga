//! The pairing code as it is printed in a terminal.
//!
//! Two modules share one text row (half-block characters), so a typical code
//! is 49 columns wide and 25 rows tall. The code is always black on white,
//! whatever the terminal theme, because phone scanners read dark-on-light
//! reliably. It is drawn only when the window is large enough; otherwise the
//! screen says what size is needed and where the image file is. The caller
//! redraws when the window size changes.

use anyhow::{Context, Result};
use qrcode::render::unicode::Dense1x2;
use qrcode::QrCode;

/// Light margin around the code, in modules. The QR standard asks for four.
const QUIET_ZONE: u32 = 4;

const TITLE: [&str; 2] = [
    "Scan with the Karga app within 5 minutes.",
    "Each code works once.",
];

/// 256-colour black on 256-colour white: the code keeps its contrast in any theme.
const BLACK_ON_WHITE: &str = "\x1b[38;5;16m\x1b[48;5;231m";
const RESET: &str = "\x1b[0m";

/// Size of the code in terminal cells, including the quiet zone: (columns, rows).
pub(crate) fn code_size(uri: &str) -> Result<(u16, u16)> {
    let code = QrCode::new(uri.as_bytes()).context("QR encode failed")?;
    let modules = code.width() as u32 + 2 * QUIET_ZONE;
    let cols = u16::try_from(modules).context("QR code too wide")?;
    let rows = u16::try_from((modules + 1) / 2).context("QR code too tall")?;
    Ok((cols, rows))
}

/// The code as text lines, each exactly `code_size(uri).0` cells wide.
pub(crate) fn code_lines(uri: &str, colour: bool) -> Result<Vec<String>> {
    let code = QrCode::new(uri.as_bytes()).context("QR encode failed")?;
    let text = code.render::<Dense1x2>().quiet_zone(true).build();
    Ok(text
        .lines()
        .filter(|line| !line.is_empty())
        .map(|line| {
            if colour {
                format!("{BLACK_ON_WHITE}{line}{RESET}")
            } else {
                line.to_string()
            }
        })
        .collect())
}

/// The whole pairing screen. `size` is the window (columns, rows), or `None`
/// when output is not a terminal, in which case the code is always printed.
pub(crate) fn screen(
    uri: &str,
    svg_path: &str,
    size: Option<(u16, u16)>,
    colour: bool,
) -> Result<String> {
    let (cols, code_rows) = code_size(uri)?;
    // The app's "Paste a pairing link" (F02.02) says the link is printed under the code.
    let link = format!("Or paste this link in the app: {uri}");
    let footer = format!("Also saved as: {svg_path}");
    // title (2) + blank + code + blank + link + footer lines
    let needed_rows = 2 + 1 + code_rows + 1 + wrapped_rows(&link, cols) + wrapped_rows(&footer, cols);
    let fits = match size {
        None => true,
        Some((width, height)) => width >= cols && height >= needed_rows,
    };
    if !fits {
        return Ok(too_small(cols, needed_rows, size, svg_path, uri));
    }
    let mut out = String::new();
    for line in TITLE {
        out.push_str(line);
        out.push('\n');
    }
    out.push('\n');
    for line in code_lines(uri, colour)? {
        out.push_str(&line);
        out.push('\n');
    }
    out.push('\n');
    out.push_str(&link);
    out.push('\n');
    out.push_str(&footer);
    out.push('\n');
    Ok(out)
}

fn too_small(cols: u16, rows: u16, size: Option<(u16, u16)>, svg_path: &str, uri: &str) -> String {
    let now = match size {
        Some((width, height)) => format!("{width} by {height}"),
        None => "unknown".to_string(),
    };
    format!(
        "Pairing code ready. This window is too small to show it.\n\n\
         Make the window at least {cols} columns by {rows} rows.\n\
         The code appears by itself once it fits. Now: {now}.\n\n\
         Or open this file to scan it: {svg_path}\n\
         Or paste this link in the app: {uri}\n"
    )
}

fn wrapped_rows(text: &str, cols: u16) -> u16 {
    let chars = text.chars().count().max(1) as u32;
    let width = u32::from(cols.max(1));
    u16::try_from((chars + width - 1) / width).unwrap_or(u16::MAX)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn uri(name_len: usize) -> String {
        format!(
            "karga-pair://100.64.0.99:8904/{}/{}?v=1",
            "n".repeat(name_len),
            "a".repeat(43)
        )
    }

    fn is_code_glyph(c: char) -> bool {
        matches!(c, '\u{2588}' | '\u{2580}' | '\u{2584}')
    }

    fn visible_width(line: &str) -> usize {
        let mut width = 0;
        let mut in_escape = false;
        for c in line.chars() {
            if in_escape {
                if c == 'm' {
                    in_escape = false;
                }
            } else if c == '\u{1b}' {
                in_escape = true;
            } else {
                width += 1;
            }
        }
        width
    }

    #[test]
    fn typical_code_fits_a_standard_window() {
        let (cols, rows) = code_size(&uri(12)).unwrap();
        assert!(cols <= 60, "typical code is {cols} columns");
        assert!(rows <= 30, "typical code is {rows} rows");
    }

    #[test]
    fn longest_allowed_name_still_fits_a_wide_window() {
        let (cols, rows) = code_size(&uri(64)).unwrap();
        assert!(cols <= 64, "longest name is {cols} columns");
        assert!(rows <= 32, "longest name is {rows} rows");
    }

    #[test]
    fn narrow_window_shows_no_code_and_says_what_size_is_needed() {
        let (cols, _) = code_size(&uri(12)).unwrap();
        let text = screen(&uri(12), "/tmp/x.svg", Some((40, 24)), true).unwrap();
        assert!(!text.chars().any(is_code_glyph));
        assert!(text.contains(&format!("at least {cols} columns")));
        assert!(text.contains("/tmp/x.svg"));
    }

    #[test]
    fn short_window_shows_no_code() {
        let text = screen(&uri(12), "/tmp/x.svg", Some((120, 15)), true).unwrap();
        assert!(!text.chars().any(is_code_glyph));
        assert!(text.contains("too small"));
    }

    #[test]
    fn fitting_window_shows_every_row_at_the_code_width() {
        let (cols, rows) = code_size(&uri(12)).unwrap();
        let text = screen(&uri(12), "/tmp/x.svg", Some((cols, rows + 8)), true).unwrap();
        let code = code_lines(&uri(12), true).unwrap();
        assert_eq!(code.len(), usize::from(rows));
        for line in &code {
            assert_eq!(visible_width(line), usize::from(cols));
            assert!(text.contains(line.as_str()), "screen is missing a code row");
        }
        assert!(text.contains("Also saved as:"));
        assert!(text.contains(&format!("Or paste this link in the app: {}", uri(12))));
    }

    #[test]
    fn code_is_black_on_white_when_coloured() {
        let lines = code_lines(&uri(12), true).unwrap();
        assert!(lines.iter().all(|l| l.starts_with(BLACK_ON_WHITE) && l.ends_with(RESET)));
    }

    #[test]
    fn piped_output_has_no_escape_codes() {
        let text = screen(&uri(12), "/tmp/x.svg", None, false).unwrap();
        assert!(!text.contains('\u{1b}'));
        assert!(text.chars().any(is_code_glyph));
    }
}
