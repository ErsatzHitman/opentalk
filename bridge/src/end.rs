//! Two systems end a program in ways a Rust library does not notice: Xlib when the X server is
//! gone, AppKit when somebody quits the app.
#[cfg(not(windows))]
use std::time::Duration;

#[cfg(target_os = "macos")]
pub use appkit::{answer, watch};
#[cfg(target_os = "linux")]
pub use xlib::watch;

/// Nothing to watch: Rune's loop returns by itself.
#[cfg(windows)]
pub fn watch() {}

/// Whether the command `quit` was the answer to an open question of the system.
#[cfg(not(target_os = "macos"))]
pub fn answer() -> bool {
    false
}

/// Xlib calls `exit(1)` from inside its own code once its handler has returned, on the thread that
/// met the lost server. Rune uses it beside its own connection, for input methods.
#[cfg(target_os = "linux")]
mod xlib {
    use super::Duration;
    use std::ffi::{c_int, c_void};
    use std::sync::atomic::{AtomicBool, Ordering};

    static LOST: AtomicBool = AtomicBool::new(false);

    /// How long the rest of the program may take to save and send `quit`.
    const HOLD: Duration = Duration::from_secs(5);

    type Handler = unsafe extern "C" fn(*mut c_void) -> c_int;
    type SetHandler = unsafe extern "C" fn(Option<Handler>) -> Option<Handler>;

    unsafe extern "C" fn lost(_display: *mut c_void) -> c_int {
        // Not `eprintln!`: it may panic when standard error is gone too, and nothing here may.
        let text = c"runebridge: the connection to the X server is lost\n".to_bytes();
        unsafe { libc::write(2, text.as_ptr().cast(), text.len()) };
        LOST.store(true, Ordering::Release);
        crate::guard((), || crate::close_and_hold(HOLD));
        0
    }

    /// The session bus often goes with the X server, a moment earlier or later, and GLib then sends
    /// SIGTERM to its own process. That must not end a program that is about to save.
    unsafe extern "C" fn terminated(_: c_int, info: *mut libc::siginfo_t, _: *mut c_void) {
        // SAFETY: the system gives a valid `info`; all three calls are allowed in a handler. The
        // signal is held back until this returns, and ends the process then.
        unsafe {
            if (*info).si_pid() != libc::getpid() && !LOST.load(Ordering::Acquire) {
                libc::signal(libc::SIGTERM, libc::SIG_DFL);
                libc::raise(libc::SIGTERM);
            }
        }
    }

    /// A program with a handler of its own keeps it.
    fn watch_term() {
        // SAFETY: plain calls with structures that live long enough; the handler has the signature
        // that SA_SIGINFO asks for.
        unsafe {
            let mut now: libc::sigaction = std::mem::zeroed();
            libc::sigaction(libc::SIGTERM, std::ptr::null(), &mut now);
            if now.sa_sigaction != libc::SIG_DFL {
                return;
            }
            now.sa_sigaction = terminated as *const () as usize;
            now.sa_flags = libc::SA_SIGINFO | libc::SA_RESTART;
            libc::sigaction(libc::SIGTERM, &now, std::ptr::null_mut());
        }
    }

    /// For the whole process, and before or after Rune loads the same library.
    pub fn watch() {
        watch_term();
        // SAFETY: the library stays loaded, so the pointer stays good; the signature is Xlib's.
        unsafe {
            let lib = libc::dlopen(c"libX11.so.6".as_ptr(), libc::RTLD_NOW | libc::RTLD_GLOBAL);
            if lib.is_null() {
                return;
            }
            let set = libc::dlsym(lib, c"XSetIOErrorHandler".as_ptr());
            if !set.is_null() {
                std::mem::transmute::<*mut c_void, SetHandler>(set)(Some(lost));
            }
        }
    }
}

/// "Quit" in the Dock, log out, restart and shut down all come as one question, and Cmd+Q of an
/// app with a menu bar. Rune would answer it at once, or with "no" while the program saves, which
/// cancels a log-out.
#[cfg(target_os = "macos")]
mod appkit {
    use super::Duration;
    use rune_objc::app_kit::NSApplication;
    use rune_objc::cf::{CFRunLoopGetMain, CFRunLoopRef, CFRunLoopWakeUp, kCFRunLoopCommonModes};
    use rune_objc::{AnyObject, RcBlock, autoreleasepool, class, msg_send};
    use std::ffi::c_void;
    use std::sync::atomic::{AtomicU8, Ordering};

    /// After this long the answer is "yes" in any case: a program that hangs must not hold up a
    /// log-out.
    const LIMIT: Duration = Duration::from_secs(4);
    const TERMINATE_NOW: usize = 1;
    const TERMINATE_LATER: usize = 2;

    const NONE: u8 = 0;
    const OPEN: u8 = 1;
    const ANSWERED: u8 = 2;
    /// The question of AppKit.
    static QUESTION: AtomicU8 = AtomicU8::new(NONE);

    #[link(name = "CoreFoundation", kind = "framework")]
    unsafe extern "C-unwind" {
        fn CFRunLoopPerformBlock(run_loop: CFRunLoopRef, mode: *const c_void, block: *const c_void);
    }

    /// Rune sets its own handler once its loop runs, so this is called again with every batch of
    /// commands. On the main thread.
    pub fn watch() {
        rune_window::platform::macos::set_should_terminate_handler(Some(asked));
    }

    fn asked() -> usize {
        crate::guard(TERMINATE_NOW, || {
            if crate::ended() || QUESTION.load(Ordering::Acquire) == ANSWERED {
                return TERMINATE_NOW;
            }
            if QUESTION.compare_exchange(NONE, OPEN, Ordering::AcqRel, Ordering::Acquire).is_ok() {
                crate::push(crate::wire::Ev::QuitRequested { session: session_ends() });
                std::thread::spawn(|| {
                    std::thread::sleep(LIMIT);
                    answer();
                });
            }
            TERMINATE_LATER
        })
    }

    /// The reason is part of the Apple event that is being handled, so it is read before returning.
    fn session_ends() -> bool {
        // SAFETY: on the main thread, inside `applicationShouldTerminate:`; both selectors are
        // Foundation's and give an object or nil.
        autoreleasepool(|| unsafe {
            let manager: *mut AnyObject = msg_send![class!(NSAppleEventManager), sharedAppleEventManager];
            let Some(manager) = manager.as_ref() else { return false };
            let event: *mut AnyObject = msg_send![manager, currentAppleEvent];
            rune_host::quit::mac::classify_apple_event(event.as_ref()) == rune::QuitReason::SessionEnd
        })
    }

    /// Says yes, once; false when there is no question. Any thread. In a turn of the main loop of
    /// its own: AppKit ends the process inside this call.
    pub fn answer() -> bool {
        if QUESTION.compare_exchange(OPEN, ANSWERED, Ordering::AcqRel, Ordering::Acquire).is_err() {
            return QUESTION.load(Ordering::Acquire) == ANSWERED;
        }
        let block = RcBlock::new(|| {
            // SAFETY: the main run loop runs this on the main thread.
            unsafe { NSApplication::shared_application() }.reply_to_application_should_terminate(true);
        });
        // SAFETY: the main loop and the mode live as long as the process; the call copies the block.
        unsafe {
            let main = CFRunLoopGetMain();
            CFRunLoopPerformBlock(main, kCFRunLoopCommonModes.cast(), block.as_raw());
            CFRunLoopWakeUp(main);
        }
        true
    }
}
