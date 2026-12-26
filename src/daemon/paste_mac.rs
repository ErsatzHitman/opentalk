//! Paste into the focused app (macOS).
pub use super::paste_types::*;
pub fn capture_foreground() -> Option<Target> { None }
pub fn read_clipboard_text() -> Option<String> { None }
pub fn copy_to_clipboard(_text: &str) -> bool { false }
pub fn prepare_clipboard_snapshot() {}
pub fn discard_clipboard_snapshot() {}
pub fn paste_text(text: &str, target: Option<&Target>, opts: PasteOptions) -> PasteOutcome { paste_text_cancellable(text, target, opts, &|| false) }
pub fn paste_text_cancellable(_text: &str, _target: Option<&Target>, _opts: PasteOptions, _cancelled: &dyn Fn() -> bool) -> PasteOutcome { PasteOutcome::NoTextField }
