//! Win32 shell of the host: the hidden daemon window, its message loop and the system broadcasts.
use std::ffi::c_void;
use std::sync::atomic::{AtomicU32, Ordering};

use windows::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
use windows::Win32::System::Com::{COINIT_APARTMENTTHREADED, CoInitializeEx};
use windows::Win32::System::LibraryLoader::GetModuleHandleW;
use windows::Win32::UI::HiDpi::{DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2, SetProcessDpiAwarenessContext};
use windows::Win32::UI::WindowsAndMessaging::{
    ChangeWindowMessageFilterEx, CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW, KillTimer,
    MSG, MSGFLT_ALLOW, PostMessageW, PostQuitMessage, RegisterClassW, SetTimer, TranslateMessage, WINDOW_EX_STYLE,
    WM_DESTROY, WM_ENDSESSION, WM_SETTINGCHANGE, WM_TIMER, WNDCLASSW, WS_POPUP,
};
use windows::core::{HSTRING, PCWSTR};

use super::{on_message, query_phase, with_app};
use crate::core::ipc;
use crate::core::nav::Route;
use crate::daemon::hotkey;
use crate::log_warn;

// Window messages without a constant in the enabled `windows` features.
const WM_POWERBROADCAST: u32 = 0x0218;
const PBT_APMRESUMEAUTOMATIC: usize = 0x12;
const WM_WTSSESSION_CHANGE: u32 = 0x02B1;
const WTS_SESSION_LOCK: usize = 0x7;
const WTS_SESSION_UNLOCK: usize = 0x8;

/// The registered `TaskbarCreated` broadcast id (0 until the window exists).
static TASKBAR_CREATED: AtomicU32 = AtomicU32::new(0);

fn hwnd_of(h: isize) -> HWND {
    HWND(h as *mut c_void)
}

/// Post `msg` to the daemon window from any thread.
pub fn post(hwnd: isize, msg: u32, wparam: usize) {
    // SAFETY: PostMessageW on a window handle; a destroyed window just makes the call fail.
    unsafe {
        let _ = PostMessageW(Some(hwnd_of(hwnd)), msg, WPARAM(wparam), LPARAM(0));
    }
}

/// Repeating timer; replaces an existing timer with the same id.
pub fn set_timer(hwnd: isize, id: usize, ms: u32) {
    // SAFETY: timer on our own window.
    unsafe {
        SetTimer(Some(hwnd_of(hwnd)), id, ms, None);
    }
}

pub fn kill_timer(hwnd: isize, id: usize) {
    // SAFETY: as above; killing an absent timer just fails.
    unsafe {
        let _ = KillTimer(Some(hwnd_of(hwnd)), id);
    }
}

/// End [`run_loop`].
pub fn quit_loop() {
    // SAFETY: ends this thread's message loop.
    unsafe { PostQuitMessage(0) };
}

/// The hotkey to use when the configured one cannot be registered.
pub fn fallback_hotkey() -> String {
    "F8".into()
}

/// Windows needs no permission for the hook: a hotkey that does not start is unusable.
pub fn hotkey_waits(_hwnd: isize, _spec: &str) -> bool {
    false
}

/// Windows asks for no permissions, so there is no page to start with.
pub fn setup_route(_hidden: bool, _initial: Option<Route>) -> Option<Route> {
    None
}

/// Nothing to check up front: a microphone Windows withholds fails to start.
pub fn microphone_blocked() -> Option<(String, String)> {
    None
}

/// Process-wide setup before the first window.
pub fn init_process() {
    // SAFETY: process-wide DPI mode; the manifest normally set it already, in which case this fails harmlessly.
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok();
    }
}

/// The hidden daemon window, ready to receive IPC and the system broadcasts.
pub fn create_window() -> Result<isize, String> {
    let hwnd = create_hidden_window()?;
    TASKBAR_CREATED.store(crate::daemon::tray::taskbar_created_message(), Ordering::Relaxed);
    allow_ipc_from_lower_integrity(hwnd_of(hwnd));
    register_session_notifications(hwnd_of(hwnd));
    Ok(hwnd)
}

pub fn destroy_window(hwnd: isize) {
    // SAFETY: destroying our own window (it may already be gone).
    unsafe {
        let _ = DestroyWindow(hwnd_of(hwnd));
    }
}

/// IPC arrives through the window, so the instance lock has no part in it.
pub fn run_loop(_instance: &ipc::SingleInstanceGuard) {
    let mut msg = MSG::default();
    // SAFETY: standard message loop; GetMessageW blocks, so an idle daemon uses no CPU.
    unsafe {
        while GetMessageW(&mut msg, None, 0, 0).0 > 0 {
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }
}

unsafe extern "system" fn wndproc(hwnd: HWND, msg: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if msg == ipc::WM_OT_QUERY_PHASE {
        return LRESULT(query_phase() as isize);
    }
    if on_message(hwnd.0 as isize, msg, wparam.0, lparam.0) {
        return LRESULT(0);
    }
    // SAFETY: default handling of a message we do not own.
    unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) }
}

/// The system's own messages. `None`: not ours. `Some(false)`: the app was busy, so nothing ran.
pub fn dispatch_system(msg: u32, wparam: usize, lparam: isize) -> Option<bool> {
    match msg {
        WM_TIMER => Some(with_app(|a| a.on_timer(wparam))),
        WM_POWERBROADCAST if wparam == PBT_APMRESUMEAUTOMATIC => Some(with_app(|a| { a.reinstall_hook("resume"); })),
        // A swallowed hotkey released on the secure desktop never sends its key-up: end the press.
        WM_WTSSESSION_CHANGE if wparam == WTS_SESSION_LOCK => Some(with_app(|_| hotkey::reset())),
        WM_WTSSESSION_CHANGE if wparam == WTS_SESSION_UNLOCK => Some(with_app(|a| { a.reinstall_hook("unlock"); })),
        // The light/dark theme changed: re-add the tray icon so its glyph follows the taskbar
        // (the pill window receives the broadcast itself).
        WM_SETTINGCHANGE if is_color_set_change(LPARAM(lparam)) => Some(with_app(|a| {
            if let Some(t) = a.tray.as_mut() {
                t.readd();
            }
        })),
        m if m != 0 && m == TASKBAR_CREATED.load(Ordering::Relaxed) => Some(with_app(|a| {
            if let Some(t) = a.tray.as_mut() {
                t.readd();
            }
        })),
        WM_ENDSESSION if wparam != 0 => Some(with_app(|a| a.quit())),
        WM_DESTROY => {
            // SAFETY: normal teardown of the main window.
            unsafe { PostQuitMessage(0) };
            Some(true)
        }
        _ => None,
    }
}

/// `WM_SETTINGCHANGE` with `lParam` = "ImmersiveColorSet" (light/dark theme switch).
fn is_color_set_change(lparam: LPARAM) -> bool {
    if lparam.0 == 0 {
        return false;
    }
    // SAFETY: for WM_SETTINGCHANGE a non-null lParam points to a NUL-terminated UTF-16 string
    // that stays valid for the duration of the call; `wide_eq` stops at the first mismatch or NUL.
    unsafe { wide_eq(lparam.0 as *const u16, "ImmersiveColorSet") }
}

/// Compare a NUL-terminated UTF-16 string with `s`.
///
/// # Safety
/// `p` must point to a readable NUL-terminated UTF-16 string.
unsafe fn wide_eq(p: *const u16, s: &str) -> bool {
    let mut i = 0;
    for w in s.encode_utf16() {
        // SAFETY: every unit read so far was non-NUL, so `p + i` is still inside the string.
        if unsafe { *p.add(i) } != w {
            return false;
        }
        i += 1;
    }
    // SAFETY: as above.
    unsafe { *p.add(i) == 0 }
}

/// Let lower-integrity processes (a non-elevated second instance or Settings window while the
/// daemon itself runs elevated) post our IPC messages, which UIPI would otherwise drop.
fn allow_ipc_from_lower_integrity(hwnd: HWND) {
    let taskbar = TASKBAR_CREATED.load(Ordering::Relaxed);
    let msgs = (ipc::WM_OT_RELOAD..=ipc::WM_OT_LAST).chain((taskbar != 0).then_some(taskbar));
    for m in msgs {
        // SAFETY: changes the message filter of our own window only.
        if let Err(e) = unsafe { ChangeWindowMessageFilterEx(hwnd, m, MSGFLT_ALLOW, None) } {
            log_warn!("cannot allow message {m:#x} from lower-integrity senders: {e}");
        }
    }
}

/// Session lock/unlock notifications (to reinstall the hook after an unlock).
fn register_session_notifications(hwnd: HWND) {
    use windows::Win32::System::RemoteDesktop::{NOTIFY_FOR_THIS_SESSION, WTSRegisterSessionNotification};
    // SAFETY: registers our own window; the registration ends when the window is destroyed.
    if let Err(e) = unsafe { WTSRegisterSessionNotification(hwnd, NOTIFY_FOR_THIS_SESSION) } {
        log_warn!("session notifications unavailable: {e}");
    }
}

fn create_hidden_window() -> Result<isize, String> {
    let class = HSTRING::from(ipc::DAEMON_WINDOW_CLASS);
    // SAFETY: registering a class and creating a hidden top-level window on this thread. A
    // top-level (not message-only) window is required to receive the `TaskbarCreated` broadcast.
    unsafe {
        let inst = GetModuleHandleW(PCWSTR::null()).map_err(|e| e.to_string())?;
        let wc = WNDCLASSW {
            lpfnWndProc: Some(wndproc),
            hInstance: inst.into(),
            lpszClassName: PCWSTR(class.as_ptr()),
            ..Default::default()
        };
        if RegisterClassW(&wc) == 0 {
            return Err("RegisterClassW failed".into());
        }
        let hwnd = CreateWindowExW(
            WINDOW_EX_STYLE(0),
            &class,
            &HSTRING::from("OpenTalk Daemon"),
            WS_POPUP,
            0,
            0,
            0,
            0,
            None,
            None,
            Some(inst.into()),
            None,
        )
        .map_err(|e| e.to_string())?;
        Ok(hwnd.0 as isize)
    }
}
