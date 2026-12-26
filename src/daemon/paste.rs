//! Text insertion + target capture. TASK win-output implements. Port of OpenWhispr
//! windows-fast-paste.c + clipboard.js Windows path, plus improvements (docs/PLAN.md §8):
//! clipboard snapshot/restore (HGLOBAL and standard GDI formats), clipboard-history exclusion formats,
//! wait (<= 1.5 s) for physically held modifiers instead of injecting key-ups, restore focus to the
//! captured HWND, Ctrl+Shift+V for terminals, UIPI (elevated target) detection, restore after 500 ms
//! only if GetClipboardSequenceNumber is unchanged. The order of these steps is `paste/flow.rs`, shared with
//! macOS; this file supplies the Win32 side.

mod flow;
mod graphics;

use std::ffi::c_void;
use std::sync::OnceLock;
use std::thread;
use std::time::{Duration, Instant};

use windows::Win32::Foundation::{
    CloseHandle, E_ACCESSDENIED, ERROR_ACCESS_DENIED, GetLastError, GlobalFree, HANDLE, HGLOBAL, HWND, LPARAM,
};
use windows::Win32::Security::{
    GetSidSubAuthority, GetSidSubAuthorityCount, GetTokenInformation, TOKEN_MANDATORY_LABEL,
    TOKEN_QUERY, TokenIntegrityLevel,
};
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, EnumClipboardFormats, GetClipboardData,
    GetClipboardFormatNameW, GetClipboardSequenceNumber, OpenClipboard, RegisterClipboardFormatW,
    SetClipboardData,
};
use windows::Win32::System::Memory::{
    GMEM_MOVEABLE, GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock,
};
use windows::Win32::System::Threading::{
    AttachThreadInput, GetCurrentProcess, GetCurrentThreadId, OpenProcess, OpenProcessToken,
    PROCESS_NAME_WIN32, PROCESS_QUERY_LIMITED_INFORMATION, QueryFullProcessImageNameW,
};
use windows::Win32::UI::Input::KeyboardAndMouse::{
    GetAsyncKeyState, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBD_EVENT_FLAGS, KEYBDINPUT,
    KEYEVENTF_KEYUP, MAPVK_VK_TO_VSC, MapVirtualKeyW, SendInput, VIRTUAL_KEY, VK_CONTROL,
    VK_LCONTROL, VK_LMENU, VK_LSHIFT, VK_LWIN, VK_MENU, VK_RCONTROL, VK_RMENU, VK_RSHIFT, VK_RWIN,
    VK_SHIFT, VK_V, VK_F24,
};
use windows::Win32::UI::WindowsAndMessaging::{
    ASFW_ANY, AllowSetForegroundWindow, BringWindowToTop, CreateWindowExW, DestroyWindow, EnumChildWindows,
    GA_ROOTOWNER, GetAncestor, GetClassNameW, GetForegroundWindow, GetWindowThreadProcessId,
    HWND_MESSAGE, IsIconic, IsWindow, SW_RESTORE, SetForegroundWindow, ShowWindow, WINDOW_EX_STYLE,
    WS_POPUP,
};
use windows::core::{BOOL, PCWSTR, PWSTR, w};

pub use super::paste_types::*;
#[allow(unused_imports)] // `paste_text` is for callers without a cancel flag
pub use flow::{discard_clipboard_snapshot, paste_text, paste_text_cancellable, prepare_clipboard_snapshot};
#[cfg(test)]
use flow::{PREFETCH, PrefetchState, RESTORE_DELAY, abandon_pending, acquire_pending, paste_inner};
use flow::{ClipRead, ClipSource, PasteEnv, SEND_FAILED_REASON, SNAPSHOT_CAP, SendError};

/// `dwExtraInfo` stamped on the keystrokes we inject ("OTPS"), so our own hook can recognise them.
pub const PASTE_EXTRA_INFO: usize = 0x4F54_5053;

const ELEVATED_REASON: &str = "Text copied \u{2014} the target app is running as administrator";

const TERMINAL_CLASSES: &[&str] = &[
    "ConsoleWindowClass",
    "CASCADIA_HOSTING_WINDOW_CLASS",
    "mintty",
    "VirtualConsoleClass",
    "PuTTY",
    "Alacritty",
    "org.wezfurlong.wezterm",
    "Hyper",
    "TMobaXterm",
    "kitty",
];

/// Electron-based terminals share `Chrome_WidgetWin_1`, so they are matched by exe name.
const TERMINAL_EXES: &[&str] = &[
    "termius.exe",
    "tabby.exe",
    "wave.exe",
    "rio.exe",
    "windowsterminal.exe",
    "wezterm-gui.exe",
    "alacritty.exe",
];

/// Terminal emulators paste with Ctrl+Shift+V. Matching is ASCII case-insensitive.
pub fn is_terminal(class_name: &str, exe_name: &str) -> bool {
    TERMINAL_CLASSES.iter().any(|c| c.eq_ignore_ascii_case(class_name))
        || TERMINAL_EXES.iter().any(|e| e.eq_ignore_ascii_case(exe_name))
}

// ---------------------------------------------------------------------------------------------
// Target capture
// ---------------------------------------------------------------------------------------------

fn to_hwnd(h: isize) -> HWND {
    HWND(h as *mut c_void)
}

pub(crate) fn class_of(hwnd: HWND) -> String {
    let mut buf = [0u16; 256];
    // SAFETY: buf is a valid, writable slice for the duration of the call.
    let n = unsafe { GetClassNameW(hwnd, &mut buf) };
    String::from_utf16_lossy(&buf[..n.max(0) as usize])
}

pub(crate) fn pid_of(hwnd: HWND) -> u32 {
    let mut pid = 0u32;
    // SAFETY: `pid` is a valid out pointer.
    unsafe { GetWindowThreadProcessId(hwnd, Some(&mut pid)) };
    pid
}

/// Full image path of `pid` (needs only PROCESS_QUERY_LIMITED_INFORMATION).
pub(crate) fn exe_path_of(pid: u32) -> Option<String> {
    // SAFETY: plain Win32 calls; the handle is closed before returning.
    unsafe {
        let h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?;
        let mut buf = vec![0u16; 1024];
        let mut len = buf.len() as u32;
        let r = QueryFullProcessImageNameW(h, PROCESS_NAME_WIN32, PWSTR(buf.as_mut_ptr()), &mut len);
        let _ = CloseHandle(h);
        r.ok()?;
        Some(String::from_utf16_lossy(&buf[..len as usize]))
    }
}

pub(crate) fn file_name(path: &str) -> &str {
    path.rsplit(['\\', '/']).next().unwrap_or(path)
}

struct ChildSearch {
    frame_pid: u32,
    /// Process of the first child window owned by another process.
    any_pid: u32,
    /// Process owning a `Windows.UI.Core.CoreWindow` child.
    core_pid: u32,
}

unsafe extern "system" fn enum_child(hwnd: HWND, lparam: LPARAM) -> BOOL {
    // SAFETY: lparam is the address of the ChildSearch owned by `resolve_uwp_pid`, alive for the
    // whole (synchronous) EnumChildWindows call.
    let s = unsafe { &mut *(lparam.0 as *mut ChildSearch) };
    let pid = pid_of(hwnd);
    if pid != 0 && pid != s.frame_pid {
        if s.any_pid == 0 {
            s.any_pid = pid;
        }
        if class_of(hwnd) == "Windows.UI.Core.CoreWindow" {
            s.core_pid = pid;
            return BOOL(0);
        }
    }
    BOOL(1)
}

/// UWP apps are hosted by `ApplicationFrameHost.exe`; the real app owns a CoreWindow child.
fn resolve_uwp_pid(frame: HWND, frame_pid: u32) -> u32 {
    let mut s = ChildSearch { frame_pid, any_pid: 0, core_pid: 0 };
    // SAFETY: the callback only dereferences `s`, which outlives the call.
    unsafe {
        let _ = EnumChildWindows(Some(frame), Some(enum_child), LPARAM(&mut s as *mut _ as isize));
    }
    if s.core_pid != 0 { s.core_pid } else if s.any_pid != 0 { s.any_pid } else { frame_pid }
}

const SECURITY_MANDATORY_MEDIUM_RID: u32 = 0x2000;
const SECURITY_MANDATORY_HIGH_RID: u32 = 0x3000;

/// Integrity RID of a process token (`token` must have TOKEN_QUERY).
fn token_integrity(token: HANDLE) -> Option<u32> {
    let mut len = 0u32;
    // SAFETY: first call only queries the required size; the second writes into an 8-byte aligned
    // buffer of exactly that size, which holds a TOKEN_MANDATORY_LABEL followed by its SID.
    unsafe {
        let _ = GetTokenInformation(token, TokenIntegrityLevel, None, 0, &mut len);
        if len == 0 {
            return None;
        }
        let mut buf = vec![0u64; (len as usize).div_ceil(8)];
        GetTokenInformation(
            token,
            TokenIntegrityLevel,
            Some(buf.as_mut_ptr() as *mut c_void),
            len,
            &mut len,
        )
        .ok()?;
        let label = &*(buf.as_ptr() as *const TOKEN_MANDATORY_LABEL);
        let sid = label.Label.Sid;
        if sid.is_invalid() {
            return None;
        }
        let count = *GetSidSubAuthorityCount(sid);
        if count == 0 {
            return None;
        }
        Some(*GetSidSubAuthority(sid, count as u32 - 1))
    }
}

fn our_integrity() -> u32 {
    static LEVEL: OnceLock<u32> = OnceLock::new();
    *LEVEL.get_or_init(|| {
        // SAFETY: querying our own pseudo-handle token.
        unsafe {
            let mut tok = HANDLE::default();
            if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut tok).is_err() {
                return SECURITY_MANDATORY_MEDIUM_RID;
            }
            let lvl = token_integrity(tok).unwrap_or(SECURITY_MANDATORY_MEDIUM_RID);
            let _ = CloseHandle(tok);
            lvl
        }
    })
}

/// True when `pid` runs at a higher integrity level than this process (UIPI would drop our
/// injected keystrokes). Access-denied while opening it counts as elevated.
fn is_elevated_pid(pid: u32) -> bool {
    let ours = our_integrity();
    let denied = |e: &windows::core::Error| e.code() == E_ACCESSDENIED;
    // SAFETY: handle is closed on every path.
    unsafe {
        let proc = match OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) {
            Ok(h) => h,
            Err(e) => return denied(&e) && ours < SECURITY_MANDATORY_HIGH_RID,
        };
        let mut tok = HANDLE::default();
        let r = OpenProcessToken(proc, TOKEN_QUERY, &mut tok);
        let _ = CloseHandle(proc);
        match r {
            Ok(()) => {
                let lvl = token_integrity(tok);
                let _ = CloseHandle(tok);
                lvl.is_some_and(|l| l > ours)
            }
            Err(e) => denied(&e) && ours < SECURITY_MANDATORY_HIGH_RID,
        }
    }
}

/// Describe an arbitrary top-level window as a paste target.
pub(crate) fn describe_window(hwnd: HWND) -> Option<Target> {
    let frame_pid = pid_of(hwnd);
    if frame_pid == 0 {
        return None;
    }
    let class_name = class_of(hwnd);
    let mut pid = frame_pid;
    let mut exe_path = exe_path_of(pid).unwrap_or_default();
    if file_name(&exe_path).eq_ignore_ascii_case("ApplicationFrameHost.exe") {
        let real = resolve_uwp_pid(hwnd, frame_pid);
        if real != frame_pid {
            if let Some(p) = exe_path_of(real) {
                pid = real;
                exe_path = p;
            }
        }
    }
    let exe_name = file_name(&exe_path).to_ascii_lowercase();
    let is_terminal = is_terminal(&class_name, &exe_name);
    Some(Target {
        hwnd: hwnd.0 as isize,
        pid,
        elevated: is_elevated_pid(pid),
        exe_path,
        exe_name,
        class_name,
        is_terminal,
    })
}

/// Foreground window at hotkey time (resolves UWP ApplicationFrameHost to the real app process).
pub fn capture_foreground() -> Option<Target> {
    // SAFETY: trivially safe query.
    let hwnd = unsafe { GetForegroundWindow() };
    if hwnd.is_invalid() {
        return None;
    }
    describe_window(hwnd)
}

// ---------------------------------------------------------------------------------------------
// Clipboard
// ---------------------------------------------------------------------------------------------

const CF_TEXT: u32 = 1;
const CF_BITMAP: u32 = 2;
const CF_METAFILEPICT: u32 = 3;
const CF_OEMTEXT: u32 = 7;
const CF_PALETTE: u32 = 9;
const CF_UNICODETEXT: u32 = 13;
const CF_ENHMETAFILE: u32 = 14;
const CF_OWNERDISPLAY: u32 = 0x80;
const CF_DSPTEXT: u32 = 0x81;
const CF_DSPBITMAP: u32 = 0x82;
const CF_DSPMETAFILEPICT: u32 = 0x83;
const CF_DSPENHMETAFILE: u32 = 0x8E;

/// Owner-drawn and private GDI formats have no safe, general way to copy them.
fn skip_format(fmt: u32) -> bool {
    matches!(
        fmt,
        CF_OWNERDISPLAY
    ) || (0x300..=0x3FF).contains(&fmt) // CF_GDIOBJFIRST..LAST
}

/// OLE bookkeeping formats that point into the previous owner's process.
const SKIPPED_REGISTERED: &[&str] =
    &["DataObject", "Ole Private Data", "OleClipboardPersistOnFlush", "Link Source"];

fn format_name(fmt: u32) -> String {
    let mut buf = [0u16; 128];
    // SAFETY: valid writable slice.
    let n = unsafe { GetClipboardFormatNameW(fmt, &mut buf) };
    String::from_utf16_lossy(&buf[..n.max(0) as usize])
}

fn register_format(name: PCWSTR) -> u32 {
    // SAFETY: `name` is a NUL-terminated wide literal.
    unsafe { RegisterClipboardFormatW(name) }
}

/// Hidden message-only window that owns the clipboard while we write to it. `SetClipboardData`
/// fails for a NULL owner, so every clipboard session creates one on its own thread.
struct Owner(HWND);

impl Owner {
    fn new() -> Option<Owner> {
        // SAFETY: STATIC is a predefined class; the window is destroyed in Drop on this thread.
        let hwnd = unsafe {
            CreateWindowExW(
                WINDOW_EX_STYLE(0),
                w!("STATIC"),
                PCWSTR::null(),
                WS_POPUP,
                0,
                0,
                0,
                0,
                Some(HWND_MESSAGE),
                None,
                None,
                None,
            )
        }
        .ok()?;
        Some(Owner(hwnd))
    }
}

impl Drop for Owner {
    fn drop(&mut self) {
        // SAFETY: window was created on this thread.
        unsafe {
            let _ = DestroyWindow(self.0);
        }
    }
}

/// How long [`Clipboard::open_with`] keeps trying while another app holds the clipboard.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum OpenPatience {
    /// 10 tries, 10 ms apart (90 ms of waiting): the paste path.
    Fast,
    /// 10 tries with exponential backoff, 10 ms doubling to 160 ms (950 ms of waiting): the
    /// restore, which is off the critical path and must not lose the user's data.
    Patient,
}

impl OpenPatience {
    const ATTEMPTS: u32 = 10;

    /// Pause after failed attempt number `attempt` (0-based); `None` once the attempts are used up.
    fn delay_after(self, attempt: u32) -> Option<Duration> {
        if attempt + 1 >= Self::ATTEMPTS {
            return None;
        }
        let ms = match self {
            OpenPatience::Fast => 10,
            OpenPatience::Patient => (10u64 << attempt.min(4)).min(160),
        };
        Some(Duration::from_millis(ms))
    }
}

/// An open clipboard (closed on drop).
struct Clipboard;

impl Clipboard {
    /// OpenClipboard fails while another app holds it: retried on the [`OpenPatience::Fast`]
    /// schedule (10 tries x 10 ms), which keeps the paste path quick.
    ///
    /// Trade-off: the prefetch keeps the clipboard open while a delay-rendering owner (an Excel
    /// range) renders every format, which can take seconds. Whatever opens the clipboard meanwhile
    /// fails once its schedule runs out. A paste never does (it waits for the prefetch first); a
    /// restore retries for about a second ([`OpenPatience::Patient`]) and is lost, with a warning,
    /// if the owner is slower than that, leaving the dictation text on the clipboard.
    fn open(owner: &Owner) -> Option<Clipboard> {
        Self::open_with(owner, OpenPatience::Fast)
    }

    fn open_with(owner: &Owner, patience: OpenPatience) -> Option<Clipboard> {
        let mut attempt = 0;
        loop {
            // SAFETY: owner window is valid for the lifetime of the guard's use.
            if unsafe { OpenClipboard(Some(owner.0)) }.is_ok() {
                return Some(Clipboard);
            }
            thread::sleep(patience.delay_after(attempt)?);
            attempt += 1;
        }
    }

    /// Place `bytes` on the (already emptied) clipboard under `fmt`.
    fn set(&self, fmt: u32, bytes: &[u8]) -> bool {
        if graphics::supported(fmt) { return graphics::set(fmt, bytes); }
        // SAFETY: standard HGLOBAL hand-off; on success the clipboard owns the memory, on failure
        // we free it. `h` is locked only while copying.
        unsafe {
            let Ok(h) = GlobalAlloc(GMEM_MOVEABLE, bytes.len().max(1)) else {
                return false;
            };
            let p = GlobalLock(h);
            if p.is_null() {
                let _ = GlobalFree(Some(h));
                return false;
            }
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), p as *mut u8, bytes.len());
            let _ = GlobalUnlock(h);
            if SetClipboardData(fmt, Some(HANDLE(h.0))).is_err() {
                let _ = GlobalFree(Some(h));
                return false;
            }
            true
        }
    }

    fn empty(&self) -> bool {
        // SAFETY: clipboard is open.
        unsafe { EmptyClipboard() }.is_ok()
    }
}

impl Drop for Clipboard {
    fn drop(&mut self) {
        // SAFETY: we hold the clipboard.
        unsafe {
            let _ = CloseClipboard();
        }
    }
}

/// Owned bytes for restorable HGLOBAL and standard GDI clipboard formats.
#[derive(Debug, Default, PartialEq, Eq)]
pub(crate) struct Snapshot {
    formats: Vec<(u32, Vec<u8>)>,
}

#[cfg(test)]
impl Snapshot {
    pub(crate) fn format_count(&self) -> usize {
        self.formats.len()
    }

    /// Some data, for the shared tests.
    pub(crate) fn sample(bytes: &[u8]) -> Snapshot {
        Snapshot { formats: vec![(CF_UNICODETEXT, bytes.to_vec())] }
    }
}

/// Read every restorable format. `None` when the clipboard can't be opened or holds too much data.
#[cfg(test)]
pub(crate) fn snapshot_clipboard() -> Option<Snapshot> {
    match read_clipboard_snapshot(SNAPSHOT_CAP)?.0 {
        ClipRead::Data(s) => Some(s),
        _ => None,
    }
}

/// One pass over the clipboard. `None`: it could not be opened. Data is copied while the total
/// stays within `keep_cap` (at most [`SNAPSHOT_CAP`]); past it the copies are dropped and the
/// pass only measures, so a large clipboard costs no memory but still renders its formats. The
/// `u32` is `GetClipboardSequenceNumber` read while the clipboard was still open, so nobody can
/// have changed it between the read and the number (rendering a delay-rendered format does not
/// count as a change).
fn read_clipboard_snapshot(keep_cap: usize) -> Option<(ClipRead, u32)> {
    let owner = Owner::new()?;
    let cb = Clipboard::open(&owner)?;
    let mut formats: Vec<(u32, Vec<u8>)> = Vec::new();
    let mut total = 0usize;
    let mut has_unicode = false;
    let mut too_big = false;
    let mut unkept = false;
    let mut fmt = 0u32;
    // SAFETY: the clipboard stays open for the whole loop; handles returned by GetClipboardData
    // are owned by the clipboard and only read here (locked, copied, unlocked).
    let seq = unsafe {
        loop {
            fmt = EnumClipboardFormats(fmt);
            if fmt == 0 {
                break;
            }
            if fmt == CF_UNICODETEXT {
                has_unicode = true;
            }
        }
        fmt = 0;
        loop {
            fmt = EnumClipboardFormats(fmt);
            if fmt == 0 {
                break;
            }
            if skip_format(fmt) {
                return None; // custom/owner-drawn handles cannot be backed up safely
            }
            // Windows re-synthesizes these from CF_UNICODETEXT.
            if has_unicode && matches!(fmt, CF_TEXT | CF_OEMTEXT | CF_DSPTEXT) {
                continue;
            }
            if fmt >= 0xC000 && SKIPPED_REGISTERED.contains(&format_name(fmt).as_str()) {
                continue;
            }
            let h = GetClipboardData(fmt).ok()?;
            let hg = HGLOBAL(h.0);
            let graphic = graphics::supported(fmt);
            let size = if graphic { graphics::size(fmt, h)? } else { GlobalSize(hg) };
            if size == 0 {
                continue;
            }
            total += size;
            if total > SNAPSHOT_CAP {
                too_big = true;
                break;
            }
            if total > keep_cap {
                if !unkept {
                    unkept = true;
                    formats = Vec::new(); // free what was copied so far
                }
                continue;
            }
            if graphic {
                formats.push((fmt, graphics::read(fmt, h, size)?));
            } else {
                let p = GlobalLock(hg);
                if p.is_null() { return None; }
                formats.push((fmt, std::slice::from_raw_parts(p as *const u8, size).to_vec()));
                let _ = GlobalUnlock(hg);
            }
        }
        GetClipboardSequenceNumber()
    };
    drop(cb);
    let read = if too_big {
        ClipRead::TooBig
    } else if unkept {
        ClipRead::Unkept
    } else {
        ClipRead::Data(Snapshot { formats })
    };
    Some((read, seq))
}

/// Put a snapshot back (an empty snapshot clears the clipboard, as it was empty before). Opening
/// the clipboard is retried for about a second ([`OpenPatience::Patient`]): this runs off the
/// critical path and a lost restore leaves the dictation text where the user's data was.
#[cfg(test)]
pub(crate) fn restore_clipboard(snap: &Snapshot) -> bool {
    restore_clipboard_if(snap, None)
}

fn restore_clipboard_if(snap: &Snapshot, expected: Option<u32>) -> bool {
    let Some(owner) = Owner::new() else { return false };
    let Some(cb) = Clipboard::open_with(&owner, OpenPatience::Patient) else { return false };
    // No other process can change the clipboard between this check and EmptyClipboard.
    if expected.is_some_and(|seq| unsafe { GetClipboardSequenceNumber() } != seq) { return true; }
    if !cb.empty() {
        return false;
    }
    let mut ok = true;
    for (fmt, bytes) in &snap.formats {
        ok &= cb.set(*fmt, bytes);
    }
    // The user's data is already known to their clipboard tools; putting it back must not make
    // Win+V history or sync pick up a second copy. A previous owner's own flags are preserved.
    if !snap.formats.is_empty() {
        let present: Vec<u32> = snap.formats.iter().map(|(f, _)| *f).collect();
        add_exclusion_markers(&cb, &present);
    }
    ok
}

fn utf16_bytes(text: &str) -> Vec<u8> {
    let mut v: Vec<u8> = Vec::with_capacity(text.len() * 2 + 2);
    for u in text.encode_utf16().chain(std::iter::once(0)) {
        v.extend_from_slice(&u.to_le_bytes());
    }
    v
}

/// Windows clipboard text uses CRLF line breaks; classic Edit controls draw a lone LF as a box and
/// keep everything on one line. A lone `\n` becomes `\r\n` (existing CRLF pairs are left alone).
fn to_crlf(text: &str) -> std::borrow::Cow<'_, str> {
    if !text.contains('\n') {
        return std::borrow::Cow::Borrowed(text);
    }
    let mut out = String::with_capacity(text.len() + 8);
    let mut prev = ' ';
    for c in text.chars() {
        if c == '\n' && prev != '\r' {
            out.push('\r');
        }
        out.push(c);
        prev = c;
    }
    std::borrow::Cow::Owned(out)
}

/// Replace the clipboard with `text`, flagged so Win+V history and cloud sync ignore it.
fn write_text(text: &str) -> bool {
    let Some(owner) = Owner::new() else { return false };
    let Some(cb) = Clipboard::open(&owner) else { return false };
    if !cb.empty() {
        return false;
    }
    let ok = cb.set(CF_UNICODETEXT, &utf16_bytes(&to_crlf(text)));
    add_exclusion_markers(&cb, &[]);
    ok
}

/// Flag the clipboard content so Win+V history, cloud sync and clipboard monitors ignore it
/// (best effort). Formats in `already` were put there by the caller and are left alone.
fn add_exclusion_markers(cb: &Clipboard, already: &[u32]) {
    // Presence (not value) matters for the monitor-exclusion format.
    let zero = 0u32.to_le_bytes();
    for name in [
        w!("ExcludeClipboardContentFromMonitorProcessing"),
        w!("CanIncludeInClipboardHistory"),
        w!("CanUploadToCloudClipboard"),
    ] {
        let f = register_format(name);
        if f != 0 && !already.contains(&f) {
            cb.set(f, &zero);
        }
    }
}

/// Read CF_UNICODETEXT (None if absent).
pub fn read_clipboard_text() -> Option<String> {
    let owner = Owner::new()?;
    let _cb = Clipboard::open(&owner)?;
    // SAFETY: clipboard open; handle read-only locked and copied.
    unsafe {
        let h = GetClipboardData(CF_UNICODETEXT).ok()?;
        let hg = HGLOBAL(h.0);
        let size = GlobalSize(hg);
        let p = GlobalLock(hg);
        if p.is_null() {
            return None;
        }
        let units = std::slice::from_raw_parts(p as *const u16, size / 2);
        let end = units.iter().position(|&u| u == 0).unwrap_or(units.len());
        let s = String::from_utf16_lossy(&units[..end]);
        let _ = GlobalUnlock(hg);
        Some(s)
    }
}

/// Put text on the clipboard (excluded from clipboard history). Returns success.
pub fn copy_to_clipboard(text: &str) -> bool {
    write_text(text)
}

// ---------------------------------------------------------------------------------------------
// Focus, modifiers, keystrokes
// ---------------------------------------------------------------------------------------------

/// True when the foreground window is `target` or a popup it owns (a dialog, a menu).
fn foreground_matches(target: &Target) -> bool {
    // SAFETY: trivially safe queries.
    unsafe {
        let fg = GetForegroundWindow();
        if fg.is_invalid() {
            return false;
        }
        let t = to_hwnd(target.hwnd);
        fg == t || GetAncestor(fg, GA_ROOTOWNER) == t
    }
}

/// Bring the captured window back to the foreground if focus moved. Returns whether it is there.
fn ensure_foreground(target: &Target) -> bool {
    if target.hwnd == 0 || foreground_matches(target) {
        return true;
    }
    let hwnd = to_hwnd(target.hwnd);
    // SAFETY: trivially safe query.
    if !unsafe { IsWindow(Some(hwnd)) }.as_bool() {
        return false;
    }
    for attempt in 0..2 {
        if attempt == 1 {
            // Windows refuses SetForegroundWindow to a process that did not receive the last input
            // event. A tap of an unassigned key (F24) counts as input and is ignored by apps.
            let _ = send_chord(&[key(VK_F24, false), key(VK_F24, true)]);
        }
        try_set_foreground(hwnd);
        let deadline = Instant::now() + Duration::from_millis(150);
        loop {
            if foreground_matches(target) {
                return true;
            }
            if Instant::now() >= deadline {
                break;
            }
            thread::sleep(Duration::from_millis(10));
        }
    }
    false
}

/// One `SetForegroundWindow` attempt, with this thread's input attached to the current foreground
/// thread so Windows treats it as the active one.
fn try_set_foreground(hwnd: HWND) {
    // SAFETY: Win32 focus calls; thread input is detached on every path.
    unsafe {
        let fg = GetForegroundWindow();
        let fg_tid = if fg.is_invalid() { 0 } else { GetWindowThreadProcessId(fg, None) };
        let our_tid = GetCurrentThreadId();
        let attached = fg_tid != 0 && fg_tid != our_tid && AttachThreadInput(our_tid, fg_tid, true).as_bool();
        let _ = AllowSetForegroundWindow(ASFW_ANY);
        if IsIconic(hwnd).as_bool() {
            let _ = ShowWindow(hwnd, SW_RESTORE);
        }
        let _ = BringWindowToTop(hwnd);
        let _ = SetForegroundWindow(hwnd);
        if attached {
            let _ = AttachThreadInput(our_tid, fg_tid, false);
        }
    }
}

const MODIFIER_VKS: [VIRTUAL_KEY; 11] = [
    VK_CONTROL, VK_LCONTROL, VK_RCONTROL, VK_MENU, VK_LMENU, VK_RMENU, VK_SHIFT, VK_LSHIFT,
    VK_RSHIFT, VK_LWIN, VK_RWIN,
];

fn modifiers_held() -> bool {
    // SAFETY: GetAsyncKeyState has no preconditions. High bit = currently down.
    MODIFIER_VKS.iter().any(|vk| unsafe { GetAsyncKeyState(vk.0 as i32) } < 0)
}

fn key(vk: VIRTUAL_KEY, up: bool) -> INPUT {
    // SAFETY: MapVirtualKeyW has no preconditions.
    let scan = unsafe { MapVirtualKeyW(vk.0 as u32, MAPVK_VK_TO_VSC) } as u16;
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: vk,
                wScan: scan,
                dwFlags: if up { KEYEVENTF_KEYUP } else { KEYBD_EVENT_FLAGS(0) },
                time: 0,
                dwExtraInfo: PASTE_EXTRA_INFO,
            },
        },
    }
}

/// The paste chord as one atomic `SendInput` batch.
fn paste_chord(terminal: bool) -> Vec<INPUT> {
    if terminal {
        vec![
            key(VK_LCONTROL, false),
            key(VK_LSHIFT, false),
            key(VK_V, false),
            key(VK_V, true),
            key(VK_LSHIFT, true),
            key(VK_LCONTROL, true),
        ]
    } else {
        vec![key(VK_LCONTROL, false), key(VK_V, false), key(VK_V, true), key(VK_LCONTROL, true)]
    }
}

fn send_chord(inputs: &[INPUT]) -> Result<(), SendError> {
    // SAFETY: `inputs` is a valid slice of fully initialised INPUT structs.
    let sent = unsafe { SendInput(inputs, std::mem::size_of::<INPUT>() as i32) } as usize;
    if sent == inputs.len() {
        return Ok(());
    }
    // SAFETY: reads the calling thread's last error, right after the failing call.
    let denied = sent == 0 && unsafe { GetLastError() } == ERROR_ACCESS_DENIED;
    if sent > 0 {
        // A partial batch may have left Ctrl/Shift down; release them.
        let ups = [key(VK_LSHIFT, true), key(VK_LCONTROL, true)];
        // SAFETY: as above.
        unsafe { SendInput(&ups, std::mem::size_of::<INPUT>() as i32) };
    }
    // Denied is UIPI: the foreground window is more privileged than we are.
    Err(SendError(if denied { ELEVATED_REASON } else { SEND_FAILED_REASON }))
}

// ---------------------------------------------------------------------------------------------
// Paste
// ---------------------------------------------------------------------------------------------

struct SystemPaste;

impl PasteEnv for SystemPaste {
    fn capture_foreground(&self) -> Option<Target> {
        capture_foreground()
    }
    fn blocked(&self, target: Option<&Target>) -> Option<String> {
        // UIPI would silently drop our keystrokes.
        target.is_some_and(|t| t.elevated).then(|| ELEVATED_REASON.to_owned())
    }
    fn write_text(&self, text: &str) -> bool {
        write_text(text)
    }
    fn sequence(&self) -> u32 {
        // SAFETY: trivially safe query.
        unsafe { GetClipboardSequenceNumber() }
    }
    fn modifiers_held(&self) -> bool {
        modifiers_held()
    }
    fn ensure_foreground(&self, target: &Target) -> bool {
        ensure_foreground(target)
    }
    fn takes_text(&self) -> Option<bool> {
        super::focus::text_input_focused()
    }
    fn send_paste(&self, target: Option<&Target>) -> Result<(), SendError> {
        send_chord(&paste_chord(target.is_some_and(|t| t.is_terminal)))
    }
    fn restore_if_unchanged(&self, snap: &Snapshot, expected: u32) -> bool {
        restore_clipboard_if(snap, Some(expected))
    }
}

struct SystemClip;

impl ClipSource for SystemClip {
    fn sequence(&self) -> u32 {
        // SAFETY: trivially safe query.
        unsafe { GetClipboardSequenceNumber() }
    }
    fn snapshot(&self, keep_cap: usize) -> Option<(ClipRead, u32)> {
        read_clipboard_snapshot(keep_cap)
    }
}

/// True when the interactive session is locked. On Windows 10/11 the lock screen (LockApp) runs on
/// the normal desktop, so `OpenInputDesktop` still succeeds there while every key and click goes
/// to the lock screen; the session's lock flag is what tells the two apart.
#[cfg(test)]
pub(crate) fn session_locked() -> bool {
    use windows::Win32::System::RemoteDesktop::{
        WTS_CURRENT_SERVER_HANDLE, WTS_CURRENT_SESSION, WTSFreeMemory, WTSINFOEXW, WTSQuerySessionInformationW,
        WTSSessionInfoEx,
    };
    let mut buf = PWSTR::null();
    let mut len = 0u32;
    // SAFETY: the buffer is allocated by WTS, read once (unaligned, size-checked) and freed here.
    unsafe {
        if WTSQuerySessionInformationW(Some(WTS_CURRENT_SERVER_HANDLE), WTS_CURRENT_SESSION, WTSSessionInfoEx, &mut buf, &mut len)
            .is_err()
        {
            return false;
        }
        let mut locked = false;
        if !buf.is_null() && len as usize >= std::mem::size_of::<WTSINFOEXW>() {
            let info = std::ptr::read_unaligned(buf.0 as *const WTSINFOEXW);
            // WTS_SESSIONSTATE_LOCK == 0 (WTS_SESSIONSTATE_UNLOCK == 1).
            locked = info.Level == 1 && info.Data.WTSInfoExLevel1.SessionFlags == 0;
        }
        WTSFreeMemory(buf.0 as *mut c_void);
        locked
    }
}

/// True when this process can drive the interactive desktop: the session is not locked and
/// `OpenInputDesktop` succeeds (it fails on the secure desktop: LogonUI, UAC, Ctrl+Alt+Del). Nothing
/// injected by `SendInput` or seen by a low-level hook reaches an app otherwise.
#[cfg(test)]
pub(crate) fn input_desktop_available() -> bool {
    use windows::Win32::System::StationsAndDesktops::{
        CloseDesktop, DESKTOP_CONTROL_FLAGS, DESKTOP_SWITCHDESKTOP, OpenInputDesktop,
    };
    if session_locked() {
        return false;
    }
    // SAFETY: opens and immediately closes a desktop handle; no pointers are involved.
    unsafe {
        match OpenInputDesktop(DESKTOP_CONTROL_FLAGS(0), false, DESKTOP_SWITCHDESKTOP) {
            Ok(desk) => {
                let _ = CloseDesktop(desk);
                true
            }
            Err(_) => false,
        }
    }
}

/// Gate for input-dependent desktop tests: returns `false` (after saying why) when they cannot run,
/// so the test returns early instead of failing or waiting on events that never arrive.
#[cfg(test)]
pub(crate) fn require_input_desktop(test: &str) -> bool {
    let ok = input_desktop_available();
    if !ok {
        eprintln!("SKIPPED {test}: no usable input desktop (workstation locked, or OpenInputDesktop failed)");
    }
    ok
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread::JoinHandle;
    use windows::Win32::Foundation::{LRESULT, WPARAM};
    use windows::Win32::UI::WindowsAndMessaging::{
        DefWindowProcW, DispatchMessageW, GetMessageW, MSG, PostMessageW, PostQuitMessage, RegisterClassW, WM_CLOSE,
        WM_DESTROY, WNDCLASSW,
    };

    #[test]
    fn terminal_classes() {
        for c in [
            "ConsoleWindowClass",
            "CASCADIA_HOSTING_WINDOW_CLASS",
            "mintty",
            "VirtualConsoleClass",
            "PuTTY",
            "Alacritty",
            "org.wezfurlong.wezterm",
            "Hyper",
            "TMobaXterm",
            "kitty",
        ] {
            assert!(is_terminal(c, "x.exe"), "{c}");
        }
        assert!(is_terminal("consolewindowclass", ""));
        assert!(is_terminal("MINTTY", ""));
    }

    #[test]
    fn terminal_exes() {
        for e in [
            "termius.exe",
            "Tabby.exe",
            "WAVE.EXE",
            "rio.exe",
            "windowsterminal.exe",
            "wezterm-gui.exe",
            "alacritty.exe",
        ] {
            assert!(is_terminal("Chrome_WidgetWin_1", e), "{e}");
        }
    }

    #[test]
    fn non_terminals() {
        assert!(!is_terminal("Notepad", "notepad.exe"));
        assert!(!is_terminal("Chrome_WidgetWin_1", "code.exe"));
        assert!(!is_terminal("CabinetWClass", "explorer.exe"));
        assert!(!is_terminal("", ""));
        // Exact match only: a longer class name is not a terminal.
        assert!(!is_terminal("HyperText", "x.exe"));
    }

    #[test]
    fn chord_shapes() {
        let c = paste_chord(false);
        assert_eq!(c.len(), 4);
        let t = paste_chord(true);
        assert_eq!(t.len(), 6);
        // SAFETY: we built every INPUT as a keyboard input.
        unsafe {
            assert_eq!(t[1].Anonymous.ki.wVk, VK_LSHIFT);
            assert_eq!(t[2].Anonymous.ki.wVk, VK_V);
            assert_eq!(t[2].Anonymous.ki.dwFlags, KEYBD_EVENT_FLAGS(0));
            assert_eq!(t[3].Anonymous.ki.dwFlags, KEYEVENTF_KEYUP);
            assert_eq!(c[0].Anonymous.ki.dwExtraInfo, PASTE_EXTRA_INFO);
            assert_ne!(c[1].Anonymous.ki.wScan, 0);
        }
    }

    #[test]
    fn utf16_has_terminator() {
        assert_eq!(utf16_bytes("a"), vec![b'a', 0, 0, 0]);
        assert_eq!(utf16_bytes(""), vec![0, 0]);
    }

    #[test]
    fn crlf_normalisation() {
        assert_eq!(to_crlf("a"), "a");
        assert_eq!(to_crlf("a\nb"), "a\r\nb");
        assert_eq!(to_crlf("a\r\nb"), "a\r\nb");
        assert_eq!(to_crlf("a\n\nb\n"), "a\r\n\r\nb\r\n");
        assert_eq!(to_crlf(""), "");
    }

    #[test]
    fn file_name_split() {
        assert_eq!(file_name(r"C:\Windows\explorer.exe"), "explorer.exe");
        assert_eq!(file_name("a.exe"), "a.exe");
    }

    #[test]
    fn open_schedule_is_bounded() {
        for (patience, total_ms) in [(OpenPatience::Fast, 90u128), (OpenPatience::Patient, 950)] {
            let mut attempts = 1;
            let mut total = Duration::ZERO;
            let mut last = Duration::ZERO;
            while let Some(d) = patience.delay_after(attempts - 1) {
                assert!(d >= last, "{patience:?}: backoff never shrinks");
                last = d;
                total += d;
                attempts += 1;
            }
            assert_eq!(attempts, OpenPatience::ATTEMPTS, "{patience:?}");
            assert_eq!(total.as_millis(), total_ms, "{patience:?}");
        }
        // The restore waits roughly a second; the paste path stays under 100 ms.
        let patient: Duration = (0..OpenPatience::ATTEMPTS).filter_map(|a| OpenPatience::Patient.delay_after(a)).sum();
        assert!((Duration::from_millis(900)..=Duration::from_millis(1100)).contains(&patient), "{patient:?}");
        assert_eq!(OpenPatience::Patient.delay_after(OpenPatience::ATTEMPTS - 1), None);
        assert_eq!(OpenPatience::Fast.delay_after(0), Some(Duration::from_millis(10)));
    }

    #[test]
    fn describe_own_window() {
        let owner = Owner::new().expect("window");
        let t = describe_window(owner.0).expect("target");
        assert_eq!(t.pid, std::process::id());
        assert!(t.exe_name.starts_with("opentalk"), "{t:?}");
        assert_eq!(t.class_name, "Static");
        assert!(!t.is_terminal);
        assert!(!t.elevated);
        assert!(t.exe_path.to_ascii_lowercase().ends_with(&t.exe_name));
    }

    #[test]
    fn uwp_frame_windows_resolve_to_the_real_app() {
        use windows::Win32::UI::WindowsAndMessaging::{EnumWindows, IsWindowVisible};
        unsafe extern "system" fn collect(hwnd: HWND, lp: LPARAM) -> BOOL {
            // SAFETY: lp points at a Vec<isize> owned by the caller for the duration of the call.
            let v = unsafe { &mut *(lp.0 as *mut Vec<isize>) };
            if unsafe { IsWindowVisible(hwnd) }.as_bool() && class_of(hwnd) == "ApplicationFrameWindow" {
                v.push(hwnd.0 as isize);
            }
            BOOL(1)
        }
        let mut frames: Vec<isize> = Vec::new();
        // SAFETY: callback only touches `frames`.
        unsafe {
            let _ = EnumWindows(Some(collect), LPARAM(&mut frames as *mut _ as isize));
        }
        for h in frames {
            let t = describe_window(to_hwnd(h)).expect("target");
            eprintln!("uwp frame -> {} (pid {})", t.exe_name, t.pid);
            // Suspended apps keep a frame without a CoreWindow child; those stay as the host.
            assert!(!t.exe_name.is_empty());
        }
    }

    #[test]
    fn integrity_is_known() {
        assert!(our_integrity() >= 0x1000);
    }

    // ----- desktop tests: touch the real clipboard / windows. Run with `--ignored --test-threads=1`.

    /// Serializes desktop tests (the clipboard is process-global).
    static DESKTOP: std::sync::Mutex<()> = std::sync::Mutex::new(());

    #[test]
    fn clipboard_graphics_and_restore_race_regression() {
        use windows::Win32::Graphics::Gdi::*;
        use windows::Win32::System::DataExchange::METAFILEPICT;
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());
        struct Restore(Snapshot);
        impl Drop for Restore { fn drop(&mut self) { let _ = restore_clipboard(&self.0); } }
        let _before = Restore(snapshot_clipboard().expect("initial clipboard backup"));
        // SAFETY: each created GDI object is handed to the clipboard; the snapshots contain only
        // owned bytes. Global allocations for METAFILEPICT are sized and locked correctly.
        unsafe {
            let owner = Owner::new().unwrap();
            let cb = Clipboard::open(&owner).unwrap();
            assert!(cb.empty());
            let pixels = [0x000000ffu32, 0x0000ff00, 0x00ff0000, 0x00ffffff];
            let bm = CreateBitmap(2, 2, 1, 32, Some(pixels.as_ptr() as _));
            assert!(!bm.is_invalid());
            let n = graphics::size(CF_BITMAP, HANDLE(bm.0)).unwrap();
            let original_bitmap = graphics::read(CF_BITMAP, HANDLE(bm.0), n).unwrap();
            assert!(SetClipboardData(CF_BITMAP, Some(HANDLE(bm.0))).is_ok());
            let dc = CreateEnhMetaFileW(None, PCWSTR::null(), None, PCWSTR::null());
            assert!(Rectangle(dc, 1, 2, 3, 4).as_bool());
            let emf = CloseEnhMetaFile(dc);
            assert!(!emf.is_invalid());
            assert!(SetClipboardData(CF_ENHMETAFILE, Some(HANDLE(emf.0))).is_ok());
            let dc = CreateMetaFileW(PCWSTR::null());
            assert!(Rectangle(dc, 1, 2, 3, 4).as_bool());
            let mf = CloseMetaFile(dc);
            let hg = GlobalAlloc(GMEM_MOVEABLE, std::mem::size_of::<METAFILEPICT>()).unwrap();
            let p = GlobalLock(hg);
            assert!(!p.is_null());
            std::ptr::write(p as *mut METAFILEPICT, METAFILEPICT { mm: MM_ANISOTROPIC.0, xExt: 100, yExt: 200, hMF: mf });
            let _ = GlobalUnlock(hg);
            assert!(SetClipboardData(CF_METAFILEPICT, Some(HANDLE(hg.0))).is_ok());
            let mut palette = [0x00020300u32, 0x000000ff, 0x0000ff00];
            let pal = CreatePalette(palette.as_mut_ptr() as *const LOGPALETTE);
            assert!(!pal.is_invalid());
            assert!(SetClipboardData(CF_PALETTE, Some(HANDLE(pal.0))).is_ok());
            drop(cb);
            let known = snapshot_clipboard().expect("GDI objects can be backed up");
            assert_eq!(known.formats.iter().find(|(f, _)| *f == CF_BITMAP).unwrap().1, original_bitmap);
            assert!(copy_to_clipboard("dictation"));
            assert!(restore_clipboard(&known));
            let again = snapshot_clipboard().unwrap();
            for fmt in [CF_BITMAP, CF_ENHMETAFILE, CF_METAFILEPICT, CF_PALETTE] {
                assert_eq!(known.formats.iter().find(|(f, _)| *f == fmt), again.formats.iter().find(|(f, _)| *f == fmt), "format {fmt} survives replacement and restore");
            }
        }
        assert!(copy_to_clipboard("old dictation"));
        let expected = unsafe { GetClipboardSequenceNumber() };
        let owner = Owner::new().unwrap();
        let cb = Clipboard::open(&owner).unwrap();
        let snap = Snapshot { formats: vec![(CF_UNICODETEXT, utf16_bytes("stale backup"))] };
        let worker = thread::spawn(move || restore_clipboard_if(&snap, Some(expected)));
        // The restore is waiting for OpenClipboard, after its old sequence would have matched.
        thread::sleep(Duration::from_millis(50));
        assert!(cb.empty());
        assert!(cb.set(CF_UNICODETEXT, &utf16_bytes("new user copy")));
        drop(cb);
        assert!(worker.join().unwrap());
        assert_eq!(read_clipboard_text().as_deref(), Some("new user copy"));
    }

    #[test]
    #[ignore]
    fn desktop_clipboard_snapshot_roundtrip() {
        if !require_input_desktop("desktop_clipboard_snapshot_roundtrip") {
            return;
        }
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());
        let before = snapshot_clipboard().expect("snapshot");
        // Put known multi-format content on the clipboard.
        let fmt_custom = register_format(w!("OpenTalkTestFormat"));
        {
            let owner = Owner::new().unwrap();
            let cb = Clipboard::open(&owner).unwrap();
            assert!(cb.empty());
            assert!(cb.set(CF_UNICODETEXT, &utf16_bytes("snapshot test \u{1f600}")));
            assert!(cb.set(fmt_custom, &[1, 2, 3, 4, 5]));
        }
        let known = snapshot_clipboard().expect("snapshot known");
        assert!(known.format_count() >= 2);
        // Clobber with dictation text, then restore the known snapshot.
        assert!(copy_to_clipboard("clobbered"));
        assert_eq!(read_clipboard_text().as_deref(), Some("clobbered"));
        assert!(restore_clipboard(&known));
        assert_eq!(read_clipboard_text().as_deref(), Some("snapshot test \u{1f600}"));
        let again = snapshot_clipboard().expect("snapshot again");
        let get = |s: &Snapshot, f: u32| s.formats.iter().find(|(x, _)| *x == f).map(|(_, b)| b.clone());
        assert_eq!(get(&again, fmt_custom), Some(vec![1, 2, 3, 4, 5]));
        assert_eq!(get(&again, CF_UNICODETEXT), get(&known, CF_UNICODETEXT));
        // Put the user's original clipboard back.
        assert!(restore_clipboard(&before));
    }

    #[test]
    #[ignore]
    fn desktop_clipboard_history_flags() {
        if !require_input_desktop("desktop_clipboard_history_flags") {
            return;
        }
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());
        let before = snapshot_clipboard().expect("snapshot");
        assert!(copy_to_clipboard("flags"));
        let names: Vec<String> = {
            let owner = Owner::new().unwrap();
            let _cb = Clipboard::open(&owner).unwrap();
            let mut v = Vec::new();
            let mut f = 0;
            // SAFETY: clipboard open.
            unsafe {
                loop {
                    f = EnumClipboardFormats(f);
                    if f == 0 {
                        break;
                    }
                    v.push(format_name(f));
                }
            }
            v
        };
        assert!(names.iter().any(|n| n == "ExcludeClipboardContentFromMonitorProcessing"), "{names:?}");
        assert!(names.iter().any(|n| n == "CanIncludeInClipboardHistory"), "{names:?}");
        assert!(names.iter().any(|n| n == "CanUploadToCloudClipboard"), "{names:?}");
        assert!(restore_clipboard(&before));
    }

    /// Another process (here: a thread with its own owner window) keeps the clipboard open, as a
    /// delay-rendering owner does during the prefetch. The paste path's fast schedule gives up; the
    /// restore's patient one waits it out and puts the user's data back.
    #[test]
    #[ignore]
    fn desktop_restore_outlasts_a_busy_clipboard() {
        if !require_input_desktop("desktop_restore_outlasts_a_busy_clipboard") {
            return;
        }
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());
        let before = snapshot_clipboard().expect("snapshot");
        let known = Snapshot { formats: vec![(CF_UNICODETEXT, utf16_bytes("busy clipboard restore"))] };
        let (held_tx, held_rx) = std::sync::mpsc::channel();
        let holder = thread::spawn(move || {
            let owner = Owner::new().expect("owner window");
            let cb = Clipboard::open(&owner).expect("holder opens the clipboard");
            held_tx.send(()).unwrap();
            thread::sleep(Duration::from_millis(400));
            drop(cb);
        });
        held_rx.recv().unwrap();
        let t = Instant::now();
        {
            let owner = Owner::new().expect("owner window");
            assert!(Clipboard::open_with(&owner, OpenPatience::Fast).is_none(), "the fast schedule (90 ms) gives up");
        }
        assert!(restore_clipboard(&known), "the patient schedule outlasts a 400 ms hold");
        assert!(t.elapsed() >= Duration::from_millis(300), "waited for the holder: {:?}", t.elapsed());
        holder.join().unwrap();
        assert_eq!(read_clipboard_text().as_deref(), Some("busy clipboard restore"));
        assert!(restore_clipboard(&before));
    }

    #[test]
    #[ignore]
    fn desktop_paste_elevated_target_copies_only() {
        if !require_input_desktop("desktop_paste_elevated_target_copies_only") {
            return;
        }
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());
        let before = snapshot_clipboard().expect("snapshot");
        let target = Target { hwnd: 1, pid: 1, elevated: true, ..Default::default() };
        let out = paste_text(
            "elevated text",
            Some(&target),
            PasteOptions { restore_clipboard: true, smart_spacing: true },
        );
        assert_eq!(out, PasteOutcome::CopiedOnly { reason: ELEVATED_REASON.to_owned() });
        // Nothing was injected and nothing restores over the text the user must paste by hand.
        thread::sleep(RESTORE_DELAY + Duration::from_millis(200));
        assert_eq!(read_clipboard_text().as_deref(), Some("elevated text "));
        assert!(restore_clipboard(&before));
    }

    /// A clipboard owner that renders on demand, like an Excel range: each `GetClipboardData`
    /// on one of its formats takes `RENDER_MS`. Returns the owner's thread and window.
    const RENDER_MS: u64 = 150;
    const RENDER_FORMATS: usize = 4;

    unsafe extern "system" fn delay_proc(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
        const WM_RENDERFORMAT: u32 = 0x0305;
        match msg {
            WM_RENDERFORMAT => {
                thread::sleep(Duration::from_millis(RENDER_MS));
                // SAFETY: the requesting thread holds the clipboard open; ownership of the 1 MiB
                // block passes to the clipboard on success.
                unsafe {
                    if let Ok(h) = GlobalAlloc(GMEM_MOVEABLE, 1 << 20) {
                        if SetClipboardData(wp.0 as u32, Some(HANDLE(h.0))).is_err() {
                            let _ = GlobalFree(Some(h));
                        }
                    }
                }
                LRESULT(0)
            }
            WM_DESTROY => {
                // SAFETY: plain message-loop call on the window's own thread.
                unsafe { PostQuitMessage(0) };
                LRESULT(0)
            }
            // SAFETY: forwarding the unhandled message with the original arguments.
            _ => unsafe { DefWindowProcW(hwnd, msg, wp, lp) },
        }
    }

    /// Put `RENDER_FORMATS` delay-rendered formats on the clipboard, owned by a window that
    /// serves them from its own thread. Returns the window to close later.
    fn delay_rendered_owner() -> (JoinHandle<()>, isize) {
        let (tx, rx) = std::sync::mpsc::channel();
        let th = thread::spawn(move || {
            // SAFETY: standard window class + message loop on this thread; the window is
            // destroyed by WM_CLOSE (posted by the test) before the thread ends.
            unsafe {
                let class = w!("OpenTalkDelayRenderOwner");
                let wc = WNDCLASSW { lpfnWndProc: Some(delay_proc), lpszClassName: class, ..Default::default() };
                RegisterClassW(&wc);
                let hwnd = CreateWindowExW(
                    WINDOW_EX_STYLE(0), class, PCWSTR::null(), WS_POPUP, 0, 0, 0, 0, Some(HWND_MESSAGE), None, None, None,
                )
                .expect("owner window");
                assert!(OpenClipboard(Some(hwnd)).is_ok());
                let _ = EmptyClipboard();
                for i in 0..RENDER_FORMATS {
                    let name: Vec<u16> = format!("OpenTalkDelayed{i}\0").encode_utf16().collect();
                    let fmt = RegisterClipboardFormatW(PCWSTR(name.as_ptr()));
                    // A NULL handle promises the data later (WM_RENDERFORMAT).
                    let _ = SetClipboardData(fmt, None);
                }
                let _ = CloseClipboard();
                tx.send(hwnd.0 as isize).unwrap();
                let mut msg = MSG::default();
                while GetMessageW(&mut msg, None, 0, 0).as_bool() {
                    DispatchMessageW(&msg);
                }
            }
        });
        (th, rx.recv().expect("owner started"))
    }

    /// The fix for the 40 ms budget: with delay-rendered formats on the clipboard, reading them at
    /// paste time costs `RENDER_MS` per format, while the prefetch taken at recording start moves
    /// that off the critical path.
    #[test]
    #[ignore]
    fn desktop_prefetch_keeps_delay_rendered_clipboard_off_the_paste_path() {
        if !require_input_desktop("desktop_prefetch_keeps_delay_rendered_clipboard_off_the_paste_path") {
            return;
        }
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());
        let before = snapshot_clipboard().expect("snapshot");
        let (th, owner) = delay_rendered_owner();

        // Without a prefetch the paste pays for every render.
        discard_clipboard_snapshot();
        let t = Instant::now();
        let (gen_id, snap) = acquire_pending().expect("inline snapshot");
        let inline = t.elapsed();
        assert!(snap.format_count() >= RENDER_FORMATS);
        abandon_pending(gen_id);

        // With one, only a sequence-number comparison is left.
        let t = Instant::now();
        prepare_clipboard_snapshot();
        let prepare = t.elapsed();
        let deadline = Instant::now() + Duration::from_secs(10);
        while !matches!(PREFETCH.lock().state, PrefetchState::Ready { .. }) {
            assert!(Instant::now() < deadline, "prefetch never finished");
            thread::sleep(Duration::from_millis(20));
        }
        let t = Instant::now();
        let (gen_id, snap) = acquire_pending().expect("prefetched snapshot");
        let prefetched = t.elapsed();
        assert!(snap.format_count() >= RENDER_FORMATS);
        abandon_pending(gen_id);
        eprintln!("prepare {prepare:?}, paste-path snapshot: inline {inline:?} vs prefetched {prefetched:?}");

        // Put the user's clipboard back and close the owner window.
        assert!(restore_clipboard(&before));
        // SAFETY: posting WM_CLOSE to our own window.
        unsafe {
            let _ = PostMessageW(Some(to_hwnd(owner)), WM_CLOSE, WPARAM(0), LPARAM(0));
        }
        th.join().unwrap();
        assert!(prepare < Duration::from_millis(20), "prepare must not block: {prepare:?}");
        assert!(inline >= Duration::from_millis(RENDER_MS * RENDER_FORMATS as u64 / 2), "{inline:?}");
        assert!(prefetched < Duration::from_millis(5), "{prefetched:?}");
    }

    #[test]
    #[ignore]
    fn desktop_capture_foreground() {
        if !require_input_desktop("desktop_capture_foreground") {
            return;
        }
        let t = capture_foreground().expect("a foreground window");
        assert!(t.hwnd != 0 && t.pid != 0);
        assert!(!t.class_name.is_empty());
        eprintln!("foreground: {t:?}");
    }

    #[test]
    #[ignore]
    fn desktop_paste_notepad() {
        paste_into_notepad(false);
    }

    /// Focus moves to another window between the hotkey press and the paste: the paste must still
    /// land in the captured window (and multi-line text arrives intact).
    #[test]
    #[ignore]
    fn desktop_paste_restores_focus() {
        paste_into_notepad(true);
    }

    /// Undoes what a Notepad test opened even when an assertion panics halfway: kills the Notepad
    /// it spawned, destroys the focus thief and puts the user's clipboard back.
    struct NotepadCleanup {
        /// Process to kill; 0 when the window lives in a Notepad that was already running.
        pid: u32,
        /// The window to close in that case.
        hwnd: isize,
        thief: Option<HWND>,
        clip: Snapshot,
    }

    impl Drop for NotepadCleanup {
        fn drop(&mut self) {
            if self.pid != 0 {
                let _ = std::process::Command::new("taskkill").args(["/F", "/T", "/PID", &self.pid.to_string()]).output();
            } else if self.hwnd != 0 {
                // SAFETY: plain message post to a window that may already be gone.
                unsafe {
                    let _ = windows::Win32::UI::WindowsAndMessaging::PostMessageW(
                        Some(to_hwnd(self.hwnd)),
                        windows::Win32::UI::WindowsAndMessaging::WM_CLOSE,
                        windows::Win32::Foundation::WPARAM(0),
                        LPARAM(0),
                    );
                }
            }
            if let Some(h) = self.thief.take() {
                // SAFETY: a window created by this test on this thread (or already gone).
                unsafe {
                    let _ = DestroyWindow(h);
                }
            }
            if !restore_clipboard(&self.clip) {
                eprintln!("NotepadCleanup: could not restore the user's clipboard");
            }
        }
    }

    fn paste_into_notepad(steal_focus: bool) {
        use std::collections::HashSet;
        use std::process::Command;
        use windows::Win32::UI::WindowsAndMessaging::{
            EnumWindows, GetWindowTextLengthW, IsWindowVisible, PostMessageW, SendMessageW,
            WM_CLOSE, WM_GETTEXT, WM_GETTEXTLENGTH, WM_SETTEXT,
        };

        if !require_input_desktop(if steal_focus { "desktop_paste_restores_focus" } else { "desktop_paste_notepad" }) {
            return;
        }
        let _g = DESKTOP.lock().unwrap_or_else(|e| e.into_inner());

        unsafe extern "system" fn collect(hwnd: HWND, lp: LPARAM) -> BOOL {
            // SAFETY: lp points at a Vec<isize> owned by the caller for the duration of the call.
            let v = unsafe { &mut *(lp.0 as *mut Vec<isize>) };
            if unsafe { IsWindowVisible(hwnd) }.as_bool() && class_of(hwnd) == "Notepad" {
                v.push(hwnd.0 as isize);
            }
            BOOL(1)
        }
        fn notepads() -> Vec<isize> {
            let mut v: Vec<isize> = Vec::new();
            // SAFETY: callback only touches `v`.
            unsafe {
                let _ = EnumWindows(Some(collect), LPARAM(&mut v as *mut _ as isize));
            }
            v
        }
        unsafe extern "system" fn find_edit(hwnd: HWND, lp: LPARAM) -> BOOL {
            // SAFETY: lp points at an isize owned by the caller.
            let out = unsafe { &mut *(lp.0 as *mut isize) };
            let c = class_of(hwnd);
            if c == "RichEditD2DPT" || c == "Edit" || c == "RICHEDIT50W" {
                *out = hwnd.0 as isize;
                return BOOL(0);
            }
            BOOL(1)
        }
        fn window_text(hwnd: HWND) -> String {
            // SAFETY: WM_GETTEXT into a buffer sized from WM_GETTEXTLENGTH + 1.
            unsafe {
                let len = SendMessageW(hwnd, WM_GETTEXTLENGTH, None, None).0.max(0) as usize;
                let mut buf = vec![0u16; len + 2];
                let n = SendMessageW(
                    hwnd,
                    WM_GETTEXT,
                    Some(windows::Win32::Foundation::WPARAM(buf.len())),
                    Some(LPARAM(buf.as_mut_ptr() as isize)),
                )
                .0
                .max(0) as usize;
                String::from_utf16_lossy(&buf[..n.min(buf.len())])
            }
        }

        let user_clip = snapshot_clipboard().expect("snapshot");
        let mut cleanup = NotepadCleanup { pid: 0, hwnd: 0, thief: None, clip: user_clip };
        let known: HashSet<isize> = notepads().into_iter().collect();
        let known_pids: HashSet<u32> = known.iter().map(|&h| pid_of(to_hwnd(h))).collect();
        let _child = Command::new("notepad.exe").spawn().expect("spawn notepad");
        let mut np = 0isize;
        for _ in 0..100 {
            thread::sleep(Duration::from_millis(100));
            if let Some(h) = notepads().into_iter().find(|h| !known.contains(h)) {
                np = h;
                break;
            }
        }
        assert!(np != 0, "notepad window did not appear");
        // A Notepad that was already running may host the new window: never kill that process.
        let np_pid = pid_of(to_hwnd(np));
        cleanup.pid = if known_pids.contains(&np_pid) { 0 } else { np_pid };
        cleanup.hwnd = np;
        thread::sleep(Duration::from_millis(800)); // let the editor finish loading

        // Make notepad the foreground window the way a user would have, then capture it.
        let hwnd = to_hwnd(np);
        let t0 = describe_window(hwnd).expect("describe notepad");
        assert!(ensure_foreground(&t0), "could not foreground notepad");
        let target = capture_foreground().expect("capture");
        assert_eq!(target.exe_name, "notepad.exe", "{target:?}");
        assert!(!target.is_terminal);
        assert!(!target.elevated);

        if steal_focus {
            use windows::Win32::UI::WindowsAndMessaging::WS_VISIBLE;
            // SAFETY: a visible popup created and destroyed on this thread.
            let h = unsafe {
                CreateWindowExW(
                    WINDOW_EX_STYLE(0),
                    w!("STATIC"),
                    w!("focus thief"),
                    WS_POPUP | WS_VISIBLE,
                    100,
                    100,
                    200,
                    100,
                    None,
                    None,
                    None,
                    None,
                )
            }
            .expect("thief window");
            cleanup.thief = Some(h);
            let t = Target { hwnd: h.0 as isize, ..Default::default() };
            assert!(ensure_foreground(&t), "thief could not take focus");
            assert!(!foreground_matches(&target));
        }

        let text = if steal_focus {
            "OpenTalk focus check\r\nsecond line"
        } else {
            "OpenTalk paste check \u{2014} caf\u{e9} 123"
        };
        assert!(copy_to_clipboard("original user clipboard"));
        let (out, restore) = paste_inner(
            text,
            Some(&target),
            PasteOptions { restore_clipboard: true, smart_spacing: false },
            &|| false,
        );
        assert_eq!(out, PasteOutcome::Pasted);
        if let Some(h) = restore {
            h.join().unwrap();
        }
        thread::sleep(Duration::from_millis(400));
        assert_eq!(read_clipboard_text().as_deref(), Some("original user clipboard"), "clipboard restored");

        // Read the text back from the edit control.
        let mut edit = 0isize;
        // SAFETY: callback writes into `edit`.
        unsafe {
            let _ = EnumChildWindows(Some(hwnd), Some(find_edit), LPARAM(&mut edit as *mut _ as isize));
        }
        let got = if edit != 0 { window_text(to_hwnd(edit)) } else { String::new() };
        let _ = unsafe { GetWindowTextLengthW(hwnd) };
        // Leave no text behind (Notepad restores unsaved tabs), then close; `cleanup` kills it if a prompt stays.
        if edit != 0 {
            // SAFETY: WM_SETTEXT with a static empty, NUL-terminated wide string.
            unsafe {
                SendMessageW(to_hwnd(edit), WM_SETTEXT, None, Some(LPARAM(w!("").as_ptr() as isize)));
            }
        }
        // SAFETY: plain message post.
        unsafe {
            let _ = PostMessageW(Some(hwnd), WM_CLOSE, windows::Win32::Foundation::WPARAM(0), LPARAM(0));
        }
        thread::sleep(Duration::from_millis(700));
        drop(cleanup);
        assert!(edit != 0, "edit control not found");
        let norm = |s: &str| s.replace("\r\n", "\n").replace('\r', "\n");
        assert!(norm(&got).contains(&norm(text)), "notepad text was {got:?}");
    }
}
