//! The two privacy permissions OpenTalk needs on macOS: the microphone, and control of the Mac
//! (Accessibility), which both the global hotkey and pasting depend on.
//!
//! macOS files a permission under the program that is responsible for a process: the app itself when
//! it was opened normally, the terminal (or CI agent) for a binary started from a shell.
use crate::core::mac::{open_url, os_at_least, post_main};
use crate::log_warn;
use std::ffi::{CStr, c_char, c_int, c_void};
use std::ptr::{NonNull, null_mut};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use block2::{DynBlock, RcBlock};
use dispatch2::{DispatchQoS, DispatchQueue, DispatchRetained, DispatchTime, GlobalQueueIdentifier};
use objc2::rc::autoreleasepool;
use objc2::runtime::Bool;
use objc2_application_services::{AXIsProcessTrusted, AXIsProcessTrustedWithOptions};
use objc2_av_foundation::{AVAuthorizationStatus, AVCaptureDevice, AVMediaTypeAudio};
use objc2_core_foundation::{CFBoolean, CFDictionary, CFString, CFType};
use objc2_core_graphics::{
    CGEvent, CGEventTapLocation, CGEventTapOptions, CGEventTapPlacement, CGEventTapProxy, CGEventType,
};
use objc2_foundation::{NSBundle, ns_string};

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

// ---------------------------------------------------------------------------------------------
// Control of the Mac
// ---------------------------------------------------------------------------------------------

/// macOS 27.3 split the permission per app ("Choose Apps").
fn per_app_control() -> bool {
    os_at_least(27, 3)
}

/// `AXIsProcessTrustedWithOptions` with the given options.
fn trusted_with(options: &[(&'static str, &CFType)]) -> bool {
    let keys: Vec<_> = options.iter().map(|(k, _)| CFString::from_static_str(k)).collect();
    let keys: Vec<&CFString> = keys.iter().map(|k| &**k).collect();
    let values: Vec<&CFType> = options.iter().map(|(_, v)| *v).collect();
    let options = CFDictionary::<CFString, CFType>::from_slices(&keys, &values);
    // SAFETY: a CFString-keyed dictionary with the documented value types.
    unsafe { AXIsProcessTrustedWithOptions(Some(options.as_opaque())) }
}

/// macOS 27.3+: may we control the app with this bundle id ("*" = every app)? Never prompts.
fn trusted_for(bundle_id: &str) -> bool {
    trusted_with(&[("AXTrustedCheckOptionTargetBundleIdentifier", CFString::from_str(bundle_id).as_ref())])
}

unsafe extern "C-unwind" fn pass(_: CGEventTapProxy, _: CGEventType, ev: NonNull<CGEvent>, _: *mut c_void) -> *mut CGEvent {
    ev.as_ptr()
}

/// Does the window server let us have an active event tap right now? `AXIsProcessTrusted` alone can
/// keep saying yes for a while after the permission was taken away.
fn may_tap() -> bool {
    // SAFETY: a valid callback without user info; the mask matches only the null event, which is never
    // delivered, so this tap cannot hold up any input.
    let tap = unsafe {
        CGEvent::tap_create(
            CGEventTapLocation::SessionEventTap,
            CGEventTapPlacement::TailAppendEventTap,
            CGEventTapOptions::Default,
            1 << CGEventType::Null.0,
            Some(pass),
            null_mut(),
        )
    };
    tap.inspect(|t| t.invalidate()).is_some()
}

/// `ask_window_server`: also catch a permission that was just taken away (see [`may_tap`]).
fn read_control(ask_window_server: bool) -> Control {
    // SAFETY: no preconditions.
    if !unsafe { AXIsProcessTrusted() } || (ask_window_server && !may_tap()) {
        Control::None
    } else if !per_app_control() || trusted_for("*") {
        Control::Full
    } else {
        // `AXIsProcessTrusted` is true as soon as one app is allowed.
        Control::ChosenAppsOnly
    }
}

/// Live answer, never prompts. Safe on any thread.
pub fn control() -> Control {
    read_control(true)
}

/// macOS 27.3+: whether the app with this bundle id may be controlled (always true for `Full`).
pub fn control_for(bundle_id: &str) -> bool {
    control() == Control::Full || (per_app_control() && trusted_for(bundle_id))
}

/// Ask for control: the system prompt where macOS still shows one, else the right Settings pane.
pub fn request_control() {
    static ASKED: AtomicBool = AtomicBool::new(false);
    // Puts OpenTalk into the list of the pane (27.3+: into "Recently Requested" behind its + button).
    let trusted = trusted_with(&[("AXTrustedCheckOptionPrompt", CFBoolean::new(true).as_ref())]);
    let prompted = !per_app_control() && !ASKED.swap(true, Ordering::Relaxed);
    // The prompt has its own button to the pane; a second one would only pile up.
    if !prompted || trusted {
        open_control_settings();
    }
}

/// Open the pane where control is granted.
pub fn open_control_settings() {
    // One address for every macOS version, whatever the pane is called there.
    open_pane("Privacy_Accessibility");
}

/// What that pane is called on this macOS ("Accessibility", ...), for on-screen instructions.
pub fn control_pane() -> &'static str {
    if per_app_control() {
        "System & App Protection Override"
    } else if os_at_least(27, 0) {
        "Device Control and Data Access"
    } else {
        "Accessibility"
    }
}

fn open_pane(pane: &str) {
    if !open_url(&format!("x-apple.systempreferences:com.apple.preference.security?{pane}")) {
        log_warn!("System Settings did not open at {pane}");
    }
}

// ---------------------------------------------------------------------------------------------
// Microphone
// ---------------------------------------------------------------------------------------------

/// Live answer, never prompts. Safe on any thread.
pub fn mic() -> Mic {
    autoreleasepool(|_| {
        // SAFETY: reading an extern constant.
        let Some(audio) = (unsafe { AVMediaTypeAudio }) else { return Mic::Denied };
        // SAFETY: audio is one of the two media types this accepts.
        match unsafe { AVCaptureDevice::authorizationStatusForMediaType(audio) } {
            AVAuthorizationStatus::Authorized => Mic::Granted,
            AVAuthorizationStatus::NotDetermined => Mic::NotAsked,
            _ => Mic::Denied, // refused, or restricted by a policy
        }
    })
}

/// Show the system microphone prompt if it was never asked; `done(granted)` runs on some thread.
pub fn request_mic(done: impl Fn(bool) + Send + 'static) {
    match mic() {
        Mic::Granted => return done(true),
        Mic::Denied => return done(false),
        Mic::NotAsked => {}
    }
    autoreleasepool(|_| {
        // macOS kills a process that asks without this text, i.e. a binary run outside its bundle.
        if NSBundle::mainBundle().objectForInfoDictionaryKey(ns_string!("NSMicrophoneUsageDescription")).is_none() {
            log_warn!("not asking for the microphone: this is not the OpenTalk app bundle");
            return done(false);
        }
        // SAFETY: reading an extern constant.
        let Some(audio) = (unsafe { AVMediaTypeAudio }) else { return done(false) };
        let block = RcBlock::new(move |granted: Bool| done(granted.as_bool()));
        // SAFETY: audio is an accepted media type; the block is `Send` and is copied by the callee.
        unsafe { AVCaptureDevice::requestAccessForMediaType_completionHandler(audio, &block) };
    });
}

pub fn open_mic_settings() {
    open_pane("Privacy_Microphone");
}

// ---------------------------------------------------------------------------------------------
// Changes
// ---------------------------------------------------------------------------------------------

unsafe extern "C" {
    fn notify_register_dispatch(name: *const c_char, token: *mut c_int, queue: &DispatchQueue, handler: &DynBlock<dyn Fn(c_int)>) -> u32;
    fn notify_cancel(token: c_int) -> u32;
}

/// Posted by the privacy daemon after any change for any app. Undocumented, so [`watch`] also polls.
const PRIVACY_CHANGED: &CStr = c"com.apple.tcc.access.changed";
/// The window server may learn of a change a moment after the notification: look twice.
const SETTLE: Duration = Duration::from_millis(500);
/// Pace of the look for a missing permission, which costs next to nothing.
const POLL: Duration = Duration::from_secs(2);

fn queue() -> DispatchRetained<DispatchQueue> {
    DispatchQueue::global_queue(GlobalQueueIdentifier::QualityOfService(DispatchQoS::UserInteractive))
}

fn later(delay: Duration, f: impl FnOnce() + Send + 'static) {
    if let Ok(at) = DispatchTime::try_from(delay) {
        let _ = queue().after(at, f);
    }
}

/// Keeps an [`on_privacy_change`] registration alive.
pub struct PrivacyWatch(c_int);

impl Drop for PrivacyWatch {
    fn drop(&mut self) {
        // SAFETY: the token of a successful registration, cancelled once.
        unsafe { notify_cancel(self.0) };
    }
}

/// Call `f` on a background thread right after any privacy setting changed and again a moment later.
pub fn on_privacy_change(f: impl Fn() + Send + Sync + 'static) -> Option<PrivacyWatch> {
    on_notification(PRIVACY_CHANGED, f)
}

fn on_notification(name: &CStr, f: impl Fn() + Send + Sync + 'static) -> Option<PrivacyWatch> {
    let f = Arc::new(f);
    let handler = RcBlock::new(move |_token: c_int| {
        f();
        let f = f.clone();
        later(SETTLE, move || f());
    });
    let mut token = 0;
    // SAFETY: valid name, token slot and queue; libnotify copies the block, which is `Send + Sync`.
    let status = unsafe { notify_register_dispatch(name.as_ptr(), &mut token, &queue(), &handler) };
    if status != 0 {
        log_warn!("cannot listen for privacy changes (notify status {status})");
        return None;
    }
    Some(PrivacyWatch(token))
}

struct Watch {
    on_change: fn(),
    last: (Control, Mic),
    /// A poll is scheduled.
    polling: bool,
}

static WATCH: Mutex<Option<Watch>> = Mutex::new(None);

fn lock_watch() -> MutexGuard<'static, Option<Watch>> {
    WATCH.lock().unwrap_or_else(|p| p.into_inner())
}

/// Call `on_change` on the main thread whenever either permission may have changed. Polls while one
/// is missing, and listens for the system's change notification. Call once, from the main thread.
pub fn watch(on_change: fn()) {
    let last = (control(), mic());
    *lock_watch() = Some(Watch { on_change, last, polling: false });
    // Lives as long as the process.
    std::mem::forget(on_privacy_change(|| post_main(|| recheck(true))));
    poll_while_missing();
}

/// Main thread: compare with the last known state and report a difference.
fn recheck(notified: bool) {
    let Some(last) = lock_watch().as_ref().map(|w| w.last) else { return };
    // A poll for a missing microphone need not ask the window server about control each time.
    settle((read_control(notified || last.0 == Control::None), mic()));
}

fn settle(now: (Control, Mic)) {
    let changed = match lock_watch().as_mut() {
        Some(w) if w.last != now => {
            w.last = now;
            Some(w.on_change)
        }
        _ => None,
    };
    poll_while_missing();
    if let Some(on_change) = changed {
        on_change();
    }
}

fn poll_while_missing() {
    let mut watch = lock_watch();
    let Some(w) = watch.as_mut() else { return };
    if w.polling || w.last == (Control::Full, Mic::Granted) {
        return;
    }
    w.polling = true;
    later(POLL, || {
        post_main(|| {
            if let Some(w) = lock_watch().as_mut() {
                w.polling = false;
            }
            recheck(false);
        })
    });
}

/// The hotkey tap was refused and has been taken down. Record control as missing even if the change
/// was too short to be seen here, so that its return is reported and the hotkey is started again.
pub fn control_lost() {
    post_main(|| settle((Control::None, mic())));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn asking_never_kills_or_blocks_a_process_without_a_bundle() {
        let (tx, rx) = std::sync::mpsc::channel();
        let before = mic();
        request_mic(move |ok| {
            let _ = tx.send(ok);
        });
        assert_eq!(rx.recv_timeout(Duration::from_secs(5)), Ok(before == Mic::Granted));
        assert_eq!(mic(), before, "asking from a test must not have changed the state");
    }

    #[test]
    fn the_pane_name_matches_the_system() {
        let want = match crate::core::mac::os_version() {
            v if v >= (27, 3) => "System & App Protection Override",
            v if v >= (27, 0) => "Device Control and Data Access",
            _ => "Accessibility",
        };
        assert_eq!(control_pane(), want);
    }

    #[test]
    fn the_answers_agree_with_each_other() {
        if control() == Control::Full {
            assert!(control_for("com.apple.TextEdit"));
            assert_eq!(read_control(false), Control::Full);
        } else if !per_app_control() {
            assert_eq!(control(), Control::None, "there is nothing in between before 27.3");
            assert!(!control_for("com.apple.TextEdit"));
        }
    }

    /// The listener is really registered (tested under a name of our own): it runs twice.
    #[test]
    fn a_notification_is_seen_and_seen_again() {
        const NAME: &CStr = c"com.opentalk.test.privacy";
        unsafe extern "C" {
            fn notify_post(name: *const c_char) -> u32;
        }
        let (tx, rx) = std::sync::mpsc::channel();
        let watch = on_notification(NAME, move || {
            let _ = tx.send(());
        })
        .expect("registers");
        // SAFETY: a valid name.
        assert_eq!(unsafe { notify_post(NAME.as_ptr()) }, 0);
        for n in 1..=2 {
            rx.recv_timeout(Duration::from_secs(5)).unwrap_or_else(|e| panic!("call {n}: {e}"));
        }
        drop(watch);
    }

    #[test]
    #[ignore = "desktop: needs the control and microphone permissions"]
    fn desktop_permissions_are_granted_to_the_test_run() {
        assert_eq!(control(), Control::Full);
        assert_eq!(mic(), Mic::Granted);
    }
}
