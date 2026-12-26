//! Paste into the focused app (macOS).
pub use super::paste_types::*;

/// Tag (`kCGEventSourceUserData`) of the keystrokes we post ("OTPS"), so our own hotkey tap can
/// recognise them.
pub const PASTE_EXTRA_INFO: usize = 0x4F54_5053;

pub fn capture_foreground() -> Option<Target> { None }
pub fn read_clipboard_text() -> Option<String> { None }
pub fn copy_to_clipboard(_text: &str) -> bool { false }
pub fn prepare_clipboard_snapshot() {}
pub fn discard_clipboard_snapshot() {}
pub fn paste_text(text: &str, target: Option<&Target>, opts: PasteOptions) -> PasteOutcome { paste_text_cancellable(text, target, opts, &|| false) }
pub fn paste_text_cancellable(_text: &str, _target: Option<&Target>, _opts: PasteOptions, _cancelled: &dyn Fn() -> bool) -> PasteOutcome { PasteOutcome::NoTextField }
