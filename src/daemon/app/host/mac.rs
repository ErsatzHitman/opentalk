//! AppKit shell of the host. There is no hidden window: a queue served by the main run loop takes the
//! place of its messages, an `NSApplication` without a Dock icon runs that loop, and the system's
//! notifications are turned into messages of the same queue. The window handle the shared code passes
//! around is just [`DAEMON`].
//!
//! The queue, the timers and the IPC port all run in the common modes, so an open menu does not hold
//! them up, as a Win32 menu loop does not either.
use std::cell::{Cell, RefCell};
use std::collections::{HashMap, VecDeque};
use std::ffi::c_void;
use std::sync::{Mutex, MutexGuard, OnceLock};

use block2::RcBlock;
use dispatch2::{DispatchObject, DispatchQueue, DispatchRetained, DispatchSource, GlobalQueueIdentifier};
use objc2::rc::{Retained, autoreleasepool};
use objc2::runtime::{AnyObject, NSObject, NSObjectProtocol, ProtocolObject, Sel};
use objc2::{MainThreadMarker, MainThreadOnly, define_class, msg_send, sel};
use objc2_app_kit::{
    NSApplication, NSApplicationActivationPolicy, NSApplicationDelegate, NSApplicationDidChangeScreenParametersNotification,
    NSApplicationTerminateReply, NSEvent, NSEventModifierFlags, NSEventType, NSMenu, NSMenuDidBeginTrackingNotification,
    NSMenuDidEndTrackingNotification, NSMenuItem, NSWorkspace,
    NSWorkspaceAccessibilityDisplayOptionsDidChangeNotification, NSWorkspaceDidWakeNotification,
    NSWorkspaceSessionDidBecomeActiveNotification, NSWorkspaceSessionDidResignActiveNotification,
};
use objc2_core_foundation::{CFRetained, CFRunLoop, CFRunLoopSource, CFRunLoopSourceContext, kCFRunLoopCommonModes};
use objc2_foundation::{
    NSActivityOptions, NSDistributedNotificationCenter, NSNotification, NSNotificationCenter, NSNotificationSuspensionBehavior,
    NSPoint, NSProcessInfo, NSRunLoop, NSRunLoopCommonModes, NSString, NSTimer,
};

use super::{App, on_message, pill_options, query_phase, with_app};
use crate::core::config::Config;
use crate::core::ipc::{self, SingleInstanceGuard};
use crate::core::nav::Route;
use crate::core::{mac, secrets};
use crate::daemon::mac::permissions::{self, Control, Mic};
use crate::daemon::{audio, hotkey, muteaudio, tray};
use crate::{log_err, log_info};

/// Stands in for the daemon window's handle.
const DAEMON: isize = 1;

// The system's events as messages of the daemon.
const WM_TIMER: u32 = ipc::WM_OT_INTERNAL_BASE + 0x60;
const WM_WAKE: u32 = WM_TIMER + 1;
const WM_LOCK: u32 = WM_TIMER + 2;
const WM_UNLOCK: u32 = WM_TIMER + 3;
/// Light / dark, or Reduce Transparency / Reduce Motion / Increase Contrast.
const WM_APPEARANCE: u32 = WM_TIMER + 4;
const WM_SCREENS: u32 = WM_TIMER + 5;
const WM_KEYBOARD_LAYOUT: u32 = WM_TIMER + 6;
/// The microphone or control permission may have changed.
const WM_PERMISSIONS: u32 = WM_TIMER + 7;
/// The user answered the keychain's question about our key.
const WM_KEYCHAIN: u32 = WM_TIMER + 8;

/// Try again to start the hotkey, which macOS can refuse for some seconds after the permission.
const TIMER_TAP: usize = 0x100;
const TAP_RETRY_MS: u32 = 5000;
const TAP_RETRIES: u32 = 12;
/// Ask the application to stop until it does.
const TIMER_QUIT: usize = 0x101;

/// The hotkey to use when the configured one is unusable. F8 is a media key on a Mac keyboard.
pub fn fallback_hotkey() -> String {
    Config::default().hotkey
}

/// Run a callback of the system: with an autorelease pool of its own (AppKit only drains one per
/// user event, and most of ours come without any), and never letting a panic unwind into AppKit.
fn guarded(f: impl FnOnce()) {
    if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| autoreleasepool(|_| f()))).is_err() {
        log_err!("panic in a system callback (recovered)");
    }
}

fn main_thread() -> MainThreadMarker {
    MainThreadMarker::new().expect("the daemon runs on the main thread")
}

// ---- the message queue ----------------------------------------------------------------------

struct Message {
    msg: u32,
    wparam: usize,
    lparam: isize,
}

static QUEUE: Mutex<VecDeque<Message>> = Mutex::new(VecDeque::new());

/// Room for every message that can reasonably be waiting, so a post does not allocate.
const QUEUE_ROOM: usize = 256;

fn queue() -> MutexGuard<'static, VecDeque<Message>> {
    QUEUE.lock().unwrap_or_else(|e| e.into_inner())
}

/// The run loop source that serves [`QUEUE`], and the main run loop to wake.
struct Waker {
    source: CFRetained<CFRunLoopSource>,
    run_loop: CFRetained<CFRunLoop>,
}

// SAFETY: signalling a source and waking a run loop, all this is used for, are thread-safe calls.
unsafe impl Send for Waker {}
// SAFETY: as above.
unsafe impl Sync for Waker {}

static WAKER: OnceLock<Waker> = OnceLock::new();

fn wake() {
    if let Some(w) = WAKER.get() {
        w.source.signal();
        w.run_loop.wake_up();
    }
}

/// `PostMessage`: queue a message for the daemon, from any thread, in order. The lock is held for one
/// push, so the hotkey tap may call this.
pub fn post_message(_hwnd: isize, msg: u32, wparam: usize, lparam: isize) {
    queue().push_back(Message { msg, wparam, lparam });
    wake();
}

/// Post `msg` to the daemon from any thread.
pub fn post(hwnd: isize, msg: u32, wparam: usize) {
    post_message(hwnd, msg, wparam, 0);
}

/// Handle one queued message. The rest is signalled before that, not after: a handler that opens a
/// menu or a dialog runs a nested loop, which must keep serving the queue.
unsafe extern "C-unwind" fn serve_queue(_info: *mut c_void) {
    let (next, more) = {
        let mut q = queue();
        (q.pop_front(), !q.is_empty())
    };
    if more {
        wake();
    }
    if let Some(m) = next {
        guarded(|| {
            on_message(DAEMON, m.msg, m.wparam, m.lparam);
        });
    }
}

fn open_queue() -> Result<(), String> {
    let mut context = CFRunLoopSourceContext {
        version: 0,
        info: std::ptr::null_mut(),
        retain: None,
        release: None,
        copyDescription: None,
        equal: None,
        hash: None,
        schedule: None,
        cancel: None,
        perform: Some(serve_queue),
    };
    // SAFETY: a version 0 context that is copied by the call; the callback needs no info.
    let source = unsafe { CFRunLoopSource::new(None, 0, &mut context) }.ok_or("CFRunLoopSourceCreate failed")?;
    let run_loop = CFRunLoop::main().ok_or("no main run loop")?;
    // SAFETY: an immutable constant.
    run_loop.add_source(Some(&source), unsafe { kCFRunLoopCommonModes });
    queue().reserve(QUEUE_ROOM);
    let _ = WAKER.set(Waker { source, run_loop });
    wake(); // for what was posted before
    Ok(())
}

// ---- timers ---------------------------------------------------------------------------------

thread_local! {
    static TIMERS: RefCell<HashMap<usize, Retained<NSTimer>>> = RefCell::default();
}

/// Repeating timer; replaces an existing timer with the same id. Main thread.
pub fn set_timer(hwnd: isize, id: usize, ms: u32) {
    kill_timer(hwnd, id);
    let fire = RcBlock::new(move |_| {
        guarded(|| {
            on_message(DAEMON, WM_TIMER, id, 0);
        })
    });
    // SAFETY: the block captures only a number and runs on this (the main) thread, whose run loop
    // the timer is added to.
    let timer = unsafe {
        let t = NSTimer::timerWithTimeInterval_repeats_block(f64::from(ms) / 1000.0, true, &fire);
        NSRunLoop::mainRunLoop().addTimer_forMode(&t, NSRunLoopCommonModes);
        t
    };
    TIMERS.with_borrow_mut(|t| t.insert(id, timer));
}

pub fn kill_timer(_hwnd: isize, id: usize) {
    if let Some(t) = TIMERS.with_borrow_mut(|t| t.remove(&id)) {
        t.invalidate();
    }
}

// ---- the application object ------------------------------------------------------------------

define_class!(
    // SAFETY: NSObject has no subclassing requirements, and the class has no `Drop`.
    #[unsafe(super(NSObject))]
    #[thread_kind = MainThreadOnly]
    #[name = "OpenTalkAppDelegate"]
    struct Delegate;

    // SAFETY: NSObjectProtocol has no safety requirements.
    unsafe impl NSObjectProtocol for Delegate {}

    // SAFETY: the methods have the signatures of the protocol.
    unsafe impl NSApplicationDelegate for Delegate {
        /// The app was opened again (Finder, Dock, Spotlight, `open`) while it runs: macOS starts no
        /// second process then. Same as a second launch on Windows.
        #[unsafe(method(applicationShouldHandleReopen:hasVisibleWindows:))]
        fn reopen(&self, _app: &NSApplication, _visible: bool) -> bool {
            post(DAEMON, ipc::WM_OT_OPEN_PAGE, Route::Home.encode());
            false
        }

        /// Log out, restart, shut down, or Cmd+Q. AppKit ends the process as soon as this returns, so
        /// everything the user would miss is put back here.
        #[unsafe(method(applicationShouldTerminate:))]
        fn should_terminate(&self, _app: &NSApplication) -> NSApplicationTerminateReply {
            guarded(end_now);
            NSApplicationTerminateReply::TerminateNow
        }

        #[unsafe(method(applicationSupportsSecureRestorableState:))]
        fn secure_state(&self, _app: &NSApplication) -> bool {
            true
        }
    }

    impl Delegate {
        #[unsafe(method(onSystem:))]
        fn on_system(&self, n: &NSNotification) {
            if let Some(msg) = system_message(&n.name().to_string()) {
                post(DAEMON, msg, 0);
            }
        }

        /// A menu of ours opened or closed: Quit has to close it.
        #[unsafe(method(onMenu:))]
        fn on_menu(&self, n: &NSNotification) {
            // SAFETY: an immutable constant.
            let opened = &*n.name() == unsafe { NSMenuDidBeginTrackingNotification };
            OPEN_MENU.set(if opened { n.object().and_then(|o| o.downcast::<NSMenu>().ok()) } else { None });
        }
    }
);

impl Delegate {
    fn new(mtm: MainThreadMarker) -> Retained<Self> {
        // SAFETY: `init` of NSObject.
        unsafe { msg_send![Self::alloc(mtm), init] }
    }
}

/// The message for a notification of the system.
fn system_message(name: &str) -> Option<u32> {
    Some(match name {
        "NSWorkspaceDidWakeNotification" => WM_WAKE,
        // Another user's session came to the front, or this one was locked.
        "com.apple.screenIsLocked" | "NSWorkspaceSessionDidResignActiveNotification" => WM_LOCK,
        "com.apple.screenIsUnlocked" | "NSWorkspaceSessionDidBecomeActiveNotification" => WM_UNLOCK,
        "AppleInterfaceThemeChangedNotification" | "NSWorkspaceAccessibilityDisplayOptionsDidChangeNotification" => WM_APPEARANCE,
        "NSApplicationDidChangeScreenParametersNotification" => WM_SCREENS,
        "com.apple.Carbon.TISNotifySelectedKeyboardInputSourceChanged" => WM_KEYBOARD_LAYOUT,
        _ => return None,
    })
}

/// Notifications macOS sends to every process, by name.
const DISTRIBUTED: [&str; 4] = [
    "com.apple.screenIsLocked",
    "com.apple.screenIsUnlocked",
    "AppleInterfaceThemeChangedNotification",
    "com.apple.Carbon.TISNotifySelectedKeyboardInputSourceChanged",
];

fn observe(delegate: &Delegate) {
    let observer: &AnyObject = delegate;
    let workspace = NSWorkspace::sharedWorkspace().notificationCenter();
    // SAFETY: the observer implements both selectors for one notification argument and is removed
    // in `destroy_window` before it goes away; the names are immutable constants.
    unsafe {
        for name in [
            NSWorkspaceDidWakeNotification,
            NSWorkspaceSessionDidResignActiveNotification,
            NSWorkspaceSessionDidBecomeActiveNotification,
            NSWorkspaceAccessibilityDisplayOptionsDidChangeNotification,
        ] {
            workspace.addObserver_selector_name_object(observer, sel!(onSystem:), Some(name), None);
        }
        NSNotificationCenter::defaultCenter().addObserver_selector_name_object(
            observer,
            sel!(onSystem:),
            Some(NSApplicationDidChangeScreenParametersNotification),
            None,
        );
        for name in [NSMenuDidBeginTrackingNotification, NSMenuDidEndTrackingNotification] {
            NSNotificationCenter::defaultCenter().addObserver_selector_name_object(observer, sel!(onMenu:), Some(name), None);
        }
        let everyone = NSDistributedNotificationCenter::defaultCenter();
        for name in DISTRIBUTED {
            // Not "drop while the app is inactive", the default: this app is never active.
            everyone.addObserver_selector_name_object_suspensionBehavior(
                observer,
                sel!(onSystem:),
                Some(&NSString::from_str(name)),
                None,
                NSNotificationSuspensionBehavior::DeliverImmediately,
            );
        }
    }
}

/// The menu bar of an app without a menu bar: nobody sees it, but macOS looks up Cmd+C, Cmd+V and
/// the like in it before a text field hears of them.
fn main_menu(mtm: MainThreadMarker) -> Retained<NSMenu> {
    type Item = (&'static str, Sel, &'static str);
    let app: [Item; 1] = [("Quit OpenTalk", sel!(terminate:), "q")];
    let edit: [Item; 6] = [
        ("Undo", sel!(undo:), "z"),
        ("Redo", sel!(redo:), "Z"),
        ("Cut", sel!(cut:), "x"),
        ("Copy", sel!(copy:), "c"),
        ("Paste", sel!(paste:), "v"),
        ("Select All", sel!(selectAll:), "a"),
    ];
    let bar = NSMenu::new(mtm);
    // The first menu is the app's own, whatever it is called.
    for (title, items) in [("OpenTalk", &app[..]), ("Edit", &edit[..])] {
        let title = NSString::from_str(title);
        let menu = NSMenu::initWithTitle(NSMenu::alloc(mtm), &title);
        for (name, action, key) in items {
            // SAFETY: standard actions that take the sender.
            let item = unsafe {
                NSMenuItem::initWithTitle_action_keyEquivalent(NSMenuItem::alloc(mtm), &NSString::from_str(name), Some(*action), &NSString::from_str(key))
            };
            menu.addItem(&item);
        }
        // SAFETY: no action.
        let holder = unsafe { NSMenuItem::initWithTitle_action_keyEquivalent(NSMenuItem::alloc(mtm), &title, None, &NSString::new()) };
        holder.setSubmenu(Some(&menu));
        bar.addItem(&holder);
    }
    bar
}

/// What must live as long as the main loop.
struct Shell {
    delegate: Retained<Delegate>,
    /// Without it macOS naps an app that has no window: late timers, a late hotkey. The Mac itself
    /// may still go to sleep.
    _awake: Retained<ProtocolObject<dyn NSObjectProtocol>>,
    _signals: [DispatchRetained<DispatchSource>; 2],
}

thread_local! {
    static SHELL: RefCell<Option<Shell>> = const { RefCell::new(None) };
    static OPEN_MENU: Cell<Option<Retained<NSMenu>>> = const { Cell::new(None) };
    static QUIT: Cell<bool> = const { Cell::new(false) };
    /// The permissions as last acted upon.
    static PERMISSIONS: Cell<(Control, Mic)> = const { Cell::new((Control::None, Mic::NotAsked)) };
    static TAP_TRIES: Cell<u32> = const { Cell::new(0) };
}

/// Process-wide setup before the first window.
pub fn init_process() {
    // LSUIElement says the same in the app bundle; this also covers the bare executable.
    NSApplication::sharedApplication(main_thread()).setActivationPolicy(NSApplicationActivationPolicy::Accessory);
    secrets::open_in_background(|| post(DAEMON, WM_KEYCHAIN, 0));
}

/// The queue that receives IPC and the system's notifications.
pub fn create_window() -> Result<isize, String> {
    let mtm = main_thread();
    let app = NSApplication::sharedApplication(mtm);
    open_queue()?;
    let delegate = Delegate::new(mtm);
    app.setDelegate(Some(ProtocolObject::from_ref(&*delegate)));
    app.setMainMenu(Some(&main_menu(mtm)));
    observe(&delegate);
    PERMISSIONS.set((permissions::control(), permissions::mic()));
    let awake = NSProcessInfo::processInfo().beginActivityWithOptions_reason(
        NSActivityOptions::UserInitiatedAllowingIdleSystemSleep,
        &NSString::from_str("Waiting for the dictation hotkey"),
    );
    let signals = [quit_on(libc::SIGTERM), quit_on(libc::SIGINT)];
    SHELL.set(Some(Shell { delegate, _awake: awake, _signals: signals }));
    Ok(DAEMON)
}

pub fn destroy_window(_hwnd: isize) {
    for (_, t) in TIMERS.take() {
        t.invalidate();
    }
    let Some(shell) = SHELL.take() else { return };
    let observer: &AnyObject = &shell.delegate;
    // SAFETY: the object registered in `observe`.
    unsafe {
        NSWorkspace::sharedWorkspace().notificationCenter().removeObserver(observer);
        NSNotificationCenter::defaultCenter().removeObserver(observer);
        NSDistributedNotificationCenter::defaultCenter().removeObserver(observer);
    }
    NSApplication::sharedApplication(main_thread()).setDelegate(None);
}

/// Turn a signal (launchd at logout, `kill`, Ctrl+C in a terminal) into an ordinary Quit.
fn quit_on(signal: libc::c_int) -> DispatchRetained<DispatchSource> {
    extern "C" fn ignore(_: libc::c_int) {}
    let quit = RcBlock::new(|| post(DAEMON, ipc::WM_OT_QUIT, 0));
    // SAFETY: a signal source for a valid signal number, whose block captures nothing. The handler
    // that does nothing keeps the signal from ending the process first; unlike SIG_IGN it is not
    // inherited by the programs we start.
    unsafe {
        libc::signal(signal, ignore as extern "C" fn(libc::c_int) as libc::sighandler_t);
        let source = DispatchSource::new(
            (&raw const dispatch2::_dispatch_source_type_signal).cast_mut(),
            signal as usize,
            0,
            Some(&DispatchQueue::global_queue(GlobalQueueIdentifier::QualityOfService(dispatch2::DispatchQoS::Default))),
        );
        source.set_event_handler_with_block(RcBlock::as_ptr(&quit));
        source.resume();
        source
    }
}

pub fn run_loop(instance: &SingleInstanceGuard) {
    instance.listen(on_ipc);
    permissions::watch(|| post(DAEMON, WM_PERMISSIONS, 0));
    // Once by ourselves: a grant between the start of the hotkey and the watch must not be missed.
    post(DAEMON, WM_PERMISSIONS, 0);
    let app = NSApplication::sharedApplication(main_thread());
    while !QUIT.get() {
        app.run();
    }
    mac::set_main_loop_running(false);
}

/// End [`run_loop`]. Never `terminate:`, which would end the process and skip the teardown.
pub fn quit_loop() {
    QUIT.set(true);
    stop_app();
    // `stop:` ends the innermost loop only (a file dialog has its own): keep asking until ours ends.
    set_timer(DAEMON, TIMER_QUIT, 100);
}

fn stop_app() {
    let app = NSApplication::sharedApplication(main_thread());
    if let Some(menu) = OPEN_MENU.take() {
        menu.cancelTrackingWithoutAnimation();
    }
    app.stop(None);
    // `stop:` takes effect after the next event: send one that means nothing.
    let nothing = NSEvent::otherEventWithType_location_modifierFlags_timestamp_windowNumber_context_subtype_data1_data2(
        NSEventType::ApplicationDefined,
        NSPoint::ZERO,
        NSEventModifierFlags::empty(),
        0.0,
        0,
        None,
        0,
        0,
        0,
    );
    if let Some(e) = nothing {
        app.postEvent_atStart(&e, true);
    }
}

/// The process ends when this returns: same teardown as Quit.
fn end_now() {
    log_info!("macOS asks the app to end");
    if !with_app(|a| a.quit()) {
        // A nested loop holds the app: at least leave the Mac as we found it.
        hotkey::stop();
        crate::stt::local::shutdown();
        muteaudio::recover();
        crate::daemon::paste::flush_promise();
    }
    log_info!("exited");
}

/// A message from another process, on the main thread.
fn on_ipc(id: u32, word: usize) -> usize {
    if id == ipc::WM_OT_QUERY_PHASE {
        return query_phase();
    }
    post(DAEMON, id, word);
    0
}

// ---- the system's events ---------------------------------------------------------------------

/// The system's own messages. `None`: not ours. `Some(false)`: the app was busy, so nothing ran.
pub fn dispatch_system(msg: u32, wparam: usize, _lparam: isize) -> Option<bool> {
    match msg {
        WM_TIMER if wparam == TIMER_QUIT => {
            stop_app();
            Some(true)
        }
        WM_TIMER if wparam == TIMER_TAP => Some(with_app(|a| a.restart_tap("retry"))),
        WM_TIMER => Some(with_app(|a| a.on_timer(wparam))),
        // A tap can be dead after sleep without a word.
        WM_WAKE => Some(with_app(|a| a.restart_tap("wake"))),
        // Keys released on the lock screen never reach the tap: end the press.
        WM_LOCK => Some(with_app(|_| hotkey::reset())),
        WM_UNLOCK => Some(with_app(|a| a.restart_tap("unlock"))),
        WM_KEYBOARD_LAYOUT => {
            hotkey::refresh_layout();
            Some(true)
        }
        WM_APPEARANCE => Some(with_app(|a| a.refresh_appearance())),
        WM_SCREENS => Some(with_app(|a| a.pill.follow_cursor_display())),
        WM_PERMISSIONS => Some(with_app(|a| a.on_permissions())),
        // Pages that showed a saved key as missing read it again.
        WM_KEYCHAIN => Some(with_app(|a| tray::sync_config(&a.cfg))),
        _ => None,
    }
}

impl App {
    /// Start the hotkey tap afresh. macOS can refuse one for some seconds after it was allowed
    /// (27.3), so a refusal is tried again for a minute while the permission is there.
    fn restart_tap(&mut self, why: &str) {
        if self.reinstall_hook(why) || permissions::control() == Control::None || TAP_TRIES.get() >= TAP_RETRIES {
            TAP_TRIES.set(0);
            self.kill_timer(TIMER_TAP);
        } else {
            TAP_TRIES.set(TAP_TRIES.get() + 1);
            self.set_timer(TIMER_TAP, TAP_RETRY_MS);
        }
    }

    /// The tap is there, or is now: starting a running one changes nothing. It ends by itself when the
    /// permission goes, which can be over before we look (taken away and given back).
    fn tap_runs(&self) -> bool {
        hotkey::start(self.hwnd, super::WM_HOTKEY_EVT, &self.cfg.hotkey).is_ok()
    }

    /// Take a permission that came or went into account at once, without a relaunch.
    fn on_permissions(&mut self) {
        let now = (permissions::control(), permissions::mic());
        let before = PERMISSIONS.replace(now);
        if now != before {
            log_info!("permissions: control {:?}, microphone {:?}", now.0, now.1);
        }
        if now.0 == Control::None {
            // A tap that outlives the permission would hold up every key press on the Mac.
            hotkey::stop();
        } else if now.0 != before.0 || (!self.machine.is_busy() && !self.tap_runs()) {
            self.restart_tap("permission");
        }
        if now.1 != before.1 && now.1 == Mic::Granted {
            super::micpolicy::prepare_in_background(self.cfg.mic_device_id.clone(), self.cfg.mic_warm_hold_secs);
        }
        tray::permissions_changed();
    }

    fn refresh_appearance(&mut self) {
        if let Some(t) = self.tray.as_mut() {
            t.readd();
        }
        let opts = pill_options(&self.cfg);
        self.pill.set_options(opts);
        tray::sync_config(&self.cfg);
        self.sync_tray_popup();
    }
}

// ---- permissions -----------------------------------------------------------------------------

/// The hotkey did not start, but not because of the hotkey: macOS does not let us watch the keyboard
/// (yet). It is kept, and starts by itself once the permission is there.
pub fn hotkey_waits(hwnd: isize, spec: &str) -> bool {
    if hotkey::parse(spec).is_err() {
        return false;
    }
    log_info!("the hotkey waits for permission to control the Mac");
    if permissions::control() != Control::None {
        set_timer(hwnd, TIMER_TAP, TAP_RETRY_MS);
    }
    true
}

/// The page that asks for the two permissions, if the app starts without one of them.
pub fn setup_route(hidden: bool, initial: Option<Route>) -> Option<Route> {
    let mic_ok = audio::inject_path().is_some() || permissions::mic() == Mic::Granted;
    needs_permission_page(hidden, initial, permissions::control(), mic_ok).then(tray::setup_route)
}

/// A page the user asked for wins. A login start stays quiet only if dictating works: the user who
/// allowed just some apps made a choice and is not asked again at every login.
fn needs_permission_page(hidden: bool, initial: Option<Route>, control: Control, mic_ok: bool) -> bool {
    let control_ok = control == Control::Full || (hidden && control == Control::ChosenAppsOnly);
    initial.is_none() && !(control_ok && mic_ok)
}

/// Why nothing can be recorded, as the title and description of an error card. Also takes the user to
/// where it can be changed: recording without the permission would yield silence.
pub fn microphone_blocked() -> Option<(String, String)> {
    if audio::inject_path().is_some() {
        return None;
    }
    let (title, text) = match permissions::mic() {
        Mic::Granted => return None,
        Mic::NotAsked => {
            permissions::request_mic(|_| post(DAEMON, WM_PERMISSIONS, 0));
            ("Allow the microphone", "macOS asks whether OpenTalk may use the microphone. Allow it, then dictate again.")
        }
        Mic::Denied => {
            post(DAEMON, ipc::WM_OT_OPEN_PAGE, tray::setup_route().encode());
            ("Microphone access is off", "Turn OpenTalk on in System Settings > Privacy & Security > Microphone.")
        }
    };
    Some((title.into(), text.into()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_observed_notification_has_its_message() {
        // SAFETY: immutable constants of AppKit.
        let (wake, away, back, access, screens) = unsafe {
            (
                NSWorkspaceDidWakeNotification,
                NSWorkspaceSessionDidResignActiveNotification,
                NSWorkspaceSessionDidBecomeActiveNotification,
                NSWorkspaceAccessibilityDisplayOptionsDidChangeNotification,
                NSApplicationDidChangeScreenParametersNotification,
            )
        };
        for (name, msg) in [(wake, WM_WAKE), (away, WM_LOCK), (back, WM_UNLOCK), (access, WM_APPEARANCE), (screens, WM_SCREENS)] {
            assert_eq!(system_message(&name.to_string()), Some(msg), "{name}");
        }
        for name in DISTRIBUTED {
            assert!(system_message(name).is_some(), "{name}");
        }
        assert_eq!(system_message("NSSomethingElse"), None);
    }

    #[test]
    fn system_messages_stay_out_of_everybody_elses_way() {
        let ours = WM_TIMER..=WM_KEYCHAIN;
        for m in [super::super::WM_HOTKEY_EVT, super::super::WM_CREATE_TRAY, tray::WM_TRAY_POPUP_CMD, tray::WM_TRAY_POPUP_ACT, ipc::WM_OT_LAST] {
            assert!(!ours.contains(&m), "{m:#x}");
        }
        for id in [super::super::TIMER_ARM, super::super::TIMER_CAP, super::super::TIMER_PRUNE] {
            assert!(id != TIMER_TAP && id != TIMER_QUIT);
        }
    }

    #[test]
    fn the_permission_page_opens_when_dictating_cannot_work() {
        use Control::{ChosenAppsOnly, Full, None as Nothing};
        for hidden in [false, true] {
            assert!(!needs_permission_page(hidden, None, Full, true), "all granted: nothing to ask");
            assert!(needs_permission_page(hidden, None, Nothing, true));
            assert!(needs_permission_page(hidden, None, Full, false));
        }
        assert!(needs_permission_page(false, None, ChosenAppsOnly, true));
        assert!(!needs_permission_page(true, None, ChosenAppsOnly, true), "no nagging at login");
        assert!(!needs_permission_page(false, Some(Route::History), Nothing, false), "a requested page wins");
    }

    #[test]
    fn the_fallback_hotkey_is_usable() {
        assert!(hotkey::parse(&fallback_hotkey()).is_ok());
    }
}
