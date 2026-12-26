//! The WinEvent hook and the worker that describes each new foreground window.
use super::{is_ignored, lock_last, own_pid};
use crate::daemon::appicon;
use crate::daemon::paste::{self, Target};
use std::cell::RefCell;
use std::sync::mpsc::{Receiver, Sender, channel};

use windows::Win32::Foundation::HWND;
use windows::Win32::System::Threading::{
    GetCurrentThread, SetThreadPriority, THREAD_MODE_BACKGROUND_BEGIN, THREAD_PRIORITY_LOWEST,
};
use windows::Win32::UI::Accessibility::{HWINEVENTHOOK, SetWinEventHook, UnhookWinEvent};
use windows::Win32::UI::WindowsAndMessaging::{
    EVENT_SYSTEM_FOREGROUND, GetForegroundWindow, OBJID_WINDOW, WINEVENT_OUTOFCONTEXT, WINEVENT_SKIPOWNPROCESS,
};

struct Tracker {
    hook: HWINEVENTHOOK,
}

impl Drop for Tracker {
    fn drop(&mut self) {
        HOOK_TX.with(|t| *t.borrow_mut() = None);
        // SAFETY: a hook this thread installed and has not removed yet.
        unsafe {
            let _ = UnhookWinEvent(self.hook);
        }
        // Dropping the sender (above) ends the worker's `recv`; it exits on its own.
        *lock_last() = None;
    }
}

thread_local! {
    static TRACKER: RefCell<Option<Tracker>> = const { RefCell::new(None) };
    /// The hook callback's way to the worker (the callback runs on the installing thread).
    static HOOK_TX: RefCell<Option<Sender<isize>>> = const { RefCell::new(None) };
}

/// Out-of-context hook callback: just hands the window to the worker (it runs inside the main
/// thread's message loop, so it must stay trivial).
unsafe extern "system" fn on_foreground(_hook: HWINEVENTHOOK, _event: u32, hwnd: HWND, id_object: i32, _id_child: i32, _thread: u32, _time: u32) {
    if id_object != OBJID_WINDOW.0 || hwnd.is_invalid() {
        return;
    }
    HOOK_TX.with(|t| {
        if let Some(tx) = t.borrow().as_ref() {
            let _ = tx.send(hwnd.0 as isize);
        }
    });
}

/// Start or stop tracking to match `enabled` (UI thread; idempotent). `px` is the icon size to
/// pre-resolve and `on_change` runs on the worker thread after a new app was published (it should
/// post a message to the UI thread).
pub fn configure(enabled: bool, px: u32, on_change: Box<dyn Fn() + Send>) {
    let running = TRACKER.with(|t| t.borrow().is_some());
    if enabled == running {
        return;
    }
    if !enabled {
        TRACKER.with(|t| *t.borrow_mut() = None);
        return;
    }
    let (tx, rx) = channel::<isize>();
    let spawned = std::thread::Builder::new().name("fg-icon".into()).stack_size(512 * 1024).spawn(move || worker(rx, px, on_change));
    if spawned.is_err() {
        return;
    }
    // SAFETY: an out-of-context hook with a static callback, removed in `Tracker::drop` on this thread.
    let hook = unsafe { SetWinEventHook(EVENT_SYSTEM_FOREGROUND, EVENT_SYSTEM_FOREGROUND, None, Some(on_foreground), 0, 0, WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS) };
    if hook.is_invalid() {
        return; // `tx` drops here: the worker ends
    }
    // Seed with the window in front now, so the first hotkey press already finds its icon.
    // SAFETY: trivially safe query.
    let fg = unsafe { GetForegroundWindow() };
    if !fg.is_invalid() {
        let _ = tx.send(fg.0 as isize);
    }
    HOOK_TX.with(|t| *t.borrow_mut() = Some(tx));
    TRACKER.with(|t| *t.borrow_mut() = Some(Tracker { hook }));
}

/// The first of `windows` (newest first) that is a valid target, described.
fn describe_newest(windows: &[isize], own: u32) -> Option<Target> {
    windows.iter().rev().find_map(|&h| {
        let t = paste::describe_window(HWND(h as *mut core::ffi::c_void))?;
        (!is_ignored(&t, own)).then_some(t)
    })
}

fn worker(rx: Receiver<isize>, px: u32, on_change: Box<dyn Fn() + Send>) {
    // SAFETY: affects only this thread. Background mode also lowers its I/O and memory priority.
    unsafe {
        let me = GetCurrentThread();
        if SetThreadPriority(me, THREAD_MODE_BACKGROUND_BEGIN).is_err() {
            let _ = SetThreadPriority(me, THREAD_PRIORITY_LOWEST);
        }
    }
    let own = own_pid();
    // Blocks while idle. A burst (Alt-Tab, a taskbar click) is handled as one: the newest window
    // that is a real target wins, which keeps an earlier real app when the burst ends on a shell
    // surface.
    while let Ok(first) = rx.recv() {
        let mut burst = vec![first];
        burst.extend(rx.try_iter());
        let Some(t) = describe_newest(&burst, own) else { continue };
        let same = lock_last().as_ref().is_some_and(|l| l.hwnd == t.hwnd && l.exe_path == t.exe_path);
        if same {
            continue;
        }
        appicon::prefetch(&t, px);
        *lock_last() = Some(t);
        on_change();
    }
}
