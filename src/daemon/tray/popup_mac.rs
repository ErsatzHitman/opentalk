//! Tray popup, AppKit side: one borderless panel under the menu bar item, created when the item is
//! clicked and destroyed as soon as it closes, so a closed popup costs nothing (no window, no bitmap;
//! the only timer, for the status strip, exists while a toast is showing). The panel takes the
//! keyboard without activating OpenTalk: the user's app stays the active one, and stays the place the
//! next dictation goes to. It closes when it loses the keyboard or the user clicks anywhere else.
//!
//! `popup_draw` (the Home menu) and `page::draw` (every other route) render the rows; the card itself
//! is the system's material (see [`view`]). [`keys`] maps the Mac's shortcuts to the page keys. A
//! chosen command row is posted to the daemon as [`WM_TRAY_POPUP_CMD`]; settings changes and other
//! page actions go through the [`page::mailbox`] followed by [`WM_TRAY_POPUP_ACT`].

#[path = "popup_mac/demo.rs"]
mod demo;
#[path = "popup_mac/keys.rs"]
mod keys;
#[path = "popup_mac/view.rs"]
mod view;

pub use demo::run as run_demo;
pub(super) use view::cg_image;

use super::page::controls::Painter;
use super::page::draw::{self as page_draw, Frame};
use super::page::edit::{Editor, FIELD_PX, FIELD_WEIGHT, LINE_H};
use super::page::metrics::GdiMetrics;
use super::page::pager::{Outward, PResp, Pager, TOAST_MS};
use super::page::session::{Clip, CursorKind, K, KeyEv};
use super::page::{self, Route, TestResult, Waker};
use super::popup::{self, Content, Decision, Edge, IRect, KeyOutcome, Layout, MARGIN, Nav, Target};
use super::popup_draw::{self, View, theme_on_material};
use super::{TrayCmd, cmd_id, icon};
use crate::core::config::Config;
use crate::core::{ipc, mac};
use crate::daemon::hotkey::post_message;
use crate::daemon::pill::kit::{Canvas, Rect, resolve_dark};
use block2::RcBlock;
use keys::{Act, Mods};
use objc2::rc::Retained;
use objc2::runtime::{AnyObject, ProtocolObject};
use objc2::MainThreadMarker;
use objc2_app_kit::*;
use objc2_foundation::*;
use std::cell::{Cell, RefCell};
use std::ptr::NonNull;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use tiny_skia::Pixmap;
use view::{Mouse, Shell};

/// Posted to the daemon when a row is chosen; `wparam` is the command id ([`cmd_id`]).
pub const WM_TRAY_POPUP_CMD: u32 = ipc::WM_OT_INTERNAL_BASE + 0x40;
/// Posted to the daemon after the popup queued actions in the [`page::mailbox`]: drain it, apply each
/// [`page::PopupAction`], save, then hand a fresh config back with [`set_config`].
pub const WM_TRAY_POPUP_ACT: u32 = ipc::WM_OT_INTERNAL_BASE + 0x41;

/// Distance between the menu bar (or a screen edge) and the card, in points, like the system's own
/// menu bar panels.
const GAP: i32 = 8;

/// Everything `open` needs, gathered by the daemon when the menu bar item is activated.
pub struct Request {
    pub owner: isize,
    pub content: Content,
    /// Full text of the recent dictations, for "click to copy".
    pub texts: Vec<String>,
    /// Windows finds its icon by this; here there is only one.
    #[allow(dead_code)]
    pub icon_id: u32,
    pub keyboard: bool,
    pub dark: bool,
    /// What to show first: `Home` is the menu, anything else a page.
    pub route: Route,
}

type Observer = (Retained<NSNotificationCenter>, Retained<ProtocolObject<dyn NSObjectProtocol>>);

struct Popup {
    /// Tells this popup from the next one, for work that was queued while it was open.
    id: u32,
    shell: Shell,
    owner: isize,
    content: Content,
    texts: Vec<String>,
    layout: Layout,
    nav: Nav,
    /// `Some` while a page (not Home) is showing.
    pager: Option<Pager>,
    metrics: GdiMetrics,
    anchor: Anchor,
    /// Card height of every page (points).
    page_h: f32,
    dark: bool,
    opened_at: u64,
    /// Whether the hotkey capture was started (so closing ends it exactly once).
    capturing: bool,
    toast: Option<Retained<NSTimer>>,
    /// The emoji picker is open: it takes the keyboard, and what it picks belongs in our field.
    emoji: bool,
    observers: Vec<Observer>,
    click_monitor: Option<Retained<AnyObject>>,
}

thread_local! {
    static POPUP: RefCell<Option<Popup>> = const { RefCell::new(None) };
    static LAST_CLOSED: Cell<Option<u64>> = const { Cell::new(None) };
    static NEXT_ID: Cell<u32> = const { Cell::new(1) };
}

/// Whether a popup is open, for workers that deliver results.
static OPEN: AtomicBool = AtomicBool::new(false);
/// The functions that start, stop and re-arm the daemon's hotkey capture.
#[derive(Clone, Copy)]
struct CaptureHooks {
    begin: fn(),
    end: fn(),
    rearm: fn(),
}
/// Start / stop the daemon's in-process hotkey capture; set by the host at startup.
static CAPTURE_HOOKS: Mutex<Option<CaptureHooks>> = Mutex::new(None);

/// Milliseconds on a monotonic clock.
fn tick() -> u64 {
    static START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
    START.get_or_init(std::time::Instant::now).elapsed().as_millis() as u64
}

/// Run `f` on the open popup. `None` when there is none or it is already borrowed (AppKit called back
/// while we were calling into it), so a re-entrant event is simply ignored.
fn with<R>(f: impl FnOnce(&mut Popup) -> R) -> Option<R> {
    POPUP.with(|c| c.try_borrow_mut().ok().and_then(|mut b| b.as_mut().map(f)))
}

pub fn is_open() -> bool {
    POPUP.with(|c| c.try_borrow().map(|b| b.is_some()).unwrap_or(true))
}

/// Register the functions that start, stop and re-arm the in-daemon hotkey capture
/// (`hotkey::begin_capture` / `end_capture` / `capture_rearm`). Until then a hotkey field simply
/// shows "Press the keys" and waits.
pub fn set_capture_hooks(begin: fn(), end: fn(), rearm: fn()) {
    *CAPTURE_HOOKS.lock().unwrap_or_else(|e| e.into_inner()) = Some(CaptureHooks { begin, end, rearm });
}

#[derive(Clone, Copy)]
enum Hook {
    Begin,
    End,
    Rearm,
}

fn capture_hook(which: Hook) {
    let hooks = *CAPTURE_HOOKS.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(h) = hooks {
        match which {
            Hook::Begin => (h.begin)(),
            Hook::End => (h.end)(),
            Hook::Rearm => (h.rearm)(),
        }
    }
}

/// A click on the menu bar item: close the popup if it is open, else open it (with the echo and
/// re-click guards).
pub fn activate(req: Request) {
    let opened_at = POPUP.with(|c| c.try_borrow().ok().and_then(|b| b.as_ref().map(|p| p.opened_at)));
    match popup::decide(opened_at, LAST_CLOSED.with(Cell::get), tick()) {
        Decision::Open => {
            let clicked = !req.keyboard;
            open(req, clicked);
        }
        Decision::Close => close(),
        Decision::Ignore if opened_at.is_none() => icon::popup_shown(false),
        Decision::Ignore => {}
    }
}

/// Show `route` now: navigate the open popup there, or open one (no toggle, no echo guard). This is
/// what `--settings <page>`, a second launch, the first run and the pill's menu use.
pub fn open_route(req: Request) {
    if is_open() {
        let route = req.route;
        let showing = with(|p| {
            p.content = req.content;
            p.texts = req.texts;
            p.layout = popup::layout(&p.content);
            match &p.pager {
                Some(pg) => pg.route() == Some(route),
                None => route == Route::Home,
            }
        });
        // Already on that page (a repeated `--settings <page>`): keep its scroll and edits.
        if showing != Some(true) {
            navigate(route);
        }
    } else {
        open(req, false);
    }
}

/// Navigate the open popup to `route` (Home shows the menu).
pub fn navigate(route: Route) {
    with(|p| goto(p, route));
}

/// The daemon's state changed while the popup is open (a hotkey press started or stopped a
/// dictation, a transcription finished): show the new state in place, so the Start / Stop row never
/// lies. A change that would resize the Home card (a Retry or recent row appearing) closes the popup
/// instead; the next click opens it with the new rows. A page is never closed for it: the Home
/// content is only stored for when the user goes back.
pub fn refresh(content: Content, texts: Vec<String>) {
    let resized = with(|p| {
        if p.content == content && p.texts == texts {
            return false;
        }
        let layout = popup::layout(&content);
        if p.pager.is_some() {
            (p.content, p.texts, p.layout) = (content, texts, layout);
            return false;
        }
        if layout.card_h != p.layout.card_h || layout.rows.len() != p.layout.rows.len() {
            return true;
        }
        if p.nav.active.is_some_and(|i| !layout.rows[i].selectable()) {
            p.nav.active = None;
            p.nav.pressed = false;
        }
        (p.content, p.texts, p.layout) = (content, texts, layout);
        present(p);
        false
    });
    if resized == Some(true) {
        close();
    }
}

/// A permission was granted or taken away; `needed`: one is still missing. Redraws the setup page, or
/// adds or removes the Home row that leads to it.
pub fn permissions_changed(needed: bool) {
    with(|p| {
        if p.content.needs_setup == needed {
            return;
        }
        p.content.needs_setup = needed;
        p.layout = popup::layout(&p.content);
        // The rows moved: a highlight would sit on another one.
        p.nav = Nav::default();
        if p.pager.is_none() {
            present(p);
        }
    });
    on_pager(|pg, m, _| if pg.route() == Some(Route::Setup) { pg.wake(m) } else { PResp::default() });
}

/// A fresh config from the daemon (after it applied a `SetConfig`): the open page re-reads it, and the
/// theme follows at once.
pub fn set_config(cfg: Config) {
    with(|p| {
        let dark = resolve_dark(cfg.theme);
        let recolour = p.dark != dark;
        if let Some(pg) = p.pager.as_mut() {
            pg.set_cfg(cfg, &p.metrics);
        }
        if p.pager.is_some() || recolour {
            set_dark(p, dark);
            present(p);
        }
    });
}

/// A provider test finished on a worker thread. Safe to call from any thread; dropped when no popup
/// is open any more.
pub fn deliver_test(result: TestResult) {
    if OPEN.load(Ordering::Acquire) {
        mac::post_main(move || on_pager(|pg, m, _| pg.test_done(result, m)));
    }
}

/// The hotkey capture's live preview ("Control+Super" so far); call on the UI thread.
pub fn capture_update(text: String) {
    on_pager(|pg, m, clip| pg.capture_update(text, m, clip));
}

/// The hotkey capture finished with this accelerator (empty: cancelled); call on the UI thread.
pub fn capture_done(accel: String) {
    on_pager(|pg, m, clip| pg.capture_done(accel, m, clip));
    with(|p| {
        // The hook stays in capture mode until told otherwise: end it, unless the page asked for
        // another capture (a rejected combination re-arms it).
        let page_capturing = p.pager.as_ref().is_some_and(Pager::capturing);
        if p.capturing && !page_capturing {
            p.capturing = false;
            capture_hook(Hook::End);
        }
    });
}

/// Show `text` in the open page's status strip. `false` when no page is showing (Home has no
/// strip, or the popup is closed).
pub fn toast(text: &str) -> bool {
    with(|p| {
        let Some(pg) = p.pager.as_mut() else { return false };
        let mut r = PResp::default();
        pg.run(vec![page::Effect::Toast(text.to_owned())], &p.metrics, &mut MacClip, &mut r);
        apply(p, r);
        true
    })
    .unwrap_or(false)
}

/// Destroy the popup (no-op when closed) and remember when, for the re-click guard. Dirty fields are
/// committed and a running hotkey capture is ended first, so closing never loses an edit.
pub fn close() {
    // Text still being composed belongs to the field, as in any Mac app.
    if let Some(view) = with(|p| p.shell.view.clone()) {
        view.finish_composition();
    }
    let taken = POPUP.with(|c| c.try_borrow_mut().ok().and_then(|mut b| b.take()));
    let Some(mut p) = taken else { return };
    OPEN.store(false, Ordering::Release);
    if let Some(mut pg) = p.pager.take() {
        let r = pg.close(&p.metrics, &mut MacClip);
        apply_outs(&mut p, r);
    }
    if std::mem::take(&mut p.capturing) {
        capture_hook(Hook::End);
    }
    LAST_CLOSED.with(|c| c.set(Some(tick())));
    // A closed popup holds no bitmaps: the cached card and body pixmaps go with the window.
    page_draw::release_caches();
    stop_toast_timer(&mut p);
    for (center, token) in p.observers.drain(..) {
        // SAFETY: the token came from this centre.
        unsafe { center.removeObserver(token.as_ref()) };
    }
    if let Some(m) = p.click_monitor.take() {
        // SAFETY: the monitor came from `addGlobalMonitor...` and is removed once.
        unsafe { NSEvent::removeMonitor(&m) };
    }
    p.shell.destroy();
    NSCursor::arrowCursor().set();
    icon::popup_shown(false);
}

// ---------------------------------------------------------------------------------------------
// Where the popup goes
// ---------------------------------------------------------------------------------------------

// Placement is done in points with y down from the top of the primary screen, which is what the shared
// model expects; AppKit counts up from that screen's bottom edge.

/// Where the popup is anchored, computed once at open so a page change can re-place the card.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Anchor {
    icon: Option<IRect>,
    work: IRect,
    scale: f64,
}

#[derive(Clone, Copy, Debug)]
struct Screen {
    frame: IRect,
    /// Without the menu bar and the Dock.
    visible: IRect,
    scale: f64,
}

/// An AppKit rectangle with y down; `top` is the height of the primary screen.
fn flip(r: NSRect, top: f64) -> IRect {
    let (l, b) = (r.origin.x, top - r.origin.y);
    IRect::new(l.round() as i32, (b - r.size.height).round() as i32, (l + r.size.width).round() as i32, b.round() as i32)
}

/// The inverse of [`flip`].
fn unflip(r: IRect, top: f64) -> NSRect {
    NSRect::new(NSPoint::new(r.l as f64, top - r.b as f64), NSSize::new(r.w() as f64, r.h() as f64))
}

/// No menu bar is taller than this, notch included.
const BAR_MAX: i32 = 60;

/// Pick the screen and the spot on its menu bar. `icon` is what AppKit says about the menu bar item:
/// it is missing or elsewhere while macOS hides the item (a full bar, the notch), and with several
/// displays it names one copy of an item that is on every menu bar, so a click (`clicked`) knows better.
fn anchor_on(icon: Option<IRect>, cursor: (i32, i32), clicked: bool, screens: &[Screen]) -> Anchor {
    let at = |x: i32, y: i32| screens.iter().position(|s| x >= s.frame.l && x < s.frame.r && y >= s.frame.t && y < s.frame.b);
    let in_bar = |i: usize, y: i32| y - screens[i].frame.t < BAR_MAX;
    let cursor_screen = at(cursor.0, cursor.1);
    let icon = icon.filter(|r| !r.is_empty());
    let icon_screen = icon.and_then(|r| at(r.cx(), r.cy()).filter(|&i| in_bar(i, r.cy())));
    let clicked_bar = cursor_screen.filter(|&i| clicked && in_bar(i, cursor.1) && icon_screen != Some(i));
    let (screen, icon) = match (clicked_bar, icon_screen) {
        (Some(i), _) => {
            let f = screens[i].frame;
            (i, Some(IRect::new(cursor.0 - 1, f.t, cursor.0 + 1, f.t + 1)))
        }
        (None, Some(i)) => (i, icon),
        (None, None) => (cursor_screen.unwrap_or(0), None),
    };
    let Some(s) = screens.get(screen) else {
        return Anchor { icon: None, work: IRect::new(0, 24, 1024, 768), scale: 1.0 };
    };
    let mut work = s.visible;
    // Over a full-screen app the bar slides in on top of the visible area.
    work.t = work.t.max(icon.map_or(work.t, |r| r.b));
    Anchor { icon, work, scale: s.scale }
}

/// Height of the primary screen, the zero line of AppKit's coordinates.
fn screen_top(mtm: MainThreadMarker) -> f64 {
    NSScreen::screens(mtm).firstObject().map_or(768.0, |s| s.frame().size.height)
}

fn anchor(mtm: MainThreadMarker, clicked: bool) -> Anchor {
    let top = screen_top(mtm);
    let screens: Vec<Screen> = NSScreen::screens(mtm)
        .iter()
        .map(|s| Screen { frame: flip(s.frame(), top), visible: flip(s.visibleFrame(), top), scale: s.backingScaleFactor() })
        .collect();
    let m = NSEvent::mouseLocation();
    // The pointer in the topmost row is at the screen's full height.
    let cursor = (m.x.floor() as i32, (top - m.y).floor() as i32);
    anchor_on(icon::button_rect(mtm).map(|r| flip(r, top)), cursor, clicked, &screens)
}

/// The window's frame for a card of `w` x `h` points: under the menu bar item, kept on the screen.
fn card_rect(a: &Anchor, w: f32, h: f32) -> IRect {
    let (w, h) = (w.ceil() as i32, h.ceil() as i32);
    let (x, y) = popup::place(w, h, a.icon, a.work, Edge::Top, GAP);
    IRect::new(x, y, x + w, y + h)
}

// ---------------------------------------------------------------------------------------------
// Window
// ---------------------------------------------------------------------------------------------

/// The card of the current view in points.
fn card_size(p: &Popup) -> (f32, f32) {
    match &p.pager {
        Some(pg) => (page::CARD_W_PAGE, pg.card_h),
        None => (p.layout.card_w, p.layout.card_h),
    }
}

fn open(req: Request, clicked: bool) {
    let Some(mtm) = MainThreadMarker::new() else {
        crate::log_warn!("menu bar popup: not on the main thread");
        return;
    };
    close();
    let layout = popup::layout(&req.content);
    let anchor = anchor(mtm, clicked);
    let page_h = popup::page_card_h(anchor.work.h(), 1.0);
    let home = req.route == Route::Home;
    let (w, h) = if home { (layout.card_w, layout.card_h) } else { (page::CARD_W_PAGE, page_h) };
    let shell = Shell::new(mtm, unflip(card_rect(&anchor, w, h), screen_top(mtm)));
    let nav = if req.keyboard { Nav::for_keyboard(&layout) } else { Nav::default() };
    let id = NEXT_ID.with(|c| c.replace(c.get().wrapping_add(1)));
    let mut p = Popup {
        id,
        shell,
        owner: req.owner,
        content: req.content,
        texts: req.texts,
        layout,
        nav,
        pager: None,
        metrics: GdiMetrics { scale: anchor.scale as f32 },
        anchor,
        page_h,
        dark: req.dark,
        opened_at: tick(),
        capturing: false,
        toast: None,
        emoji: false,
        observers: Vec::new(),
        click_monitor: None,
    };
    set_dark(&mut p, req.dark);
    if !home {
        start_pager(&mut p, req.route);
    }
    present(&mut p);
    let panel = p.shell.panel.clone();
    p.observers = observe(&panel, id);
    p.click_monitor = watch_clicks(id);
    POPUP.with(|c| *c.borrow_mut() = Some(p));
    OPEN.store(true, Ordering::Release);
    // Outside the borrow: AppKit calls the view back while it makes it the key window's responder.
    panel.makeKeyAndOrderFront(None);
    icon::popup_shown(true);
}

/// Close popup `id` once the current event is done, unless `keep` says it should stay.
fn close_later(id: u32, keep: fn(&Popup) -> bool) {
    mac::post_main(move || {
        if with(|p| p.id == id && !keep(p)) == Some(true) {
            close();
        }
    });
}

/// macOS 27 ended the menu bar item's session: the user clicked the item again or went elsewhere.
pub(super) fn session_ended() {
    let Some(id) = with(|p| p.id) else { return };
    let on_item = MainThreadMarker::new().and_then(icon::button_rect).is_some_and(|r| NSMouseInRect(NSEvent::mouseLocation(), r, false));
    close_later(id, if on_item { |_| false } else { |p| p.emoji || guides_setup(p) });
}

/// The setup page stays up next to System Settings while a permission is missing, or its steps would
/// vanish at the moment the user follows them.
fn guides_setup(p: &Popup) -> bool {
    p.pager.as_ref().is_some_and(|pg| pg.route() == Some(Route::Setup)) && page::settings::setup::needed()
}

/// What ends the popup besides our own input: the keyboard going to another window, another app or
/// Space coming to the front, and a change of screens or of the system theme.
fn observe(panel: &view::PopupPanel, id: u32) -> Vec<Observer> {
    let mut v = Vec::new();
    let mut add = |center: Retained<NSNotificationCenter>, name: &NSNotificationName, object: Option<&AnyObject>, f: fn(u32)| {
        let block = RcBlock::new(move |_: NonNull<NSNotification>| f(id));
        // SAFETY: these notifications are posted on the main thread, where the block has to run.
        let token = unsafe { center.addObserverForName_object_queue_usingBlock(Some(name), object, None, &block) };
        v.push((center, token));
    };
    let lost: fn(u32) = |id| close_later(id, |p| p.emoji || guides_setup(p));
    let changed: fn(u32) = |id| close_later(id, |_| false);
    let app = NSNotificationCenter::defaultCenter;
    let workspace = || NSWorkspace::sharedWorkspace().notificationCenter();
    // SAFETY: immutable framework constants.
    unsafe {
        add(app(), NSWindowDidResignKeyNotification, Some(panel), lost);
        add(app(), NSWindowDidBecomeKeyNotification, Some(panel), |_| {
            with(|p| p.emoji = false);
        });
        add(app(), NSApplicationDidChangeScreenParametersNotification, None, changed);
        add(workspace(), NSWorkspaceActiveSpaceDidChangeNotification, None, lost);
        add(workspace(), NSWorkspaceDidActivateApplicationNotification, None, |id| {
            let front = NSWorkspace::sharedWorkspace().frontmostApplication();
            if front.is_some_and(|a| a.processIdentifier() != std::process::id() as i32) {
                close_later(id, |p| p.emoji || guides_setup(p));
            }
        });
    }
    let themes = Retained::into_super(NSDistributedNotificationCenter::defaultCenter());
    add(themes, ns_string!("AppleInterfaceThemeChangedNotification"), None, changed);
    v
}

/// Watch for clicks in other apps: one on the active app does not always take the keyboard away.
fn watch_clicks(id: u32) -> Option<Retained<AnyObject>> {
    let block = RcBlock::new(move |_: NonNull<NSEvent>| {
        let Some(mtm) = MainThreadMarker::new() else { return };
        let at = NSEvent::mouseLocation();
        // A click on our menu bar item toggles the popup by itself, and one on the input method's
        // candidates or the emoji picker is part of typing here.
        let on_item = icon::button_rect(mtm).is_some_and(|r| NSMouseInRect(at, r, false));
        if !on_item && !input_window_at(at, mtm) {
            close_later(id, guides_setup);
        }
    });
    NSEvent::addGlobalMonitorForEventsMatchingMask_handler(NSEventMask::LeftMouseDown | NSEventMask::RightMouseDown | NSEventMask::OtherMouseDown, &block)
}

/// Whether the window at `at` belongs to an input method, the accent menu or the emoji picker. They
/// run in processes of their own.
fn input_window_at(at: NSPoint, mtm: MainThreadMarker) -> bool {
    let number = NSWindow::windowNumberAtPoint_belowWindowWithWindowNumber(at, 0, mtm);
    let Some(pid) = window_owner(number) else { return false };
    let id = NSRunningApplication::runningApplicationWithProcessIdentifier(pid).and_then(|a| a.bundleIdentifier());
    id.is_some_and(|id| is_input_ui(&id.to_string()))
}

fn is_input_ui(bundle_id: &str) -> bool {
    let id = bundle_id.to_ascii_lowercase();
    ["inputmethod", "characterpalette", "pressandhold", "textinput"].iter().any(|s| id.contains(s))
}

/// The process that owns a window of any app.
fn window_owner(number: NSInteger) -> Option<i32> {
    use objc2_core_foundation::{CFDictionary, CFNumber, CFString, CFType};
    use objc2_core_graphics::{CGWindowListCopyWindowInfo, CGWindowListOption, kCGWindowOwnerPID};
    let list = CGWindowListCopyWindowInfo(CGWindowListOption::OptionIncludingWindow, u32::try_from(number).ok()?)?;
    // SAFETY: documented to be an array of dictionaries with string keys.
    let list = unsafe { list.cast_unchecked::<CFDictionary<CFString, CFType>>() };
    // SAFETY: an immutable framework constant.
    list.iter().next()?.get(unsafe { kCGWindowOwnerPID })?.downcast_ref::<CFNumber>()?.as_i32()
}

/// The wake-up a worker uses to reach the page. A wake for a popup that closed meanwhile reaches the
/// next one or nobody, and both are harmless.
fn make_waker() -> Waker {
    std::sync::Arc::new(|| mac::post_main(|| on_pager(|pg, m, _| pg.wake(m))))
}

/// Create the pager and show `route` in it. The working config starts from the daemon's applied
/// config ([`super::latest_config`]); the file is read only when the host never pushed one.
fn start_pager(p: &mut Popup, route: Route) {
    let cfg = super::latest_config().unwrap_or_else(Config::load);
    let mut pg = Pager::new(cfg, p.dark, p.page_h, make_waker());
    let r = pg.open(route, &p.metrics, &mut MacClip);
    p.pager = Some(pg);
    apply_outs(p, r);
}

/// Show `route`: a page, or Home.
fn goto(p: &mut Popup, route: Route) {
    if route == Route::Home {
        go_home(p);
        return;
    }
    if let Some(pg) = p.pager.as_mut() {
        let r = pg.open(route, &p.metrics, &mut MacClip);
        apply(p, r);
        return;
    }
    start_pager(p, route);
    present(p);
}

fn go_home(p: &mut Popup) {
    if let Some(mut pg) = p.pager.take() {
        let r = pg.close(&p.metrics, &mut MacClip);
        apply_outs(p, r);
    }
    if std::mem::take(&mut p.capturing) {
        capture_hook(Hook::End);
    }
    p.nav = Nav::default();
    stop_toast_timer(p);
    present(p);
}

fn set_dark(p: &mut Popup, dark: bool) {
    p.dark = dark;
    if let Some(pg) = p.pager.as_mut() {
        pg.dark = dark;
    }
    p.shell.set_theme(dark);
}

/// Render the current state and show it, resizing and re-placing the window when the view changed size.
fn present(p: &mut Popup) {
    // pages are as tall as their content
    if let Some(pg) = p.pager.as_mut() {
        pg.fit(&p.metrics);
    }
    let scale = p.metrics.scale;
    let pm = match &p.pager {
        Some(pg) => page_draw::render(&Frame { pager: pg, scale, text: true, card: false, m: &p.metrics }),
        None => popup_draw::render(&View { content: &p.content, layout: &p.layout, nav: p.nav, dark: p.dark, scale, text: true, card: false }),
    };
    let (Some(mut pm), Some(mtm)) = (pm, MainThreadMarker::new()) else { return };
    draw_marked(&mut pm, p);
    let (w, h) = card_size(p);
    let frame = unflip(card_rect(&p.anchor, w, h), screen_top(mtm));
    p.shell.show(frame, &pm, MARGIN as f64, scale as f64);
}

/// The text an input method is composing, underlined over the field at the caret, where Windows shows
/// its composition window.
fn draw_marked(pm: &mut Pixmap, p: &Popup) {
    let marked = p.shell.view.marked();
    let caret = p.pager.as_ref().and_then(|pg| pg.caret_card_pos(&p.metrics));
    let (false, Some((x, bottom))) = (marked.is_empty(), caret) else { return };
    let th = theme_on_material(p.dark);
    let mut pt = Painter::new(Canvas::new(pm, p.metrics.scale), th, true, &p.metrics);
    let w = pt.width(&marked, FIELD_PX, FIELD_WEIGHT);
    // Near the right edge it moves left instead of running out of the card.
    let l = MARGIN + x.min(page::CARD_W_PAGE - 20.0 - w).max(8.0);
    let (t, b) = (MARGIN + bottom - LINE_H, MARGIN + bottom);
    pt.fill(Rect::new(l - 1.0, t, l + w + 1.0, b), 2.0, th.popover, 1.0);
    pt.text(&marked, FIELD_PX, FIELD_WEIGHT, l, (t + b) * 0.5, th.fg, 1.0);
    pt.hline(l, l + w, b - 1.0, th.fg, 0.8);
    pt.caret(l + w + 1.0, t + 1.0, LINE_H - 2.0);
}

// ---------------------------------------------------------------------------------------------
// Pager plumbing
// ---------------------------------------------------------------------------------------------

/// The system clipboard for the page editor.
struct MacClip;

impl Clip for MacClip {
    fn get(&mut self) -> Option<String> {
        crate::daemon::paste::read_clipboard_text()
    }
    fn set(&mut self, text: &str) -> bool {
        crate::daemon::paste::copy_to_clipboard(text)
    }
}

/// Open a folder in the Finder or a web page (key pages, docs) in the browser.
fn open_path(path: &std::path::Path) {
    let s = path.to_string_lossy();
    let ok = if s.starts_with("https://") || s.starts_with("http://") {
        mac::open_url(&s)
    } else {
        NSWorkspace::sharedWorkspace().openURL(&NSURL::fileURLWithPath(&NSString::from_str(&s)))
    };
    if !ok {
        crate::log_warn!("menu bar popup: could not open {s}");
    }
}

fn stop_toast_timer(p: &mut Popup) {
    if let Some(t) = p.toast.take() {
        t.invalidate();
    }
}

/// Carry out what the pager asked for (everything but redrawing).
fn apply_outs(p: &mut Popup, r: PResp) {
    for o in r.out {
        match o {
            Outward::CopyText(t) => {
                if !crate::daemon::paste::copy_to_clipboard(&t) {
                    crate::log_warn!("menu bar popup: could not copy to the clipboard");
                }
            }
            Outward::OpenPath(path) => open_path(&path),
            Outward::Post(a) => {
                page::mailbox::push(a);
                post_message(p.owner, WM_TRAY_POPUP_ACT, 0, 0);
            }
            Outward::BeginCapture => {
                // Already capturing (a rejected combination, or a second click on the field):
                // record again without forgetting keys that are still held.
                capture_hook(if p.capturing { Hook::Rearm } else { Hook::Begin });
                p.capturing = true;
            }
            Outward::EndCapture => {
                if std::mem::take(&mut p.capturing) {
                    capture_hook(Hook::End);
                }
            }
            Outward::ToastTimer(arm) => {
                stop_toast_timer(p);
                if arm {
                    let block = RcBlock::new(|_: NonNull<NSTimer>| on_pager(|pg, m, _| pg.toast_expired(m)));
                    // SAFETY: the block needs the main thread, and the main run loop is where the timer
                    // goes; the mode is an immutable framework constant.
                    unsafe {
                        let t = NSTimer::timerWithTimeInterval_repeats_block(TOAST_MS as f64 / 1000.0, false, &block);
                        NSRunLoop::mainRunLoop().addTimer_forMode(&t, NSRunLoopCommonModes);
                        p.toast = Some(t);
                    }
                }
            }
        }
    }
}

/// `apply_outs` plus the state changes and the redraw.
fn apply(p: &mut Popup, r: PResp) {
    let (home, saved, redraw) = (r.home, r.saved, r.redraw);
    apply_outs(p, r);
    if let (true, Some(pg)) = (saved, p.pager.as_ref()) {
        let dark = resolve_dark(pg.cfg.theme);
        if dark != p.dark {
            set_dark(p, dark);
        }
    }
    if home {
        go_home(p);
    } else if redraw || saved {
        present(p);
    }
}

/// Run `f` on the pager of the open popup and apply the result.
fn on_pager(f: impl FnOnce(&mut Pager, &GdiMetrics, &mut MacClip) -> PResp) {
    with(|p| {
        let Some(pg) = p.pager.as_mut() else { return };
        let r = f(pg, &p.metrics, &mut MacClip);
        apply(p, r);
    });
}

/// Run the chosen Home row: a page row navigates inside the window, the others run and close.
fn choose(target: Target) {
    if let Some(route) = target.route() {
        with(|p| goto(p, route));
        return;
    }
    let (owner, text) = with(|p| {
        let text = match target {
            Target::Recent(i) => p.texts.get(i).cloned(),
            _ => None,
        };
        (p.owner, text)
    })
    .unwrap_or_default();
    close();
    if let Some(text) = text {
        if !crate::daemon::paste::copy_to_clipboard(&text) {
            crate::log_warn!("menu bar popup: could not copy to the clipboard");
        }
    } else if let Some(cmd) = target.cmd() {
        run(owner, cmd);
    }
}

/// Post `cmd` to the daemon.
fn run(owner: isize, cmd: TrayCmd) {
    post_message(owner, WM_TRAY_POPUP_CMD, cmd_id(cmd), 0);
}

// ---------------------------------------------------------------------------------------------
// Input, from the view
// ---------------------------------------------------------------------------------------------

/// The text field with the caret.
fn editor(pg: &Pager) -> Option<&Editor> {
    pg.top()?.edit.as_ref().map(|e| &e.ed)
}

/// A key press. `false`: not a key of ours, so it is text for the input method (or a shortcut of the
/// system).
fn key(code: u16, mods: Mods, letter: Option<char>) -> bool {
    let editing = with(|p| p.pager.as_ref().is_some_and(|pg| editor(pg).is_some())) == Some(true);
    let act = keys::act(code, mods, letter, editing);
    if let Some(a) = act {
        perform(a);
    }
    act.is_some()
}

/// An editing command of the system key bindings, e.g. `moveToEndOfParagraph:` for Ctrl+E.
fn command(selector: &str) {
    let editing = with(|p| p.pager.as_ref().is_some_and(|pg| editor(pg).is_some())) == Some(true);
    if let (true, Some(a)) = (editing, keys::command(selector)) {
        perform(a);
    }
}

fn perform(act: Act) {
    let page_key = |k, shift| on_pager(|pg, m, clip| pg.key(KeyEv { k, shift, ctrl: false, alt: false }, m, clip));
    let selecting = || with(|p| p.pager.as_ref().and_then(editor).is_some_and(|e| e.selection().is_some())) == Some(true);
    match act {
        Act::Key(ev) => match with(|p| p.pager.as_ref().map(Pager::capturing)).flatten() {
            // The hotkey capture swallows its keys before they get here. Without the permission it
            // hears nothing, and Escape must still end it.
            Some(true) if ev.k == K::Esc => capture_done(String::new()),
            Some(_) => on_pager(|pg, m, clip| pg.key(ev, m, clip)),
            None => menu_key(ev),
        },
        Act::DeleteTo(end) => {
            if !selecting() {
                page_key(end, true);
            }
            if selecting() {
                page_key(K::Backspace, false);
            }
        }
        Act::Settings => navigate(Route::SettingsIndex),
        Act::Emoji => {
            if let (Some(mtm), true) = (MainThreadMarker::new(), caret().is_some()) {
                with(|p| p.emoji = true);
                NSApplication::sharedApplication(mtm).orderFrontCharacterPalette(None);
            }
        }
        Act::Close => close(),
        Act::Ignore => {}
    }
}

/// A key on the Home menu.
fn menu_key(ev: KeyEv) {
    let Some(key) = keys::menu_key(ev) else { return };
    let out = with(|p| {
        let o = p.nav.key(&p.layout, key);
        if o == KeyOutcome::Moved {
            present(p);
        }
        o
    });
    match out {
        Some(KeyOutcome::Close) => close(),
        Some(KeyOutcome::Choose(t)) => choose(t),
        _ => {}
    }
}

/// Typed, composed or picked text. `replace` (UTF-16 offsets) is the text it stands for when the accent
/// menu turns an "e" that is already there into an "é".
fn insert_text(text: &str, replace: Option<(usize, usize)>) {
    let old = with(|p| {
        let ed = p.pager.as_ref().and_then(editor)?;
        let (a, b) = replace?;
        // Only what sits right before the caret can be replaced with Backspace.
        (ed.selection().is_none() && utf16_at(ed.chars(), ed.caret) == b).then(|| ed.caret - char_at(ed.chars(), a))
    });
    for _ in 0..old.flatten().unwrap_or(0) {
        perform(Act::Key(KeyEv { k: K::Backspace, shift: false, ctrl: false, alt: false }));
    }
    // Control characters are keys, not text.
    let text: String = text.chars().filter(|c| !c.is_control()).collect();
    if !text.is_empty() {
        on_pager(|pg, m, clip| pg.text(&text, m, clip));
    }
    redraw();
}

/// Draw again: the text being composed changed.
fn redraw() {
    with(|p| present(p));
}

/// UTF-16 offset of char index `i`.
fn utf16_at(chars: &[char], i: usize) -> usize {
    chars.iter().take(i).map(|c| c.len_utf16()).sum()
}

/// Char index of UTF-16 offset `at` (the end when it lies beyond).
fn char_at(chars: &[char], at: usize) -> usize {
    let mut n = 0;
    chars
        .iter()
        .position(|c| {
            let here = n >= at;
            n += c.len_utf16();
            here
        })
        .unwrap_or(chars.len())
}

/// The selection of the field being edited in UTF-16 offsets (empty: the caret).
fn selection_utf16() -> Option<(usize, usize)> {
    with(|p| {
        let ed = p.pager.as_ref().and_then(editor)?;
        let (a, b) = ed.selection().unwrap_or((ed.caret, ed.caret));
        Some((utf16_at(ed.chars(), a), utf16_at(ed.chars(), b)))
    })
    .flatten()
}

/// A piece of the field's text for the input method; a key field never hands its text out.
fn text_utf16(a: usize, b: usize) -> Option<String> {
    with(|p| {
        let ed = p.pager.as_ref().and_then(editor).filter(|e| !e.secret)?;
        let (a, b) = (char_at(ed.chars(), a), char_at(ed.chars(), b));
        (a < b).then(|| ed.chars()[a..b].iter().collect())
    })
    .flatten()
}

/// The caret in card points: x, top, height.
fn caret() -> Option<(f64, f64, f64)> {
    let (x, bottom) = with(|p| p.pager.as_ref()?.caret_card_pos(&p.metrics)).flatten()?;
    Some((x as f64, (bottom - LINE_H) as f64, LINE_H as f64))
}

fn wheel(units: i32) {
    on_pager(|pg, _, _| pg.wheel(units));
}

/// A pointer event at a card point.
fn mouse(kind: Mouse, at: (f32, f32)) {
    let target = with(|p| {
        if let Some(pg) = p.pager.as_mut() {
            let (m, clip) = (&p.metrics, &mut MacClip);
            let r = match kind {
                Mouse::Move { pressed } => pg.pointer(Some(at), pressed, m, clip),
                Mouse::Down { double } => pg.press(at, double, m, clip),
                Mouse::Up => pg.release(at, m, clip),
                Mouse::Leave => pg.leave(m, clip),
            };
            apply(p, r);
            return None;
        }
        let changed = match kind {
            Mouse::Move { .. } => p.nav.pointer(&p.layout, Some(at)),
            Mouse::Leave => p.nav.pointer(&p.layout, None),
            Mouse::Down { .. } => p.nav.press(&p.layout, at),
            Mouse::Up => match p.nav.release(&p.layout, at) {
                None => true,
                target => return target,
            },
        };
        if changed {
            present(p);
        }
        None
    })
    .flatten();
    if let Some(t) = target {
        choose(t);
    }
    set_cursor();
}

fn set_cursor() {
    let kind = with(|p| p.pager.as_ref().map_or(CursorKind::Arrow, Pager::cursor)).unwrap_or(CursorKind::Arrow);
    let cursor = match kind {
        CursorKind::Arrow => NSCursor::arrowCursor(),
        CursorKind::IBeam => NSCursor::IBeamCursor(),
        CursorKind::Hand => NSCursor::pointingHandCursor(),
    };
    cursor.set();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::daemon::pill::kit::Rgba;

    #[test]
    fn nothing_is_open_in_a_unit_test_and_the_entry_points_are_inert() {
        assert!(!is_open());
        // These are no-ops without a popup (they must never panic or open a window).
        navigate(Route::History);
        set_config(Config::default());
        permissions_changed(true);
        capture_update("Control".into());
        capture_done("Control+Super".into());
        deliver_test(TestResult { kind: page::TestKind::Stt, ok: true, badge: String::new(), text: String::new() });
        assert!(!toast("Saved"));
        close();
        assert!(!is_open());
        assert_eq!(WM_TRAY_POPUP_ACT, WM_TRAY_POPUP_CMD + 1);
    }

    // ---- placement: a 1440 x 900 MacBook with a 1920 x 1080 display to its right, 100 points higher ----

    const TOP: f64 = 900.0;

    fn screens() -> Vec<Screen> {
        let s = |x: f64, y: f64, w: f64, h: f64, bar: f64, scale: f64| Screen {
            frame: flip(NSRect::new(NSPoint::new(x, y), NSSize::new(w, h)), TOP),
            visible: flip(NSRect::new(NSPoint::new(x, y + 70.0), NSSize::new(w, h - 70.0 - bar)), TOP),
            scale,
        };
        vec![s(0.0, 0.0, 1440.0, 900.0, 38.0, 2.0), s(1440.0, -80.0, 1920.0, 1080.0, 24.0, 1.0)]
    }

    #[test]
    fn appkit_rectangles_flip_and_flip_back() {
        let r = NSRect::new(NSPoint::new(1300.0, 862.0), NSSize::new(30.0, 38.0));
        assert_eq!(flip(r, TOP), IRect::new(1300, 0, 1330, 38));
        assert_eq!(unflip(flip(r, TOP), TOP), r);
        assert_eq!(screens()[1].frame, IRect::new(1440, -100, 3360, 980));
    }

    #[test]
    fn the_card_hangs_under_the_item_and_stays_on_the_screen() {
        let icon = IRect::new(1000, 0, 1030, 38);
        let a = anchor_on(Some(icon), (1015, 10), true, &screens());
        assert_eq!((a.icon, a.work.t, a.scale), (Some(icon), 38, 2.0));
        let r = card_rect(&a, 288.0, 300.0);
        assert_eq!((r.cx(), r.t), (1015, 38 + GAP));
        let a = anchor_on(Some(IRect::new(1400, 0, 1430, 38)), (1415, 10), true, &screens());
        assert_eq!(card_rect(&a, 380.0, 600.0).r, 1440 - GAP, "clamped at the right edge");
    }

    #[test]
    fn a_hidden_item_falls_back_to_the_corner_next_to_the_menu_bar_extras() {
        // No rectangle yet, one far off every screen, and one below the menu bar.
        for icon in [None, Some(IRect::new(-4000, 0, -3970, 38)), Some(IRect::new(500, 400, 530, 424))] {
            let a = anchor_on(icon, (700, 500), false, &screens());
            assert_eq!(a.icon, None, "{icon:?}");
            let r = card_rect(&a, 288.0, 300.0);
            assert_eq!((r.r, r.t), (1440 - GAP, 38 + GAP), "{icon:?}");
        }
        // The pointer picks the display.
        let r = card_rect(&anchor_on(None, (2000, 500), false, &screens()), 288.0, 300.0);
        assert_eq!((r.r, r.t), (3360 - GAP, -100 + 24 + GAP));
    }

    #[test]
    fn a_click_on_the_other_displays_menu_bar_opens_there() {
        let icon = Some(IRect::new(1000, 0, 1030, 38));
        let a = anchor_on(icon, (2900, -95), true, &screens());
        assert_eq!((card_rect(&a, 288.0, 300.0).cx(), a.scale), (2900, 1.0));
        // Opened by anything but a click, the item's own rectangle counts.
        assert_eq!(anchor_on(icon, (2900, -95), false, &screens()).icon, icon);
    }

    #[test]
    fn over_a_full_screen_app_the_card_clears_the_bar_that_slid_in() {
        let mut s = screens();
        s[0].visible = s[0].frame;
        let a = anchor_on(Some(IRect::new(1000, 0, 1030, 38)), (1015, 10), true, &s);
        assert_eq!(card_rect(&a, 288.0, 300.0).t, 38 + GAP);
    }

    #[test]
    fn no_screen_at_all_does_not_panic() {
        assert_eq!(anchor_on(None, (0, 0), true, &[]).icon, None);
    }

    // ---- text ----------------------------------------------------------------------------------

    #[test]
    fn utf16_offsets_count_emoji_as_two() {
        let c: Vec<char> = "a\u{1F600}b".chars().collect();
        assert_eq!((0..=3).map(|i| utf16_at(&c, i)).collect::<Vec<_>>(), [0, 1, 3, 4]);
        assert_eq!([0, 1, 3, 4, 99].map(|u| char_at(&c, u)), [0, 1, 2, 3, 3]);
    }

    #[test]
    fn windows_of_the_input_system_are_recognised() {
        for id in ["com.apple.CharacterPaletteIM", "com.apple.PressAndHold", "com.apple.inputmethod.Kotoeri", "com.google.inputmethod.Japanese", "com.apple.TextInputUI.xpc.CursorUIViewService"] {
            assert!(is_input_ui(id), "{id}");
        }
        assert!(!is_input_ui("com.apple.finder") && !is_input_ui("com.apple.TextEdit"));
    }

    // ---- contrast ------------------------------------------------------------------------------

    fn luminance(c: Rgba) -> f32 {
        let l = |v: f32| if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) };
        0.2126 * l(c.r) + 0.7152 * l(c.g) + 0.0722 * l(c.b)
    }

    /// Text on the tinted glass keeps 4.5:1 over the worst window behind it. The glass alone turns a
    /// white window behind the dark look, and a black one behind the light look, into a mid grey at worst.
    #[test]
    fn text_keeps_its_contrast_over_any_window() {
        for (dark, behind) in [(true, 0.62), (false, 0.38)] {
            let th = theme_on_material(dark);
            let back = Rgba::new(behind, behind, behind, 1.0).lerp(th.popover, view::GLASS_TINT);
            for (name, c) in [("text", th.fg), ("muted", th.muted)] {
                let (a, b) = (luminance(c), luminance(back));
                let ratio = (a.max(b) + 0.05) / (a.min(b) + 0.05);
                assert!(ratio >= 4.5, "dark={dark} {name}: {ratio:.2}");
            }
        }
    }

    // ---- the live popup --------------------------------------------------------------------------

    /// AppKit needs the main thread, which a test does not get: the app itself runs the checks
    /// (`--popup-demo check`, see `demo`).
    #[test]
    #[ignore = "desktop: opens the real popup, types into it and closes it"]
    fn desktop_popup_opens_types_navigates_and_closes() {
        let exe = std::env::current_exe().unwrap();
        let app = exe.ancestors().map(|d| d.join(env!("CARGO_PKG_NAME"))).find(|p| p.is_file());
        let app = app.expect("the app itself next to the tests: run `cargo build` first");
        let out = std::process::Command::new(&app).args(["--popup-demo", "check"]).output().unwrap();
        let text = |b: &[u8]| String::from_utf8_lossy(b).into_owned();
        println!("{}", text(&out.stdout));
        assert!(out.status.success(), "{}\n{}", text(&out.stdout), text(&out.stderr));
    }
}
