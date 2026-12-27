//! The pill on a real macOS desktop: the executable shows it (`--pill-demo`), and these tests move and
//! click the real mouse, ask the window server what is on the screen and take pictures of it
//! (`target/pill-shots/`). They need the Accessibility and Screen Recording permissions, and nobody at the
//! mouse: `cargo test -- --ignored --test-threads=1 desktop_pill`.
#![cfg(target_os = "macos")]

use objc2::runtime::AnyObject;
use objc2_core_foundation::CGPoint;
use objc2_core_graphics::{
    CGEvent, CGEventTapLocation, CGEventType, CGMouseButton, CGWindowListCopyWindowInfo, CGWindowListOption, kCGWindowBounds, kCGWindowLayer,
    kCGWindowOwnerPID,
};
use objc2_foundation::{NSArray, NSDictionary, NSNumber, NSString};
use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc::{Receiver, channel};
use std::time::{Duration, Instant};

const EXE: &str = env!("CARGO_BIN_EXE_opentalk");
/// `NSStatusWindowLevel` and `NSPopUpMenuWindowLevel`.
const PILL_LEVEL: i64 = 25;
const MENU_LEVEL: i64 = 101;

type Point = (f64, f64);

/// `(x, y, width, height)` in global points, y down.
type Rect = (f64, f64, f64, f64);

fn center(r: Rect) -> Point {
    (r.0 + r.2 * 0.5, r.1 + r.3 * 0.5)
}

fn wait(ms: u64) {
    std::thread::sleep(Duration::from_millis(ms));
}

/// A running `--pill-demo` and what it has printed so far.
struct Demo {
    child: Child,
    out: Receiver<String>,
    lines: Vec<String>,
}

impl Demo {
    /// Start it with the cursor out of the way, and wait until the pill is in its state.
    fn start(args: &[&str]) -> Demo {
        mouse(CGEventType::MouseMoved, (120.0, 300.0));
        let mut child = Command::new(EXE).arg("--pill-demo").args(args).stdout(Stdio::piped()).spawn().expect("start the pill demo");
        let (tx, out) = channel();
        let stdout = BufReader::new(child.stdout.take().unwrap());
        std::thread::spawn(move || stdout.lines().map_while(Result::ok).try_for_each(|l| tx.send(l)));
        let mut demo = Demo { child, out, lines: Vec::new() };
        demo.expect("ready", 20_000);
        demo
    }

    /// Wait for a line starting with `what`.
    fn expect(&mut self, what: &str, ms: u64) -> String {
        let end = Instant::now() + Duration::from_millis(ms);
        loop {
            match self.out.recv_timeout(end.saturating_duration_since(Instant::now())) {
                Ok(l) => {
                    self.lines.push(l.clone());
                    if l.starts_with(what) {
                        return l;
                    }
                }
                Err(e) => panic!("no '{what}' from the pill ({e}); it said {:#?}", self.lines),
            }
        }
    }

    /// The `event` lines that arrive within `ms`.
    fn events(&mut self, ms: u64) -> Vec<String> {
        wait(ms);
        let new: Vec<String> = self.out.try_iter().collect();
        self.lines.extend(new.iter().cloned());
        new.iter().filter_map(|l| l.strip_prefix("event ").map(str::to_string)).collect()
    }

    fn rect(&self, name: &str) -> Rect {
        let l = self.lines.iter().find(|l| l.split(' ').next() == Some(name)).unwrap_or_else(|| panic!("no {name} in {:#?}", self.lines));
        let v: Vec<f64> = l.split(' ').skip(1).take(4).map(|v| v.parse().unwrap()).collect();
        (v[0], v[1], v[2], v[3])
    }

    /// The bounds of this process's windows at a window level.
    fn windows(&self, level: i64) -> Vec<Rect> {
        windows().into_iter().filter(|w| w.0 == self.child.id() as i64 && w.1 == level).map(|w| w.2).collect()
    }

    /// Let it run to its end and return its last line.
    fn finish(mut self) -> String {
        self.expect("end ", 30_000)
    }
}

impl Drop for Demo {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// Every window on the screen: process, level, bounds.
fn windows() -> Vec<(i64, i64, Rect)> {
    let list = CGWindowListCopyWindowInfo(CGWindowListOption::OptionOnScreenOnly, 0).expect("the window list");
    // SAFETY: the array holds dictionaries with string keys, and Core Foundation collections are
    // toll-free bridged.
    let list = unsafe { &*std::ptr::from_ref(&*list).cast::<NSArray<NSDictionary<NSString, AnyObject>>>() };
    // SAFETY: constants exported by Core Graphics; `CFString` is toll-free bridged.
    let [pid, layer, bounds] = unsafe { [kCGWindowOwnerPID, kCGWindowLayer, kCGWindowBounds].map(|k| &*std::ptr::from_ref(k).cast::<NSString>()) };
    let int = |d: &NSDictionary<NSString, AnyObject>, k: &NSString| d.objectForKey(k).and_then(|n| n.downcast::<NSNumber>().ok()).map(|n| n.longLongValue());
    list.iter()
        .filter_map(|w| {
            let b = w.objectForKey(bounds)?.downcast::<NSDictionary>().ok()?;
            let side = |k: &str| {
                let v = b.objectForKey(&NSString::from_str(k))?;
                v.downcast::<NSNumber>().ok().map(|n| n.doubleValue())
            };
            Some((int(&w, pid)?, int(&w, layer)?, (side("X")?, side("Y")?, side("Width")?, side("Height")?)))
        })
        .collect()
}

fn mouse(kind: CGEventType, at: Point) {
    let button = if matches!(kind, CGEventType::RightMouseDown | CGEventType::RightMouseUp) { CGMouseButton::Right } else { CGMouseButton::Left };
    let e = CGEvent::new_mouse_event(None, kind, CGPoint::new(at.0, at.1), button).expect("a mouse event");
    CGEvent::post(CGEventTapLocation::HIDEventTap, Some(&e));
    // A cursor that jumped rests before it presses, as a hand does: a slow machine takes more than
    // 100 ms to notice which window it is over.
    wait(if matches!(kind, CGEventType::MouseMoved) { 300 } else { 60 });
}

fn click(at: Point) {
    mouse(CGEventType::MouseMoved, at);
    mouse(CGEventType::LeftMouseDown, at);
    mouse(CGEventType::LeftMouseUp, at);
}

/// The active application, as the system names it.
fn front() -> String {
    let out = Command::new("/usr/bin/lsappinfo").arg("front").output().expect("lsappinfo");
    String::from_utf8_lossy(&out.stdout).trim().to_string()
}

#[test]
#[ignore = "desktop: shows windows"]
fn desktop_pill_floats_above_everything_without_becoming_active() {
    let before = front();
    let demo = Demo::start(&["idle", "8"]);
    wait(300);
    let w = demo.windows(PILL_LEVEL);
    assert_eq!(w.len(), 1, "one window at the status level: {:?}", windows());
    assert_eq!(w[0], demo.rect("window"));
    assert_eq!(front(), before, "showing the pill changed the active application");
}

#[test]
#[ignore = "desktop: moves and clicks the mouse"]
fn desktop_pill_takes_a_click_and_leaves_the_active_app_alone() {
    let before = front();
    let mut demo = Demo::start(&["idle", "15"]);
    let pill = center(demo.rect("pill"));
    click(pill);
    assert_eq!(demo.events(300), ["Clicked"]);
    click(pill);
    assert_eq!(demo.events(300), ["Clicked"], "the pill stays clickable");
    assert_eq!(front(), before, "clicking the pill changed the active application");
}

#[test]
#[ignore = "desktop: moves and clicks the mouse"]
fn desktop_pill_error_toast_and_cancel_button_answer_a_click() {
    let mut demo = Demo::start(&["error", "15"]);
    wait(700);
    click(center(demo.rect("toast")));
    assert_eq!(demo.events(300), ["ErrorRetry"]);
    drop(demo);

    let mut demo = Demo::start(&["recording", "15"]);
    wait(1200);
    // hovering the pill brings the button out, next to where the pill has then moved
    let resting = demo.rect("pill");
    mouse(CGEventType::MouseMoved, center(resting));
    wait(900);
    let side = resting.3;
    click((resting.0 + resting.2 - side * 0.5, resting.1 + side * 0.5));
    assert_eq!(demo.events(300), ["CancelClicked"]);
}

#[test]
#[ignore = "desktop: moves and clicks the mouse"]
fn desktop_pill_lets_clicks_through_where_nothing_is_drawn() {
    let mut demo = Demo::start(&["idle", "15", "--backdrop", "white", "--trace"]);
    let (w, pill) = (demo.rect("window"), center(demo.rect("pill")));
    let empty = (w.0 + 8.0, w.1 + 8.0);
    mouse(CGEventType::MouseMoved, empty);
    wait(200);
    click(empty);
    let got = demo.events(300);
    assert_eq!(got, ["Backdrop"], "a click on a transparent corner is for the window below: {:#?}", demo.lines);
    click(pill);
    assert_eq!(demo.events(300), ["Clicked"], "the pill itself takes clicks again");
    click(empty);
    let got = demo.events(300);
    if got != ["Backdrop"] {
        click(empty);
        let again = demo.events(300);
        panic!("a click on a transparent corner, right after one on the pill: {got:?}, and once more: {again:?}\n{:#?}", demo.lines);
    }
}

#[test]
#[ignore = "desktop: drags with the mouse"]
fn desktop_pill_follows_a_drag_and_does_not_count_it_as_a_click() {
    let mut demo = Demo::start(&["idle", "15", "--trace"]);
    let (was, from) = (demo.rect("window"), center(demo.rect("pill")));
    mouse(CGEventType::MouseMoved, from);
    mouse(CGEventType::LeftMouseDown, from);
    for i in 1..=8 {
        mouse(CGEventType::LeftMouseDragged, (from.0 - 10.0 * i as f64, from.1 - 5.0 * i as f64));
    }
    let to = (from.0 - 80.0, from.1 - 40.0);
    mouse(CGEventType::LeftMouseUp, to);
    assert_eq!(demo.events(300), [""; 0], "a drag is not a click");
    // a slow machine is still drawing its way there
    let there = |now: Rect| (now.0 - was.0 + 80.0).abs() <= 1.0 && (now.1 - was.1 + 40.0).abs() <= 1.0;
    let mut now = demo.windows(PILL_LEVEL)[0];
    for _ in 0..15 {
        if there(now) {
            break;
        }
        assert_eq!(demo.events(200), [""; 0], "a drag is not a click");
        now = demo.windows(PILL_LEVEL)[0];
    }
    assert!(there(now), "{was:?} -> {now:?}\n{:#?}", demo.lines);
    // a small slip of the hand is still a click
    mouse(CGEventType::LeftMouseDown, to);
    mouse(CGEventType::LeftMouseDragged, (to.0 + 2.0, to.1 + 2.0));
    mouse(CGEventType::LeftMouseUp, (to.0 + 2.0, to.1 + 2.0));
    assert_eq!(demo.events(300), ["Clicked"]);
}

#[test]
#[ignore = "desktop: opens a menu and clicks in it"]
fn desktop_pill_right_click_menu_starts_listening() {
    let before = front();
    let mut demo = Demo::start(&["idle", "20"]);
    let pill = center(demo.rect("pill"));
    mouse(CGEventType::MouseMoved, pill);
    mouse(CGEventType::RightMouseDown, pill);
    mouse(CGEventType::RightMouseUp, pill);
    wait(500);
    let menus = demo.windows(MENU_LEVEL);
    assert_eq!(menus.len(), 1, "a menu is open: {:?}", windows());
    let (x, y, w, h) = menus[0];
    // down from the top edge, through whatever padding this macOS has, to the first item
    let mut got = Vec::new();
    for step in 1..(h / 6.0) as i32 {
        click((x + w * 0.5, y + 6.0 * step as f64));
        got = demo.events(150);
        if !got.is_empty() {
            break;
        }
    }
    assert_eq!(got, ["MenuToggleListening"]);
    wait(300);
    assert!(demo.windows(MENU_LEVEL).is_empty(), "the menu closed");
    assert_eq!(front(), before, "the menu changed the active application");
    click(pill);
    assert_eq!(demo.events(300), ["Clicked"], "the pill works after its menu");
}

#[test]
#[ignore = "desktop: shows windows"]
fn desktop_pill_draws_nothing_at_rest_and_every_refresh_while_recording() {
    let end = Demo::start(&["idle", "2"]).finish();
    assert!(end.ends_with("in the last 500 ms 0 clock off"), "an idle pill still works: {end}");
    let end = Demo::start(&["recording", "2", "--level", "0.7"]).finish();
    let n: u32 = end.split("500 ms ").nth(1).and_then(|r| r.split(' ').next()).unwrap().parse().unwrap();
    assert!((15..=60).contains(&n) && !end.ends_with("off"), "a recording runs at the display's rate: {end}");
    let end = Demo::start(&["thinking", "1"]).finish();
    assert!(!end.ends_with("off"), "the glow turns: {end}");
}

/// A picture of the pill, and where in it a point of the screen is.
struct Shot {
    pm: tiny_skia::Pixmap,
    origin: Point,
    scale: f64,
}

impl Shot {
    fn take(name: &str, args: &[&str]) -> (Shot, Demo) {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target/pill-shots");
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join(format!("{name}.png"));
        let _ = std::fs::remove_file(&path);
        let mut demo = Demo::start(&[args, &["--shot", path.to_str().unwrap()]].concat());
        demo.expect("end ", 40_000);
        let pm = tiny_skia::Pixmap::load_png(&path).expect("a screenshot");
        let shown = demo.rect("shot");
        let scale = pm.width() as f64 / shown.2;
        (Shot { pm, origin: (shown.0, shown.1), scale }, demo)
    }

    /// Relative luminance at a point of the screen.
    fn luminance(&self, x: f64, y: f64) -> f64 {
        let at = |v: f64, o: f64, max: u32| (((v - o) * self.scale) as u32).min(max - 1);
        let p = self.pm.pixel(at(x, self.origin.0, self.pm.width()), at(y, self.origin.1, self.pm.height())).unwrap();
        let lin = |c: u8| {
            let v = c as f64 / 255.0;
            if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) }
        };
        0.2126 * lin(p.red()) + 0.7152 * lin(p.green()) + 0.0722 * lin(p.blue())
    }
}

/// The logo against the body it is on, over the two worst desktops, in both themes.
#[test]
#[ignore = "desktop: takes screenshots"]
fn desktop_pill_is_legible_over_white_and_black() {
    let mut bad = Vec::new();
    for theme in ["dark", "light"] {
        for desktop in ["white", "black"] {
            let (shot, demo) = Shot::take(&format!("idle-{theme}-over-{desktop}"), &["idle", "1", &format!("--{theme}"), "--backdrop", desktop]);
            let (cx, cy) = center(demo.rect("pill"));
            let body = shot.luminance(cx - 14.5, cy);
            let ratio = |l: f64| (l.max(body) + 0.05) / (l.min(body) + 0.05);
            let spots = (-20..=20).flat_map(|y| (-20..=20).map(move |x| (x as f64 * 0.5, y as f64 * 0.5)));
            let best = spots.map(|(x, y)| ratio(shot.luminance(cx + x, cy + y))).fold(0.0, f64::max);
            println!("{theme} pill over {desktop}: body luminance {body:.3}, contrast {best:.2}");
            if best < 4.5 {
                bad.push(format!("{theme} over {desktop}: {best:.2}"));
            }
        }
    }
    assert!(bad.is_empty(), "contrast below 4.5:1: {bad:?}");
}

/// Every state over a busy desktop, for people to look at; none may come out blank.
#[test]
#[ignore = "desktop: takes screenshots"]
fn desktop_pill_states_show_on_the_screen() {
    for theme in ["dark", "light"] {
        for (state, seconds) in [("recording", "1.5"), ("cancel", "1"), ("thinking", "1"), ("error", "0.8"), ("copied", "0.6"), ("tooltip", "1")] {
            let args = [state, seconds, &format!("--{theme}"), "--backdrop", "gradient", "--level", "0.8"];
            let (shot, demo) = Shot::take(&format!("{state}-{theme}"), &args);
            let (x, y, w, h) = demo.rect("pill");
            let row: Vec<f64> = (0..(w * 2.0) as i32).map(|i| shot.luminance(x + i as f64 * 0.5, y + h * 0.5)).collect();
            let (lo, hi) = row.iter().fold((f64::MAX, f64::MIN), |(lo, hi), &l| (lo.min(l), hi.max(l)));
            assert!(hi - lo > 0.1, "{state} ({theme}): nothing is drawn on the pill ({lo:.3} to {hi:.3})");
        }
    }
}
