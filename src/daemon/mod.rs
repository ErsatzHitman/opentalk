//! Background daemon: tray, floating pill, global hotkey, capture, transcription, paste.
//! Threads: main (message loop + pill + tray + state machine), hook, capture, anim, workers.
pub mod app;
#[cfg_attr(target_os = "macos", path = "appicon_mac.rs")]
pub mod appicon;
pub mod audio;
pub mod cli;
#[cfg_attr(target_os = "macos", path = "focus_mac.rs")]
pub mod focus;
pub mod foreground;
pub mod hotkey;
#[cfg(target_os = "macos")]
pub mod mac;
#[cfg_attr(target_os = "macos", path = "media_mac.rs")]
pub mod media;
pub mod muteaudio;
#[cfg_attr(target_os = "macos", path = "paste_mac.rs")]
pub mod paste;
mod paste_types;
pub mod pill;
pub mod sound;
pub mod tray;

/// Entry point for daemon mode. Returns the process exit code.
pub fn run(hidden: bool) -> i32 {
    run_with(hidden, None)
}

/// Daemon entry with a route to open once the tray icon exists (`--settings [page]` when no
/// daemon is running). `hidden` (launch at login) never opens a view. `None` = the normal
/// interactive start: the first run opens Settings > Speech-to-Text, otherwise the Home popup.
///
/// If another daemon already runs, this asks it to open `initial` (Home when `None`, nothing
/// when `hidden`) and exits.
pub fn run_with(hidden: bool, initial: Option<crate::core::nav::Route>) -> i32 {
    app::run(hidden, initial)
}
