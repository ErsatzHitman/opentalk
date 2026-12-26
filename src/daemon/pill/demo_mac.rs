//! `--pill-demo`: the real pill window over the real desktop, held in one state for a while. The only way
//! to see Liquid Glass, which the system composites: `--render-pill` has none. `tests/pill_desktop.rs`
//! drives it with real mouse events and takes screenshots of it.

use super::super::preview::{backdrop_path, load_icon, synthetic_level};
use super::*;
use crate::core::config::PanelPosition;
use crate::daemon::audio::publish_level;
use objc2_foundation::{NSDate, NSDefaultRunLoopMode};
use std::time::{Duration, Instant};

const USAGE: &str = "usage: --pill-demo <state> <seconds> [--dark | --light] [--position left|center|right] [--auto-hide] [--level 0..1]
                   [--app-icon file] [--backdrop white|black|gradient|busy-text|file.png] [--shot out.png] [--trace]
states: idle, tooltip, preparing, recording, thinking, unavailable, cancel, cancel-hot, copied, error, error-noretry";

/// How long the recording runs before a state that follows one.
const PREROLL_MS: u64 = 1500;

define_class!(
    // SAFETY: NSView has no subclassing requirements beyond being used on the main thread.
    /// Stands in for the user's desktop, and tells which clicks the pill let through.
    #[unsafe(super(NSView))]
    #[thread_kind = MainThreadOnly]
    #[name = "OpenTalkPillBackdrop"]
    struct Backdrop;

    impl Backdrop {
        #[unsafe(method(acceptsFirstMouse:))]
        fn accepts_first_mouse(&self, _e: Option<&NSEvent>) -> bool {
            true
        }

        #[unsafe(method(mouseDown:))]
        fn mouse_down(&self, _e: &NSEvent) {
            println!("event Backdrop");
        }
    }
);

/// A 640x360 picture around the pill's window, one level below it.
fn backdrop(mtm: MainThreadMarker, picture: &str, pill: NSRect) -> Option<Retained<NSPanel>> {
    let pm = Pixmap::load_png(backdrop_path(picture)).ok()?;
    let size = NSSize::new(640.0, 360.0);
    let at = NSPoint::new(pill.origin.x + (pill.size.width - size.width) * 0.5, pill.origin.y + (pill.size.height - size.height) * 0.5);
    let panel = NSPanel::initWithContentRect_styleMask_backing_defer(
        NSPanel::alloc(mtm),
        NSRect::new(at, size),
        NSWindowStyleMask::Borderless | NSWindowStyleMask::NonactivatingPanel,
        NSBackingStoreType::Buffered,
        false,
    );
    // SAFETY: the panel is owned by `Retained`; AppKit must not release it once more on close.
    unsafe { panel.setReleasedWhenClosed(false) };
    panel.setHidesOnDeactivate(false);
    panel.setLevel(NSStatusWindowLevel - 1);
    // SAFETY: NSView's designated initialiser.
    let view: Retained<Backdrop> = unsafe { msg_send![super(Backdrop::alloc(mtm).set_ivars(())), initWithFrame: NSRect::new(NSPoint::ZERO, size)] };
    view.setWantsLayer(true);
    panel.setContentView(Some(&view));
    let layer = CALayer::new();
    put(&layer, &pm, DevRect::full(pm.width() as i32, pm.height() as i32), pm.width() as f64 / size.width);
    view.layer()?.addSublayer(&layer);
    panel.orderFrontRegardless();
    Some(panel)
}

/// Run the application's event loop until `done` or for `ms`.
fn pump(mtm: MainThreadMarker, ms: u64, mut done: impl FnMut() -> bool) {
    let app = NSApplication::sharedApplication(mtm);
    let trace = std::env::args().any(|a| a == "--trace");
    let end = Instant::now() + Duration::from_millis(ms);
    while Instant::now() < end && !done() {
        autoreleasepool(|_| {
            let until = NSDate::dateWithTimeIntervalSinceNow(0.02);
            // SAFETY: a constant exported by Foundation.
            let mode = unsafe { NSDefaultRunLoopMode };
            if let Some(e) = app.nextEventMatchingMask_untilDate_inMode_dequeue(NSEventMask::Any, Some(&until), mode, true) {
                if trace {
                    let p = e.locationInWindow();
                    println!("trace {:?} window {} at {:.0},{:.0}", e.r#type(), e.windowNumber(), p.x, p.y);
                }
                app.sendEvent(&e);
            }
        });
    }
}

/// The microphone: a constant level, or something like speech.
fn microphone(level: Arc<AtomicU32>, constant: Option<f32>) {
    std::thread::spawn(move || {
        let t0 = Instant::now();
        loop {
            publish_level(&level, constant.unwrap_or_else(|| synthetic_level(t0.elapsed().as_secs_f64() * 1000.0)));
            std::thread::sleep(Duration::from_millis(10));
        }
    });
}

/// Bring the pill into `state`; `false` when there is no such state.
fn enter(win: &Window, mtm: MainThreadMarker, state: &str) -> bool {
    let recorded = || {
        win.with(|i| i.set_mode(PillMode::Recording));
        pump(mtm, PREROLL_MS, || false);
    };
    match state {
        "idle" => {}
        "tooltip" => win.with(|i| i.update_pointer(Hit::Pill)),
        "preparing" => win.with(|i| i.set_mode(PillMode::Preparing)),
        "recording" => win.with(|i| i.set_mode(PillMode::Recording)),
        "thinking" | "unavailable" => {
            recorded();
            win.with(|i| i.set_mode(if state == "thinking" { PillMode::Thinking } else { PillMode::Unavailable }));
        }
        "cancel" | "cancel-hot" => {
            recorded();
            win.with(|i| i.update_pointer(if state == "cancel" { Hit::Pill } else { Hit::Cancel }));
        }
        "copied" => win.with(|i| i.show_copied()),
        "error" => win.with(|i| i.show_error("Transcription failed", "demo", true)),
        "error-noretry" => win.with(|i| i.show_error("Microphone unavailable", "demo", false)),
        _ => return false,
    }
    true
}

/// Where the pill, cancel button, app bubble, toast and tooltip rest, for whoever clicks on them.
fn print_layout(win: &Window) {
    win.with(|i| {
        let (w, h) = i.size();
        println!("window {} {} {w} {h} scale {} {:?} still {}", i.pos.0, i.pos.1, i.st.scale, i.finish, i.still);
        let settled = i.st.geometry(i.now() + 10_000.0);
        for (name, r) in ["pill", "cancel", "bubble", "toast", "tooltip"].iter().zip(super::super::layers::surfaces(&i.st, &settled)) {
            if let Some(r) = r {
                println!("{name} {} {} {} {}", i.pos.0 + r.l as f64, i.pos.1 + r.t as f64, r.w(), r.h());
            }
        }
    });
}

/// A picture of the window and up to 24 points around it, as it is on the screen; prints which part of
/// the screen it shows.
fn shoot(win: &Window, mtm: MainThreadMarker, path: &str) -> bool {
    let (l, t, r, b) = win.with(|i| {
        let ((w, h), (l, t, r, b)) = (i.size(), i.monitor.frame);
        ((i.pos.0 as i32 - 24).max(l), (i.pos.1 as i32 - 24).max(t), ((i.pos.0 + w) as i32 + 24).min(r), ((i.pos.1 + h) as i32 + 24).min(b))
    });
    println!("shot {l} {t} {} {}", r - l, b - t);
    let rect = format!("{l},{t},{},{}", r - l, b - t);
    let Ok(mut child) = std::process::Command::new("/usr/sbin/screencapture").args(["-x", "-R", &rect, path]).spawn() else { return false };
    let mut ok = None;
    pump(mtm, 20_000, || {
        ok = child.try_wait().ok().flatten().map(|s| s.success());
        ok.is_some()
    });
    ok == Some(true)
}

/// Prints `window` (position and size in global points, y down) and the shapes, `ready`, an `event` line
/// for everything the pill reports, and at the end how many frames it still draws and by which clock.
pub fn run(args: &[String]) -> i32 {
    let value = |flag: &str| args.iter().position(|a| a == flag).and_then(|i| args.get(i + 1)).map(String::as_str);
    let has = |flag: &str| args.iter().any(|a| a == flag);
    let (Some(state), Some(seconds)) = (args.first(), args.get(1).and_then(|s| s.parse::<f64>().ok())) else {
        eprintln!("{USAGE}");
        return 2;
    };
    let Some(mtm) = MainThreadMarker::new() else { return 1 };
    let app = NSApplication::sharedApplication(mtm);
    app.setActivationPolicy(NSApplicationActivationPolicy::Accessory);
    app.finishLaunching();
    let level = Arc::new(AtomicU32::new(0));
    let opts = PillOptions {
        position: match value("--position") {
            Some("left") => PanelPosition::BottomLeft,
            Some("center") => PanelPosition::BottomCenter,
            _ => PanelPosition::BottomRight,
        },
        auto_hide: has("--auto-hide"),
        show_app_bubble: true,
        theme: if has("--dark") { Theme::Dark } else if has("--light") { Theme::Light } else { Theme::Auto },
        hotkey_label: "Right Command".into(),
    };
    let win = match Window::create(level.clone(), opts, Box::new(|e| println!("event {e:?}"))) {
        Ok(w) => w,
        Err(e) => {
            eprintln!("pill window: {e}");
            return 1;
        }
    };
    let behind = value("--backdrop").map(|p| backdrop(mtm, p, win.with(|i| i.view.panel.frame())));
    if matches!(behind, Some(None)) {
        eprintln!("cannot show the backdrop");
        return 1;
    }
    if let Some((name, rgba, size)) = value("--app-icon").and_then(|p| load_icon(p, 64)) {
        win.with(|i| i.set_app(super::super::model::AppBubble::new(&name, &rgba, size, i.st.scale)));
    }
    microphone(level, value("--level").and_then(|v| v.parse().ok()));
    if !enter(&win, mtm, state) {
        eprintln!("{USAGE}");
        return 2;
    }
    print_layout(&win);
    if has("--trace") {
        println!("trace pill {} backdrop {:?}", win.with(|i| i.view.panel.windowNumber()), behind.iter().flatten().map(|p| p.windowNumber()).collect::<Vec<_>>());
    }
    println!("ready");
    pump(mtm, (seconds * 1000.0) as u64, || false);
    if let Some(path) = value("--shot")
        && !shoot(&win, mtm, path) {
            eprintln!("cannot take a screenshot (screen recording permission?)");
            return 1;
        }
    // how much still moves once the state has been shown for that long
    let before = win.with(|i| i.frames);
    pump(mtm, 500, || false);
    win.with(|i| {
        let clock = match i.clock {
            Clock::Off => "off",
            Clock::Slow(_) => "slow",
            Clock::Link(_) => "link",
            Clock::Timer(_) => "timer",
        };
        println!("end frames {} drawn {} in the last 500 ms {} clock {clock}", i.frames, i.frames - i.skipped, i.frames - before);
    });
    0
}
