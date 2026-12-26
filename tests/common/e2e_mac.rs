//! The macOS half of `tests/e2e.rs`: a dictation from the hotkey to the text in another app, on the
//! real desktop.
//!
//! The daemon runs with a scratch `OPENTALK_HOME`, a WAV instead of the microphone and the mock STT
//! server. Control+Command is posted at the HID level, as a keyboard would send it; the text is read
//! back from TextEdit through Accessibility. Set `OPENTALK_SHOTS` to a folder to get screenshots.
//!
//! The process that starts these tests (the terminal) needs the Accessibility permission, and Screen
//! Recording for the screenshots: the daemon is its child and shares them. Each test leaves the Mac as
//! it found it, except that clipboard contents other than text are lost.
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::ptr::NonNull;
use std::time::{Duration, Instant};

use objc2_app_kit::NSRunningApplication;
use objc2_application_services::{AXError, AXIsProcessTrusted, AXUIElement};
use objc2_core_foundation::{CFArray, CFMessagePort, CFRetained, CFString, CFType};
use objc2_core_graphics::{CGEvent, CGEventFlags, CGEventSource, CGEventSourceStateID, CGEventTapLocation, CGEventType};
use objc2_foundation::NSString;

use crate::{Home, Mock, Msg, WaitTimeout, exe, fixture};

/// What `tts_fillers.wav` becomes: the mock's raw sentence after the on-device cleanup.
const TEXT: &str = "So I think we should ship the new release on Friday because the client is waiting.";

fn wait_for(limit: Duration, mut done: impl FnMut() -> bool) -> bool {
    let t0 = Instant::now();
    loop {
        if done() {
            return true;
        }
        if t0.elapsed() > limit {
            return false;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}

fn secs(s: u64) -> Duration {
    Duration::from_secs(s)
}

// ---- the daemon -----------------------------------------------------------------------------

/// `opentalk --bench <args>`: exit code and output.
fn bench(home: &Home, args: &[&str]) -> (i32, String) {
    let out = Command::new(exe()).arg("--bench").args(args).env("OPENTALK_HOME", &home.0).output().expect("run opentalk --bench");
    (out.status.code().unwrap_or(-1), String::from_utf8_lossy(&out.stdout).trim().to_string())
}

fn phase(home: &Home) -> String {
    let (_, out) = bench(home, &["phase"]);
    serde_json::from_str::<serde_json::Value>(&out).ok().and_then(|v| v["phase"].as_str().map(String::from)).unwrap_or_default()
}

fn log(home: &Home) -> String {
    std::fs::read_to_string(home.0.join("logs/daemon.log")).unwrap_or_default()
}

/// Every history entry, oldest first.
fn history(home: &Home) -> Vec<serde_json::Value> {
    let text = std::fs::read_to_string(home.0.join("history.jsonl")).unwrap_or_default();
    text.lines().filter_map(|l| serde_json::from_str(l).ok()).collect()
}

/// Wait until the daemon answers.
pub fn daemon_ready(home: &Home) -> bool {
    wait_for(secs(15), || phase(home) == "idle")
}

/// Send IPC messages (`core::ipc`: WM_APP + 4 toggle, + 5 cancel) straight to the daemon's port, so
/// that they arrive back to back.
pub fn post_to_daemon(_home: &Home, _daemon: &Child, msgs: &[Msg]) -> bool {
    let port = CFMessagePort::new_remote(None, Some(&CFString::from_static_str("com.opentalk.OpenTalk.daemon")));
    let Some(port) = port else {
        eprintln!("the daemon has no message port");
        return false;
    };
    let sent = msgs.iter().all(|m| {
        let id = match m {
            Msg::Toggle => 0x8000 + 4,
            Msg::Cancel => 0x8000 + 5,
        };
        // SAFETY: no reply mode and no reply pointer make this a one-way send.
        let status = unsafe { port.send_request(id, None, 2.0, 0.0, None, std::ptr::null_mut()) };
        if status != 0 {
            eprintln!("message {id:#x} was not sent: {status}");
        }
        status == 0
    });
    // Core Foundation would hand the same, then dead, port to the next test in this process.
    port.invalidate();
    sent
}

/// A daemon that dictates `tts_fillers.wav`; killed on drop if the test did not quit it.
struct Daemon(Child);

impl Daemon {
    fn start(home: &Home, mock: &Mock, streaming: bool) -> Daemon {
        // A second daemon would only hand over to the first.
        assert_ne!(bench(home, &["phase"]).0, 0, "OpenTalk is already running: quit it first");
        let stt = if streaming {
            serde_json::json!({ "provider": "deepgram", "prefer_streaming": true, "models": { "deepgram": "nova-3" } })
        } else {
            serde_json::json!({ "provider": "openai" })
        };
        let cfg = serde_json::json!({
            "audio_cues": false, "mute_system_audio": false, "auto_paste": true, "keep_in_clipboard": false,
            "history_enabled": true, "show_app_bubble": true, "start_minimized": true, "stt": stt
        });
        home.config(&cfg.to_string());
        let child = Command::new(exe())
            .arg("--hidden")
            .env("OPENTALK_HOME", &home.0)
            .env("OPENTALK_INJECT_WAV", fixture("tts_fillers.wav"))
            .env("OPENTALK_ALLOW_INJECTED", "1")
            .env("OPENTALK_STT_BASE_URL", &mock.url)
            .env("OPENTALK_STT_WS_BASE_URL", mock.url.replacen("http://", "ws://", 1))
            .env("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456")
            .env("OPENTALK_SECRET_DEEPGRAM", "e2e-dummy-key-123456")
            .spawn()
            .expect("start daemon");
        let daemon = Daemon(child);
        assert!(daemon_ready(home), "the daemon never became ready:\n{}", log(home));
        daemon
    }

    fn quit(mut self, home: &Home) {
        assert_eq!(bench(home, &["quit"]).0, 0, "--bench quit failed");
        let status = self.0.wait_timeout_ms(8000);
        assert!(status.is_some_and(|s| s.success()), "the daemon did not end cleanly ({status:?}):\n{}", log(home));
        assert_ne!(bench(home, &["phase"]).0, 0, "something still answers after quit");
        assert!(!log(home).contains("panic"), "{}", log(home));
    }
}

impl Drop for Daemon {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

// ---- the desktop ----------------------------------------------------------------------------

/// Tap Control+Command: one flagsChanged event per edge, flags being the state after it.
fn press_hotkey() {
    const CONTROL: u16 = 0x3b;
    const COMMAND: u16 = 0x37;
    for (key, down, flags) in [(CONTROL, true, 0x4_0101), (COMMAND, true, 0x14_0109), (COMMAND, false, 0x4_0101), (CONTROL, false, 0x100)] {
        let source = CGEventSource::new(CGEventSourceStateID::HIDSystemState);
        let ev = CGEvent::new_keyboard_event(source.as_deref(), key, down).expect("keyboard event");
        CGEvent::set_type(Some(&ev), CGEventType::FlagsChanged);
        CGEvent::set_flags(Some(&ev), CGEventFlags(flags));
        CGEvent::post(CGEventTapLocation::HIDEventTap, Some(&ev));
        std::thread::sleep(Duration::from_millis(40));
    }
}

fn attribute(el: &AXUIElement, name: &str) -> Option<CFRetained<CFType>> {
    let mut out: *const CFType = std::ptr::null();
    // SAFETY: `out` is a valid out pointer; on success it holds a reference we own.
    unsafe {
        if el.copy_attribute_value(&CFString::from_str(name), NonNull::from(&mut out)) != AXError::Success {
            return None;
        }
        NonNull::new(out.cast_mut()).map(|p| CFRetained::from_raw(p))
    }
}

fn element(el: &AXUIElement, name: &str) -> Option<CFRetained<AXUIElement>> {
    attribute(el, name)?.downcast().ok()
}

fn string(el: &AXUIElement, name: &str) -> Option<String> {
    attribute(el, name)?.downcast_ref::<CFString>().map(ToString::to_string)
}

fn app_element(pid: libc::pid_t) -> CFRetained<AXUIElement> {
    // SAFETY: makes a token for the pid; nothing is dereferenced.
    unsafe { AXUIElement::new_application(pid) }
}

/// The app in front. Asked of LaunchServices: the system-wide accessibility element often has no answer.
fn front_pid() -> Option<libc::pid_t> {
    let ask = |args: &[&str]| {
        let out = Command::new("/usr/bin/lsappinfo").args(args).output().expect("lsappinfo");
        String::from_utf8_lossy(&out.stdout).trim().to_string()
    };
    ask(&["info", "-only", "pid", &ask(&["front"])]).split('=').nth(1)?.trim().parse().ok()
}

/// The value of the first text area in `el`.
fn text_area(el: &AXUIElement, depth: u32) -> Option<String> {
    if string(el, "AXRole").as_deref() == Some("AXTextArea") {
        return Some(string(el, "AXValue").unwrap_or_default());
    }
    if depth == 0 {
        return None;
    }
    let children = attribute(el, "AXChildren")?.downcast::<CFArray>().ok()?;
    // SAFETY: the array of AXChildren holds CF objects; each is type-checked before use.
    let children = unsafe { CFRetained::cast_unchecked::<CFArray<CFType>>(children) };
    children.iter().filter_map(|c| c.downcast::<AXUIElement>().ok()).find_map(|c| text_area(&c, depth - 1))
}

fn pid_of(process: &str) -> Option<libc::pid_t> {
    let out = Command::new("/usr/bin/pgrep").args(["-x", process]).output().expect("pgrep");
    String::from_utf8_lossy(&out.stdout).lines().next()?.parse().ok()
}

fn open(args: &[&str]) {
    assert!(Command::new("/usr/bin/open").args(args).status().expect("open").success(), "open {args:?} failed");
}

/// TextEdit with one empty plain-text file; quit on drop.
struct TextEdit(libc::pid_t);

impl TextEdit {
    fn open(home: &Home) -> TextEdit {
        assert!(pid_of("TextEdit").is_none(), "TextEdit is already running: quit it first, the test must not touch your documents");
        let file = home.0.join("dictation.txt");
        std::fs::write(&file, "").expect("create the text file");
        // -F: without the windows of the last session.
        open(&["-F", "-a", "TextEdit", file.to_str().expect("utf-8 path")]);
        assert!(wait_for(secs(30), || pid_of("TextEdit").is_some()), "TextEdit did not start");
        let app = TextEdit(pid_of("TextEdit").expect("just seen"));
        // its first start on a new Mac can take a minute
        if !wait_for(secs(120), || front_pid() == Some(app.0) && app.text().as_deref() == Some("")) {
            screenshot("textedit-not-ready");
            let stacks = Command::new("/usr/bin/sample").args([&app.0.to_string(), "1", "-file", "/dev/stdout"]).output().map(|o| String::from_utf8_lossy(&o.stdout).lines().take(80).collect::<Vec<_>>().join("\n"));
            panic!("TextEdit ({}) did not show the empty file (text {:?}, in front: {:?})\n{stacks:?}", app.0, app.text(), front_pid());
        }
        app
    }

    fn text(&self) -> Option<String> {
        let window = element(&app_element(self.0), "AXFocusedWindow")?;
        text_area(&window, 6)
    }
}

impl Drop for TextEdit {
    fn drop(&mut self) {
        // It saves the scratch file by itself and quits without a question.
        let id = NSString::from_str("com.apple.TextEdit");
        for app in NSRunningApplication::runningApplicationsWithBundleIdentifier(&id).iter() {
            app.terminate();
        }
        if !wait_for(secs(8), || pid_of("TextEdit").is_none()) {
            let _ = Command::new("/bin/kill").args(["-9", &self.0.to_string()]).status();
        }
    }
}

/// Puts a known text on the clipboard; the text that was there comes back on drop.
struct Clipboard(String);

impl Clipboard {
    const MARK: &str = "opentalk e2e: the clipboard before the dictation";

    fn mark() -> Clipboard {
        let before = Clipboard(Clipboard::read());
        Clipboard::write(Clipboard::MARK);
        before
    }

    fn read() -> String {
        let out = Command::new("/usr/bin/pbpaste").env("LC_CTYPE", "UTF-8").output().expect("pbpaste");
        String::from_utf8_lossy(&out.stdout).into_owned()
    }

    fn write(text: &str) {
        use std::io::Write;
        let mut child = Command::new("/usr/bin/pbcopy").env("LC_CTYPE", "UTF-8").stdin(Stdio::piped()).spawn().expect("pbcopy");
        child.stdin.take().expect("piped stdin").write_all(text.as_bytes()).expect("write to pbcopy");
        child.wait().expect("pbcopy");
    }
}

impl Drop for Clipboard {
    fn drop(&mut self) {
        Clipboard::write(&self.0);
    }
}

/// `<OPENTALK_SHOTS>/<name>.png`, the whole screen (glass is only drawn there).
fn screenshot(name: &str) {
    let Some(dir) = std::env::var_os("OPENTALK_SHOTS").map(PathBuf::from) else { return };
    std::fs::create_dir_all(&dir).expect("screenshot folder");
    let file = dir.join(format!("{name}.png"));
    let status = Command::new("/usr/sbin/screencapture").arg("-x").arg(&file).status().expect("screencapture");
    assert!(status.success() && file.is_file(), "screencapture made no {}", file.display());
}

// ---- the tests ------------------------------------------------------------------------------

fn require_control() {
    // SAFETY: plain query.
    let trusted = unsafe { AXIsProcessTrusted() };
    assert!(trusted, "these tests need Accessibility (macOS 27: Device Control and Data Access, or System & App Protection Override) for the app that runs them, e.g. your terminal");
}

/// Hotkey, talk, hotkey: returns the new history entry. `target` is the app the daemon must have
/// picked, which is checked before anything can be pasted.
fn dictate(home: &Home, target: &str, shots: &str, streaming: bool) -> serde_json::Value {
    let before = history(home).len();
    let wav_len = std::fs::metadata(fixture("tts_fillers.wav")).expect("fixture").len();
    let spoken = Duration::from_millis(wav_len.saturating_sub(44) / 32); // 16 kHz mono PCM16
    press_hotkey();
    assert!(wait_for(secs(5), || phase(home) == "recording"), "the hotkey started no recording:\n{}", log(home));
    let mut started = String::new();
    wait_for(secs(5), || {
        started = log(home).lines().rev().find(|l| l.contains("recording #") && l.contains(" started ")).unwrap_or_default().to_lowercase();
        !started.is_empty()
    });
    if !started.contains(&format!("target={}", target.to_lowercase())) {
        bench(home, &["cancel"]);
        panic!("the dictation went to the wrong app ({started}), expected {target}");
    }
    std::thread::sleep(Duration::from_millis(1500));
    screenshot(&format!("{shots}-1-recording"));
    std::thread::sleep(spoken.saturating_sub(Duration::from_millis(800)));
    assert_eq!(phase(home), "recording", "the recording ended by itself:\n{}", log(home));
    press_hotkey();
    if !streaming {
        // The mock takes its time (--delay-ms), so the phase can be seen.
        assert!(wait_for(secs(2), || phase(home) == "thinking"), "the hotkey did not stop the recording:\n{}", log(home));
        std::thread::sleep(Duration::from_millis(500));
        screenshot(&format!("{shots}-2-thinking"));
    }
    assert!(wait_for(secs(20), || history(home).len() > before), "no history entry:\n{}", log(home));
    std::thread::sleep(Duration::from_millis(700));
    screenshot(&format!("{shots}-3-done"));
    let entry = history(home).pop().expect("just counted");
    assert_eq!(entry["status"], "ok", "{entry}\n{}", log(home));
    assert_eq!(entry["text"].as_str().map(str::trim_end), Some(TEXT), "{entry}");
    assert!(entry["raw"].as_str().is_some_and(|r| r.starts_with("Um,")), "raw is not the recognizer's text: {entry}");
    entry
}

fn dictate_into_textedit(tag: &str, streaming: bool) {
    require_control();
    let mock = Mock::start_with(&["--delay-ms", if streaming { "40" } else { "2000" }]);
    let home = Home::new(tag);
    let _clipboard = Clipboard::mark();
    let daemon = Daemon::start(&home, &mock, streaming);
    let app = TextEdit::open(&home);
    for round in 1..=2 {
        if round == 2 {
            // Our own popup has the keyboard now; the text must still go to TextEdit.
            let asked = Command::new(exe()).args(["--settings", "dictionary"]).env("OPENTALK_HOME", &home.0).status().expect("run opentalk --settings");
            assert!(asked.success(), "--settings failed");
            std::thread::sleep(secs(1));
            screenshot(&format!("{tag}-popup"));
        }
        let entry = dictate(&home, "textedit", &format!("{tag}-{round}"), streaming);
        assert_eq!(entry["app_name"], "TextEdit", "{entry}");
        // The second dictation follows the first, separated by a space.
        let expected = vec![TEXT; round].join(" ");
        let arrived = wait_for(secs(5), || app.text().is_some_and(|t| t.trim_end() == expected));
        assert!(arrived, "round {round}: TextEdit holds {:?}, expected {expected:?}\n{}", app.text(), log(&home));
        assert!(wait_for(secs(5), || Clipboard::read() == Clipboard::MARK), "the clipboard was not restored: {:?}", Clipboard::read());
    }
    if streaming {
        let line = log(&home).lines().rev().find(|l| l.contains("latency seq=")).unwrap_or_default().to_string();
        assert!(line.contains("streamed=1"), "the dictation was not streamed: {line}");
    }
    daemon.quit(&home);
}

#[test]
#[ignore = "desktop: opens TextEdit, posts the hotkey, pastes into it (needs Accessibility)"]
fn desktop_e2e_textedit() {
    dictate_into_textedit("textedit", false);
}

#[test]
#[ignore = "desktop: like desktop_e2e_textedit, with the Deepgram live protocol from the local mock"]
fn desktop_e2e_textedit_streaming() {
    dictate_into_textedit("textedit-streaming", true);
}

/// Finder in front: nothing can take the text, so it lands on the clipboard and the pill says "Copied".
#[test]
#[ignore = "desktop: brings Finder to the front, posts the hotkey (needs Accessibility)"]
fn desktop_e2e_no_text_field() {
    require_control();
    let mock = Mock::start_with(&["--delay-ms", "2000"]);
    let home = Home::new("no-field");
    let _clipboard = Clipboard::mark();
    let daemon = Daemon::start(&home, &mock, false);
    let finder = pid_of("Finder").expect("Finder runs");
    let had_window = element(&app_element(finder), "AXFocusedWindow").is_some();
    open(&["-a", "Finder"]);
    assert!(wait_for(secs(10), || front_pid() == Some(finder)), "Finder did not come to the front");
    let entry = dictate(&home, "finder", "finder", false);
    let copied = wait_for(secs(5), || Clipboard::read().trim_end() == TEXT);
    if !had_window && let Some(close) = element(&app_element(finder), "AXFocusedWindow").and_then(|w| element(&w, "AXCloseButton")) {
        // SAFETY: plain action on a live element.
        unsafe { close.perform_action(&CFString::from_static_str("AXPress")) };
    }
    assert!(copied, "the clipboard holds {:?}\n{}", Clipboard::read(), log(&home));
    assert!(log(&home).contains("no text field has focus; the dictation was copied to the clipboard"), "{entry}\n{}", log(&home));
    daemon.quit(&home);
}
