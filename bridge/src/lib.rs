//! A generic bridge: any program that can call C drives Rune with bytes. Nothing here knows about
//! the program. `wire.rs` reads and writes the bytes, `PROTOCOL.md` lists every number.
mod end;
mod headless;
mod live;
mod place;
mod reg;
mod system;
mod view;
mod wire;

use std::collections::VecDeque;
use std::sync::{Condvar, Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant};
use wire::{Cmd, Ev};

/// A panic inside a call. Far below every `-1 - offset` and `-2 - length`.
const PANICKED: i64 = i64::MIN;

/// What `rb_run` answers.
mod code {
    pub const OK: i32 = 0;
    pub const FAILED: i32 = 1;
    pub const BAD_OPTIONS: i32 = 2;
    pub const PANICKED: i32 = 3;
}

/// A panic while a lock was held must not take the whole program with it.
pub(crate) fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Default)]
struct Events {
    queue: VecDeque<Vec<u8>>,
    woken: bool,
    running: bool,
    /// The code the UI ended with. Commands are accepted and dropped from then on.
    closed: Option<i32>,
    /// `quit` came after the end: nobody needs the UI thread any more.
    quit: bool,
}

type Wake = Box<dyn Fn() + Send>;

/// Taken in this order where two are needed: `events`, `cmds`.
#[derive(Default)]
struct Bridge {
    events: Mutex<Events>,
    ready: Condvar,
    /// Commands not taken yet, in order.
    cmds: Mutex<Vec<Cmd>>,
    cmd_ready: Condvar,
    /// Tells the UI thread that there are commands.
    wake: Mutex<Option<Wake>>,
}

fn bridge() -> &'static Bridge {
    static B: OnceLock<Bridge> = OnceLock::new();
    B.get_or_init(Bridge::default)
}

pub(crate) fn push(ev: Ev) {
    let mut b = Vec::with_capacity(32);
    ev.write(&mut b);
    push_record(b)
}

/// Only the last of a run of drags, geometries, places or row ranges matters: a slow reader never
/// lags behind. The first and last step of a drag stay.
fn replaces(new: &[u8], last: &[u8]) -> bool {
    matches!(new[0], 4 | 11 | 21 | 24)
        && new[..wire::HEAD] == last[..wire::HEAD]
        && (new[0] != 4 || (new[wire::HEAD] == 1 && last[wire::HEAD] == 1))
}

pub(crate) fn push_record(b: Vec<u8>) {
    let mut e = lock(&bridge().events);
    match e.queue.back_mut() {
        Some(last) if replaces(&b, last) => *last = b,
        _ => e.queue.push_back(b),
    }
    bridge().ready.notify_one();
}

/// How to call the UI thread. Commands that came before it ran are announced at once.
pub(crate) fn set_wake(f: impl Fn() + Send + 'static) {
    *lock(&bridge().wake) = Some(Box::new(f));
    wake_ui()
}

fn wake_ui() {
    bridge().cmd_ready.notify_one();
    if let Some(w) = &*lock(&bridge().wake) {
        w()
    }
}

pub(crate) fn take_cmds() -> Vec<Cmd> {
    std::mem::take(&mut *lock(&bridge().cmds))
}

pub(crate) fn wait_cmds() -> Vec<Cmd> {
    let mut c = lock(&bridge().cmds);
    while c.is_empty() {
        c = bridge().cmd_ready.wait(c).unwrap_or_else(|e| e.into_inner())
    }
    std::mem::take(&mut *c)
}

/// The UI is over: readers of events hear of it, and commands go nowhere from here on.
/// True when the last command, `quit`, came before.
fn close(code: i32) -> bool {
    let b = bridge();
    let mut e = lock(&b.events);
    let mut cmds = lock(&b.cmds);
    e.quit |= cmds.iter().any(|c| matches!(c, Cmd::Quit));
    cmds.clear();
    e.closed.get_or_insert(code);
    b.ready.notify_all();
    e.quit
}

#[cfg(target_os = "macos")]
pub(crate) fn ended() -> bool {
    lock(&bridge().events).closed.is_some()
}

/// For a UI thread that will end the process when it goes on: closes, and holds it until the rest
/// of the program has sent `quit`, at most `limit`.
#[cfg(target_os = "linux")]
pub(crate) fn close_and_hold(limit: Duration) {
    if close(code::FAILED) {
        return;
    }
    let b = bridge();
    let e = lock(&b.events);
    let _ = b.ready.wait_timeout_while(e, limit, |e| !e.quit);
}

/// No panic may cross into the caller: it is a foreign language without unwinding.
fn guard<T>(broken: T, f: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(broken)
}

/// One line on standard error. `eprintln!` would panic where nobody reads it any more.
pub(crate) fn say(text: impl std::fmt::Display) {
    use std::io::Write;
    let _ = writeln!(std::io::stderr(), "runebridge: {text}");
}

/// What a panic says, without what the user wrote: a message put together at run time may quote the
/// string it stumbled over, so it ends at the first quote.
fn told(payload: &(dyn std::any::Any + Send)) -> &str {
    if let Some(fixed) = payload.downcast_ref::<&'static str>() {
        return fixed;
    }
    let made = payload.downcast_ref::<String>().map_or("no text", String::as_str);
    made.split(['`', '"', '\'', '\n']).next().unwrap_or_default().trim_end()
}

/// One plain line instead of Rust's own two, also for the threads Rune starts.
fn say_panics() {
    static ONCE: std::sync::Once = std::sync::Once::new();
    ONCE.call_once(|| {
        std::panic::set_hook(Box::new(|info| {
            let at = info.location().map(|l| format!(" ({}:{})", l.file(), l.line())).unwrap_or_default();
            say(format_args!("internal error: {}{at}", told(info.payload())));
        }))
    })
}

/// # Safety
/// `p` must point at `n` readable bytes, or be null with `n == 0`.
unsafe fn bytes<'a>(p: *const u8, n: usize) -> &'a [u8] {
    if p.is_null() || n == 0 { &[] } else { unsafe { std::slice::from_raw_parts(p, n) } }
}

#[unsafe(no_mangle)]
pub extern "C" fn rb_abi_version() -> u32 {
    wire::ABI
}

/// Runs the UI on the calling (main) thread until `quit`. `PROTOCOL.md` has the options.
/// 0, or 1 when the UI could not start or ended by itself, 2 for bad options, 3 after a panic;
/// standard error says why.
/// # Safety
/// See [`bytes`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rb_run(p: *const u8, n: usize) -> i32 {
    say_panics();
    let options = match wire::options(unsafe { bytes(p, n) }) {
        Ok(o) => o,
        Err(why) => {
            say(why);
            close(code::BAD_OPTIONS);
            return code::BAD_OPTIONS;
        }
    };
    {
        let mut e = lock(&bridge().events);
        if std::mem::replace(&mut e.running, true) {
            say("the UI runs already");
            return code::BAD_OPTIONS;
        }
        (e.closed, e.quit, e.woken) = (None, false, false);
        e.queue.clear();
    }
    let code = guard(code::PANICKED, || run(options));
    if code == code::PANICKED {
        say("the UI has stopped after an internal error");
    }
    close(code);
    *lock(&bridge().wake) = None;
    guard((), reg::clear);
    lock(&bridge().events).running = false;
    code
}

fn run(o: wire::Options) -> i32 {
    rune::ensure_el_hooks();
    view::forget_theme();
    let mut tx = rune::Tx::default();
    for font in &o.fonts {
        if tx.add_font(font.clone()).is_empty() {
            say("a font was refused")
        }
    }
    let ended = if o.headless { headless::run(o) } else { live::run(o) };
    match ended {
        Ok(()) => code::OK,
        Err(why) => {
            say(why);
            code::FAILED
        }
    }
}

/// Queues a batch of commands, whole or not at all. Any thread. 0, or `-1 - offset` of the first
/// byte that is wrong, or `i64::MIN` after a panic. Once the UI has ended every batch gets 0.
/// # Safety
/// See [`bytes`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rb_submit(p: *const u8, n: usize) -> i64 {
    let b = unsafe { bytes(p, n) };
    guard(PANICKED, || {
        let batch = wire::batch(b);
        let mut e = lock(&bridge().events);
        if e.closed.is_some() {
            if batch.is_ok_and(|cmds| cmds.iter().any(|c| matches!(c, Cmd::Quit))) {
                e.quit = true;
                bridge().ready.notify_all();
            }
            return 0;
        }
        match batch {
            Ok(cmds) => {
                let quits = cmds.iter().any(|c| matches!(c, Cmd::Quit));
                lock(&bridge().cmds).extend(cmds);
                drop(e);
                // While AppKit waits for the answer its loop may not get to commands.
                if quits {
                    end::answer();
                }
                wake_ui();
                0
            }
            Err(at) => -1 - at as i64,
        }
    })
}

/// The hot path: `n / 12` entries of `u32 id, f32 a, f32 b`. No tree, no queue, no view run.
/// 0, or -1 when an entry is broken or a number is not finite.
/// # Safety
/// See [`bytes`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rb_live(p: *const u8, n: usize) -> i64 {
    let b = unsafe { bytes(p, n) };
    guard(PANICKED, || {
        let mut r = wire::Rd::new(b);
        while !r.done() {
            let mut entry = || -> wire::R<()> {
                let (id, a, b) = (r.u32()?, r.f32()?, r.f32()?);
                reg::live(id).set(a, b);
                Ok(())
            };
            if entry().is_err() {
                return -1;
            }
        }
        0
    })
}

/// Waits up to `timeout_ms` (negative: for ever) for one event and copies it to `out`.
/// Above 0: its length. 0: timeout or `rb_wake`. -1: the UI has ended and the queue is empty.
/// `-2 - length`: `out` is too small; the event stays queued. `i64::MIN`: a panic.
/// # Safety
/// `out` must point at `cap` writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn rb_next_event(out: *mut u8, cap: usize, timeout_ms: i64) -> i64 {
    guard(PANICKED, || {
        let b = bridge();
        // A time so far away that the clock cannot hold it is no limit.
        let until = u64::try_from(timeout_ms).ok().and_then(|ms| Instant::now().checked_add(Duration::from_millis(ms)));
        let mut e = lock(&b.events);
        loop {
            if let Some(ev) = e.queue.front() {
                let len = ev.len();
                if len > cap {
                    return -2 - len as i64;
                }
                unsafe { std::ptr::copy_nonoverlapping(ev.as_ptr(), out, len) };
                e.queue.pop_front();
                return len as i64;
            }
            if e.closed.is_some() {
                return -1;
            }
            if std::mem::take(&mut e.woken) {
                return 0;
            }
            e = match until {
                None => b.ready.wait(e).unwrap_or_else(|p| p.into_inner()),
                Some(t) => {
                    let left = t.saturating_duration_since(Instant::now());
                    if left.is_zero() {
                        return 0;
                    }
                    b.ready.wait_timeout(e, left).unwrap_or_else(|p| p.into_inner()).0
                }
            }
        }
    })
}

/// Makes a waiting `rb_next_event`, or the next one, return 0. Any thread.
#[unsafe(no_mangle)]
pub extern "C" fn rb_wake() {
    guard((), || {
        lock(&bridge().events).woken = true;
        bridge().ready.notify_all()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_panic_is_told_without_the_text_it_stumbled_over() {
        let said = |f: fn()| told(&*std::panic::catch_unwind(f).unwrap_err()).to_string();
        let dictated = || std::hint::black_box("é, my secret".to_string());
        assert_eq!(said(|| panic!("a `fixed` text")), "a `fixed` text");
        let slice = std::panic::catch_unwind(|| dictated()[1..].len()).unwrap_err();
        assert!(!told(&*slice).contains("secret"), "{}", told(&*slice));
        let wrong = std::panic::catch_unwind(|| assert_eq!(dictated(), "")).unwrap_err();
        assert!(!told(&*wrong).contains("secret"), "{}", told(&*wrong));
        assert_eq!(
            said(|| _ = std::hint::black_box(vec![0])[7]),
            "index out of bounds: the len is 1 but the index is 7"
        );
    }
}
