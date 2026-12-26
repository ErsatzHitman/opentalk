//! macOS shell of the hotkey matcher: one active session event tap (keyboard only) on its own
//! thread, the keyboard layout behind [`refresh_layout`], and the secure-input check.
//!
//! The tap needs the "control this Mac" permission. An enabled active tap of a process that has lost
//! it stalls every keyboard and mouse event of the whole Mac, so the thread listens for permission
//! changes and takes its tap down the moment the grant is gone ([`check_access`]).
//!
//! The callback answers from the event itself: every keyboard event carries the full modifier state,
//! which is what [`key_is_down`] reads. It takes no blocking lock and does not log or allocate; only
//! the few events that reach the daemon go through `post_main`, which queues a small block.
use super::{MATCHER, NO_PERMISSION, Outcome, VK_CAPITAL, VK_FN, post};
use crate::daemon::mac::permissions::{self, Control};
use crate::{log_info, log_warn};
use std::cell::Cell;
use std::ffi::c_void;
use std::ptr::{NonNull, null_mut};
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::{Mutex, TryLockError, mpsc};

use block2::RcBlock;
use objc2::MainThreadMarker;
use objc2::rc::autoreleasepool;
use objc2_app_kit::NSRunningApplication;
use objc2_core_foundation::{
    CFData, CFDictionary, CFMachPort, CFNumber, CFRetained, CFRunLoop, CFRunLoopActivity, CFRunLoopObserver, CFString, CFType, kCFRunLoopCommonModes,
};
use objc2_core_graphics::{
    CGEvent, CGEventField, CGEventSource, CGEventSourceStateID, CGEventTapLocation, CGEventTapOptions,
    CGEventTapPlacement, CGEventTapProxy, CGEventType, CGSessionCopyCurrentDictionary,
};

#[path = "keymap_mac.rs"]
mod keymap;
use keymap::{KC_CAPS_LOCK, KC_GLOBE_ACTION, ansi_vk, flags_edge, layout_table, modifier_down};

/// Should the tap feed an event to the matcher? The keystrokes `paste` posts carry its tag and are
/// never processed, even when injected input is allowed.
fn tap_accepts(user_data: i64) -> bool {
    user_data != crate::daemon::paste::PASTE_EXTRA_INFO as i64
}

// ---------------------------------------------------------------------------------------------
// Key state
// ---------------------------------------------------------------------------------------------

thread_local! {
    /// Flags of the event being handled; `None` outside the tap callback.
    static EVENT_FLAGS: Cell<Option<u64>> = const { Cell::new(None) };
}

/// Physical state of a key: from the event being handled, else from the system.
pub fn key_is_down(vk: u32) -> bool {
    let session = CGEventSourceStateID::CombinedSessionState;
    let flags = EVENT_FLAGS.get().unwrap_or_else(|| CGEventSource::flags_state(session).0);
    modifier_down(vk, flags).unwrap_or_else(|| (0..128).any(|kc| vk_of(kc) == vk && CGEventSource::key_state(session, kc)))
}

/// Post to the daemon on the main thread, in order.
pub fn post_message(hwnd: isize, msg: u32, wparam: usize, lparam: isize) {
    #[cfg(test)]
    if tests::desktop::took(msg, wparam) {
        return;
    }
    crate::daemon::app::post_message(hwnd, msg, wparam, lparam);
}

// ---------------------------------------------------------------------------------------------
// Keyboard layout and secure input (HIToolbox: main thread only)
// ---------------------------------------------------------------------------------------------

#[link(name = "Carbon", kind = "framework")]
unsafe extern "C" {
    static kTISPropertyUnicodeKeyLayoutData: &'static CFString;
    fn TISCopyCurrentKeyboardLayoutInputSource() -> *mut CFType;
    fn TISCopyCurrentASCIICapableKeyboardLayoutInputSource() -> *mut CFType;
    fn TISGetInputSourceProperty(source: &CFType, key: &CFString) -> *const c_void;
    fn LMGetKbdType() -> u8;
    #[allow(clippy::too_many_arguments)]
    fn UCKeyTranslate(
        layout: *const c_void,
        keycode: u16,
        action: u16,
        modifiers: u32,
        keyboard: u32,
        options: u32,
        dead_keys: *mut u32,
        max_len: usize,
        len: *mut usize,
        out: *mut u16,
    ) -> i32;
    fn IsSecureEventInputEnabled() -> u8;
}

/// Keycode -> virtual key for the current layout; 0 = not read yet (the US positions apply).
static KEYMAP: [AtomicU8; 128] = [const { AtomicU8::new(0) }; 128];

fn vk_of(keycode: u16) -> u32 {
    match KEYMAP.get(keycode as usize).map_or(0, |v| v.load(Ordering::Relaxed)) {
        0 => ansi_vk(keycode),
        vk => vk as u32,
    }
}

/// The characters a layout gives without modifiers; `None` when the source has no layout data.
///
/// # Safety
/// `source` must be null or an owned (+1) `TISInputSourceRef`; main thread only.
unsafe fn layout_chars(source: *mut CFType) -> Option<[Option<char>; 128]> {
    // SAFETY: the caller hands over one reference.
    let source = unsafe { CFRetained::from_raw(NonNull::new(source)?) };
    // SAFETY: a valid source and a constant key; the CFData lives as long as `source`.
    let data = unsafe { TISGetInputSourceProperty(&source, kTISPropertyUnicodeKeyLayoutData).cast::<CFData>().as_ref() }?;
    let layout = data.byte_ptr().cast::<c_void>();
    // SAFETY: no preconditions.
    let keyboard = unsafe { LMGetKbdType() } as u32;
    Some(std::array::from_fn(|kc| {
        const DISPLAY: u16 = 3; // kUCKeyActionDisplay
        const NO_DEAD_KEYS: u32 = 1; // kUCKeyTranslateNoDeadKeysMask
        let (mut dead, mut len, mut out) = (0u32, 0usize, [0u16; 4]);
        // SAFETY: `layout` is the UCKeyboardLayout of the live `data`; the out buffers match their sizes.
        let err = unsafe {
            UCKeyTranslate(layout, kc as u16, DISPLAY, 0, keyboard, NO_DEAD_KEYS, &mut dead, out.len(), &mut len, out.as_mut_ptr())
        };
        if err == 0 && len == 1 { char::from_u32(out[0] as u32) } else { None }
    }))
}

/// Read the keyboard layout, so that a hotkey letter is the key that types it. `start` does this;
/// call it again whenever the layout changes (the distributed notification
/// `com.apple.Carbon.TISNotifySelectedKeyboardInputSourceChanged`). Runs on the main thread, wherever
/// it is called from.
pub fn refresh_layout() {
    if MainThreadMarker::new().is_none() {
        // The input-source functions abort the process on any other thread.
        return crate::core::mac::post_main(refresh_layout);
    }
    let latin = |c: &[Option<char>; 128]| c.iter().flatten().any(char::is_ascii_alphabetic);
    // Cyrillic, Greek, Hebrew...: use the Latin layout macOS itself resolves shortcuts with.
    // SAFETY: main thread; both functions return an owned source or null.
    let chars = unsafe {
        layout_chars(TISCopyCurrentKeyboardLayoutInputSource())
            .filter(latin)
            .or_else(|| layout_chars(TISCopyCurrentASCIICapableKeyboardLayoutInputSource()))
    };
    let table = layout_table(|kc| chars.and_then(|c| c[kc as usize]));
    for (slot, vk) in KEYMAP.iter().zip(table) {
        slot.store(vk, Ordering::Relaxed);
    }
}

/// The app that turned on secure keyboard entry (a password field, Terminal's menu item), or `None`
/// when it is off. While it is on no tap sees ordinary keys: Esc cannot cancel a dictation and only a
/// modifier-only hotkey works. Main thread only (`None` elsewhere). The name is a best guess of macOS.
pub fn secure_input_owner() -> Option<String> {
    MainThreadMarker::new()?;
    // SAFETY: called on the main thread, its only precondition.
    if unsafe { IsSecureEventInputEnabled() } == 0 {
        return None;
    }
    let name = || {
        let session = CGSessionCopyCurrentDictionary()?;
        // SAFETY: the session dictionary has CFString keys and CF object values.
        let session: CFRetained<CFDictionary<CFString, CFType>> = unsafe { CFRetained::cast_unchecked(session) };
        let pid = session.get(&CFString::from_static_str("kCGSSessionSecureInputPID"))?.downcast::<CFNumber>().ok()?.as_i32()?;
        Some(NSRunningApplication::runningApplicationWithProcessIdentifier(pid)?.localizedName()?.to_string())
    };
    Some(name().unwrap_or_else(|| "another app".into()))
}

// ---------------------------------------------------------------------------------------------
// The event tap
// ---------------------------------------------------------------------------------------------

struct TapLoop(CFRetained<CFRunLoop>);
// SAFETY: `CFRunLoopPerformBlock` and `CFRunLoopWakeUp`, all this is used for, are thread-safe.
unsafe impl Send for TapLoop {}
// SAFETY: as above.
unsafe impl Sync for TapLoop {}

impl TapLoop {
    /// Run `f` on the tap thread. Unlike a bare `CFRunLoopStop` a queued block is not lost when the
    /// loop has not started yet.
    fn run(&self, f: fn()) {
        let block = RcBlock::new(move || f());
        // SAFETY: a mode constant and a block that captures only a `fn` pointer.
        unsafe { self.0.perform_block(kCFRunLoopCommonModes.map(|m| m.as_ref()), Some(&block)) };
        self.0.wake_up();
    }
}

/// Run loop of the live tap thread.
static TAP_LOOP: Mutex<Option<TapLoop>> = Mutex::new(None);

fn tap_loop() -> std::sync::MutexGuard<'static, Option<TapLoop>> {
    TAP_LOOP.lock().unwrap_or_else(|p| p.into_inner())
}

thread_local! {
    /// The tap of this (tap) thread.
    static TAP: Cell<Option<NonNull<CFMachPort>>> = const { Cell::new(None) };
    /// The last press of Fn was swallowed, so the Globe action that follows it must be too.
    static FN_SWALLOWED: Cell<bool> = const { Cell::new(false) };
    /// The thread is ending because the permission is gone.
    static REVOKED: Cell<bool> = const { Cell::new(false) };
    /// Key events posted by other programs (ignored unless `OPENTALK_ALLOW_INJECTED=1`); logged when
    /// the thread ends, to explain a hotkey that is dead under a remote-control or remapping tool.
    static INJECTED: Cell<u32> = const { Cell::new(0) };
}

fn enable_tap(on: bool) {
    if let Some(tap) = TAP.get() {
        // SAFETY: `hook_thread_main` owns the port and clears `TAP` before releasing it.
        CGEvent::tap_enable(unsafe { tap.as_ref() }, on);
    }
}

/// Switch a tap on again that the system switched off.
fn revive_tap() {
    let Some(tap) = TAP.get() else { return };
    // SAFETY: as in `enable_tap`.
    if !REVOKED.get() && !CGEvent::tap_is_enabled(unsafe { tap.as_ref() }) && check_access() {
        log_warn!("hotkey: macOS had switched the keyboard tap off; it is on again");
        super::reset();
        enable_tap(true);
    }
}

fn stop_loop() {
    if let Some(rl) = CFRunLoop::current() {
        rl.stop();
    }
}

/// Tap thread: is the tap still allowed? If not, switch it off at once and end the thread. Returns
/// whether it may stay.
fn check_access() -> bool {
    let ok = autoreleasepool(|_| permissions::control() != Control::None);
    if !ok {
        enable_tap(false);
        REVOKED.set(true);
        stop_loop();
    }
    ok
}

fn step(vk: u32, down: bool, injected: bool) -> bool {
    let out = match MATCHER.try_lock() {
        Ok(mut m) => m.step(vk, down, injected),
        Err(TryLockError::Poisoned(p)) => p.into_inner().step(vk, down, injected),
        // A setter holds the lock for microseconds; passing one key through is fine.
        Err(TryLockError::WouldBlock) => Outcome::default(),
    };
    for ev in out.events() {
        post(ev);
    }
    if vk == VK_FN && down {
        FN_SWALLOWED.set(out.swallow);
    }
    // `out.mask` has no counterpart here: macOS has no Start menu to hold back.
    out.swallow
}

/// Handle one event of the tap; true = swallow it.
fn on_event(ty: CGEventType, ev: NonNull<CGEvent>) -> bool {
    if ty == CGEventType::TapDisabledByTimeout || ty == CGEventType::TapDisabledByUserInput {
        // Events were missed meanwhile, so what the matcher remembers is stale. The tap is off:
        // nothing waits for this callback, and the lock in `reset` is held for microseconds.
        if check_access() {
            super::reset();
            enable_tap(true);
        }
        return false;
    }
    // SAFETY: the system passes a valid event for the duration of the call.
    let ev = Some(unsafe { ev.as_ref() });
    let field = |f| CGEvent::integer_value_field(ev, f);
    if !tap_accepts(field(CGEventField::EventSourceUserData)) {
        return false;
    }
    // Hardware events have no source process.
    let injected = field(CGEventField::EventSourceUnixProcessID) != 0;
    if injected {
        INJECTED.set(INJECTED.get().saturating_add(1));
    }
    let keycode = field(CGEventField::KeyboardEventKeycode) as u16;
    let flags = CGEvent::flags(ev).0;
    EVENT_FLAGS.set(Some(flags));
    let down = ty == CGEventType::KeyDown;
    let swallow = match ty {
        CGEventType::FlagsChanged if keycode == KC_CAPS_LOCK => {
            // One event per toggle and never a release. The lock has already changed: let it pass.
            step(VK_CAPITAL, true, injected);
            step(VK_CAPITAL, false, injected);
            false
        }
        CGEventType::FlagsChanged => flags_edge(keycode, flags).is_some_and(|(vk, down)| step(vk, down, injected)),
        CGEventType::KeyDown | CGEventType::KeyUp if keycode == KC_GLOBE_ACTION => {
            FN_SWALLOWED.get() || MATCHER.try_lock().is_ok_and(|m| m.claims_fn(injected))
        }
        CGEventType::KeyDown | CGEventType::KeyUp => {
            let vk = vk_of(keycode);
            if down && field(CGEventField::KeyboardEventAutorepeat) == 0 && let Ok(mut m) = MATCHER.try_lock() {
                let missed = m.new_press(vk);
                drop(m);
                for ev in missed.events() {
                    post(ev);
                }
            }
            step(vk, down, injected)
        }
        _ => false,
    };
    EVENT_FLAGS.set(None);
    swallow
}

unsafe extern "C-unwind" fn tap_callback(
    _: CGEventTapProxy,
    ty: CGEventType,
    ev: NonNull<CGEvent>,
    _: *mut c_void,
) -> *mut CGEvent {
    // A panic must not unwind into the system; the key then simply passes.
    let swallow = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| on_event(ty, ev))).unwrap_or(false);
    if swallow { null_mut() } else { ev.as_ptr() }
}

pub fn hook_thread_main(ready: mpsc::Sender<Result<(), String>>) {
    // Every key press on the Mac waits for this thread.
    // SAFETY: only changes the calling thread's scheduling class.
    unsafe { libc::pthread_set_qos_class_self_np(libc::qos_class_t::QOS_CLASS_USER_INTERACTIVE, 0) };
    // Asked first, because creating a tap without the permission may raise a system prompt.
    if autoreleasepool(|_| permissions::control() == Control::None) {
        let _ = ready.send(Err(NO_PERMISSION.into()));
        return;
    }
    let mask = (1u64 << CGEventType::KeyDown.0) | (1 << CGEventType::KeyUp.0) | (1 << CGEventType::FlagsChanged.0);
    // SAFETY: a valid callback that uses no user info. The session tap, not the HID one, which macOS
    // 27.3 refuses when only some apps are allowed.
    let tap = unsafe {
        CGEvent::tap_create(
            CGEventTapLocation::SessionEventTap,
            CGEventTapPlacement::HeadInsertEventTap,
            CGEventTapOptions::Default,
            mask,
            Some(tap_callback),
            null_mut(),
        )
    };
    let Some(tap) = tap else {
        let _ = ready.send(Err(NO_PERMISSION.into()));
        return;
    };
    let (Some(source), Some(rl)) = (CFMachPort::new_run_loop_source(None, Some(&tap), 0), CFRunLoop::current()) else {
        tap.invalidate();
        let _ = ready.send(Err("the event tap has no run loop source".into()));
        return;
    };
    TAP.set(Some(NonNull::from(&*tap)));
    // SAFETY: reading an extern constant.
    let mode = unsafe { kCFRunLoopCommonModes };
    rl.add_source(Some(&source), mode);
    enable_tap(true);
    // The system switches a tap off that kept a key waiting, but says so only with the next key, which
    // is lost. So look for that whenever this thread has done its work; that is once per key.
    // SAFETY: the block captures nothing.
    let watchdog = unsafe {
        CFRunLoopObserver::with_handler(None, CFRunLoopActivity::BeforeWaiting.0, true, 0, Some(&RcBlock::new(|_: *mut CFRunLoopObserver, _: CFRunLoopActivity| revive_tap())))
    };
    rl.add_observer(watchdog.as_deref(), mode);
    let notify = TapLoop(rl.clone());
    let watch = permissions::on_privacy_change(move || {
        notify.run(|| {
            check_access();
        })
    });
    *tap_loop() = Some(TapLoop(rl.clone()));
    let _ = ready.send(Ok(()));

    CFRunLoop::run(); // parked until a key, a permission change or `quit_hook_thread`

    rl.remove_observer(watchdog.as_deref(), mode);
    enable_tap(false);
    TAP.set(None);
    rl.remove_source(Some(&source), mode);
    tap.invalidate();
    drop(watch);
    *tap_loop() = None;
    let injected = INJECTED.get();
    if injected > 0 {
        log_info!("hotkey: {injected} key events came from other programs, not from a keyboard");
    }
    if REVOKED.get() {
        log_warn!("hotkey off: macOS no longer lets OpenTalk watch the keyboard");
        super::reset(); // a press in flight still needs its Up
        permissions::control_lost();
    }
}

/// Ask the tap thread to leave its run loop.
pub fn quit_hook_thread() {
    if let Some(rl) = &*tap_loop() {
        rl.run(stop_loop);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn our_own_paste_keys_are_never_processed() {
        assert!(!tap_accepts(crate::daemon::paste::PASTE_EXTRA_INFO as i64));
        assert!(tap_accepts(0) && tap_accepts(0x1234));
    }

    /// The real tap, fed with keys posted at the HID level (`--ignored --test-threads=1 desktop_`).
    pub mod desktop {
        use super::super::*;
        use crate::daemon::hotkey::HotkeyEvent::{self, *};
        use crate::daemon::hotkey::*;
        use objc2_core_graphics::CGEventFlags;
        use std::time::{Duration, Instant};

        /// Message id of these tests; see [`took`].
        const MSG: u32 = 0x5E57;
        static SEEN: Mutex<Vec<HotkeyEvent>> = Mutex::new(Vec::new());
        /// The tests share the process-wide tap and matcher.
        static LOCK: Mutex<()> = Mutex::new(());

        /// Collect a message posted for a test instead of sending it to the (absent) daemon.
        pub fn took(msg: u32, wparam: usize) -> bool {
            if msg == MSG {
                SEEN.lock().unwrap().extend(HotkeyEvent::from_wparam(wparam));
            }
            msg == MSG
        }

        const CTRL: (u16, u64) = (0x3B, 0x40001);
        const SHIFT: (u16, u64) = (0x38, 0x20002);
        const CMD: (u16, u64) = (0x37, 0x100008);
        const FN: (u16, u64) = (0x3F, 0x800000);
        const KC_F13: u16 = 0x69;
        const KC_F16: u16 = 0x6A;
        const KC_ESC: u16 = 0x35;

        fn post_key(keycode: u16, down: bool, flags: u64, modifier: bool, tag: i64) {
            let source = CGEventSource::new(CGEventSourceStateID::HIDSystemState);
            let ev = CGEvent::new_keyboard_event(source.as_deref(), keycode, down).expect("event");
            if modifier {
                CGEvent::set_type(Some(&ev), CGEventType::FlagsChanged);
            }
            CGEvent::set_flags(Some(&ev), CGEventFlags(flags));
            CGEvent::set_integer_value_field(Some(&ev), CGEventField::EventSourceUserData, tag);
            CGEvent::post(CGEventTapLocation::HIDEventTap, Some(&ev));
            std::thread::sleep(Duration::from_millis(15));
        }

        /// Hold `mods` (pressed in order), press and release each of `keys`, let go in reverse.
        fn chord_tagged(mods: &[(u16, u64)], keys: &[u16], tag: i64) {
            let mut flags = 0;
            for &(kc, bits) in mods {
                flags |= bits;
                post_key(kc, true, flags, true, tag);
            }
            for &kc in keys {
                post_key(kc, true, flags, false, tag);
                post_key(kc, false, flags, false, tag);
            }
            for &(kc, bits) in mods.iter().rev() {
                flags &= !bits;
                post_key(kc, false, flags, true, tag);
            }
        }

        fn chord(mods: &[(u16, u64)], keys: &[u16]) {
            chord_tagged(mods, keys, 0);
        }

        /// The events since the last call, once there are `want` of them (or after `ms`), plus any
        /// that should not have followed.
        fn events(want: usize, ms: u64) -> Vec<HotkeyEvent> {
            let end = Instant::now() + Duration::from_millis(ms);
            while Instant::now() < end && SEEN.lock().unwrap().len() < want {
                std::thread::sleep(Duration::from_millis(5));
            }
            std::thread::sleep(Duration::from_millis(60));
            std::mem::take(&mut *SEEN.lock().unwrap())
        }

        /// The running tap, removed again whatever the test does.
        struct Session(#[allow(dead_code)] std::sync::MutexGuard<'static, ()>);

        impl Session {
            fn start(spec: &str) -> Session {
                let session = Session(LOCK.lock().unwrap_or_else(|p| p.into_inner()));
                set_allow_injected(true);
                start(0, MSG, spec).expect("the test run may control this Mac");
                SEEN.lock().unwrap().clear();
                session
            }
        }

        impl Drop for Session {
            fn drop(&mut self) {
                end_capture();
                set_esc_capture(false);
                stop();
                set_allow_injected(false);
            }
        }

        static PASSED: Mutex<Vec<u16>> = Mutex::new(Vec::new());

        unsafe extern "C-unwind" fn witness_callback(_: CGEventTapProxy, _: CGEventType, ev: NonNull<CGEvent>, _: *mut c_void) -> *mut CGEvent {
            // SAFETY: a valid event for the duration of the call.
            let kc = CGEvent::integer_value_field(Some(unsafe { ev.as_ref() }), CGEventField::KeyboardEventKeycode);
            PASSED.lock().unwrap_or_else(|p| p.into_inner()).push(kc as u16);
            ev.as_ptr()
        }

        /// Keycodes of the key events that got past our tap while `f` ran, i.e. what the focused app
        /// would see: a listen-only tap behind ours records them.
        fn passed(f: impl FnOnce()) -> Vec<u16> {
            let (tx, rx) = mpsc::channel();
            let witness = std::thread::spawn(move || {
                let mask = (1u64 << CGEventType::KeyDown.0) | (1 << CGEventType::KeyUp.0) | (1 << CGEventType::FlagsChanged.0);
                // SAFETY: a valid callback without user info.
                let tap = unsafe {
                    CGEvent::tap_create(
                        CGEventTapLocation::SessionEventTap,
                        CGEventTapPlacement::TailAppendEventTap,
                        CGEventTapOptions::ListenOnly,
                        mask,
                        Some(witness_callback),
                        null_mut(),
                    )
                }
                .expect("listen-only tap");
                let source = CFMachPort::new_run_loop_source(None, Some(&tap), 0).expect("source");
                let rl = CFRunLoop::current().expect("run loop");
                // SAFETY: reading an extern constant.
                rl.add_source(Some(&source), unsafe { kCFRunLoopCommonModes });
                CGEvent::tap_enable(&tap, true);
                tx.send(TapLoop(rl)).unwrap();
                CFRunLoop::run();
                tap.invalidate();
            });
            let rl = rx.recv().expect("witness runs");
            PASSED.lock().unwrap_or_else(|p| p.into_inner()).clear();
            f();
            std::thread::sleep(Duration::from_millis(200));
            rl.run(stop_loop);
            witness.join().expect("witness");
            std::mem::take(&mut *PASSED.lock().unwrap_or_else(|p| p.into_inner()))
        }

        #[test]
        #[ignore = "desktop: installs a real event tap and posts keys"]
        fn desktop_hook_smoke() {
            let _s = Session::start("Control+Shift+F13");
            chord(&[CTRL, SHIFT], &[KC_F13]);
            assert_eq!(events(2, 2000), [Down, Up]);

            // Esc is swallowed and reported only while a dictation wants it.
            set_esc_capture(true);
            assert!(!passed(|| chord(&[], &[KC_ESC])).contains(&KC_ESC));
            assert_eq!(events(1, 2000), [Escape]);
            set_esc_capture(false);
            assert!(passed(|| chord(&[], &[KC_ESC])).contains(&KC_ESC));
            assert_eq!(events(1, 200), []);

            // Live reconfiguration, and keys of other programs are ignored by default.
            set_hotkey("F16").unwrap();
            chord(&[], &[KC_F16]);
            assert_eq!(events(2, 2000), [Down, Up]);
            set_allow_injected(false);
            chord(&[], &[KC_F16]);
            assert_eq!(events(1, 300), []);
        }

        #[test]
        #[ignore = "desktop: installs a real event tap and posts keys"]
        fn desktop_ctrl_cmd_fires_and_a_joining_key_interrupts() {
            let _s = Session::start("Control+Super");
            let through = passed(|| chord(&[CTRL, CMD], &[]));
            assert_eq!(events(2, 2000), [Down, Up]);
            assert_eq!(through, [CTRL.0, CMD.0, CMD.0, CTRL.0], "modifiers always reach the apps");
            let through = passed(|| chord(&[CMD, CTRL], &[KC_F13]));
            assert_eq!(events(3, 2000), [Down, Interrupted, Up]);
            assert!(through.contains(&KC_F13), "the other shortcut still works");
        }

        #[test]
        #[ignore = "desktop: installs a real event tap and posts keys"]
        fn desktop_main_key_is_hidden_from_the_apps() {
            let _s = Session::start("Control+Shift+F13");
            let through = passed(|| chord(&[CTRL, SHIFT], &[KC_F13, KC_F16]));
            assert_eq!(events(2, 2000), [Down, Up]);
            assert_eq!(through, [CTRL.0, SHIFT.0, KC_F16, KC_F16, SHIFT.0, CTRL.0]);
        }

        #[test]
        #[ignore = "desktop: installs a real event tap and posts the Fn key"]
        fn desktop_fn_hotkey_swallows_the_globe_key() {
            let _s = Session::start("Fn");
            let through = passed(|| {
                chord(&[FN], &[]);
                chord(&[], &[KC_GLOBE_ACTION]);
            });
            assert_eq!(events(2, 2000), [Down, Up]);
            assert!(through.is_empty(), "neither the key nor its Globe action may reach macOS: {through:x?}");
        }

        #[test]
        #[ignore = "desktop: installs a real event tap and posts the paste chord"]
        fn desktop_our_own_paste_keys_are_filtered() {
            let _s = Session::start("Super+F13");
            chord_tagged(&[CMD], &[KC_F13], crate::daemon::paste::PASTE_EXTRA_INFO as i64);
            assert_eq!(events(1, 400), [], "tagged keys must not reach the matcher");
            chord(&[CMD], &[KC_F13]);
            assert_eq!(events(2, 2000), [Down, Up], "the same chord from anyone else does");
        }

        #[test]
        #[ignore = "desktop: installs a real event tap and posts keys"]
        fn desktop_capture_records_and_swallows() {
            let _s = Session::start("F16");
            for (mods, keys, want) in [
                (&[CTRL, CMD][..], &[][..], "Control+Super"),
                (&[FN][..], &[][..], "Fn"),
                (&[FN][..], &[KC_F13][..], "F13"),
                (&[CTRL][..], &[KC_F16][..], "Control+F16"),
            ] {
                begin_capture();
                let through = passed(|| chord(mods, keys));
                assert!(through.is_empty(), "{want}: recorded keys reached the apps: {through:x?}");
                assert_eq!(events(1, 2000).last(), Some(&CaptureDone), "{want}");
                assert_eq!(capture_result(), Some(Captured::Combo(want.into())));
                end_capture();
            }
            chord(&[], &[KC_F16]);
            assert_eq!(events(2, 2000), [Down, Up], "the hotkey works again");
        }

        #[test]
        #[ignore = "desktop: installs and removes a real event tap repeatedly"]
        fn desktop_hook_stop_then_start_is_reliable() {
            let _s = Session::start("F13");
            for round in 0..20 {
                chord(&[], &[KC_F13]);
                assert_eq!(events(2, 2000), [Down, Up], "round {round}");
                stop();
                start(0, MSG, "F13").expect("starts again");
            }
            stop();
            stop();
            assert!(tap_loop().is_none());
        }

        /// A tap thread that stalls gets its tap switched off by the system; it must come back.
        #[test]
        #[ignore = "desktop: stalls keyboard input for some seconds"]
        fn desktop_tap_survives_being_disabled() {
            let _s = Session::start("F13");
            tap_loop().as_ref().expect("running").run(|| std::thread::sleep(Duration::from_secs(4)));
            chord(&[], &[KC_F13, KC_F13]);
            std::thread::sleep(Duration::from_secs(5));
            SEEN.lock().unwrap().clear();
            chord(&[], &[KC_F13]);
            // Before it may come the end of a press whose key-up the stall swallowed.
            let seen = events(3, 1000);
            assert!(seen.ends_with(&[Down, Up]), "after a stall: {seen:?}");
            // Switched off through the API, which the system reports to the callback too.
            tap_loop().as_ref().expect("running").run(|| enable_tap(false));
            std::thread::sleep(Duration::from_millis(500));
            SEEN.lock().unwrap().clear();
            chord(&[], &[KC_F13]);
            assert_eq!(events(2, 2000), [Down, Up], "after being switched off");
        }
    }
}
