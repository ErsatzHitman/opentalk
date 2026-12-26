//! The two privacy permissions OpenTalk needs on macOS: the microphone, and control of the Mac
//! (Accessibility), which both the global hotkey and pasting depend on.

/// Permission to watch the keyboard and send keystrokes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Control {
    /// Hotkey and paste work everywhere.
    Full,
    /// macOS 27.3+: the user allowed only some apps, so hotkey and paste fail in the others.
    ChosenAppsOnly,
    None,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mic {
    Granted,
    /// Refused by the user or by policy: recording would deliver silence.
    Denied,
    /// Never asked: the first request shows the system prompt.
    NotAsked,
}

/// Live answer, never prompts. Safe on any thread.
pub fn control() -> Control {
    Control::None
}

/// macOS 27.3+: whether the app with this bundle id may be controlled (always true for `Full`).
pub fn control_for(_bundle_id: &str) -> bool {
    false
}

/// Ask for control: the system prompt where macOS still shows one, else the right Settings pane.
pub fn request_control() {}

/// Open the pane where control is granted.
pub fn open_control_settings() {}

/// What that pane is called on this macOS ("Accessibility", ...), for on-screen instructions.
pub fn control_pane() -> &'static str {
    "Accessibility"
}

/// Live answer, never prompts. Safe on any thread.
pub fn mic() -> Mic {
    Mic::NotAsked
}

/// Show the system microphone prompt if it was never asked; `done(granted)` runs on some thread.
pub fn request_mic(done: impl Fn(bool) + Send + 'static) {
    done(false);
}

pub fn open_mic_settings() {}

/// Call `on_change` on the main thread whenever either permission may have changed. Polls while one
/// is missing, and listens for the system's change notification. Call once, from the main thread.
pub fn watch(_on_change: fn()) {}
