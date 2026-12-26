//! `--popup-demo <route> <seconds> [--dark|--light]`: the menu bar item and the live popup with sample
//! content, for screenshots. `--popup-demo check`: drive the live popup with real key presses and
//! exit with 1 when something is off (the `desktop_` test runs this). Both work in a data folder of
//! their own, never the user's.

use super::super::{Activation, Tray, TrayState, activate, open_route, sync_config};
use super::page::Route;
use crate::core::config::{Config, Snippet, Theme};
use crate::core::{history, mac};
use crate::daemon::pill::kit::resolve_dark;
use block2::RcBlock;
use objc2::{MainThreadMarker, rc::autoreleasepool};
use objc2_app_kit::{NSApplication, NSApplicationActivationPolicy, NSEvent, NSEventModifierFlags, NSEventType, NSWorkspace};
use objc2_core_graphics::{CGEvent, CGEventFlags, CGEventTapLocation};
use objc2_foundation::{NSPoint, NSTimer};
use std::cell::Cell;
use std::ptr::NonNull;

const RECENT: [&str; 2] = ["Send the revised budget to Priya before the Thursday review.", "Remind me to renew the domain and check the DNS records."];

pub fn run(args: &[String]) -> i32 {
    let flag = |f: &str| args.iter().any(|a| a == f);
    let mut plain = args.iter().filter(|a| !a.starts_with("--"));
    let Some(what) = plain.next().cloned() else {
        eprintln!("usage: --popup-demo <route> <seconds> [--dark|--light]");
        eprintln!("       --popup-demo check");
        return 2;
    };
    let seconds = plain.next().and_then(|s| s.parse::<f64>().ok()).unwrap_or(5.0).clamp(0.5, 600.0);
    let Some(mtm) = MainThreadMarker::new() else { return 1 };

    let home = std::env::temp_dir().join(format!("opentalk-demo-{}", std::process::id()));
    // SAFETY: the process has not started any other thread yet.
    unsafe { std::env::set_var("OPENTALK_HOME", &home) };
    let theme = match (flag("--dark"), flag("--light")) {
        (true, _) => Theme::Dark,
        (_, true) => Theme::Light,
        _ => Theme::Auto,
    };
    let state = sample(theme);

    let app = NSApplication::sharedApplication(mtm);
    app.setActivationPolicy(NSApplicationActivationPolicy::Accessory);
    let mut tray = match Tray::create(0, 0) {
        Ok(t) => t,
        Err(e) => {
            eprintln!("{e}");
            return 1;
        }
    };
    mac::set_main_loop_running(true);
    let check = what == "check";
    // The menu bar needs a moment to place the new item.
    after(1.0, move || {
        FRONT.set(front());
        if check {
            step(0, state);
        } else {
            open_route(0, Route::parse(Some(&what)), false, &state);
            print_frame();
            after(seconds, || finish(0));
        }
    });
    app.run();
    // `finish` stopped the loop.
    tray.remove();
    let _ = std::fs::remove_dir_all(&home);
    CODE.get()
}

thread_local! {
    static CODE: Cell<i32> = const { Cell::new(0) };
    /// The app that was in front before the popup opened.
    static FRONT: Cell<i32> = const { Cell::new(0) };
}

fn finish(code: i32) {
    CODE.set(code);
    super::close();
    let Some(mtm) = MainThreadMarker::new() else { return };
    let app = NSApplication::sharedApplication(mtm);
    app.stop(None);
    // `stop` takes effect after the next event, so there has to be one.
    let wake = NSEvent::otherEventWithType_location_modifierFlags_timestamp_windowNumber_context_subtype_data1_data2(
        NSEventType::ApplicationDefined,
        NSPoint::ZERO,
        NSEventModifierFlags::empty(),
        0.0,
        0,
        None,
        0,
        0,
        0,
    );
    if let Some(e) = wake {
        app.postEvent_atStart(&e, false);
    }
}

/// Sample dictations, words and snippets, and the state of an idle daemon.
fn sample(theme: Theme) -> TrayState {
    let cfg = Config {
        theme,
        dictionary: ["OpenTalk", "Priya", "Kubernetes", "Figma", "Zürich"].map(String::from).to_vec(),
        snippets: vec![Snippet { trigger: "my email".into(), replacement: "priya@example.com".into() }],
        ..Config::default()
    };
    let now = crate::core::timing::unix_ms();
    for (i, text) in RECENT.iter().rev().enumerate() {
        let e = history::Entry {
            ts: now - (20 - 9 * i as i64) * 60_000,
            text: (*text).into(),
            raw: (*text).into(),
            app_name: Some("Notes".into()),
            app_path: Some("/System/Applications/Notes.app".into()),
            duration_ms: 4200,
            latency_ms: 480,
            ..history::Entry::default()
        };
        if let Err(e) = history::append_new(e) {
            crate::log_warn!("popup demo: {e}");
        }
    }
    sync_config(&cfg);
    TrayState {
        floating_icon_visible: true,
        hotkey: crate::daemon::hotkey::label(&cfg.hotkey),
        dark: resolve_dark(cfg.theme),
        recent: RECENT.map(String::from).to_vec(),
        ..TrayState::default()
    }
}

/// Run `f` on the main thread in `secs` seconds.
fn after(secs: f64, f: impl FnOnce() + 'static) {
    let f = Cell::new(Some(f));
    let block = RcBlock::new(move |_: NonNull<NSTimer>| {
        if let Some(f) = f.take() {
            f();
        }
    });
    // SAFETY: scheduled on this (the main) thread's run loop, which is where the block runs.
    unsafe { NSTimer::scheduledTimerWithTimeInterval_repeats_block(secs, false, &block) };
}

/// Where the popup is, in points from the top left of the primary screen (what `screencapture -R` takes).
fn print_frame() {
    let Some(mtm) = MainThreadMarker::new() else { return };
    if let Some(r) = super::with(|p| super::flip(p.shell.panel.frame(), super::screen_top(mtm))) {
        println!("popup {},{},{},{}", r.l, r.t, r.w(), r.h());
    }
}

fn front() -> i32 {
    NSWorkspace::sharedWorkspace().frontmostApplication().map_or(0, |a| a.processIdentifier())
}

// ---------------------------------------------------------------------------------------------
// The check
// ---------------------------------------------------------------------------------------------

const KEY_H: u16 = 4;
const KEY_I: u16 = 34;
const KEY_TAB: u16 = 48;
const KEY_SPACE: u16 = 49;
const KEY_DELETE: u16 = 51;
const KEY_ESC: u16 = 53;
const KEY_LEFT: u16 = 123;

/// Press and release a key for the whole system, as a keyboard does.
fn press(key: u16, flags: CGEventFlags) {
    for down in [true, false] {
        let e = CGEvent::new_keyboard_event(None, key, down);
        CGEvent::set_flags(e.as_deref(), flags);
        CGEvent::post(CGEventTapLocation::HIDEventTap, e.as_deref());
    }
}

fn plain(key: u16) {
    press(key, CGEventFlags(0));
}

fn field_text() -> Option<String> {
    super::with(|p| p.pager.as_ref().and_then(super::editor).map(|e| e.text())).flatten()
}

fn expect(ok: bool, what: &str) -> Result<(), String> {
    if ok { Ok(()) } else { Err(what.to_owned()) }
}

fn expect_field(want: &str) -> Result<(), String> {
    let got = field_text();
    expect(got.as_deref() == Some(want), &format!("the field holds {got:?}, not {want:?}"))
}

fn route() -> Option<Route> {
    super::with(|p| p.pager.as_ref().and_then(super::Pager::route)).flatten()
}

fn click(state: &TrayState) {
    activate(0, Activation { keyboard: false }, state);
}

type Step = (&'static str, fn(&TrayState) -> Result<(), String>);

/// Each step runs half a second after the one before, so what it did has arrived.
const STEPS: &[Step] = &[
    ("a click opens the menu", |s| {
        click(s);
        expect(super::is_open(), "nothing opened")
    }),
    ("the menu has the keyboard and the user's app stays in front", |_| {
        print_frame();
        let (key, visible) = super::with(|p| (p.shell.panel.isKeyWindow(), p.shell.panel.isVisible())).unwrap_or_default();
        expect(visible, "the panel is not visible")?;
        expect(key, "the panel is not the key window")?;
        expect(front() == FRONT.get(), "another app came to the front")
    }),
    ("it opens the dictionary", |_| {
        super::navigate(Route::Dictionary);
        expect(route() == Some(Route::Dictionary), "the page did not open")
    }),
    ("Tab reaches the first field", |_| {
        for _ in 0..12 {
            if field_text().is_some() {
                return Ok(());
            }
            super::key(KEY_TAB, super::Mods::default(), None);
        }
        Err("no field took the focus".into())
    }),
    ("typing", |_| {
        for k in [KEY_H, KEY_I, KEY_SPACE, KEY_H, KEY_I] {
            plain(k);
        }
        Ok(())
    }),
    ("the typed text is in the field", |_| {
        expect_field("hi hi")?;
        press(KEY_DELETE, CGEventFlags::MaskAlternate);
        Ok(())
    }),
    ("Option-Delete removed a word", |_| {
        expect_field("hi ")?;
        press(KEY_LEFT, CGEventFlags::MaskCommand);
        plain(KEY_I);
        Ok(())
    }),
    ("Command-Left went to the start", |_| expect_field("ihi ")),
    ("an input method composes and commits", |_| {
        use objc2_app_kit::NSTextInputClient;
        use objc2_foundation::{NSNotFound, NSRange, ns_string};
        let view = super::with(|p| p.shell.view.clone()).ok_or("closed")?;
        let none = NSRange::new(NSNotFound as usize, 0);
        // SAFETY: NSString is one of the two documented argument types.
        unsafe { view.setMarkedText_selectedRange_replacementRange(ns_string!("に"), NSRange::new(1, 0), none) };
        expect(view.hasMarkedText(), "no marked text")?;
        expect_field("ihi ")?;
        // SAFETY: as above.
        unsafe { view.insertText_replacementRange(ns_string!("日"), none) };
        expect(!view.hasMarkedText(), "still composing")?;
        expect_field("i日hi ")
    }),
    ("the menu again", |_| {
        super::navigate(Route::Home);
        expect(super::is_open() && route().is_none(), "Home is not showing")?;
        plain(KEY_ESC);
        Ok(())
    }),
    ("Escape closed it", |s| {
        expect(!super::is_open(), "still open")?;
        click(s);
        expect(super::is_open(), "the click did not open it again")
    }),
    ("a second click closes it", |s| {
        click(s);
        expect(!super::is_open(), "still open")?;
        click(s);
        expect(!super::is_open(), "the tail of the closing click opened it again")
    }),
    ("the user's app is still in front", |_| expect(front() == FRONT.get(), "another app came to the front")),
];

fn step(i: usize, state: TrayState) {
    let Some((name, f)) = STEPS.get(i) else { return finish(0) };
    match autoreleasepool(|_| f(&state)) {
        Ok(()) => {
            println!("ok: {name}");
            after(0.5, move || step(i + 1, state));
        }
        Err(e) => {
            println!("FAILED: {name}: {e}");
            finish(1);
        }
    }
}
