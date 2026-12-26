//! Small builders shared by the Settings pages, and (tests only) the text dump the pages are
//! reviewed through: every page's `items()` is rendered to plain text and compared with a file in
//! `snapshots/`, so wording, ordering and consistency can be read without a screenshot. Set
//! `OPENTALK_UPDATE_SNAPSHOTS=1` to rewrite the files after an intended change.
use crate::core::config::Config;
use crate::daemon::tray::page::{BtnStyle, Effect, Event, FieldKind, Icon, Item, ItemId, Tool, ToolTone};

/// The computer, in on-screen text.
pub const THIS_DEVICE: &str = if cfg!(target_os = "macos") { "this Mac" } else { "this PC" };

pub fn group(s: &str) -> Item {
    Item::Group(s.into())
}

pub fn note(s: &str) -> Item {
    Item::Note(s.into())
}

pub fn toggle(id: ItemId, label: &str, desc: &str, on: bool) -> Item {
    Item::Toggle { id, label: label.into(), desc: desc.into(), on }
}

pub fn segmented(id: ItemId, label: &str, options: &[&str], sel: usize) -> Item {
    Item::Segmented { id, label: label.into(), options: options.iter().map(|s| s.to_string()).collect(), sel }
}

pub fn choice(id: ItemId, label: &str, value: &str) -> Item {
    Item::Choice { id, label: label.into(), value: value.into() }
}

pub fn radio(id: ItemId, label: &str, desc: &str, on: bool) -> Item {
    Item::Radio { id, label: label.into(), desc: desc.into(), on }
}

pub fn button(id: ItemId, label: &str, style: BtnStyle, enabled: bool) -> Item {
    Item::Button { id, label: label.into(), style, enabled }
}

/// A test line: what it checks (or why it cannot run yet) and a play button that emits `Picked(0)`.
pub fn test_line(id: ItemId, label: &str, sub: &str, busy: bool, ready: bool) -> Item {
    let tip = if busy { "Testing\u{2026}" } else { "Run the test" };
    Item::Tools { id, label: label.into(), sub: if busy { "Testing\u{2026}".into() } else { sub.into() }, tools: vec![Tool::new(Icon::Play, tip, ToolTone::Primary, ready && !busy)] }
}

/// A line with one icon button that emits `Picked(0)`.
pub fn icon_line(id: ItemId, label: &str, sub: &str, icon: Icon, tip: &str, tone: ToolTone) -> Item {
    Item::Tools { id, label: label.into(), sub: sub.into(), tools: vec![Tool::new(icon, tip, tone, true)] }
}

/// `Picked(0)` from an [`icon_line`] counts as a press.
pub fn pressed(ev: Event) -> Event {
    if ev == Event::Picked(0) { Event::Pressed } else { ev }
}

/// A plain single-line text field.
pub fn text_field(id: ItemId, label: &str, hint: &str, value: &str) -> Item {
    Item::Field { id, label: label.into(), hint: hint.into(), value: value.into(), kind: FieldKind::Text, error: None, max_chars: 0 }
}

/// A boolean setting bound to a toggle: one table drives both `items()` and `event()`.
pub struct ToggleDef {
    pub id: ItemId,
    pub label: &'static str,
    pub desc: &'static str,
    pub get: fn(&Config) -> bool,
    pub set: fn(&mut Config, bool),
}

impl ToggleDef {
    pub fn item(&self, cfg: &Config) -> Item {
        toggle(self.id, self.label, self.desc, (self.get)(cfg))
    }
}

/// Apply a `Toggled` event to the setting of the matching entry of `defs`. True when it did.
pub fn apply_toggle(defs: &[ToggleDef], id: ItemId, ev: &Event, cfg: &mut Config) -> bool {
    match (defs.iter().find(|d| d.id == id), ev) {
        (Some(d), Event::Toggled(v)) => {
            (d.set)(cfg, *v);
            true
        }
        _ => false,
    }
}

/// The effects of an event that changed `cx.cfg`.
pub fn saved() -> Vec<Effect> {
    vec![Effect::Saved]
}

/// Plain-text rendering of a page, one line per item (tests only).
#[cfg(test)]
pub fn dump(title: &str, items: &[Item]) -> String {
    use crate::daemon::tray::page::{Trailing, Tone};
    let tone = |t: Tone| match t {
        Tone::Info => "info",
        Tone::Warn => "warn",
        Tone::Ok => "ok",
        Tone::Err => "error",
    };
    let mut out = format!("# {title}\n");
    for it in items {
        let line = match it {
            Item::Group(s) => format!("\n## {s}"),
            Item::Note(s) => format!("  note: {s}"),
            Item::Text(s) => format!("  text: {s}"),
            Item::Banner { tone: t, text } => format!("  banner[{}]: {text}", tone(*t)),
            Item::Toggle { id, label, desc, on } => format!("  [{}] #{id} {label}{}", if *on { "x" } else { " " }, tail(desc)),
            Item::Segmented { id, label, options, sel } => {
                let o: Vec<String> = options.iter().enumerate().map(|(i, s)| if i == *sel { format!("({s})") } else { s.clone() }).collect();
                format!("  seg #{id} {label}: {}", o.join(" | "))
            }
            Item::Choice { id, label, value } => format!("  choice #{id} {label} > {value}"),
            Item::Radio { id, label, desc, on } => format!("  ({}) #{id} {label}{}", if *on { "*" } else { " " }, tail(desc)),
            Item::Field { id, label, hint, value, kind, error, max_chars } => {
                let k = match kind {
                    FieldKind::Text => "text".to_string(),
                    FieldKind::Secret => "secret".to_string(),
                    FieldKind::Multiline { rows } => format!("multiline x{rows}"),
                    FieldKind::Hotkey => "hotkey".to_string(),
                    FieldKind::Search => "search".to_string(),
                };
                let shown = if matches!(kind, FieldKind::Secret) && !value.is_empty() { "*".repeat(value.chars().count().min(12)) } else { value.clone() };
                let mut s = format!("  field #{id} {label} [{k}] = \"{shown}\" (hint \"{hint}\"");
                if *max_chars > 0 {
                    s.push_str(&format!(", max {max_chars}"));
                }
                s.push(')');
                if let Some(e) = error {
                    s.push_str(&format!("\n    error: {e}"));
                }
                s
            }
            Item::Button { id, label, style, enabled } => format!("  button #{id} {label} <{style:?}>{}", if *enabled { "" } else { " (disabled)" }),
            Item::Tools { id, label, sub, tools } => {
                let t: Vec<String> = tools.iter().map(|t| format!("[{}{}]", t.tip, if t.enabled { "" } else { " (disabled)" })).collect();
                format!("  tools #{id} {label}{} {}", tail(sub), t.join(" "))
            }
            Item::Result { ok, badge, text } => format!("  result[{}] {badge}: {text}", if *ok { "ok" } else { "error" }),
            Item::Row(r) => {
                let trailing = match &r.trailing {
                    Trailing::None => String::new(),
                    Trailing::Chevron => " >".to_string(),
                    Trailing::Value(v) => format!(" {v} >"),
                    Trailing::Badge { text, tone: t } => format!(" [{text}:{}]", tone(*t)),
                    Trailing::Delete => " (x)".to_string(),
                    Trailing::Copy => " (copy)".to_string(),
                };
                let sec = if r.secondary.is_empty() { String::new() } else { format!(" -- {}", r.secondary) };
                format!("  row #{} {}{}{}", r.id, r.primary, trailing, sec)
            }
            Item::Divider => "  ---".to_string(),
            Item::Space(_) => continue,
        };
        out.push_str(&line);
        out.push('\n');
    }
    out
}

#[cfg(test)]
fn tail(desc: &str) -> String {
    if desc.is_empty() { String::new() } else { format!(" -- {desc}") }
}

/// Where the macOS pages read differently from the Windows snapshot files (Windows text, Mac text).
#[cfg(all(test, target_os = "macos"))]
const MAC_TEXT: &[(&str, &str)] = &[
    ("this PC", "this Mac"),
    ("Ctrl + Win", "Ctrl + Cmd"),
    ("Works anywhere in Windows", "Works in every app"),
    ("\n## Behaviour\n  [x] #5 Suppress the Start menu -- When the hotkey uses the Windows key\n", "\n## Behaviour\n"),
    ("in the tray when you sign in to Windows", "in the menu bar when you log in"),
    ("the Windows default input device", "the Mac's default input device"),
];

/// Compare `actual` with the committed snapshot (tests only). The files hold the Windows wording;
/// macOS expects the same text with [`MAC_TEXT`] applied.
#[cfg(test)]
pub fn check_snapshot(name: &str, actual: &str, expected: &str) {
    #[cfg(target_os = "macos")]
    let expected = &MAC_TEXT.iter().fold(expected.to_string(), |s, (win, mac)| s.replace(win, mac));
    #[cfg(not(target_os = "macos"))]
    if std::env::var("OPENTALK_UPDATE_SNAPSHOTS").is_ok_and(|v| v == "1") {
        let path = format!("{}/src/daemon/tray/page/settings/snapshots/{name}.txt", env!("CARGO_MANIFEST_DIR"));
        std::fs::write(&path, actual).unwrap_or_else(|e| panic!("{path}: {e}"));
        return;
    }
    assert_eq!(actual.trim_end(), expected.trim_end(), "snapshot {name} differs (OPENTALK_UPDATE_SNAPSHOTS=1 rewrites it)");
}

/// `check_snapshot` against `snapshots/<name>.txt` embedded at compile time.
#[cfg(test)]
macro_rules! snapshot {
    ($name:expr, $actual:expr) => {
        $crate::daemon::tray::page::settings::kit::check_snapshot($name, &$actual, include_str!(concat!("snapshots/", $name, ".txt")))
    };
}
#[cfg(test)]
pub(crate) use snapshot;
