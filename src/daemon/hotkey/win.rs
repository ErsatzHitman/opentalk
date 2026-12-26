//! Win32 shell of the hotkey matcher: the WH_KEYBOARD_LL hook thread, `PostMessageW` and the
//! Start-menu mask injection.
use super::{MATCHER, Outcome, VK_MASK, post};
use std::sync::TryLockError;
use std::sync::atomic::{AtomicU32, Ordering};

use windows::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_KEYBOARD, KEYBD_EVENT_FLAGS, KEYBDINPUT, KEYEVENTF_KEYUP, SendInput, VIRTUAL_KEY,
};
use windows::Win32::UI::WindowsAndMessaging::{
    CallNextHookEx, DispatchMessageW, GetMessageW, HC_ACTION, KBDLLHOOKSTRUCT, LLKHF_INJECTED,
    LLKHF_LOWER_IL_INJECTED, MSG, PostMessageW, PostThreadMessageW, SetWindowsHookExW, TranslateMessage,
    UnhookWindowsHookEx, WH_KEYBOARD_LL, WM_KEYDOWN, WM_KEYUP, WM_QUIT, WM_SYSKEYDOWN, WM_SYSKEYUP,
};

/// `dwExtraInfo` stamped on our own mask key so the hook never reacts to it ("OTK1").
const OWN_MAGIC: usize = 0x4F54_4B31;

/// Should the hook feed an event to the matcher? Our own keystrokes (the Start-menu mask and the
/// paste/focus taps from `paste.rs`) are never processed, even when injected input is allowed.
pub fn hook_accepts(extra_info: usize) -> bool {
    extra_info != OWN_MAGIC && extra_info != crate::daemon::paste::PASTE_EXTRA_INFO
}

static HOOK_THREAD: AtomicU32 = AtomicU32::new(0);

pub fn key_is_down(vk: u32) -> bool {
    // SAFETY: GetAsyncKeyState has no preconditions; any VK value is accepted.
    let s = unsafe { windows::Win32::UI::Input::KeyboardAndMouse::GetAsyncKeyState(vk as i32) };
    (s as u16) & 0x8000 != 0
}

/// Post to the daemon window. Allocation-free; safe to call from the hook.
pub fn post_message(hwnd: isize, msg: u32, wparam: usize, lparam: isize) {
    // SAFETY: PostMessageW is thread-safe; a stale/invalid HWND only makes it fail.
    let _ = unsafe { PostMessageW(Some(HWND(hwnd as *mut _)), msg, WPARAM(wparam), LPARAM(lparam)) };
}

/// Inject VK 0xE8 down/up so Windows sees "another key was pressed" and skips the Start menu.
fn inject_mask() {
    let key = |flags: KEYBD_EVENT_FLAGS| INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(VK_MASK as u16),
                wScan: 0,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: OWN_MAGIC,
            },
        },
    };
    let inputs = [key(KEYBD_EVENT_FLAGS(0)), key(KEYEVENTF_KEYUP)];
    // SAFETY: `inputs` is a valid slice of fully-initialised INPUT structs; size matches.
    unsafe { SendInput(&inputs, std::mem::size_of::<INPUT>() as i32) };
}

unsafe extern "system" fn hook_proc(code: i32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if code == HC_ACTION as i32 && lparam.0 != 0 {
        // SAFETY: for HC_ACTION the OS passes a valid KBDLLHOOKSTRUCT in lParam for the call.
        let kbd = unsafe { &*(lparam.0 as *const KBDLLHOOKSTRUCT) };
        let w = wparam.0 as u32;
        let down = w == WM_KEYDOWN || w == WM_SYSKEYDOWN;
        let up = w == WM_KEYUP || w == WM_SYSKEYUP;
        if (down || up) && hook_accepts(kbd.dwExtraInfo) {
            let injected = kbd.flags.0 & (LLKHF_INJECTED.0 | LLKHF_LOWER_IL_INJECTED.0) != 0;
            let out = match MATCHER.try_lock() {
                Ok(mut m) => m.step(kbd.vkCode, down, injected),
                Err(TryLockError::Poisoned(p)) => p.into_inner().step(kbd.vkCode, down, injected),
                // A setter holds the lock for microseconds; passing one key through is fine.
                Err(TryLockError::WouldBlock) => Outcome::default(),
            };
            for ev in out.events() {
                post(ev);
            }
            if out.mask {
                inject_mask();
            }
            if out.swallow {
                return LRESULT(1);
            }
        }
    }
    // SAFETY: forwarding the unmodified hook arguments.
    unsafe { CallNextHookEx(None, code, wparam, lparam) }
}

pub fn hook_thread_main(ready: std::sync::mpsc::Sender<Result<(), String>>) {
    // SAFETY: standard LL hook installation; the callback is a valid `extern "system"` fn and
    // this thread pumps messages for as long as the hook lives.
    let hook = match unsafe { SetWindowsHookExW(WH_KEYBOARD_LL, Some(hook_proc), None, 0) } {
        Ok(h) => h,
        Err(e) => {
            let _ = ready.send(Err(format!("SetWindowsHookExW failed: {e}")));
            return;
        }
    };
    // SAFETY: GetCurrentThreadId has no preconditions.
    let tid = unsafe { windows::Win32::System::Threading::GetCurrentThreadId() };
    HOOK_THREAD.store(tid, Ordering::SeqCst);
    let _ = ready.send(Ok(()));
    let mut msg = MSG::default();
    // SAFETY: plain message loop on the thread that owns the hook.
    unsafe {
        while GetMessageW(&mut msg, None, 0, 0).0 > 0 {
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        let _ = UnhookWindowsHookEx(hook);
    }
    HOOK_THREAD.store(0, Ordering::SeqCst);
}

/// Ask the hook thread to leave its message loop.
pub fn quit_hook_thread() {
    let tid = HOOK_THREAD.load(Ordering::SeqCst);
    if tid != 0 {
        // SAFETY: posting WM_QUIT to a thread id; failure just means the thread is gone.
        let _ = unsafe { PostThreadMessageW(tid, WM_QUIT, WPARAM(0), LPARAM(0)) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hook_filter_skips_own_keystrokes() {
        assert!(!hook_accepts(OWN_MAGIC));
        assert!(!hook_accepts(crate::daemon::paste::PASTE_EXTRA_INFO));
        assert!(hook_accepts(0));
        assert!(hook_accepts(0x1234));
    }
}
