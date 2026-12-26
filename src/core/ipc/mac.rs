//! macOS transport: one named `CFMessagePort`. Owning the name is the single-instance lock (the
//! kernel gives it back when the process dies, so nothing goes stale), the message id and one word
//! travel as on Windows, and the phase query is the port's synchronous reply. The name lives in the
//! login session, like the `Local\` mutex: two logged-in users each get their own daemon.
use std::cell::Cell;
use std::ffi::c_void;
use std::ptr::{self, NonNull};

use objc2_core_foundation::{CFData, CFMessagePort, CFRetained, CFRunLoop, CFString, kCFRunLoopCommonModes, kCFRunLoopDefaultMode};

use super::{DaemonPhase, IpcMsg, WM_OT_LAST, WM_OT_QUERY_PHASE, WM_OT_RELOAD};

/// Longest a sender waits for the daemon to take a message, and for its answer (seconds).
const TIMEOUT: f64 = 2.0;

fn port_name() -> String {
    format!("{}.daemon", crate::core::mac::BUNDLE_ID)
}

/// Handles one message (id, word) on the thread that listens. The result answers
/// [`WM_OT_QUERY_PHASE`]; it is ignored for every other message.
pub type Handler = fn(u32, usize) -> usize;

thread_local! {
    /// Set by [`SingleInstanceGuard::listen`] on the thread whose run loop serves the port.
    static HANDLER: Cell<Option<Handler>> = const { Cell::new(None) };
}

/// Holds the port, and with it the single-instance lock, until dropped.
pub struct SingleInstanceGuard {
    /// `None`: the system refused a port although nobody owns the name (fails open, as on Windows).
    port: Option<CFRetained<CFMessagePort>>,
}

impl SingleInstanceGuard {
    /// Start handing messages to `handler` on this thread's run loop, also while a menu or another
    /// nested loop runs. Messages sent since the lock was taken have waited in the port.
    pub fn listen(&self, handler: Handler) {
        HANDLER.set(Some(handler));
        let Some(port) = &self.port else { return };
        let source = CFMessagePort::new_run_loop_source(None, Some(port), 0);
        if let (Some(source), Some(rl)) = (source, CFRunLoop::current()) {
            // SAFETY: an immutable CoreFoundation constant.
            rl.add_source(Some(&source), unsafe { kCFRunLoopCommonModes });
        }
    }
}

impl Drop for SingleInstanceGuard {
    fn drop(&mut self) {
        if let Some(port) = &self.port {
            port.invalidate();
        }
    }
}

/// Become the one daemon. `None` means another one already runs. A port that cannot be created
/// although nobody owns the name fails open with a guard that owns nothing, so a broken environment
/// never locks the user out of the app.
pub fn acquire_single_instance() -> Option<SingleInstanceGuard> {
    acquire_named(&port_name())
}

fn acquire_named(name: &str) -> Option<SingleInstanceGuard> {
    // Ask first: creating a taken name makes CoreFoundation complain on stderr, and within one
    // process it would return the existing port.
    if remote(name).is_some() {
        return None;
    }
    // SAFETY: the callback matches the port's callback type and needs no context.
    let port = unsafe { CFMessagePort::new_local(None, Some(&CFString::from_str(name)), Some(on_message), ptr::null_mut(), ptr::null_mut()) };
    if port.is_none() && remote(name).is_some() {
        return None; // another launch was faster
    }
    Some(SingleInstanceGuard { port })
}

/// The port's callback, on the run loop of the thread that listens.
unsafe extern "C-unwind" fn on_message(_port: *mut CFMessagePort, id: i32, data: *const CFData, _info: *mut c_void) -> *const CFData {
    let id = id as u32;
    // Other processes may only send the public messages, never the daemon's internal ones.
    if !(WM_OT_RELOAD..=WM_OT_LAST).contains(&id) {
        return ptr::null();
    }
    // SAFETY: `data` is null or a CFData that is valid during the callback.
    let word = decode(unsafe { data.as_ref() }).unwrap_or(0);
    let Some(handler) = HANDLER.get() else { return ptr::null() };
    // A panic must not unwind into CoreFoundation.
    let reply = std::panic::catch_unwind(|| handler(id, word)).unwrap_or(0);
    if id != WM_OT_QUERY_PHASE {
        return ptr::null();
    }
    // The port sends and then releases the returned object, so it gets our reference.
    CFRetained::into_raw(encode(reply)).as_ptr()
}

fn encode(word: usize) -> CFRetained<CFData> {
    CFData::from_bytes(&(word as u64).to_le_bytes())
}

fn decode(data: Option<&CFData>) -> Option<usize> {
    Some(u64::from_le_bytes(data?.to_vec().try_into().ok()?) as usize)
}

fn remote(name: &str) -> Option<CFRetained<CFMessagePort>> {
    CFMessagePort::new_remote(None, Some(&CFString::from_str(name)))
}

/// Ask the running daemon what it is doing. `None`: no daemon, no answer within 2 s, or it was
/// momentarily busy (retry). Bench/automation only; the daemon never calls this.
pub fn query_daemon_phase() -> Option<DaemonPhase> {
    query_phase_of(&port_name())
}

fn query_phase_of(name: &str) -> Option<DaemonPhase> {
    let port = remote(name)?;
    let mut out: *const CFData = ptr::null();
    // SAFETY: waits for the reply in the default mode of this thread's run loop; `out` outlives the call.
    let status = unsafe { port.send_request(WM_OT_QUERY_PHASE as i32, None, TIMEOUT, TIMEOUT, kCFRunLoopDefaultMode, &mut out) };
    // SAFETY: a non-null `out` is a reference the call handed to us.
    let reply = NonNull::new(out.cast_mut()).map(|p| unsafe { CFRetained::from_raw(p) });
    if status != 0 { None } else { DaemonPhase::from_code(decode(reply.as_deref())?) }
}

/// Send `msg` to the running daemon. Returns false if none runs.
pub fn notify_daemon(msg: IpcMsg) -> bool {
    send_to(&port_name(), msg)
}

/// True if a daemon holds the port.
pub fn daemon_running() -> bool {
    remote(&port_name()).is_some()
}

fn send_to(name: &str, msg: IpcMsg) -> bool {
    let Some(port) = remote(name) else { return false };
    let (id, word) = msg.encode();
    // SAFETY: no reply mode and no reply pointer make this a one-way send.
    unsafe { port.send_request(id as i32, Some(&encode(word)), TIMEOUT, 0.0, None, ptr::null_mut()) == 0 }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::nav::Route;
    use std::cell::RefCell;
    use std::process::Command;
    use std::time::{Duration, Instant};

    const PORT_ENV: &str = "OPENTALK_TEST_IPC_PORT";

    fn wait_until(what: &str, cond: impl Fn() -> bool) {
        let end = Instant::now() + Duration::from_secs(20);
        while !cond() {
            assert!(Instant::now() < end, "timed out: {what}");
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    #[test]
    fn words_survive_the_wire() {
        for w in [0, 1, Route::History.encode(), usize::MAX] {
            assert_eq!(decode(Some(&encode(w))), Some(w));
        }
        assert_eq!(decode(None), None);
        assert_eq!(decode(Some(&CFData::from_bytes(b"short"))), None);
    }

    #[test]
    fn no_port_means_not_running() {
        let name = "com.opentalk.test.no-such-port";
        assert!(remote(name).is_none());
        assert_eq!(query_phase_of(name), None);
        assert!(!send_to(name, IpcMsg::Reload));
    }

    #[test]
    fn single_instance_port_excludes_second_holder() {
        let name = format!("com.opentalk.test.lock.{}", std::process::id());
        let first = acquire_named(&name).expect("first acquire");
        assert!(first.port.is_some(), "the system gave us a port");
        assert!(acquire_named(&name).is_none(), "second acquire must fail while held");
        drop(first);
        wait_until("the name is free again", || acquire_named(&name).is_some());
    }

    thread_local! {
        static SEEN: RefCell<Vec<(u32, usize)>> = const { RefCell::new(Vec::new()) };
    }

    /// The daemon's half, in the child process: answers the phase query and stops at `Quit`.
    fn child_handler(id: u32, word: usize) -> usize {
        if id == WM_OT_QUERY_PHASE {
            return DaemonPhase::Recording.code();
        }
        SEEN.with_borrow_mut(|s| s.push((id, word)));
        if (id, word) == IpcMsg::Quit.encode() {
            CFRunLoop::current().unwrap().stop();
        }
        0
    }

    #[test]
    #[ignore = "helper process of round_trip_across_two_processes"]
    fn child_port_owner() {
        let name = std::env::var(PORT_ENV).expect("started by round_trip_across_two_processes");
        let guard = acquire_named(&name).expect("the child owns the name");
        guard.listen(child_handler);
        // SAFETY: an immutable CoreFoundation constant.
        CFRunLoop::run_in_mode(unsafe { kCFRunLoopDefaultMode }, 30.0, false);
        let want = [IpcMsg::Reload, IpcMsg::OpenPage(Route::History), IpcMsg::Quit].map(IpcMsg::encode);
        assert_eq!(SEEN.take(), want, "every message once, in order, and nothing private");
    }

    /// Lock, one-way messages and the synchronous query between two real processes: this test binary
    /// starts itself again as the daemon.
    #[test]
    fn round_trip_across_two_processes() {
        let name = format!("com.opentalk.test.pair.{}", std::process::id());
        let helper = concat!(module_path!(), "::child_port_owner");
        let mut child = Command::new(std::env::current_exe().unwrap())
            // libtest names tests without the crate
            .args([helper.split_once("::").unwrap().1, "--exact", "--ignored", "--nocapture"])
            .env(PORT_ENV, &name)
            .spawn()
            .expect("start the helper process");
        wait_until("the helper owns the port", || remote(&name).is_some());
        assert!(acquire_named(&name).is_none(), "another process holds the lock");
        assert_eq!(query_phase_of(&name), Some(DaemonPhase::Recording));
        let port = remote(&name).unwrap();
        // SAFETY: as in `send_to`; an internal id, which the owner must ignore.
        unsafe { port.send_request((super::super::WM_OT_INTERNAL_BASE + 1) as i32, None, TIMEOUT, 0.0, None, ptr::null_mut()) };
        for msg in [IpcMsg::Reload, IpcMsg::OpenPage(Route::History), IpcMsg::Quit] {
            assert!(send_to(&name, msg), "{msg:?}");
        }
        assert!(child.wait().unwrap().success(), "the helper saw every message");
        wait_until("a dead owner frees the name", || remote(&name).is_none());
    }
}
