//! NSWorkspace's "another app came to the front" notification and the worker that describes the app.
//! Same shape as the Windows tracker: the notification only forwards a process id, everything slow
//! happens on one low-priority thread.
use super::{is_ignored, lock_last, own_pid};
use crate::daemon::appicon;
use crate::daemon::paste::{self, Target};
use std::cell::RefCell;
use std::ptr::NonNull;
use std::sync::mpsc::{Receiver, channel};

use block2::RcBlock;
use objc2::rc::{Retained, autoreleasepool};
use objc2::runtime::{NSObjectProtocol, ProtocolObject};
use objc2_app_kit::{NSRunningApplication, NSWorkspace, NSWorkspaceApplicationKey, NSWorkspaceDidActivateApplicationNotification};
use objc2_foundation::NSNotification;

/// The registered observer. Its block owns the sender, so removing it also ends the worker.
struct Tracker(Retained<ProtocolObject<dyn NSObjectProtocol>>);

impl Drop for Tracker {
    fn drop(&mut self) {
        // SAFETY: the observer this thread added and has not removed yet.
        unsafe { NSWorkspace::sharedWorkspace().notificationCenter().removeObserver((*self.0).as_ref()) };
        *lock_last() = None;
    }
}

thread_local! {
    static TRACKER: RefCell<Option<Tracker>> = const { RefCell::new(None) };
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
    let (tx, rx) = channel::<libc::pid_t>();
    let spawned = std::thread::Builder::new().name("fg-icon".into()).stack_size(512 * 1024).spawn(move || worker(rx, px, on_change));
    if spawned.is_err() {
        return;
    }
    // Seed with the app in front now, so the first hotkey press already finds its icon.
    if let Some(t) = paste::capture_foreground() {
        let _ = tx.send(t.pid as libc::pid_t);
    }
    let activated = RcBlock::new(move |n: NonNull<NSNotification>| {
        // SAFETY: the notification is valid for the call, and the key is a constant of AppKit.
        let app = unsafe { n.as_ref().userInfo().and_then(|u| u.objectForKey(NSWorkspaceApplicationKey)) };
        if let Some(app) = app.and_then(|o| o.downcast::<NSRunningApplication>().ok()) {
            let _ = tx.send(app.processIdentifier());
        }
    });
    // SAFETY: the block takes the notification it is declared for; without a queue it runs where
    // NSWorkspace posts, on the main thread.
    let observer = unsafe {
        NSWorkspace::sharedWorkspace().notificationCenter().addObserverForName_object_queue_usingBlock(
            Some(NSWorkspaceDidActivateApplicationNotification),
            None,
            None,
            &activated,
        )
    };
    TRACKER.with(|t| *t.borrow_mut() = Some(Tracker(observer)));
}

/// The first of `pids` (newest first) that is a valid target, described.
fn describe_newest(pids: &[libc::pid_t], own: u32) -> Option<Target> {
    pids.iter().rev().find_map(|&pid| {
        let t = paste::describe(&*NSRunningApplication::runningApplicationWithProcessIdentifier(pid)?)?;
        (!is_ignored(&t, own)).then_some(t)
    })
}

fn worker(rx: Receiver<libc::pid_t>, px: u32, on_change: Box<dyn Fn() + Send>) {
    // SAFETY: affects only this thread.
    unsafe { libc::pthread_set_qos_class_self_np(libc::qos_class_t::QOS_CLASS_UTILITY, 0) };
    let own = own_pid();
    // Blocks while idle. A burst (Cmd-Tab through several apps) is handled as one: the newest app that
    // is a real target wins.
    while let Ok(first) = rx.recv() {
        let mut burst = vec![first];
        burst.extend(rx.try_iter());
        autoreleasepool(|_| {
            let Some(t) = describe_newest(&burst, own) else { return };
            let same = lock_last().as_ref().is_some_and(|l| l.hwnd == t.hwnd && l.exe_path == t.exe_path);
            if same {
                return;
            }
            appicon::prefetch(&t, px);
            *lock_last() = Some(t);
            on_change();
        });
    }
}
