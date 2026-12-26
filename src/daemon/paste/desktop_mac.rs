//! Desktop tests: the real clipboard, the real keyboard and real apps. They need the Accessibility
//! permission and a logged-in session, and put the clipboard back.
//!
//! A promise is served, an app activated and a notification delivered by AppKit's main loop, but the
//! main thread of a test process belongs to the test harness. So each test runs itself again in a
//! process of its own ([`with_main_loop`]), where the main loop starts once the harness is done.
use super::*;
use crate::core::mac::{post_main, set_main_loop_running};
use crate::daemon::{appicon, foreground};
use objc2::MainThreadOnly;
use objc2_app_kit::{NSApplicationActivationPolicy, NSBackingStoreType, NSButton, NSWindow, NSWindowStyleMask};
use objc2_core_foundation::{CGPoint, CGRect, CGSize};
use objc2_foundation::NSString;
use std::io::Write;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::Arc;
use std::sync::mpsc::channel;

const CHILD: &str = "OPENTALK_DESKTOP_TEST";
/// Exit code of a child whose test passed (0 would also mean "no such test").
const PASSED: i32 = 42;

/// Run `body` on a worker thread while the main thread runs AppKit's loop, as in the app. `test` is
/// the name of the calling test.
fn with_main_loop(test: &str, body: fn()) {
    if std::env::var_os(CHILD).is_none() {
        let module = module_path!().split_once("::").expect("crate::module").1;
        let status = Command::new(std::env::current_exe().unwrap())
            .args(["--exact", &format!("{module}::{test}"), "--ignored", "--nocapture", "--test-threads=1"])
            .env(CHILD, "1")
            .status()
            .expect("the test binary runs again");
        assert_eq!(status.code(), Some(PASSED), "{test} failed in its own process, see above");
        return;
    }
    thread::spawn(move || {
        let (tx, rx) = channel();
        post_main(move || {
            let _ = tx.send(());
        });
        let ran = rx.recv_timeout(Duration::from_secs(60)).is_ok() && std::panic::catch_unwind(body).is_ok();
        // SAFETY: ends the process without running the exit handlers a second time.
        unsafe { libc::_exit(if ran { PASSED } else { 1 }) };
    });
    thread::spawn(|| {
        thread::sleep(Duration::from_secs(180));
        eprintln!("desktop test timed out");
        // SAFETY: as above.
        unsafe { libc::_exit(3) };
    });
    // The harness ends the process by returning from `main`, on the main thread, which then runs this.
    // SAFETY: a static function that never returns to `exit`.
    assert_eq!(unsafe { libc::atexit(main_loop) }, 0);
}

extern "C" fn main_loop() {
    let Some(mtm) = MainThreadMarker::new() else { return };
    let app = NSApplication::sharedApplication(mtm);
    app.setActivationPolicy(NSApplicationActivationPolicy::Accessory);
    set_main_loop_running(true);
    app.run();
}

fn eventually<T>(what: &str, mut f: impl FnMut() -> Option<T>) -> T {
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        if let Some(v) = f() {
            return v;
        }
        assert!(Instant::now() < deadline, "never happened: {what}");
        thread::sleep(Duration::from_millis(50));
    }
}

fn need_control() {
    assert_eq!(permissions::control(), Control::Full, "this process needs the Accessibility permission");
}

/// Everything on the clipboard.
fn backup() -> Snapshot {
    match board::snapshot(flow::SNAPSHOT_CAP).expect("the clipboard is readable").0 {
        ClipRead::Data(s) => s,
        other => panic!("{other:?}"),
    }
}

/// Puts the clipboard back as it was, also when the test fails.
struct KeepClipboard(Snapshot);

impl KeepClipboard {
    fn new() -> KeepClipboard {
        KeepClipboard(backup())
    }
}

impl Drop for KeepClipboard {
    fn drop(&mut self) {
        if !board::restore(&self.0, None) {
            eprintln!("could not put the clipboard back");
        }
    }
}

/// The clipboard as another process sees it.
fn pbpaste() -> String {
    let out = Command::new("/usr/bin/pbpaste").env("LC_ALL", "en_US.UTF-8").output().expect("pbpaste");
    String::from_utf8(out.stdout).expect("UTF-8")
}

/// Another process copies something.
fn pbcopy(text: &str) {
    let mut p = Command::new("/usr/bin/pbcopy").env("LC_ALL", "en_US.UTF-8").stdin(Stdio::piped()).spawn().expect("pbcopy");
    p.stdin.take().unwrap().write_all(text.as_bytes()).unwrap();
    assert!(p.wait().unwrap().success());
}

/// What a user may have on the clipboard: text with a picture, then two files.
fn rich_clipboard() -> Snapshot {
    let mut png = Vec::new();
    let mut enc = png::Encoder::new(&mut png, 2, 2);
    enc.set_color(png::ColorType::Rgba);
    enc.write_header().unwrap().write_image_data(&[200; 16]).unwrap();
    let rep = |t: &str, b: &[u8]| (t.to_owned(), b.to_vec());
    Snapshot {
        items: vec![
            vec![rep("public.utf8-plain-text", b"the user's text"), rep("public.png", &png)],
            vec![rep("public.file-url", b"file:///Applications/")],
            vec![rep("public.file-url", b"file:///System/")],
        ],
    }
}

fn running(bundle_id: &str) -> Vec<Target> {
    autoreleasepool(|_| {
        let apps = NSRunningApplication::runningApplicationsWithBundleIdentifier(&NSString::from_str(bundle_id));
        apps.iter().filter_map(|a| describe(&a)).collect()
    })
}

fn finder() -> Target {
    running("com.apple.finder").pop().expect("the Finder runs")
}

/// A TextEdit of our own with an empty document, in front and ready for typing.
struct TextEdit {
    target: Target,
    dir: PathBuf,
}

impl TextEdit {
    fn open() -> TextEdit {
        const ID: &str = "com.apple.TextEdit";
        let dir = std::env::temp_dir().join(format!("opentalk-textedit-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join("note.txt");
        std::fs::write(&file, "").unwrap();
        let before = running(ID);
        // a new instance, without the windows of last time
        let opened = Command::new("/usr/bin/open").args(["-n", "-F", "-b", ID]).arg(&file).status().unwrap();
        assert!(opened.success(), "open TextEdit");
        let target = eventually("TextEdit starts", || running(ID).into_iter().find(|t| before.iter().all(|b| b.pid != t.pid)));
        let edit = TextEdit { target, dir };
        eventually("TextEdit has a focused document", || (ensure_foreground(&edit.target) && edit.text().is_some()).then_some(()));
        edit
    }

    fn text(&self) -> Option<String> {
        focus::focused_text(self.target.pid as libc::pid_t)
    }

    fn wait_for(&self, want: &str) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while !self.text().is_some_and(|t| t.contains(want)) {
            assert!(Instant::now() < deadline, "TextEdit has {:?}, not {want:?}", self.text());
            thread::sleep(Duration::from_millis(50));
        }
    }
}

impl Drop for TextEdit {
    fn drop(&mut self) {
        // SAFETY: the instance this test started; a kill asks no questions about the document.
        unsafe { libc::kill(self.target.pid as libc::pid_t, libc::SIGKILL) };
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

const RESTORE: PasteOptions = PasteOptions { restore_clipboard: true, smart_spacing: false };

#[test]
#[ignore = "desktop: pastes into TextEdit"]
fn desktop_paste_arrives_and_the_whole_clipboard_comes_back() {
    with_main_loop("desktop_paste_arrives_and_the_whole_clipboard_comes_back", || {
        need_control();
        let _keep = KeepClipboard::new();
        let edit = TextEdit::open();
        assert!(board::restore(&rich_clipboard(), None));
        let users = backup();
        assert_eq!(users.items.len(), 3);

        prepare_clipboard_snapshot();
        let first = "OpenTalk \u{2014} caf\u{e9} \u{1f600}\nsecond line. ";
        let (out, restore) = flow::paste_inner(first, Some(&edit.target), RESTORE, &|| false);
        assert_eq!(out, PasteOutcome::Pasted);
        // the next dictation, before the clipboard is back
        let (out, restore2) = flow::paste_inner("And more.", Some(&edit.target), RESTORE, &|| false);
        assert_eq!(out, PasteOutcome::Pasted);
        edit.wait_for(&format!("{first}And more."));
        for th in [restore, restore2] {
            th.expect("restore thread").join().unwrap();
        }
        backup().assert_holds(&users); // text, picture and both files are back
        assert_eq!(pbpaste(), "the user's text");
        assert!(board::current().is_none(), "no promise is left behind");

        // "keep in clipboard": the text stays, as plain data that outlives us
        let keep = PasteOptions { restore_clipboard: false, smart_spacing: true };
        assert_eq!(paste_text("Kept.", Some(&edit.target), keep), PasteOutcome::Pasted);
        edit.wait_for("And more.Kept. ");
        assert!(board::current().is_none());
        assert_eq!(pbpaste(), "Kept. ");
    });
}

#[test]
#[ignore = "desktop: switches between the Finder and TextEdit"]
fn desktop_paste_returns_to_the_target_app() {
    with_main_loop("desktop_paste_returns_to_the_target_app", || {
        need_control();
        let _keep = KeepClipboard::new();
        let edit = TextEdit::open();
        assert!(ensure_foreground(&finder()), "the Finder comes to the front");
        assert_eq!(capture_foreground().map(|t| t.exe_name).as_deref(), Some("Finder.app"));
        let (out, restore) = flow::paste_inner("Back again.", Some(&edit.target), RESTORE, &|| false);
        assert_eq!(out, PasteOutcome::Pasted);
        assert_eq!(capture_foreground().map(|t| t.pid), Some(edit.target.pid));
        edit.wait_for("Back again.");
        restore.expect("restore thread").join().unwrap();
        // an app that is gone
        let gone = edit.target.clone();
        drop(edit);
        eventually("TextEdit ends", || running("com.apple.TextEdit").iter().all(|t| t.pid != gone.pid).then_some(()));
        assert!(matches!(paste_text("Too late.", Some(&gone), RESTORE), PasteOutcome::CopiedOnly { .. }));
        assert_eq!(pbpaste(), "Too late.");
    });
}

#[test]
#[ignore = "desktop: brings a window of its own to the front"]
fn desktop_paste_without_a_text_field_leaves_the_text_on_the_clipboard() {
    with_main_loop("desktop_paste_without_a_text_field_leaves_the_text_on_the_clipboard", || {
        need_control();
        let _keep = KeepClipboard::new();
        on_main(|| {
            let mtm = MainThreadMarker::new().expect("main thread");
            NSApplication::sharedApplication(mtm).setActivationPolicy(NSApplicationActivationPolicy::Regular);
            let frame = CGRect::new(CGPoint::new(200.0, 200.0), CGSize::new(300.0, 120.0));
            // SAFETY: a plain window on the main thread; it is leaked, so nothing is released twice.
            let window = unsafe {
                NSWindow::initWithContentRect_styleMask_backing_defer(
                    NSWindow::alloc(mtm),
                    frame,
                    NSWindowStyleMask::Titled,
                    NSBackingStoreType::Buffered,
                    false,
                )
            };
            // SAFETY: a button that does nothing.
            let button = unsafe { NSButton::buttonWithTitle_target_action(&NSString::from_str("No text here"), None, None, mtm) };
            window.setContentView(Some(&button));
            window.makeKeyAndOrderFront(None);
            std::mem::forget(window);
        });
        let us = Target { pid: std::process::id(), ..Target::default() };
        assert!(ensure_foreground(&us), "our window comes to the front");
        assert!(board::restore(&rich_clipboard(), None));
        let t = Instant::now();
        let (out, restore) = flow::paste_inner("Nowhere to go", Some(&us), RESTORE, &|| false);
        assert_eq!(out, PasteOutcome::NoTextField, "after {:?}", t.elapsed());
        assert!(restore.is_none());
        assert!(board::current().is_none(), "plain data, not a promise");
        assert_eq!(pbpaste(), "Nowhere to go");
    });
}

#[test]
#[ignore = "desktop: uses the real clipboard"]
fn desktop_read_receipt_and_what_becomes_of_a_promise() {
    with_main_loop("desktop_read_receipt_and_what_becomes_of_a_promise", || {
        let _keep = KeepClipboard::new();
        let limit = Duration::from_millis(300);
        let promised = |text: &str| {
            assert!(board::promise_text(text));
            board::current().expect("a promise")
        };
        // nobody reads it, then another process does
        let (seq, receipt) = promised("promised \u{e9}");
        assert_eq!(seq, board::sequence());
        receipt.note_sent();
        assert_eq!(receipt.wait(limit), None);
        assert_eq!(pbpaste(), "promised \u{e9}");
        assert!(receipt.wait(limit).is_some(), "the read was seen");
        // looking at the types is not a read
        let (_, receipt) = promised("types only");
        receipt.note_sent();
        let types = on_main(|| objc2_app_kit::NSPasteboard::generalPasteboard().types().map_or(0, |t| t.len()));
        assert!(types >= 4, "{types}");
        assert_eq!(receipt.wait(limit), None);
        // kept: the same text, no promise
        board::keep_text();
        assert!(board::current().is_none());
        assert_eq!(pbpaste(), "types only");
        // what the user copies meanwhile wins over keeping and over restoring
        let (seq, _) = promised("overtaken");
        pbcopy("the user's copy");
        board::keep_text();
        assert_eq!(pbpaste(), "the user's copy");
        assert!(board::restore(&Snapshot::sample(b"stale"), Some(seq)));
        assert_eq!(pbpaste(), "the user's copy");

        // quitting: a text that arrived makes way for the user's clipboard, another one stays
        for arrived in [true, false] {
            let (_, receipt) = promised("dictation");
            *flow::PENDING.lock().unwrap() = Some((0, Arc::new(Snapshot::sample(b"the user's data"))));
            receipt.note_sent();
            if arrived {
                assert_eq!(pbpaste(), "dictation");
            }
            on_main(flush_promise);
            assert!(board::current().is_none());
            assert_eq!(pbpaste(), if arrived { "the user's data" } else { "dictation" });
        }
    });
}

#[test]
#[ignore = "desktop: types into TextEdit"]
fn desktop_typing_and_keyboard_layouts() {
    with_main_loop("desktop_typing_and_keyboard_layouts", || {
        // "v" moves with the layout, except where Command brings QWERTY back
        for (layout, v) in [("US", 9), ("Dvorak", 47), ("DVORAK-QWERTYCMD", 9), ("French", 9), ("Russian", 9)] {
            let got = on_main(|| keys::v_key_of(&format!("com.apple.keylayout.{layout}")));
            assert_eq!(got.unwrap_or(9), v, "{layout}: {got:?}");
        }
        need_control();
        let edit = TextEdit::open();
        let text = "Hello from the keyboard";
        assert!(keys::type_text(edit.target.pid as libc::pid_t, text));
        edit.wait_for(text);
    });
}

#[test]
#[ignore = "desktop: switches between the Finder and TextEdit"]
fn desktop_tracker_follows_the_app_in_front() {
    with_main_loop("desktop_tracker_follows_the_app_in_front", || {
        need_control();
        assert!(ensure_foreground(&finder()), "the Finder comes to the front");
        let (tx, rx) = channel();
        on_main(move || {
            foreground::configure(true, 64, Box::new(move || {
                let _ = tx.send(foreground::last().map(|t| t.exe_name));
            }));
        });
        let next = || rx.recv_timeout(Duration::from_secs(30)).expect("the UI is told").unwrap_or_default();
        assert_eq!(next(), "Finder.app", "seeded with the app in front");
        let edit = TextEdit::open();
        eventually("TextEdit is published", || foreground::last().filter(|t| t.pid == edit.target.pid));
        assert_eq!(appicon::cached(&edit.target, 64).map(|i| i.name).as_deref(), Some("TextEdit"), "its icon is ready");
        assert!(ensure_foreground(&finder()));
        eventually("the Finder is published", || foreground::last().filter(|t| t.exe_name == "Finder.app"));
        on_main(|| foreground::configure(false, 64, Box::new(|| {})));
        assert!(foreground::last().is_none(), "switching the bubble off clears the tracker");
    });
}
