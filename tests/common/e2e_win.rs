//! The Windows half of `tests/e2e.rs`: the paste into Notepad (`tests/e2e.ps1`) under a hard time
//! limit, and messages to the daemon window.
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};

use crate::{Home, Msg, WaitTimeout, exe};

/// True when the interactive desktop can be driven: the session is not locked (the Win10/11 lock
/// screen runs on the normal desktop, so `OpenInputDesktop` alone still succeeds there) and
/// `OpenInputDesktop` works (it fails on the secure desktop: LogonUI, UAC). Nothing injected reaches
/// an app otherwise.
fn input_desktop_available() -> bool {
    use windows::Win32::System::RemoteDesktop::{
        WTS_CURRENT_SERVER_HANDLE, WTS_CURRENT_SESSION, WTSFreeMemory, WTSINFOEXW, WTSQuerySessionInformationW,
        WTSSessionInfoEx,
    };
    use windows::Win32::System::StationsAndDesktops::{CloseDesktop, DESKTOP_CONTROL_FLAGS, DESKTOP_SWITCHDESKTOP, OpenInputDesktop};
    let mut buf = windows::core::PWSTR::null();
    let mut len = 0u32;
    // SAFETY: the WTS buffer is read once (unaligned, size-checked) and freed; the desktop handle is closed.
    unsafe {
        if WTSQuerySessionInformationW(Some(WTS_CURRENT_SERVER_HANDLE), WTS_CURRENT_SESSION, WTSSessionInfoEx, &mut buf, &mut len).is_ok() {
            let mut locked = false;
            if !buf.is_null() && len as usize >= std::mem::size_of::<WTSINFOEXW>() {
                let info = std::ptr::read_unaligned(buf.0 as *const WTSINFOEXW);
                locked = info.Level == 1 && info.Data.WTSInfoExLevel1.SessionFlags == 0; // WTS_SESSIONSTATE_LOCK
            }
            WTSFreeMemory(buf.0 as *mut std::ffi::c_void);
            if locked {
                return false;
            }
        }
        match OpenInputDesktop(DESKTOP_CONTROL_FLAGS(0), false, DESKTOP_SWITCHDESKTOP) {
            Ok(d) => {
                let _ = CloseDesktop(d);
                true
            }
            Err(_) => false,
        }
    }
}

/// Returns false (after saying why) when an input-dependent desktop test cannot run.
fn require_input_desktop(test: &str) -> bool {
    let ok = input_desktop_available();
    if !ok {
        eprintln!("SKIPPED {test}: no usable input desktop (workstation locked, or OpenInputDesktop failed)");
    }
    ok
}

/// One row of a process snapshot.
struct ProcRow {
    pid: u32,
    parent: u32,
    image: String,
}

/// Every running process (pid, parent pid, image name) from a Toolhelp32 snapshot.
fn process_table() -> Vec<ProcRow> {
    use windows::Win32::Foundation::CloseHandle;
    use windows::Win32::System::Diagnostics::ToolHelp::{CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW, TH32CS_SNAPPROCESS};
    let mut rows = Vec::new();
    // SAFETY: the snapshot handle is closed; `entry` is a plain struct whose `dwSize` is set as the API requires.
    unsafe {
        let Ok(snap) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) else { return rows };
        let mut entry = PROCESSENTRY32W { dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
        let mut more = Process32FirstW(snap, &mut entry).is_ok();
        while more {
            let len = entry.szExeFile.iter().position(|&c| c == 0).unwrap_or(entry.szExeFile.len());
            rows.push(ProcRow { pid: entry.th32ProcessID, parent: entry.th32ParentProcessID, image: String::from_utf16_lossy(&entry.szExeFile[..len]) });
            more = Process32NextW(snap, &mut entry).is_ok();
        }
        let _ = CloseHandle(snap);
    }
    rows
}

/// Pids reachable from `root` through the parent-pid chain (`root` itself excluded).
fn descendants(table: &[ProcRow], root: u32) -> std::collections::HashSet<u32> {
    let mut found = std::collections::HashSet::new();
    let mut frontier = vec![root];
    while let Some(parent) = frontier.pop() {
        for row in table.iter().filter(|r| r.parent == parent && r.pid != root && r.pid != parent) {
            if found.insert(row.pid) {
                frontier.push(row.pid);
            }
        }
    }
    found
}

/// Run `cmd` with a hard time limit; true when it exits successfully in time. A hang (a lost
/// foreground, a stuck UI Automation call) used to block the whole suite and leave Notepad and
/// daemons behind: on timeout the process tree is killed and so is every descendant of the child
/// (found through a snapshot taken before the kill) whose image is in `sweep` (e.g. Notepad).
/// Processes the user or another test started are never touched, even when they match `sweep`.
fn run_limited(cmd: Command, limit: std::time::Duration, sweep: &[&str]) -> bool {
    run_limited_family(cmd, limit, sweep).0
}

/// `run_limited`, also returning the pids the child had started when the limit hit (empty when
/// it finished in time), so a test can check those very processes are gone.
fn run_limited_family(mut cmd: Command, limit: std::time::Duration, sweep: &[&str]) -> (bool, std::collections::HashSet<u32>) {
    let mut child = cmd.spawn().expect("spawn");
    match child.wait_timeout_ms(limit.as_millis() as u64) {
        Some(status) => (status.success(), Default::default()),
        None => {
            eprintln!("{cmd:?} exceeded {limit:?}; killing it and what it opened");
            let table = process_table();
            let family = descendants(&table, child.id());
            let _ = Command::new("taskkill").args(["/F", "/T", "/PID", &child.id().to_string()]).output();
            let _ = child.wait();
            for row in table.iter().filter(|r| family.contains(&r.pid)) {
                if sweep.iter().any(|img| img.eq_ignore_ascii_case(&row.image)) {
                    let _ = Command::new("taskkill").args(["/F", "/T", "/PID", &row.pid.to_string()]).output();
                }
            }
            (false, family)
        }
    }
}

/// Run `tests/e2e.ps1` for the given STT mode under `limit`.
fn run_e2e_script(stt: &str, limit: std::time::Duration) -> bool {
    let script = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/e2e.ps1");
    let image = std::path::Path::new(exe()).file_name().and_then(|n| n.to_str()).unwrap_or("opentalk.exe").to_owned();
    let mut cmd = Command::new("powershell");
    cmd.args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"]).arg(script).args(["-Exe", exe(), "-Stt", stt]);
    run_limited(cmd, limit, &["notepad.exe", &image])
}

/// The two `run_limited` tests below watch `PING.EXE` process ids, so they must not overlap.
static PING_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// Kills the wrapped child when dropped, so a failed assertion cannot leak it.
struct KillOnDrop(Child);

impl Drop for KillOnDrop {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn hung_ping_cmd() -> Command {
    let mut cmd = Command::new("cmd");
    cmd.args(["/C", "ping -n 60 127.0.0.1 >nul"]);
    cmd
}

#[test]
fn a_hung_child_is_killed_with_what_it_started() {
    let _serial = PING_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let t0 = std::time::Instant::now();
    let (ok, family) = run_limited_family(hung_ping_cmd(), std::time::Duration::from_millis(1500), &["PING.EXE"]);
    assert!(!ok);
    assert!(t0.elapsed() < std::time::Duration::from_secs(10), "the limit was not enforced");
    // Judge the child's own descendants (cmd's ping), not every PING.EXE on the machine: other
    // test runs and the user start pings of their own.
    assert!(!family.is_empty(), "the hung child had started nothing, so the test proves nothing");
    std::thread::sleep(std::time::Duration::from_millis(300));
    let alive: Vec<_> = process_table().into_iter().filter(|r| family.contains(&r.pid) && r.image.eq_ignore_ascii_case("PING.EXE")).map(|r| r.pid).collect();
    assert!(alive.is_empty(), "the hung child's ping outlived the limit: {alive:?}");
}

#[test]
fn the_timeout_sweep_spares_processes_the_child_did_not_start() {
    let _serial = PING_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    // An unrelated PING.EXE appears while the limited run is in flight (as a user's or another
    // test's process would); it is not a descendant of the hung child, so it must survive.
    let starter = std::thread::spawn(|| {
        std::thread::sleep(std::time::Duration::from_millis(500));
        let mut cmd = Command::new("ping");
        cmd.args(["-n", "60", "127.0.0.1"]).stdout(Stdio::null()).stderr(Stdio::null());
        cmd.spawn().map(KillOnDrop)
    });
    assert!(!run_limited(hung_ping_cmd(), std::time::Duration::from_millis(2000), &["PING.EXE"]));
    let mut unrelated = starter.join().expect("starter thread").expect("start the unrelated ping");
    std::thread::sleep(std::time::Duration::from_millis(300));
    assert!(matches!(unrelated.0.try_wait(), Ok(None)), "the sweep killed a process that is not a descendant of the hung child");
}

#[test]
fn descendants_follow_the_parent_chain_only() {
    let row = |pid, parent| ProcRow { pid, parent, image: String::new() };
    let table = [row(10, 1), row(11, 10), row(12, 11), row(13, 2), row(1, 11), row(10, 10)];
    let mut got: Vec<_> = descendants(&table, 10).into_iter().collect();
    got.sort_unstable();
    // 1 is a (bogus) child of 11 and 10 a child of itself: both cycle back to the root and are bounded.
    assert_eq!(got, [1, 11, 12]);
    assert!(descendants(&table, 99).is_empty());
}

/// Upper bound for one e2e script run (it normally takes ~15-25 s).
const E2E_LIMIT: std::time::Duration = std::time::Duration::from_secs(180);

#[test]
#[ignore = "desktop: opens Notepad, injects a WAV, pastes into it (tests/e2e.ps1)"]
fn desktop_e2e_notepad() {
    if !require_input_desktop("desktop_e2e_notepad") {
        return;
    }
    assert!(run_e2e_script("mock", E2E_LIMIT), "tests/e2e.ps1 failed");
}

#[test]
#[ignore = "desktop: like desktop_e2e_notepad, with the Deepgram live protocol from the local mock (tests/e2e.ps1 -Stt mock-stream)"]
fn desktop_e2e_notepad_streaming() {
    if !require_input_desktop("desktop_e2e_notepad_streaming") {
        return;
    }
    assert!(run_e2e_script("mock-stream", E2E_LIMIT), "tests/e2e.ps1 -Stt mock-stream failed");
}

/// Wait for the daemon's window.
pub fn daemon_ready(_home: &Home) -> bool {
    (0..300).any(|_| {
        std::thread::sleep(std::time::Duration::from_millis(10));
        // SAFETY: plain window lookup.
        unsafe { windows::Win32::UI::WindowsAndMessaging::FindWindowW(windows::core::w!("OpenTalkDaemon"), None) }.is_ok()
    })
}

/// Post IPC messages (`core::ipc`: WM_APP + 4 toggle, + 5 cancel) straight to the daemon window, so
/// that they land in its queue back to back.
pub fn post_to_daemon(_home: &Home, _daemon: &Child, msgs: &[Msg]) -> bool {
    use windows::Win32::Foundation::{LPARAM, WPARAM};
    use windows::Win32::UI::WindowsAndMessaging::{FindWindowW, PostMessageW};
    msgs.iter().all(|m| {
        let id = match m {
            Msg::Toggle => 0x8000 + 4,
            Msg::Cancel => 0x8000 + 5,
        };
        // SAFETY: plain window lookup and post; a missing window just fails.
        unsafe {
            let Ok(hwnd) = FindWindowW(windows::core::w!("OpenTalkDaemon"), None) else { return false };
            PostMessageW(Some(hwnd), id, WPARAM(0), LPARAM(0)).is_ok()
        }
    })
}
