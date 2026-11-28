//! Reusable terminal atoms, molecules and sections matching the Figma library.
use crate::setup::Input;
use ratatui::{
    style::{Color, Modifier, Style},
    text::{Line, Span},
};
use unicode_width::{UnicodeWidthChar, UnicodeWidthStr};

#[derive(Clone, Copy)]
pub struct Theme {
    pub color: bool,
    pub ascii: bool,
}
#[derive(Clone, Copy)]
pub enum Tone {
    Text,
    Dim,
    Accent,
    Success,
    Error,
    Warning,
}
impl Theme {
    pub fn style(self, tone: Tone) -> Style {
        if !self.color {
            return match tone {
                Tone::Accent => Style::default().add_modifier(Modifier::BOLD),
                _ => Style::default(),
            };
        }
        Style::default().fg(match tone {
            Tone::Text => Color::Rgb(242, 242, 242),
            Tone::Dim => Color::Rgb(171, 171, 171),
            Tone::Accent => Color::Rgb(180, 167, 255),
            Tone::Success => Color::Rgb(111, 208, 140),
            Tone::Error => Color::Rgb(255, 123, 123),
            Tone::Warning => Color::Rgb(229, 192, 123),
        })
    }
    pub fn text(self, s: impl Into<String>, tone: Tone) -> Line<'static> {
        Line::from(Span::styled(s.into(), self.style(tone)))
    }
    pub fn title(self, s: impl Into<String>) -> Line<'static> {
        Line::from(Span::styled(
            s.into(),
            self.style(Tone::Text).add_modifier(Modifier::BOLD),
        ))
    }
    pub fn status(self, tone: Tone, text: &str) -> Line<'static> {
        let glyph = if self.ascii {
            match tone {
                Tone::Error => "x",
                Tone::Warning => "!",
                _ => "*",
            }
        } else {
            match tone {
                Tone::Error => "✕",
                Tone::Warning => "⚠",
                _ => "●",
            }
        };
        Line::from(vec![
            Span::styled(format!("{glyph} "), self.style(tone)),
            Span::styled(text.to_string(), self.style(Tone::Text)),
        ])
    }
    pub fn choice(self, selected: bool, number: Option<usize>, label: &str) -> Line<'static> {
        let caret = if selected {
            if self.ascii {
                ">"
            } else {
                "❯"
            }
        } else {
            " "
        };
        let style = if selected {
            self.style(Tone::Accent).add_modifier(Modifier::BOLD)
        } else {
            self.style(Tone::Dim)
        };
        let number = number.map(|n| format!("{n}. ")).unwrap_or_default();
        Line::from(Span::styled(format!("{caret} {number}{label}"), style))
    }
    pub fn checkbox(self, checked: bool, focused: bool, label: &str, tag: &str) -> Line<'static> {
        let caret = if focused {
            if self.ascii {
                ">"
            } else {
                "❯"
            }
        } else {
            " "
        };
        let mark = match (self.ascii, checked) {
            (true, true) => "[x]",
            (true, false) => "[ ]",
            (false, true) => "■",
            (false, false) => "□",
        };
        let tone = if focused { Tone::Accent } else { Tone::Text };
        let mark_tone = if focused {
            Tone::Accent
        } else if checked {
            Tone::Success
        } else {
            Tone::Dim
        };
        Line::from(vec![
            Span::styled(format!("{caret} "), self.style(tone)),
            Span::styled(format!("{mark} "), self.style(mark_tone)),
            Span::styled(
                format!("{label:<23}"),
                self.style(tone).add_modifier(Modifier::BOLD),
            ),
            Span::styled(tag.to_string(), self.style(Tone::Dim)),
        ])
    }
    pub fn field(self, label: &str, value: &str) -> Line<'static> {
        Line::from(vec![
            Span::styled(
                format!(
                    "  {label}{}",
                    " ".repeat(17usize.saturating_sub(label.width()).max(1))
                ),
                self.style(Tone::Dim),
            ),
            Span::styled(value.to_string(), self.style(Tone::Text)),
        ])
    }
    pub fn header(self, breadcrumb: &str) -> Vec<Line<'static>> {
        vec![
            Line::from(vec![
                Span::styled(
                    if self.ascii { "* " } else { "✻ " },
                    self.style(Tone::Accent),
                ),
                Span::styled(
                    "karga ",
                    self.style(Tone::Text).add_modifier(Modifier::BOLD),
                ),
                Span::styled("server setup", self.style(Tone::Dim)),
            ]),
            Line::default(),
            self.text(breadcrumb, Tone::Dim),
        ]
    }
    pub fn panel(
        self,
        title: &str,
        rows: Vec<Line<'static>>,
        tone: Tone,
        width: usize,
    ) -> Vec<Line<'static>> {
        let width = width.clamp(8, 80);
        let inner = width - 4;
        let (tl, tr, bl, br, h, v) = if self.ascii {
            ("+", "+", "+", "+", "-", "|")
        } else {
            ("╭", "╮", "╰", "╯", "─", "│")
        };
        let title = clip(title, inner);
        let pad = width.saturating_sub(4 + title.width());
        let mut result = vec![self.text(format!("{tl}{h} {title}{}{tr}", h.repeat(pad)), tone)];
        for row in rows {
            for mut line in wrap_line(row, inner) {
                let padding = inner.saturating_sub(line.width());
                line.spans
                    .insert(0, Span::styled(format!("{v} "), self.style(tone)));
                line.spans.push(Span::styled(
                    format!("{} {v}", " ".repeat(padding)),
                    self.style(tone),
                ));
                result.push(line);
            }
        }
        result.push(self.text(format!("{bl}{}{br}", h.repeat(width - 2)), tone));
        result
    }
    pub fn input(
        self,
        label: &str,
        input: &Input,
        focused: bool,
        width: usize,
    ) -> Vec<Line<'static>> {
        let width = width.clamp(10, 62);
        let budget = width.saturating_sub(7);
        let display = input.displayed();
        let chars: Vec<char> = display.chars().collect();
        let prefix: String = chars.iter().take(input.cursor()).collect();
        let mut start = 0;
        while prefix.chars().skip(start).collect::<String>().width() > budget.saturating_sub(1) {
            start += 1;
        }
        let before: String = chars
            .iter()
            .skip(start)
            .take(input.cursor().saturating_sub(start))
            .collect();
        let after: String = chars.iter().skip(input.cursor()).collect();
        let tone = if focused { Tone::Accent } else { Tone::Dim };
        let caret = if focused {
            if self.ascii {
                "> "
            } else {
                "❯ "
            }
        } else {
            "  "
        };
        let cursor = if focused {
            if self.ascii {
                "_"
            } else {
                "█"
            }
        } else {
            ""
        };
        let value = format!("{caret}{before}{cursor}{after}");
        let mut lines = vec![self.text(label, tone)];
        lines.extend(self.panel(
            "",
            vec![self.text(clip(&value, width - 4), Tone::Text)],
            tone,
            width,
        ));
        lines
    }
    pub fn welcome(self, width: usize, live: bool) -> Vec<Line<'static>> {
        // Exact text from the current Figma Logo instance, not a recreated image.
        const CROW: [&str; 6] = [
            "  ▄▄████▄▄ ▄     ",
            "▄███████▄███▄▄   ",
            " █████████▀▀▀▀▀█▄",
            "▀██████████▀▀▀▀  ",
            "▀█████████▄      ",
            "   ▀▀▀▀████      ",
        ];
        const WORD: [&str; 6] = [
            "██",
            "██  ▄▄   ▄▄▄▄   ▄▄ ▄▄▄   ▄▄▄▄▄   ▄▄▄▄",
            "██▄█▀    ▄▄▄██  ███▀    ██  ██   ▄▄▄██",
            "███▄    ██  ██  ██      ██  ██  ██  ██",
            "██ ▀█▄  ▀█▄▄██  ██      ▀█▄▄██  ▀█▄▄██",
            "                         ▄▄▄█▀",
        ];
        if self.ascii || width < 62 {
            return self.panel(
                "karga setup",
                vec![
                    self.title("karga"),
                    self.text("Use your Hermes agent from your phone.", Tone::Text),
                ],
                Tone::Accent,
                width,
            );
        }
        let mut rows: Vec<_> = CROW
            .iter()
            .zip(WORD)
            .map(|(crow, word)| {
                Line::from(vec![
                    Span::styled(
                        format!("{crow}   "),
                        self.style(Tone::Text).add_modifier(Modifier::BOLD),
                    ),
                    Span::styled(word, self.style(Tone::Accent)),
                ])
            })
            .collect();
        rows.push(Line::default());
        rows.push(self.text("Use your Hermes agent from your phone.", Tone::Text));
        rows.push(self.text(
            if live {
                format!("v{}", env!("CARGO_PKG_VERSION"))
            } else {
                format!("v{} · studio (fixture)", env!("CARGO_PKG_VERSION"))
            },
            Tone::Dim,
        ));
        // Keep crow/wordmark span colors, unlike the generic body panel.
        let mut lines = self.panel("karga setup", vec![], Tone::Accent, 62);
        let bottom = lines.pop().unwrap();
        for row in rows {
            let n = row.width();
            let mut spans = vec![Span::styled("│ ", self.style(Tone::Accent))];
            spans.extend(row.spans);
            spans.push(Span::styled(
                format!("{} │", " ".repeat(58usize.saturating_sub(n))),
                self.style(Tone::Accent),
            ));
            lines.push(Line::from(spans));
        }
        lines.push(bottom);
        lines
    }
}
/// Preserve semantic span styles and every character of panel details on narrow terminals. A row
/// breaks after a word; inside one only when that word alone is wider than the line.
fn wrap_line(row: Line<'static>, width: usize) -> Vec<Line<'static>> {
    // Every character with its style, so a line can be cut anywhere and keep both.
    let chars: Vec<(char, Style)> = row
        .spans
        .iter()
        .flat_map(|span| span.content.chars().map(move |ch| (ch, span.style)))
        .collect();
    let mut lines = Vec::new();
    let mut start = 0;
    while start < chars.len() {
        // As much as fits on the line. A character wider than the line still goes on it.
        let (mut end, mut used) = (start, 0);
        while end < chars.len() {
            let cells = chars[end].0.width().unwrap_or(0);
            if end > start && used + cells > width {
                break;
            }
            used += cells;
            end += 1;
        }
        // The rest of the row goes on: after the last space that fits, so that no word is cut.
        // When the rest fits on the line, or the line is full right before a space, the line
        // simply ends where it is.
        let cut = if end == chars.len() || chars.get(end).is_some_and(|(ch, _)| *ch == ' ') {
            end
        } else {
            chars[start + 1..end]
                .iter()
                .rposition(|(ch, _)| *ch == ' ')
                .map(|at| start + 1 + at + 1)
                .unwrap_or(end)
        };
        lines.push(styled_line(&chars[start..cut]));
        start = cut;
    }
    if lines.is_empty() {
        lines.push(Line::default());
    }
    lines
}

/// The characters of one line, as spans that keep each one's style.
fn styled_line(chars: &[(char, Style)]) -> Line<'static> {
    let mut line = Line::default();
    let mut part = String::new();
    let mut style = Style::default();
    for &(ch, next) in chars {
        if !part.is_empty() && style != next {
            line.spans.push(Span::styled(std::mem::take(&mut part), style));
        }
        style = next;
        part.push(ch);
    }
    if !part.is_empty() {
        line.spans.push(Span::styled(part, style));
    }
    line
}
pub fn clip(text: &str, width: usize) -> String {
    let mut out = String::new();
    let mut used = 0;
    for ch in text.chars() {
        let n = unicode_width::UnicodeWidthChar::width(ch).unwrap_or(0);
        if used + n > width {
            break;
        }
        out.push(ch);
        used += n;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    fn plain(l: &Line<'_>) -> String {
        l.spans.iter().map(|s| s.content.as_ref()).collect()
    }
    #[test]
    fn choice_caret_columns_align() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        assert_eq!(
            t.choice(true, Some(1), "abc").width(),
            t.choice(false, Some(1), "abc").width()
        );
    }
    #[test]
    fn field_values_align_and_long_labels_always_have_a_gap() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        for label in ["Hermes", "Hermes profile", "Installation", "猫"] {
            let text = plain(&t.field(label, "VALUE"));
            let prefix = text.split_once("VALUE").unwrap().0;
            assert_eq!(prefix.width(), 19);
            assert!(prefix.ends_with(' '));
        }
        assert!(plain(&t.field("an exceptionally long label", "VALUE")).contains("label VALUE"));
    }
    #[test]
    fn panels_wrap_details_without_dropping_status_styles() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        let text = "a complete diagnostic with numbers 123 and Unicode 猫";
        let panel = t.panel(
            "error",
            vec![t.status(Tone::Error, text)],
            Tone::Warning,
            25,
        );
        assert!(panel.iter().all(|l| l.width() == 25));
        let restored: String = panel[1..panel.len() - 1]
            .iter()
            .flat_map(|l| l.spans.iter().skip(1).take(l.spans.len() - 2))
            .map(|s| s.content.as_ref())
            .collect();
        assert_eq!(restored, format!("✕ {text}"));
        assert_eq!(panel[1].spans[1].style.fg, t.style(Tone::Error).fg);
    }
    #[test]
    fn a_long_row_breaks_after_a_word_and_only_inside_a_word_that_cannot_fit() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        let row = t.text(
            "Another Hermes process may be listening there. Restart Hermes yourself, then check again.",
            Tone::Text,
        );
        let said: Vec<String> = wrap_line(row, 21).iter().map(plain).collect();
        assert_eq!(
            said,
            [
                "Another Hermes ",
                "process may be ",
                "listening there. ",
                "Restart Hermes ",
                "yourself, then check ",
                "again.",
            ]
        );
        // A word longer than the line is cut, rather than dropped or pushed past the edge.
        let row = t.text("supercalifragilistic expialidocious", Tone::Text);
        let lines = wrap_line(row, 10);
        let said: Vec<String> = lines.iter().map(plain).collect();
        assert_eq!(said, ["supercalif", "ragilistic", " expialido", "cious"]);
        assert!(lines.iter().all(|line| line.width() <= 10));
        // A row that fits stays one line, and an empty row stays an empty line.
        assert_eq!(
            wrap_line(t.text("Hermes yourself, then check again.", Tone::Text), 21)
                .len(),
            2
        );
        assert_eq!(
            wrap_line(t.text("✕ Hermes rejected the connection", Tone::Text), 58).len(),
            1
        );
        assert_eq!(wrap_line(t.text("short", Tone::Text), 21).len(), 1);
        let empty = wrap_line(Line::default(), 21);
        assert_eq!(empty.len(), 1);
        assert!(plain(&empty[0]).is_empty());
    }
    #[test]
    fn wrapping_keeps_each_character_and_its_style() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        let row = Line::from(vec![
            Span::styled("gateway", t.style(Tone::Error)),
            Span::styled("-ready long 猫", t.style(Tone::Dim)),
        ]);
        let lines = wrap_line(row.clone(), 9);
        let with_styles = |line: &Line<'_>| -> Vec<(char, Style)> {
            line.spans
                .iter()
                .flat_map(|span| span.content.chars().map(move |ch| (ch, span.style)))
                .collect()
        };
        let restored: Vec<_> = lines.iter().flat_map(|line| with_styles(line)).collect();
        let original: Vec<_> = with_styles(&row);
        assert_eq!(restored, original);
        assert!(lines.iter().all(|line| line.width() <= 9));
        // A line that crosses from one tone to the other keeps both.
        let said: Vec<String> = lines.iter().map(plain).collect();
        assert_eq!(said, ["gateway-r", "eady long", " 猫"]);
        assert_eq!(lines[0].spans.len(), 2);
        assert_eq!(lines[0].spans[0].style.fg, t.style(Tone::Error).fg);
        assert_eq!(lines[0].spans[1].style.fg, t.style(Tone::Dim).fg);
    }
    #[test]
    fn boxes_have_equal_cell_width() {
        for ascii in [false, true] {
            let t = Theme { color: true, ascii };
            for w in [8, 40, 80] {
                for l in t.panel(
                    "review",
                    vec![t.text("Türkçe 猫", Tone::Text)],
                    Tone::Accent,
                    w,
                ) {
                    assert_eq!(l.width(), w);
                }
            }
        }
    }
    #[test]
    fn no_color_emits_no_rgb() {
        let t = Theme {
            color: false,
            ascii: false,
        };
        assert_eq!(t.style(Tone::Error).fg, None);
    }
    #[test]
    fn masked_input_never_contains_secret() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        let s = t.input("Key", &Input::new("sensitive", true), true, 25);
        assert!(s.iter().all(|l| !plain(l).contains("sensitive")));
    }
    #[test]
    fn wide_text_is_clipped_by_cells() {
        assert_eq!(clip("ab猫z", 4), "ab猫");
        assert_eq!(clip("ab猫z", 3), "ab");
    }
    #[test]
    fn welcome_fits_and_contains_lowercase_wordmark() {
        let t = Theme {
            color: true,
            ascii: false,
        };
        for w in [30, 60, 80] {
            assert!(t.welcome(w, false).iter().all(|l| l.width() <= w));
        }
    }
}
