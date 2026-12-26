//! macOS basics every other macOS module builds on: the app's identity, the OS version and running
//! code on the main thread.

use block2::RcBlock;
use objc2::MainThreadMarker;
use objc2_core_foundation::{CFRunLoop, kCFRunLoopCommonModes};
use objc2_foundation::{NSProcessInfo, NSString, NSURL};
use std::cell::Cell;
use std::sync::atomic::{AtomicBool, Ordering};

/// The app's bundle identifier. The privacy grants, the Keychain item, the IPC port and the login
/// agent all hang on it: changing it loses the user's permissions and keys.
pub const BUNDLE_ID: &str = "com.opentalk.OpenTalk";

/// `(major, minor)` of the running macOS.
pub fn os_version() -> (isize, isize) {
    static V: std::sync::OnceLock<(isize, isize)> = std::sync::OnceLock::new();
    *V.get_or_init(|| {
        let v = NSProcessInfo::processInfo().operatingSystemVersion();
        (v.majorVersion, v.minorVersion)
    })
}

pub fn os_at_least(major: isize, minor: isize) -> bool {
    os_version() >= (major, minor)
}

/// Queue `f` on the main thread, in order, from any thread. Unlike the main GCD queue this also runs
/// inside nested loops (menus, tracking), which is what `PostMessage` does on Windows.
pub fn post_main(f: impl FnOnce() + Send + 'static) {
    let cell = Cell::new(Some(f));
    let block = RcBlock::new(move || {
        if let Some(f) = cell.take() {
            f();
        }
    });
    let Some(rl) = CFRunLoop::main() else { return };
    // SAFETY: the closure is `Send` and runs once, on the main thread.
    unsafe { rl.perform_block(kCFRunLoopCommonModes.map(|m| m.as_ref()), Some(&block)) };
    rl.wake_up();
}

static MAIN_LOOP: AtomicBool = AtomicBool::new(false);

/// Whether the daemon's main loop is running (set by the host around `NSApplication::run`).
pub fn set_main_loop_running(on: bool) {
    MAIN_LOOP.store(on, Ordering::Release);
}

/// Run `f` on the main thread and wait for it. Runs it right here when this is the main thread or
/// there is no main loop to hand it to (CLI commands, unit tests).
pub fn on_main<R: Send>(f: impl FnOnce() -> R + Send) -> R {
    if MAIN_LOOP.load(Ordering::Acquire) && MainThreadMarker::new().is_none() {
        dispatch2::run_on_main(move |_| f())
    } else {
        f()
    }
}

/// Open a URL (web page or `x-apple.systempreferences:` pane) in its default handler.
pub fn open_url(url: &str) -> bool {
    NSURL::URLWithString(&NSString::from_str(url)).is_some_and(|u| objc2_app_kit::NSWorkspace::sharedWorkspace().openURL(&u))
}
