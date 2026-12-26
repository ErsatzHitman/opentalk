//! Paste into the focused app (macOS): which app is in front, getting back to it, and the pieces the
//! shared paste (`paste/flow.rs`) needs. The clipboard is `paste/board_mac.rs`, the keyboard
//! `paste/keys_mac.rs`.
//!
//! What macOS makes different from Windows:
//! - The text goes on the clipboard as a promise, so we see when an app reads it. The user's clipboard
//!   comes back only after that, however slow the app is; and when nobody reads it, there was no text
//!   field and the text stays on the clipboard.
//! - Sending keys needs the user's permission. Without it the text is left on the clipboard.
//! - An app is a target, not a window: `Target::hwnd` is its process id, `class_name` its bundle id,
//!   `exe_path` the `.app` folder and `exe_name` that folder's name.
#[path = "paste/board_mac.rs"]
mod board;
#[cfg(test)]
#[path = "paste/desktop_mac.rs"]
mod desktop;
#[path = "paste/flow.rs"]
mod flow;
#[path = "paste/keys_mac.rs"]
mod keys;

use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

use objc2::rc::{Retained, autoreleasepool};
use objc2::MainThreadMarker;
use objc2_app_kit::{NSApplication, NSApplicationActivationOptions, NSRunningApplication, NSWorkspace, NSWorkspaceOpenConfiguration};

use super::focus;
use super::mac::permissions::{self, Control};
use crate::core::mac::{on_main, os_at_least};

pub use super::paste_types::*;
pub use board::{copy_text as copy_to_clipboard, flush_promise, read_text as read_clipboard_text};
#[allow(unused_imports)] // `paste_text` is for callers without a cancel flag
pub use flow::{discard_clipboard_snapshot, paste_text, paste_text_cancellable, prepare_clipboard_snapshot};
#[allow(unused_imports)] // for the event tap; the paste refreshes the layout itself
pub use keys::{PASTE_EXTRA_INFO, refresh_v_key};

use board::Snapshot;
use flow::{ClipRead, ClipSource, PasteEnv, SEND_FAILED_REASON, SendError};

/// Terminals (bundle ids): they take text whatever Accessibility says about them.
const TERMINALS: &[&str] = &[
    "com.apple.Terminal",
    "com.googlecode.iterm2",
    "com.mitchellh.ghostty",
    "net.kovidgoyal.kitty",
    "org.alacritty",
    "io.alacritty",
    "com.github.wez.wezterm",
    "dev.warp.Warp-Stable",
    "co.zeit.hyper",
    "com.termius-dmg.mac",
    "com.termius.mac",
    "org.tabby",
    "com.raphaelamorim.rio",
    "dev.commandline.waveterm",
];

/// Apps that pass the keyboard on to another system and follow every single key.
const REMOTE_DESKTOPS: &[&str] = &[
    "com.microsoft.rdc.macos",
    "com.apple.ScreenSharing",
    "com.teamviewer.TeamViewer",
    "com.philandro.anydesk",
    "com.carriez.rustdesk",
    "com.p5sys.jump.mac.viewer",
    "com.citrix.receiver.icaviewer.mac",
    "com.omnissa.horizon.client.mac",
    "com.vmware.horizon",
    "com.vmware.fusion",
    "com.parallels.desktop.console",
    "com.utmapp.UTM",
    "org.virtualbox.app.VirtualBoxVM",
];

/// Terminal emulators, by bundle id. All of them paste with Cmd+V.
pub fn is_terminal(bundle_id: &str) -> bool {
    TERMINALS.iter().any(|t| t.eq_ignore_ascii_case(bundle_id))
}

pub(crate) fn file_name(path: &str) -> &str {
    path.rsplit('/').next().unwrap_or(path)
}

// ---------------------------------------------------------------------------------------------
// The app in front
// ---------------------------------------------------------------------------------------------

/// Describe a running app as a paste target. `None` while macOS has no process id for it.
pub(crate) fn describe(app: &NSRunningApplication) -> Option<Target> {
    let pid = u32::try_from(app.processIdentifier()).ok().filter(|p| *p != 0)?;
    // a program without a bundle is known by its executable
    let url = app.bundleURL().or_else(|| app.executableURL());
    let exe_path = url.and_then(|u| u.path()).map(|p| p.to_string()).unwrap_or_default();
    let class_name = app.bundleIdentifier().map(|b| b.to_string()).unwrap_or_default();
    Some(Target {
        hwnd: pid as isize,
        pid,
        // the user reads this in the history when the app is gone, so it keeps its capitals
        exe_name: file_name(&exe_path).to_owned(),
        exe_path,
        is_terminal: is_terminal(&class_name),
        class_name,
        // asked when pasting (see `blocked`): the user can change it at any time
        elevated: false,
    })
}

fn front_app() -> Option<Retained<NSRunningApplication>> {
    NSWorkspace::sharedWorkspace().frontmostApplication()
}

/// The app in front. Floating panels (the pill, Spotlight, Raycast) do not count.
pub fn capture_foreground() -> Option<Target> {
    autoreleasepool(|_| describe(&*front_app()?))
}

fn front_pid() -> Option<libc::pid_t> {
    autoreleasepool(|_| front_app().map(|a| a.processIdentifier()))
}

fn wait_front(pid: libc::pid_t, limit: Duration) -> bool {
    let deadline = Instant::now() + limit;
    loop {
        if front_pid() == Some(pid) {
            return true;
        }
        if Instant::now() >= deadline {
            return false;
        }
        thread::sleep(Duration::from_millis(10));
    }
}

/// Bring the target's app back to the front if another one is there. Returns whether it is. Worker
/// threads only: macOS updates "the app in front" from the main loop.
fn ensure_foreground(target: &Target) -> bool {
    // Our popup has the keyboard without being the app in front: hand it back first.
    if on_main(crate::daemon::tray::close_popup) {
        thread::sleep(Duration::from_millis(50));
    }
    let pid = target.pid as libc::pid_t;
    if pid == 0 || front_pid() == Some(pid) {
        return true;
    }
    autoreleasepool(|_| {
        let Some(app) = NSRunningApplication::runningApplicationWithProcessIdentifier(pid).filter(|a| !a.isTerminated()) else {
            return false;
        };
        if app.isHidden() {
            app.unhide();
        }
        // macOS 14+: only the active app can give the front away, should that be us.
        if os_at_least(14, 0) {
            on_main(|| {
                if let Some(mtm) = MainThreadMarker::new() {
                    NSApplication::sharedApplication(mtm).yieldActivationToApplication(&app);
                }
            });
        }
        app.activateWithOptions(NSApplicationActivationOptions::empty());
        if wait_front(pid, Duration::from_millis(100)) {
            return true;
        }
        focus::set_frontmost(pid);
        if wait_front(pid, Duration::from_millis(200)) {
            return true;
        }
        // The last resort, as if the app was opened again: that may open a new window in it.
        if let Some(url) = app.bundleURL() {
            let how = NSWorkspaceOpenConfiguration::configuration();
            how.setActivates(true);
            how.setAddsToRecentItems(false);
            NSWorkspace::sharedWorkspace().openApplicationAtURL_configuration_completionHandler(&url, &how, None);
        }
        wait_front(pid, Duration::from_millis(500))
    })
}

// ---------------------------------------------------------------------------------------------
// Paste
// ---------------------------------------------------------------------------------------------

/// Chromium 155 and 156 lose a synthetic Cmd+V in a race with their own clipboard check (fixed in
/// 157). Told by the browser framework in the bundle, so that all Chromium browsers are covered and
/// Electron apps, which are not affected, are left out.
fn loses_paste(bundle: &str) -> bool {
    let Ok(frameworks) = std::fs::read_dir(Path::new(bundle).join("Contents/Frameworks")) else { return false };
    frameworks
        .flatten()
        .filter(|f| f.file_name().to_string_lossy().ends_with(" Framework.framework"))
        .filter_map(|f| std::fs::read_dir(f.path().join("Versions")).ok())
        .flat_map(|versions| versions.flatten())
        .any(|v| {
            let v = v.file_name();
            let v = v.to_string_lossy();
            v.split('.').count() == 4 && matches!(v.split('.').next(), Some("155" | "156"))
        })
}

/// How long an app may take to read the text after Cmd+V before we say there was no text field, and
/// how long when it is visibly busy.
const READ_LIMIT: Duration = Duration::from_millis(1000);
const BUSY_READ_LIMIT: Duration = Duration::from_millis(3000);

struct SystemPaste;

impl PasteEnv for SystemPaste {
    fn capture_foreground(&self) -> Option<Target> {
        capture_foreground()
    }
    fn blocked(&self, target: Option<&Target>) -> Option<String> {
        match permissions::control() {
            Control::Full => None,
            Control::None => Some(format!("Text copied \u{2014} turn on {} for OpenTalk", permissions::control_pane())),
            Control::ChosenAppsOnly => target
                .filter(|t| !t.class_name.is_empty() && !permissions::control_for(&t.class_name))
                .map(|_| "Text copied \u{2014} macOS does not let OpenTalk paste into this app".to_owned()),
        }
    }
    fn write_text(&self, text: &str) -> bool {
        board::promise_text(text)
    }
    fn keep_text(&self) {
        board::keep_text();
    }
    fn sequence(&self) -> u32 {
        // our own write, not whatever may have been copied right after it
        board::current().map_or_else(board::sequence, |(seq, _)| seq)
    }
    fn modifiers_held(&self) -> bool {
        keys::modifiers_held()
    }
    fn ensure_foreground(&self, target: &Target) -> bool {
        ensure_foreground(target)
    }
    fn takes_text(&self) -> Option<bool> {
        focus::text_input_focused()
    }
    fn send_paste(&self, target: Option<&Target>) -> Result<(), SendError> {
        on_main(refresh_v_key);
        if let Some((_, receipt)) = board::current() {
            receipt.note_sent();
        }
        let whole = target.is_some_and(|t| REMOTE_DESKTOPS.iter().any(|r| r.eq_ignore_ascii_case(&t.class_name)));
        if keys::send_paste(whole) { Ok(()) } else { Err(SendError(SEND_FAILED_REASON)) }
    }
    fn delivered(&self) -> Option<Duration> {
        // no promise: the app is quitting and already settled the clipboard (`flush_promise`)
        let Some((seq, receipt)) = board::current() else { return Some(Duration::ZERO) };
        let read = receipt.wait(READ_LIMIT).or_else(|| {
            let busy = front_pid().is_some_and(|p| !focus::answers(p));
            busy.then(|| receipt.wait(BUSY_READ_LIMIT)).flatten()
        });
        // Somebody replaced the clipboard under the paste (a tool that strips formatting): nothing can
        // be told any more, and there is nothing of ours to restore over.
        read.or_else(|| (board::sequence() != seq).then_some(Duration::ZERO))
    }
    fn types_instead(&self, target: Option<&Target>, text: &str, restore_clipboard: bool) -> bool {
        let pasting_fails = || target.is_some_and(|t| loses_paste(&t.exe_path)) || (restore_clipboard && !board::can_back_up());
        if !keys::typeable(text) || !pasting_fails() {
            return false;
        }
        on_main(refresh_v_key);
        !keys::input_method_active()
    }
    fn backup_denied(&self) -> bool {
        !board::can_back_up()
    }
    fn type_text(&self, target: Option<&Target>, text: &str) -> Result<(), SendError> {
        let pid = target.map(|t| t.pid as libc::pid_t).or_else(front_pid);
        if pid.is_some_and(|p| keys::type_text(p, text)) { Ok(()) } else { Err(SendError(SEND_FAILED_REASON)) }
    }
    fn restore_if_unchanged(&self, snap: &Snapshot, expected: u32) -> bool {
        board::restore(snap, Some(expected))
    }
}

struct SystemClip;

impl ClipSource for SystemClip {
    fn sequence(&self) -> u32 {
        board::sequence()
    }
    fn snapshot(&self, keep_cap: usize) -> Option<(ClipRead, u32)> {
        board::snapshot(keep_cap)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terminals_are_known_by_bundle_id() {
        for id in TERMINALS {
            assert!(is_terminal(id), "{id}");
        }
        assert!(is_terminal("com.apple.terminal"));
        for id in ["", "com.apple.TextEdit", "com.microsoft.VSCode", "com.apple.TerminalX"] {
            assert!(!is_terminal(id), "{id}");
        }
    }

    #[test]
    fn a_running_app_is_described_by_its_bundle() {
        // this test process has no bundle: it is known by its executable
        let us = describe(&NSRunningApplication::currentApplication());
        if let Some(t) = us {
            assert_eq!((t.pid, t.hwnd), (std::process::id(), std::process::id() as isize));
            assert_eq!(t.exe_name, file_name(&t.exe_path));
            assert!(!t.is_terminal && !t.elevated);
        }
        // the Finder always runs in a user session
        let id = objc2_foundation::NSString::from_str("com.apple.finder");
        let finder = NSRunningApplication::runningApplicationsWithBundleIdentifier(&id).firstObject().expect("the Finder runs");
        let t = describe(&finder).expect("target");
        assert_eq!((t.class_name.as_str(), t.exe_name.as_str()), ("com.apple.finder", "Finder.app"));
        assert_eq!(t.exe_path, "/System/Library/CoreServices/Finder.app");
        assert!(t.pid != 0);
    }

    #[test]
    fn file_names() {
        assert_eq!(file_name("/Applications/Visual Studio Code.app"), "Visual Studio Code.app");
        assert_eq!(file_name("tool"), "tool");
    }

    /// Only the two broken Chromium releases, and only where the framework carries its version.
    #[test]
    fn browsers_that_lose_a_paste_are_told_by_their_framework() {
        let dir = std::env::temp_dir().join(format!("opentalk-chromium-{}", std::process::id()));
        let app = |name: &str, framework: &str, version: &str| {
            let app = dir.join(name);
            std::fs::create_dir_all(app.join("Contents/Frameworks").join(framework).join("Versions").join(version)).unwrap();
            app.to_string_lossy().into_owned()
        };
        assert!(loses_paste(&app("a.app", "Google Chrome Framework.framework", "155.0.7780.81")));
        assert!(loses_paste(&app("b.app", "Brave Browser Framework.framework", "156.1.90.2")));
        assert!(!loses_paste(&app("c.app", "Google Chrome Framework.framework", "157.0.7900.1")));
        assert!(!loses_paste(&app("d.app", "Electron Framework.framework", "A")));
        assert!(!loses_paste(&app("e.app", "Sparkle.framework", "155.0.0.0")));
        assert!(!loses_paste("/no/such.app") && !loses_paste(""));
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
