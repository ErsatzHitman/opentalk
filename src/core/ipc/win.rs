//! Windows transport: window messages to the daemon's hidden window, found by class name.
use windows::Win32::Foundation::{CloseHandle, ERROR_ACCESS_DENIED, ERROR_ALREADY_EXISTS, GetLastError, HANDLE, HWND, LPARAM, WPARAM};
use windows::Win32::System::Threading::CreateMutexW;
use windows::Win32::UI::WindowsAndMessaging::{
    AllowSetForegroundWindow, FindWindowExW, FindWindowW, GetWindowThreadProcessId, HWND_MESSAGE, PostMessageW,
    SMTO_ABORTIFHUNG, SendMessageTimeoutW,
};
use windows::core::{HSTRING, PCWSTR};

use super::{DaemonPhase, IpcMsg, WM_OT_QUERY_PHASE};

pub const DAEMON_WINDOW_CLASS: &str = "OpenTalkDaemon";
pub const SINGLE_INSTANCE_MUTEX: &str = "Local\\OpenTalk.Daemon";

/// Ask the running daemon what it is doing. `None`: no daemon, no answer within 2 s, or it was
/// momentarily busy (retry). Bench/automation only; the daemon never calls this.
pub fn query_daemon_phase() -> Option<DaemonPhase> {
    query_phase_of(DAEMON_WINDOW_CLASS)
}

fn query_phase_of(class: &str) -> Option<DaemonPhase> {
    let hwnd = find_window(class)?;
    let mut reply = 0usize;
    // SAFETY: SendMessageTimeoutW to a window handle; a stale handle or a hung receiver just
    // makes it fail, and `reply` outlives the call.
    let ok = unsafe { SendMessageTimeoutW(hwnd, WM_OT_QUERY_PHASE, WPARAM(0), LPARAM(0), SMTO_ABORTIFHUNG, 2000, Some(&mut reply)) };
    if ok.0 == 0 { None } else { DaemonPhase::from_code(reply) }
}

/// Post `msg` to the running daemon. Returns false if no daemon window exists.
pub fn notify_daemon(msg: IpcMsg) -> bool {
    post_to(DAEMON_WINDOW_CLASS, msg)
}

/// True if a daemon window is currently registered.
pub fn daemon_running() -> bool {
    find_window(DAEMON_WINDOW_CLASS).is_some()
}

fn post_to(class: &str, msg: IpcMsg) -> bool {
    let Some(hwnd) = find_window(class) else { return false };
    if matches!(msg, IpcMsg::OpenPage(_)) {
        allow_foreground(hwnd);
    }
    let (id, wparam) = msg.encode();
    // SAFETY: plain PostMessageW to a window handle; a stale handle just makes the call fail.
    unsafe { PostMessageW(Some(hwnd), id, WPARAM(wparam), LPARAM(0)).is_ok() }
}

/// Let the process that owns `hwnd` take the foreground: the popup it is about to open for us
/// needs the keyboard, and Windows only grants that to the process the user is working with (or
/// one it delegates to). Harmless when this process has no foreground right to give.
fn allow_foreground(hwnd: HWND) {
    let mut pid = 0u32;
    // SAFETY: `pid` outlives the call; a stale handle just leaves it 0.
    unsafe {
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
        if pid != 0 {
            let _ = AllowSetForegroundWindow(pid);
        }
    }
}

/// Find a top-level window of `class`, falling back to message-only windows
/// (`FindWindowW` never returns those).
fn find_window(class: &str) -> Option<HWND> {
    let class = HSTRING::from(class);
    // SAFETY: the HSTRING outlives both calls; null window title matches any.
    unsafe {
        if let Ok(h) = FindWindowW(&class, PCWSTR::null())
            && !h.is_invalid()
        {
            return Some(h);
        }
        match FindWindowExW(Some(HWND_MESSAGE), None, &class, PCWSTR::null()) {
            Ok(h) if !h.is_invalid() => Some(h),
            _ => None,
        }
    }
}

/// Holds the single-instance mutex; the lock is released when dropped (or the process exits).
pub struct SingleInstanceGuard(HANDLE);

// SAFETY: a mutex kernel handle is valid on any thread; we only ever close it.
unsafe impl Send for SingleInstanceGuard {}
unsafe impl Sync for SingleInstanceGuard {}

impl Drop for SingleInstanceGuard {
    fn drop(&mut self) {
        // SAFETY: the handle was returned by CreateMutexW and is closed exactly once.
        unsafe {
            let _ = CloseHandle(self.0);
        }
    }
}

/// Take the process-wide single-instance lock. `None` means another daemon already holds it.
/// Access denied means a daemon at a higher integrity level (elevated) holds it, so that also
/// counts as taken. Any other failure to create it fails open with a guard that owns nothing,
/// so a broken environment never locks the user out of the app.
pub fn acquire_single_instance() -> Option<SingleInstanceGuard> {
    acquire_named(SINGLE_INSTANCE_MUTEX)
}

fn acquire_named(name: &str) -> Option<SingleInstanceGuard> {
    // SAFETY: the HSTRING outlives the call; GetLastError is read immediately after, before
    // any other Win32 call can overwrite it.
    unsafe {
        match CreateMutexW(None, false, &HSTRING::from(name)) {
            Ok(h) => {
                if GetLastError() == ERROR_ALREADY_EXISTS {
                    let _ = CloseHandle(h);
                    None
                } else {
                    Some(SingleInstanceGuard(h))
                }
            }
            Err(e) if e.code() == ERROR_ACCESS_DENIED.to_hresult() => None,
            Err(_) => Some(SingleInstanceGuard(HANDLE::default())),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::{WM_APP, WM_OT_OPEN_PAGE, WM_OT_QUIT, WM_OT_RELOAD};
    use crate::core::nav::Route;
    use windows::Win32::Foundation::LRESULT;
    use windows::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, MSG, PM_REMOVE, PeekMessageW, RegisterClassW,
        UnregisterClassW, WINDOW_EX_STYLE, WNDCLASSW, WS_POPUP,
    };

    #[test]
    fn no_window_means_not_running() {
        assert!(find_window("OpenTalkTestNoSuchClass").is_none());
        assert_eq!(query_phase_of("OpenTalkTestNoSuchClass"), None);
        assert!(!post_to("OpenTalkTestNoSuchClass", IpcMsg::Reload));
    }

    #[test]
    fn single_instance_mutex_excludes_second_holder() {
        let name = format!(r"Local\OpenTalk.Test.{}", std::process::id());
        let first = acquire_named(&name).expect("first acquire");
        assert!(acquire_named(&name).is_none(), "second acquire must fail while held");
        drop(first);
        let again = acquire_named(&name);
        assert!(again.is_some(), "released on drop");
    }

    unsafe extern "system" fn proc(h: HWND, m: u32, w: WPARAM, l: LPARAM) -> LRESULT {
        // SAFETY: forwarding to the default procedure with the same arguments.
        unsafe { DefWindowProcW(h, m, w, l) }
    }

    /// Create a window of a unique class, post to it by class name, receive it.
    fn roundtrip(message_only: bool) {
        let class = format!("OpenTalkTest{}{}", if message_only { "Msg" } else { "Top" }, std::process::id());
        let class_w = HSTRING::from(class.as_str());
        // SAFETY: standard window class registration / creation on this thread; the window is
        // destroyed and the class unregistered before returning.
        unsafe {
            let inst = GetModuleHandleW(PCWSTR::null()).unwrap();
            let wc = WNDCLASSW {
                lpfnWndProc: Some(proc),
                hInstance: inst.into(),
                lpszClassName: PCWSTR(class_w.as_ptr()),
                ..Default::default()
            };
            assert_ne!(RegisterClassW(&wc), 0);
            let parent = message_only.then_some(HWND_MESSAGE);
            let hwnd = CreateWindowExW(
                WINDOW_EX_STYLE(0), &class_w, PCWSTR::null(), WS_POPUP, 0, 0, 0, 0, parent, None, Some(inst.into()), None,
            )
            .unwrap();

            assert!(find_window(&class).is_some());
            assert!(post_to(&class, IpcMsg::Reload));
            assert!(post_to(&class, IpcMsg::OpenPage(Route::Settings(crate::core::nav::Section::SpeechToText))));
            assert!(post_to(&class, IpcMsg::Quit));

            let mut m = MSG::default();
            assert!(PeekMessageW(&mut m, Some(hwnd), WM_APP, WM_APP + 0x100, PM_REMOVE).as_bool());
            assert_eq!((m.message, m.wParam.0), (WM_OT_RELOAD, 0));
            assert!(PeekMessageW(&mut m, Some(hwnd), WM_APP, WM_APP + 0x100, PM_REMOVE).as_bool());
            assert_eq!(m.message, WM_OT_OPEN_PAGE);
            assert_eq!(Route::decode(m.wParam.0), Some(Route::Settings(crate::core::nav::Section::SpeechToText)));
            assert!(PeekMessageW(&mut m, Some(hwnd), WM_APP, WM_APP + 0x100, PM_REMOVE).as_bool());
            assert_eq!(m.message, WM_OT_QUIT);

            let _ = DestroyWindow(hwnd);
            let _ = UnregisterClassW(&class_w, Some(inst.into()));
        }
        assert!(find_window(&class).is_none());
    }

    #[test]
    #[ignore = "desktop: creates a hidden window"]
    fn desktop_post_reaches_top_level_window() {
        roundtrip(false);
    }

    #[test]
    #[ignore = "desktop: creates a message-only window"]
    fn desktop_post_reaches_message_only_window() {
        roundtrip(true);
    }
}
