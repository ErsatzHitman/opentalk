//! Signalling to a running daemon (a second launch, `--settings [page]`, `--bench`): on Windows via window
//! messages to its hidden window (class `DAEMON_WINDOW_CLASS`), on macOS via its named message port.
//! Config/history live in files; messages only notify.
use crate::core::nav::Route;

#[cfg(windows)]
#[path = "ipc/win.rs"]
mod sys;
#[cfg(target_os = "macos")]
#[path = "ipc/mac.rs"]
mod sys;

#[allow(unused_imports)] // the daemon and the CLI use different halves
pub use sys::*;

/// WM_APP-based message ids handled by the daemon window.
pub const WM_APP: u32 = 0x8000;
pub const WM_OT_RELOAD: u32 = WM_APP + 1; // config.json changed
/// Sent by the old Settings window around its hotkey capture; ignored (the popup captures in the
/// daemon). The id stays reserved.
pub const WM_OT_SUSPEND_HOTKEYS: u32 = WM_APP + 2;
/// An older build's second launch: opens the Home popup (same as `OpenPage(Home)`).
pub const WM_OT_OPEN_SETTINGS: u32 = WM_APP + 3;
pub const WM_OT_TOGGLE: u32 = WM_APP + 4; // toggle dictation (bench/automation)
pub const WM_OT_CANCEL: u32 = WM_APP + 5;
pub const WM_OT_RETRY_LAST: u32 = WM_APP + 6;
pub const WM_OT_QUIT: u32 = WM_APP + 7;
/// Start dictating; does nothing unless the daemon is idle (idempotent, unlike [`WM_OT_TOGGLE`]).
pub const WM_OT_START: u32 = WM_APP + 8;
/// Stop the running recording; does nothing unless one is running (idempotent).
pub const WM_OT_STOP: u32 = WM_APP + 9;
/// Synchronous query (`SendMessage`, not posted): the reply is [`DaemonPhase::code`], 0 if the daemon was busy.
pub const WM_OT_QUERY_PHASE: u32 = WM_APP + 10;
/// Open the tray popup at a page. `wparam` is [`Route::encode`]; a stray or undecodable value
/// opens Home. Sent by `opentalk --settings [page]` and by a second launch.
pub const WM_OT_OPEN_PAGE: u32 = WM_APP + 11;
/// Last id of the `WM_OT_*` range (the daemon lets lower-integrity senders use all of them).
pub const WM_OT_LAST: u32 = WM_OT_OPEN_PAGE;
/// First id the daemon may use for its own internal messages.
pub const WM_OT_INTERNAL_BASE: u32 = WM_APP + 0x100;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IpcMsg {
    /// Re-read `config.json` (after an external edit).
    Reload,
    /// Open the tray popup at this page.
    OpenPage(Route),
    Toggle,
    Cancel,
    RetryLast,
    Quit,
    Start,
    Stop,
}

impl IpcMsg {
    pub fn encode(self) -> (u32, usize) {
        match self {
            IpcMsg::Reload => (WM_OT_RELOAD, 0),
            IpcMsg::OpenPage(r) => (WM_OT_OPEN_PAGE, r.encode()),
            IpcMsg::Toggle => (WM_OT_TOGGLE, 0),
            IpcMsg::Cancel => (WM_OT_CANCEL, 0),
            IpcMsg::RetryLast => (WM_OT_RETRY_LAST, 0),
            IpcMsg::Quit => (WM_OT_QUIT, 0),
            IpcMsg::Start => (WM_OT_START, 0),
            IpcMsg::Stop => (WM_OT_STOP, 0),
        }
    }
}

/// What the daemon is doing, as answered to [`WM_OT_QUERY_PHASE`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DaemonPhase { Idle, Arming, Recording, Thinking }

impl DaemonPhase {
    /// Reply code; never 0 (0 means "no answer").
    pub fn code(self) -> usize {
        match self {
            DaemonPhase::Idle => 1,
            DaemonPhase::Arming => 2,
            DaemonPhase::Recording => 3,
            DaemonPhase::Thinking => 4,
        }
    }

    pub fn from_code(code: usize) -> Option<DaemonPhase> {
        Some(match code {
            1 => DaemonPhase::Idle,
            2 => DaemonPhase::Arming,
            3 => DaemonPhase::Recording,
            4 => DaemonPhase::Thinking,
            _ => return None,
        })
    }

    pub fn name(self) -> &'static str {
        match self {
            DaemonPhase::Idle => "idle",
            DaemonPhase::Arming => "arming",
            DaemonPhase::Recording => "recording",
            DaemonPhase::Thinking => "thinking",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_ids_and_wparam() {
        assert_eq!(IpcMsg::Reload.encode(), (WM_OT_RELOAD, 0));
        // Ids an older build may still send keep their numbers (Settings-process hotkey suspend,
        // open Home).
        assert_eq!((WM_OT_SUSPEND_HOTKEYS, WM_OT_OPEN_SETTINGS), (WM_APP + 2, WM_APP + 3));
        assert_eq!(IpcMsg::Toggle.encode().0, WM_APP + 4);
        assert_eq!(IpcMsg::Cancel.encode().0, WM_APP + 5);
        assert_eq!(IpcMsg::RetryLast.encode().0, WM_APP + 6);
        assert_eq!(IpcMsg::Quit.encode().0, WM_APP + 7);
        assert_eq!(IpcMsg::Start.encode(), (WM_OT_START, 0));
        assert_eq!(IpcMsg::Stop.encode(), (WM_OT_STOP, 0));
        assert_eq!((WM_OT_START, WM_OT_STOP, WM_OT_QUERY_PHASE), (WM_APP + 8, WM_APP + 9, WM_APP + 10));
        assert!(WM_OT_LAST < WM_OT_INTERNAL_BASE);
    }

    #[test]
    fn open_page_carries_the_encoded_route() {
        use crate::core::nav::{PickerId, Section};
        assert_eq!(WM_OT_OPEN_PAGE, WM_APP + 11);
        assert_eq!(WM_OT_LAST, WM_OT_OPEN_PAGE, "the lower-integrity message filter covers it");
        let routes = [Route::Home, Route::History, Route::HistoryEntry(7), Route::Dictionary, Route::SettingsIndex, Route::Settings(Section::SpeechToText), Route::Picker(PickerId::Language)];
        for r in routes {
            let (id, w) = IpcMsg::OpenPage(r).encode();
            assert_eq!(id, WM_OT_OPEN_PAGE);
            assert_eq!(Route::decode(w), Some(r), "{r:?}");
        }
        assert_eq!(Route::decode(0), None, "a stray message is not a route");
    }

    #[test]
    fn phase_codes_round_trip_and_zero_is_no_answer() {
        for p in [DaemonPhase::Idle, DaemonPhase::Arming, DaemonPhase::Recording, DaemonPhase::Thinking] {
            assert_ne!(p.code(), 0);
            assert_eq!(DaemonPhase::from_code(p.code()), Some(p));
        }
        assert_eq!(DaemonPhase::from_code(0), None);
        assert_eq!(DaemonPhase::from_code(5), None);
    }
}
