//! The real thing: one Rune app without a window of its own, and windows and overlays on demand.
use crate::{
    end, lock,
    place::{self, Ask, Target, displays_json},
    push, reg, system, take_cmds,
    view::{Drags, Mover, Spot, Win, left_over, view},
    wire::{Able, Cmd, Ev, Node, Options, Place},
};
use rune::*;
use std::collections::HashMap;
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, Ordering},
};
use std::time::{Duration, Instant};

/// `Open::flags`.
pub mod flag {
    pub const HIDDEN: u32 = 1;
    pub const TRANSPARENT: u32 = 2;
    pub const BORDERLESS: u32 = 4;
    pub const TOP: u32 = 8;
    pub const RESIZABLE: u32 = 16;
    pub const NO_CAPTURE: u32 = 32;
    pub const FOLLOW: u32 = 64;
    pub const KEYS: u32 = 128;
    pub const NO_TASKBAR: u32 = 256;
    pub const FIT_HEIGHT: u32 = 512;
    pub const OUTSIDE: u32 = 1024;
}
enum Host {
    Window(AppHandle<Win>, WindowHandle),
    Overlay(OverlayHandle<Win>),
}
struct Slot {
    /// Tells it from an earlier or later window with the same number.
    nr: u64,
    gone: Arc<AtomicBool>,
    host: Host,
    size: (f32, f32),
    /// Its height is its content's, so only the window knows it.
    fit: Option<Arc<Mutex<(f32, f32)>>>,
    place: Place,
    display: u8,
    shown: bool,
    keys: bool,
    follow: bool,
    /// It is an overlay that the processor draws.
    painted: bool,
    /// As it was opened, and the last tree: for an overlay that is made a second time.
    flags: u32,
    tree: Option<(u32, Arc<Node>)>,
    /// What the app wanted the keys to go to last.
    focus: Option<String>,
    outside: bool,
    /// What was told last, so that it is told once.
    able: Able,
    told: bool,
}
impl Slot {
    fn size_now(&self) -> (f32, f32) {
        let real = self.fit.as_ref().map_or(0.0, |r| lock(r).1);
        (self.size.0, if real > 0.0 { real } else { self.size.1 })
    }
    fn show(&self, h: &OverlayHandle<Win>, focus: bool) {
        h.show();
        if self.outside {
            h.set_outside(Some(OutsideArea::default()))
        }
        if focus && self.keys {
            h.request_keys()
        }
    }
}

/// What the command `open` asks for.
struct Want {
    win: u32,
    overlay: bool,
    title: String,
    size: (f32, f32),
    min: (f32, f32),
    flags: u32,
    place: Place,
    display: u8,
}

struct Hub {
    me: Option<AppHandle<Hub>>,
    wins: HashMap<u32, Slot>,
    tray: Option<Tray>,
    app_id: String,
    fonts: (String, String),
    x11_overlays: bool,
    scheme: ColorScheme,
    /// With a number that tells it from an earlier one, and nothing while the system is asked.
    shortcuts: HashMap<u32, (u64, Option<ShortcutId>)>,
    /// The last number given to a window or a shortcut.
    nr: u64,
    able: Able,
    /// Overlays are drawn by the processor; unknown before the first one.
    by_processor: Option<bool>,
    /// Whether overlays show what is behind them, and when that was asked.
    see_through: bool,
    asked: Option<Instant>,
}

/// Whether an overlay that fails is made again, drawn by the processor. Rune can do that on Windows only; the tests here
/// look at who is made again, not at the picture.
const MADE_AGAIN: bool = cfg!(any(windows, test));

/// A compositor may start after the app, or end: with the commands it is asked for again this often.
const ASK_AGAIN: Duration = Duration::from_secs(2);

fn hub_view(_: &Hub, _: &mut Cx<Hub>) -> El {
    el()
}
fn geometry(w: &mut Win, g: WindowGeometry, _: &mut Tx) -> bool {
    let scale = g.scale_factor as f32;
    let size = (g.physical_size.0 as f32 / scale, g.physical_size.1 as f32 / scale);
    w.moved(|s| (s.size, s.scale) = (size, scale));
    false
}
/// Only Wayland's own overlays need it: everywhere else the window's place on the screen comes with
/// its layout. Where the compositor picks the display nobody says which: the primary one stands for
/// it, here and in `drag_to`, so that a drag begins where the overlay is.
fn placed(w: &mut Win, at: ResolvedPlacement, _: &mut Tx) {
    let origin = place::corner_of(&place::areas(), w.display);
    w.moved_to((at.origin.0 + origin.0, at.origin.1 + origin.1), Some(at.size))
}
/// Rune hides an overlay whose picture fails, which takes the keys from it, and says only then that it failed. An app
/// that closes a window without the keys would close it before it could be made again. So the hub tells it: its turn
/// comes when Rune is done and the reason is known.
fn focus(w: &mut Win, on: bool, _: &mut Tx) {
    let (win, nr) = (w.id, w.nr);
    hub(move |hub, _| hub.focused(win, nr, on))
}
/// The user or the window system has closed it. The hub forgets it before the app hears of it, so
/// that it can be opened again.
fn closed(w: &mut Win, _: &mut Tx) {
    let (win, nr) = (w.id, w.nr);
    hub(move |hub, _| {
        if hub.wins.get(&win).is_some_and(|s| s.nr == nr) {
            hub.wins.remove(&win);
            state(win, 0)
        }
    })
}
fn outside(w: &mut Win, _: PointerButton, _: &mut Tx) {
    if !w.is_gone() {
        state(w.id, 5)
    }
}
fn state(win: u32, state: u8) {
    push(Ev::Window { win, state, note: String::new() })
}

/// What `able.overlay` says of an overlay that may show nothing of what is behind it.
fn seen(overlay: u8, see_through: bool) -> u8 {
    match overlay {
        system::YES | system::OPAQUE => {
            if see_through {
                system::YES
            } else {
                system::OPAQUE
            }
        }
        other => other,
    }
}
/// Rune tells nobody when the system refuses to make a window: Windows without DirectComposition
/// makes no transparent one. So it is looked after, some time after it was to be shown.
fn look_after(win: u32, nr: u64) {
    std::thread::spawn(move || {
        for ms in [150, 850, 4000] {
            std::thread::sleep(Duration::from_millis(ms));
            hub(move |hub, _| {
                let Some(s) = hub.wins.get_mut(&win).filter(|s| s.nr == nr && !s.told) else { return };
                let Host::Window(_, w) = &s.host else { return };
                if let Some(why) = w.failure() {
                    s.told = true;
                    crate::say(format_args!("window {win}: {why}"));
                    push(Ev::OverlayFailed { win, why })
                }
            })
        }
    });
}

/// The hub, for the callbacks Rune takes as plain functions.
static HUB: Mutex<Option<AppHandle<Hub>>> = Mutex::new(None);
fn hub(f: impl FnOnce(&mut Hub, &mut Tx) + Send + 'static) {
    if let Some(h) = &*lock(&HUB) {
        h.update(f)
    }
}
fn available(w: &mut Win, a: Availability, _: &mut Tx) {
    let (win, nr, up) = (w.id, w.nr, a == Availability::Available);
    hub(move |hub, _| hub.report(win, nr, up))
}

pub fn run(o: Options) -> Result<(), String> {
    let hub = Hub {
        me: None,
        wins: HashMap::new(),
        tray: None,
        app_id: o.app_id.clone(),
        fonts: (o.sans, o.mono),
        x11_overlays: o.x11_overlays,
        scheme: ColorScheme::System,
        shortcuts: HashMap::new(),
        nr: 0,
        able: system::able(o.x11_overlays),
        by_processor: None,
        see_through: true,
        asked: None,
    };
    let mut app = App::new(AppSpec::new("", (1.0, 1.0), || unreachable!("state is given"), hub_view))
        .with_state(hub)
        .args(Vec::<String>::new())
        .windowless()
        .keep_running()
        .app_id(o.app_id.clone())
        .on_open_url(|_, url, _| push(Ev::OpenUrl { url: url.to_string() }))
        // True: whoever drives this decides what an app opened again shows.
        .on_reopen(|_, visible, _| {
            push(Ev::Reopened { visible });
            true
        })
        .on_displays(|_, all| {
            place::set_areas(all.iter().map(place::area).collect());
            push(Ev::Displays { req: 0, json: displays_json(all) })
        });
    if o.accessory {
        app = app.accessory()
    }
    identity(&o.app_id, &o.name);
    rune::orderly_exit(); // else a quit ends the process inside `try_run`: the app could not save or join its threads
    end::watch();
    let me = app.handle();
    *lock(&HUB) = Some(me.clone());
    let started = Arc::new(AtomicBool::new(false));
    let (h, s) = (me.clone(), started.clone());
    me.update(move |hub, tx| {
        s.store(true, Ordering::Relaxed);
        if !hub.fonts.0.is_empty() || !hub.fonts.1.is_empty() {
            let (a, b) = hub.fonts.clone();
            tx.set_font_families(a, b)
        }
        hub.me = Some(h);
        hub.look();
        push(Ev::Able { win: 0, able: hub.able });
    });
    crate::set_wake(move || {
        me.update(|hub, tx| {
            end::watch();
            hub.look();
            hub.look_through();
            for c in take_cmds() {
                hub.apply(c, tx)
            }
        })
    });
    let ended = app.try_run();
    *lock(&HUB) = None;
    ended.map_err(|e| {
        if started.load(Ordering::Relaxed) {
            format!("the UI has ended by itself: {e}")
        } else {
            format!("the UI cannot start: {e}")
        }
    })
}

impl Hub {
    /// The displays as they are now: the pointer and the panels move without an event.
    fn look(&self) {
        place::set_areas(displays().iter().map(place::area).collect())
    }
    fn look_through(&mut self) {
        if self.asked.is_some_and(|t| t.elapsed() < ASK_AGAIN) {
            return;
        }
        self.asked = Some(Instant::now());
        self.see_through = system::see_through();
        for (win, s) in self.wins.iter_mut().filter(|(_, s)| matches!(s.host, Host::Overlay(_))) {
            // Not yet told anything: what it can do comes with its first showing.
            let able = Able { overlay: seen(s.able.overlay, self.see_through), ..s.able };
            if s.told && std::mem::replace(&mut s.able, able) != able {
                push(Ev::Able { win: *win, able })
            }
        }
    }
    fn ask<T>(&self, place: Place, size: (f32, f32), display: u8, follow: bool, f: impl FnOnce(Ask) -> T) -> T {
        let all = place::areas();
        let icon = self.tray.as_ref().and_then(|t| t.rect());
        let pointer = system::pointer_area(&all);
        f(Ask { all: &all, place, display, size, pointer, icon, follow, from_work_area: cfg!(windows) })
    }
    fn resolve(&self, place: Place, size: (f32, f32), display: u8, follow: bool) -> Target {
        self.ask(place, size, display, follow, place::resolve)
    }
    /// A step of a drag: `to` is the corner the overlay should have.
    fn drag_to(&mut self, win: u32, to: Spot, done: bool) {
        let all = place::areas();
        let unit = if place::in_points() { 1.0 } else { to.scale };
        let Some((i, x, y)) = place::whereabouts(&all, to.at.0 * unit, to.at.1 * unit, to.size) else { return };
        let Some(s) = self.wins.get_mut(&win) else { return };
        let local = system::layer_shell();
        let origin = place::corner_of(&all, s.display);
        let (x, y) = if local { (to.at.0 - origin.0, to.at.1 - origin.1) } else { (x, y) };
        let display = if local { s.display } else { (i + 2).min(255) as u8 };
        let Host::Overlay(h) = &s.host else { return };
        if s.follow {
            s.follow = false;
            h.set_follow_pointer(false)
        }
        if (s.display != display || done && !local)
            && let Some(id) = &all[i].id
        {
            h.set_display(DisplayTarget::Id(id.clone()))
        }
        (s.place, s.display) = (Place::At { x, y }, display);
        let (width, height) = s.size_now();
        h.set_placement(Some(OverlayPlacement::Rect { x, y, width, height }));
    }
    fn focused(&self, win: u32, nr: u64, on: bool) {
        let Some(s) = self.wins.get(&win).filter(|s| s.nr == nr) else { return };
        if let (false, Host::Overlay(h)) = (on, &s.host)
            && h.failure().is_some()
        {
            return crate::say(format_args!("overlay {win}: it lost the keys because it failed; the app is not told"));
        }
        state(win, if on { 3 } else { 4 })
    }
    /// What an overlay turned out to be able to do. The first one also settles what was unknown
    /// about the system.
    fn report(&mut self, win: u32, nr: u64, up: bool) {
        let (tray, see_through) = (self.able.tray, self.see_through);
        // An earlier one with this number may still speak: it says nothing about the one that took its place.
        let Some(s) = self.wins.get_mut(&win).filter(|s| s.nr == nr) else {
            if !up {
                crate::say(format_args!("overlay {win}: it failed, but is closed or made again already"))
            }
            return;
        };
        let Host::Overlay(h) = &s.host else { return };
        if !up {
            let why = h.failure().unwrap_or_else(|| "the system cannot show it".into());
            if MADE_AGAIN && !std::mem::replace(&mut s.painted, true) {
                crate::say(format_args!("overlay {win}: {why}; the processor draws it from now on"));
                self.by_processor = Some(true);
                return self.open_again(win);
            }
            // An ordinary window can do without a graphics card, an overlay cannot.
            let why =
                if why.contains("GPU") { format!("there is no graphics driver that works here ({why})") } else { why };
            crate::say(format_args!("overlay {win}: {why}"));
            return push(Ev::OverlayFailed { win, why });
        }
        let is = |v: &[OverlaySupport]| match () {
            _ if v.iter().any(|v| matches!(v, OverlaySupport::Unsupported | OverlaySupport::Failed)) => system::NO,
            _ if v.contains(&OverlaySupport::Unknown) => system::UNKNOWN,
            _ => system::YES,
        };
        let c = h.capabilities();
        let able = Able {
            tray,
            overlay: seen(is(&[c.always_on_top, c.click_through]), see_through),
            position: is(&[c.placement]),
            blur: self.able.blur,
        };
        s.told = true;
        if std::mem::replace(&mut s.able, able) != able {
            push(Ev::Able { win, able })
        }
        if self.able.overlay == system::UNKNOWN {
            self.now_able(Able { overlay: able.overlay, position: able.position, ..self.able })
        }
    }
    /// The graphics card, or what stands in for it, cannot draw this overlay: a new one takes its place,
    /// and the app does not notice.
    fn open_again(&mut self, win: u32) {
        let Some(s) = self.wins.remove(&win) else { return };
        s.gone.store(true, Ordering::Release);
        if let Host::Overlay(h) = &s.host {
            h.close()
        }
        let follow = if s.follow { flag::FOLLOW } else { 0 };
        self.open(Want {
            win,
            overlay: true,
            title: String::new(),
            size: s.size,
            min: (0.0, 0.0),
            flags: s.flags & !flag::FOLLOW | follow | flag::HIDDEN,
            place: s.place,
            display: s.display,
        });
        if let Some((serial, root)) = s.tree {
            self.set_tree(win, serial, true, root)
        }
        if let Some(key) = s.focus {
            self.focus(win, key)
        }
        if let (true, Some(new)) = (s.shown, self.wins.get_mut(&win)) {
            new.shown = true;
            if let Host::Overlay(h) = &new.host {
                new.show(h, true)
            }
        }
    }
    fn set_tree(&mut self, win: u32, serial: u32, instant: bool, root: Arc<Node>) {
        if let Some(s) = self.wins.get_mut(&win) {
            s.tree = Some((serial, root.clone()))
        }
        self.with(win, move |w, tx| w.set_tree(serial, instant, root, tx))
    }
    fn focus(&mut self, win: u32, key: String) {
        if let Some(s) = self.wins.get_mut(&win) {
            s.focus = Some(key.clone())
        }
        self.with(win, move |_, tx| tx.focus_when_shown(key, false))
    }
    fn now_able(&mut self, able: Able) {
        if std::mem::replace(&mut self.able, able) != able {
            push(Ev::Able { win: 0, able })
        }
    }
    fn open(&mut self, w: Want) {
        let on = |f: u32| w.flags & f != 0;
        let (win, shown, outside) = (w.win, !on(flag::HIDDEN), on(flag::OUTSIDE));
        let follow = w.overlay && on(flag::FOLLOW);
        let target = self.resolve(w.place, w.size, w.display, follow);
        let plain = w.overlay && self.must_be_plain(on(flag::KEYS));
        let painted = w.overlay && !plain && *self.by_processor.get_or_insert_with(system::no_graphics_card);
        let mut state_of = Win::new(win);
        self.nr += 1;
        (state_of.nr, state_of.display) = (self.nr, w.display);
        let mut slot = Slot {
            nr: self.nr,
            gone: state_of.gone.clone(),
            fit: on(flag::FIT_HEIGHT).then(|| state_of.real.clone()),
            size: w.size,
            place: w.place,
            display: w.display,
            shown,
            keys: on(flag::KEYS),
            follow,
            painted,
            flags: w.flags,
            tree: None,
            focus: None,
            outside,
            able: Able::default(),
            told: false,
            host: if w.overlay && !plain {
                self.overlay(&w, state_of, target, follow, painted)
            } else {
                self.window(w, state_of, target, plain)
            },
        };
        // Told before it is seen: the first picture should have a ground already.
        if matches!(slot.host, Host::Overlay(_)) && !self.see_through {
            let able = Able { overlay: system::OPAQUE, ..self.able };
            (slot.able, slot.told) = (able, true);
            push(Ev::Able { win, able })
        }
        if let (true, Host::Overlay(h)) = (shown, &slot.host) {
            slot.show(h, false)
        }
        self.wins.insert(win, slot);
        self.dress(win);
        if shown {
            state(win, 1)
        }
        if plain {
            let able = Able { tray: self.able.tray, overlay: system::NO, position: system::NO, blur: self.able.blur };
            push(Ev::Able { win, able })
        }
    }

    /// Without layer-shell Rune falls back to a window of its own, and commits to it before the
    /// compositor has answered, which ends the connection. An ordinary window does the same better.
    fn must_be_plain(&self, keys: bool) -> bool {
        system::on_wayland() && !system::layer_shell() && (keys || !system::beside_wayland(self.x11_overlays))
    }

    /// `plain`: in place of an overlay.
    fn window(&self, w: Want, state: Win, t: Target, plain: bool) -> Host {
        let on = |f: u32| w.flags & f != 0;
        let always = |f: u32| plain || on(f);
        let mut spec = AppSpec::new(w.title, w.size, || unreachable!("state is given"), view);
        spec.on_key = Some(left_over);
        let mut app = App::new(spec)
            .with_state(state)
            .app_id(self.app_id.clone())
            .on_window_geometry(geometry)
            .on_focus(focus)
            .on_close(closed);
        if on(flag::FIT_HEIGHT) {
            app = app.fit_content_height()
        }
        let handle = app.handle();
        // Not the number alone: a window that is closing holds its name a little longer.
        let name = format!("w{}.{}", w.win, self.nr);
        let options = WindowOptions::default()
            .transparent(always(flag::TRANSPARENT))
            .borderless(always(flag::BORDERLESS))
            .always_on_top(always(flag::TOP))
            .resizable(on(flag::RESIZABLE))
            .visible(!on(flag::HIDDEN))
            // Rune's own least width is 420 points.
            .min_size(if w.min.0 > 0.0 { w.min } else { (1.0, 1.0) })
            .windows(|w| w.skip_taskbar(on(flag::NO_TASKBAR)).exclude_from_capture(on(flag::NO_CAPTURE)))
            .linux(|l| l.skip_taskbar(always(flag::NO_TASKBAR)));
        let window = open_window(WindowSpec::from_app(name, app.window_options(options)));
        // The middle of the primary display is where Rune puts a window anyway.
        if w.place != Place::Center || w.display != 0 {
            window.place(t.display, t.at)
        }
        Host::Window(handle, window)
    }

    fn overlay(&self, w: &Want, mut state: Win, t: Target, follow: bool, painted: bool) -> Host {
        let on = |f: u32| w.flags & f != 0;
        let options = OverlayOptions {
            placement: Some(t.at),
            display: t.display,
            follow_pointer: follow,
            xwayland_input: self.x11_overlays,
            exclude_from_capture: on(flag::NO_CAPTURE),
            keys: if on(flag::KEYS) { KeyPolicy::OnDemand } else { KeyPolicy::None },
            input: if on(flag::KEYS) { OverlayInput::All } else { OverlayInput::Regions },
            ..Default::default()
        };
        let beside = system::beside_wayland(self.x11_overlays);
        let at = if beside { self.ask(w.place, w.size, w.display, follow, place::foreseen) } else { None };
        let (win, size, fit, catch) = (w.win, w.size, on(flag::FIT_HEIGHT), on(flag::OUTSIDE));
        let me = self.me.clone().expect("the hub runs");
        let hub = me.clone();
        let mover: Mover = Arc::new(move |win, to, done| hub.update(move |hub, _| hub.drag_to(win, to, done)));
        Host::Overlay(me.overlay(move || {
            // Rune keeps names for ever; the numbers of overlays are few.
            let name = Box::leak(format!("w{win}").into_boxed_str());
            let mut spec = OverlaySpec::new(name, size, view)
                .options(options)
                .renderer(if painted { RendererKind::Cpu } else { RendererKind::Gpu })
                .on_focus(focus)
                .on_key(left_over)
                .on_availability(available)
                .on_placement(placed);
            if catch {
                spec = spec.outside(format!("w{win}-outside"), outside)
            }
            if fit {
                spec = spec.fit_content_height()
            }
            state.mover = Some(mover);
            state.drags = match () {
                _ if beside => Drags::HereAndUp,
                _ if system::drags_follow() => Drags::Here,
                _ => Drags::Start,
            };
            if let Some(at) = at {
                state.moved_to(at, Some(size))
            }
            (spec, state)
        }))
    }

    /// Colours and fonts belong to a window in Rune, and to all of them here.
    fn dress(&self, win: u32) {
        let (scheme, (sans, mono)) = (self.scheme, self.fonts.clone());
        self.with(win, move |_, tx| {
            tx.set_color_scheme(scheme);
            if !sans.is_empty() || !mono.is_empty() {
                tx.set_font_families(sans, mono)
            }
        })
    }
    fn with(&self, win: u32, f: impl FnOnce(&mut Win, &mut Tx) + Send + 'static) {
        match self.wins.get(&win).map(|s| &s.host) {
            Some(Host::Window(h, _)) => h.update(f),
            Some(Host::Overlay(h)) => h.update(f),
            None => no_window(win),
        }
    }
    fn replace(&mut self, win: u32) {
        let Some(s) = self.wins.get(&win) else { return };
        let (place, size, display, follow) = (s.place, s.size_now(), s.display, s.follow);
        let Target { display: target, at } = self.resolve(place, size, display, follow);
        self.with(win, move |w, _| w.display = display);
        match &s.host {
            Host::Window(_, w) => w.place(target, at),
            Host::Overlay(h) => {
                h.set_display(target);
                h.set_placement(Some(at));
                h.resize(match at {
                    OverlayPlacement::Rect { width, height, .. } => (width, height),
                    _ => size,
                })
            }
        }
        if system::beside_wayland(self.x11_overlays)
            && matches!(s.host, Host::Overlay(_))
            && let Some(at) = self.ask(place, size, display, follow, place::foreseen)
        {
            self.with(win, move |w, _| w.moved_to(at, None))
        }
    }
    fn apply(&mut self, cmd: Cmd, tx: &mut Tx) {
        match cmd {
            Cmd::Show { win, .. }
            | Cmd::Hide { win }
            | Cmd::Close { win }
            | Cmd::Move { win, .. }
            | Cmd::Resize { win, .. }
            | Cmd::Input { win, .. }
                if !self.wins.contains_key(&win) =>
            {
                no_window(win)
            }
            Cmd::Open { win, .. } if self.wins.contains_key(&win) => {
                push(Ev::Refused { at: win, why: format!("window {win} is open") })
            }
            Cmd::Open { win, kind, title, size, min, flags, place, display } => {
                self.open(Want { win, overlay: kind != 0, title, size, min, flags, place, display })
            }
            Cmd::Tree { win, serial, instant, root } => self.set_tree(win, serial, instant, root),
            Cmd::Show { win, focus } => self.show(win, focus),
            Cmd::Hide { win } => self.hide(win),
            Cmd::Close { win } => self.close(win),
            Cmd::Move { win, place, display } => {
                if let Some(s) = self.wins.get_mut(&win) {
                    (s.place, s.display) = (place, display)
                }
                self.replace(win)
            }
            Cmd::Resize { win, size } => self.resize(win, size),
            Cmd::Input { win, mode } => self.take_pointer(win, mode),
            Cmd::Focus { win, key } => self.focus(win, key),
            Cmd::ScrollTo { win, key } => self.with(win, move |_, tx| tx.scroll_into_view(key)),
            Cmd::Title { win, title } => self.with(win, move |_, tx| tx.set_title(title)),
            Cmd::Announce { win, text } => self.with(win, move |_, tx| tx.announce(text, LiveRegion::Polite)),
            Cmd::RowsReset { .. }
            | Cmd::RowPut { .. }
            | Cmd::IconDef { .. }
            | Cmd::Pixels { .. }
            | Cmd::LiveText { .. }
            | Cmd::LiveShape { .. }
            | Cmd::Forget { .. } => {
                let rows = matches!(cmd, Cmd::RowsReset { .. } | Cmd::RowPut { .. });
                stores(cmd);
                if rows {
                    for id in self.wins.keys().copied().collect::<Vec<_>>() {
                        self.with(id, |_, _| {})
                    }
                }
            }
            Cmd::Tray { w, h, rgba, template, tooltip, menu, primary_menu } => {
                self.set_tray(TrayIcon { template, ..TrayIcon::rgba(w, h, rgba) }, tooltip, menu, primary_menu)
            }
            Cmd::TrayHighlight(on) => {
                if let Some(t) = &self.tray {
                    t.set_highlighted(on)
                }
            }
            Cmd::HoldShortcut { id, chord, desktop_id, description } => {
                self.hold_shortcut(id, chord, desktop_id, description)
            }
            Cmd::ClipSet { text, secret } => {
                if secret {
                    let _ = tx.copy_secret(text, Duration::from_secs(60));
                } else {
                    tx.copy(text)
                }
            }
            Cmd::ClipGet { req } => tx.read_clipboard(move |_: &mut Hub, c, _| {
                push(Ev::Clipboard { req, text: Some(c.text().to_string()).filter(|t| !t.is_empty()) })
            }),
            Cmd::Displays { req } => push(Ev::Displays { req, json: displays_json(&displays()) }),
            Cmd::OpenUrl { url } => {
                if tx.open_url(&url).is_err() {
                    push(Ev::Refused { at: 0, why: "url refused".into() })
                }
            }
            Cmd::Notify { id, title, body, sound } => notify(id, title, body, sound),
            // Rune has no native menu on Linux: the app opens an overlay at `Place::Pointer` instead.
            Cmd::Menu { win, .. } if cfg!(target_os = "linux") => {
                push(Ev::Refused { at: win, why: "no native menu here".into() })
            }
            Cmd::Menu { win, at, items } => self.with(win, move |_, tx| menu(win, at, items, tx)),
            Cmd::Symbols => {
                if !system::open_symbols() {
                    no_symbols()
                }
            }
            Cmd::Scheme(v) => {
                self.scheme = [ColorScheme::System, ColorScheme::Light, ColorScheme::Dark][v.min(2) as usize];
                let s = self.scheme;
                for id in self.wins.keys().copied().collect::<Vec<_>>() {
                    self.with(id, move |_, tx| tx.set_color_scheme(s))
                }
            }
            Cmd::Quit => {
                self.tray = None;
                if !end::answer() {
                    tx.quit()
                }
            }
            Cmd::Test(_) => push(Ev::Refused { at: 0, why: "test commands need headless mode".into() }),
        }
    }
    fn show(&mut self, win: u32, focus: bool) {
        // Another one has shown since it was opened that the graphics card is no good.
        if self.by_processor == Some(true)
            && self.wins.get(&win).is_some_and(|s| matches!(s.host, Host::Overlay(_)) && !s.painted && !s.shown)
        {
            crate::say(format_args!("overlay {win}: the processor draws it from now on, as the others"));
            self.open_again(win)
        }
        self.replace_if_hidden(win);
        let Some(s) = self.wins.get_mut(&win) else { return };
        s.shown = true;
        match &s.host {
            Host::Window(_, w) => {
                w.show();
                if focus {
                    w.focus()
                }
                if !s.told {
                    look_after(win, s.nr)
                }
            }
            Host::Overlay(h) => {
                s.show(h, focus);
            }
        }
        state(win, 1)
    }
    fn hide(&mut self, win: u32) {
        if let Some(s) = self.wins.get_mut(&win) {
            s.shown = false;
            match &s.host {
                Host::Window(_, w) => w.hide(),
                Host::Overlay(h) => {
                    if s.outside {
                        h.set_outside(None)
                    }
                    h.hide()
                }
            }
            state(win, 2)
        }
    }
    fn close(&mut self, win: u32) {
        if let Some(s) = self.wins.remove(&win) {
            s.gone.store(true, Ordering::Release);
            match &s.host {
                Host::Window(_, w) => w.close(),
                Host::Overlay(h) => h.close(),
            }
            state(win, 0)
        }
    }
    fn resize(&mut self, win: u32, size: (f32, f32)) {
        if let Some(s) = self.wins.get_mut(&win) {
            s.size = size;
            if let Host::Window(_, w) = &s.host {
                return w.resize(size);
            }
        }
        self.replace(win)
    }
    fn hold_shortcut(&mut self, id: u32, chord: String, desktop_id: String, description: String) {
        let me = self.me.clone().expect("the hub runs");
        if let Some((_, Some(old))) = self.shortcuts.remove(&id) {
            let _ = me.unregister_shortcut(old);
        }
        if chord.is_empty() {
            return;
        }
        self.nr += 1;
        let nr = self.nr;
        self.shortcuts.insert(id, (nr, None));
        // Wayland's portal may ask the user first and wait two minutes: not on this thread.
        std::thread::spawn(move || {
            let r = chord.parse::<Shortcut>().map_err(|e| format!("{e:?}")).and_then(|c| {
                me.register_hold_shortcut_named(c, desktop_id, description, move |_, e, _| {
                    push(Ev::Shortcut { id, down: e.phase == ShortcutPhase::Pressed })
                })
                .map_err(|e| format!("{e:?}"))
            });
            // It may have been given back, or replaced, while the system was asked.
            let hub = me.clone();
            hub.update(move |hub, _| match (hub.shortcuts.get_mut(&id).filter(|s| s.0 == nr), r) {
                (Some(kept), Ok(s)) => kept.1 = Some(s),
                (Some(_), Err(why)) => push(Ev::ShortcutFailed { id, why }),
                (None, Ok(s)) => _ = me.unregister_shortcut(s),
                (None, Err(_)) => {}
            });
        });
    }
    fn take_pointer(&self, win: u32, mode: u8) {
        match self.wins.get(&win).map(|s| &s.host) {
            Some(Host::Overlay(h)) => h.set_input(match mode {
                0 => OverlayInput::None,
                1 => OverlayInput::Regions,
                _ => OverlayInput::All,
            }),
            Some(Host::Window(_, w)) => {
                if let Err(why) = w.set_click_through(mode == 0) {
                    push(Ev::Refused { at: win, why })
                }
            }
            None => {}
        }
    }
    fn replace_if_hidden(&mut self, win: u32) {
        if self.wins.get(&win).is_some_and(|s| !s.shown) {
            self.replace(win)
        }
    }
    fn set_tray(&mut self, icon: TrayIcon, tooltip: String, menu: Vec<(u32, String, u8)>, primary: bool) {
        let items: Vec<TrayItem> = menu
            .into_iter()
            .map(|(id, label, f)| {
                if label.is_empty() {
                    TrayItem::Separator
                } else if f & 4 != 0 {
                    TrayItem::Check { id: id.to_string(), label, enabled: f & 1 == 0, checked: f & 2 != 0 }
                } else {
                    TrayItem::Action { id: id.to_string(), label, enabled: f & 1 == 0 }
                }
            })
            .collect();
        if let Some(t) = &self.tray {
            let _ = t.set_icon(icon);
            t.set_tooltip(tooltip);
            t.set_menu(items);
            return;
        }
        let spec = TraySpec::new(self.app_id.clone(), tooltip.clone(), icon)
            .tooltip(tooltip)
            .menu(items)
            .menu_on_primary_click(primary);
        let me = self.me.clone();
        match Tray::new(spec, move |e| match e {
            TrayEvent::Activate { .. } => {
                if let Some(me) = &me {
                    me.update(|hub, _| {
                        push(Ev::TrayActivate { rect: hub.tray.as_ref().and_then(|t| t.rect()).unwrap_or_default() })
                    })
                }
            }
            TrayEvent::Menu(id) => push(Ev::MenuItem { win: 0, id: id.parse().unwrap_or(0) }),
            TrayEvent::HostChanged(shown) => {
                push(Ev::TrayHost { shown });
                hub(move |hub, _| hub.now_able(Able { tray: shown as u8, ..hub.able }))
            }
            _ => {}
        }) {
            Ok(t) => self.tray = Some(t),
            Err(e) => {
                push(Ev::TrayFailed { why: format!("{e:?}") });
                self.now_able(Able { tray: system::NO, ..self.able })
            }
        }
    }
}

fn menu(win: u32, at: (f32, f32), items: Vec<(u32, String, u8)>, tx: &mut Tx) {
    let mut m = PopupMenu::new();
    for (id, label, flags) in items {
        m = if label.is_empty() {
            m.separator()
        } else {
            m.item(PopupItem::new(id.to_string(), label).enabled(flags & 1 == 0).checked(flags & 2 != 0))
        }
    }
    tx.popup_menu(m, at, move |_: &mut Win, pick, _| {
        push(Ev::MenuItem { win, id: pick.and_then(|p| p.parse().ok()).unwrap_or(0) })
    })
}

pub fn no_window(win: u32) {
    push(Ev::Refused { at: win, why: format!("no window {win}") })
}

/// More rows than this are left out: Rune takes memory for each, known or not.
const MOST_ROWS: u32 = 1_000_000;

/// Commands that only fill the registries; the headless runner shares them.
pub fn stores(cmd: Cmd) {
    let r = match cmd {
        Cmd::RowsReset { list, count } => {
            let l = reg::list(list);
            let mut l = crate::lock(&l);
            l.rows.clear();
            l.count = count.min(MOST_ROWS);
            l.version += 1;
            Ok(())
        }
        Cmd::RowPut { index, .. } if index >= MOST_ROWS => Ok(()),
        Cmd::RowPut { list, index, key, root } => {
            let l = reg::list(list);
            let mut l = crate::lock(&l);
            l.count = l.count.max(index + 1);
            l.rows.insert(index, (key, root));
            l.version += 1;
            Ok(())
        }
        Cmd::IconDef { id, svg } => reg::set_icon(id, &svg),
        Cmd::Pixels { id, w, h, rgba } => {
            reg::set_pixels(id, w, h, rgba);
            Ok(())
        }
        Cmd::LiveText { id, text } => {
            reg::text(id).set(text);
            Ok(())
        }
        Cmd::LiveShape { id, ops } => reg::set_shape(id, &ops),
        Cmd::Forget { what, from, to } => {
            reg::forget(what, from..=to);
            Ok(())
        }
        _ => Ok(()),
    };
    if let Err(why) = r {
        push(Ev::Refused { at: 0, why })
    }
}

pub fn no_symbols() {
    push(Ev::Refused { at: 0, why: "no picker for symbols here".into() })
}

fn identity(id: &str, name: &str) {
    if let Err(e) = rune_notify::register(&rune_notify::Identity::new(id, name)) {
        crate::say(e)
    }
    rune_notify::on_click(|c| push(Ev::Notification { id: c.id }));
}

fn notify(id: String, title: String, body: String, sound: bool) {
    if !rune_notify::post(&rune_notify::Notification::new(id, title).body(body).sound(sound)) {
        push(Ev::Refused { at: 0, why: "notification refused".into() })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn a_hub() -> Hub {
        let hub = || Hub {
            me: None,
            wins: HashMap::new(),
            tray: None,
            app_id: "test".into(),
            fonts: Default::default(),
            x11_overlays: false,
            scheme: ColorScheme::System,
            shortcuts: HashMap::new(),
            nr: 0,
            able: Able::default(),
            by_processor: Some(false),
            see_through: true,
            asked: None,
        };
        let app = App::new(AppSpec::new("", (1.0, 1.0), || unreachable!("state is given"), hub_view)).with_state(hub());
        Hub { me: Some(app.handle()), ..hub() }
    }
    fn open(hub: &mut Hub, win: u32, flags: u32) {
        let (size, place) = ((200.0, 100.0), Place::At { x: 0.0, y: 0.0 });
        let title = String::new();
        hub.open(Want { win, overlay: true, title, size, min: (0.0, 0.0), flags, place, display: 0 })
    }
    /// The numbers and first bytes of what the app is told of these windows.
    fn told(wins: &[u32]) -> Vec<(u8, u32, u8)> {
        let mut all = lock(&crate::bridge().events);
        let (ours, rest) = std::mem::take(&mut all.queue)
            .into_iter()
            .partition::<std::collections::VecDeque<_>, _>(|e| wins.iter().any(|w| e[1..5] == w.to_le_bytes()));
        all.queue = rest;
        ours.iter().map(|e| (e[0], u32::from_le_bytes(e[1..5].try_into().unwrap()), e[crate::wire::HEAD])).collect()
    }
    /// What Rune does when an overlay's surface is refused (`OverlayCore::surface_refused`): it hides it, which takes the
    /// keys, notes the reason, says that it is unavailable. All of it before the hub has its turn.
    fn fails(hub: &mut Hub, win: u32) {
        let s = &hub.wins[&win];
        let (nr, keys) = (s.nr, s.keys);
        let Host::Overlay(h) = &s.host else { panic!("not an overlay") };
        *lock(&h.shared.core.failure) = Some("its GPU surface refused a new configuration".into());
        if keys {
            hub.focused(win, nr, false)
        }
        hub.report(win, nr, false)
    }
    fn is_painted(hub: &Hub, win: u32, shown: bool) -> bool {
        let s = &hub.wins[&win];
        let Host::Overlay(h) = &s.host else { return false };
        s.painted && s.shown == shown && h.failure().is_none()
    }

    /// 71 is like the pill, 73 like the popup, which its app closes when it loses the keys.
    #[test]
    fn every_overlay_that_loses_its_card_comes_back_in_either_order() {
        for order in [[73, 71], [71, 73]] {
            let hub = &mut a_hub();
            open(hub, 71, flag::HIDDEN);
            open(hub, 73, flag::HIDDEN | flag::KEYS | flag::OUTSIDE | flag::FIT_HEIGHT);
            open(hub, 72, flag::HIDDEN);
            for win in [71, 73] {
                hub.show(win, true)
            }
            hub.focus(73, "f7".into());
            hub.focused(73, hub.wins[&73].nr, true);
            assert_eq!(told(&[71, 72, 73]), [(20, 71, 1), (20, 73, 1), (20, 73, 3)]);
            let before = order.map(|win| hub.wins[&win].nr);
            for win in order {
                assert!(!hub.wins[&win].painted);
                fails(hub, win);
                assert!(is_painted(hub, win, true), "{win} of {order:?}");
            }
            assert_eq!(told(&[71, 72, 73]), [], "the app does not notice ({order:?})");
            assert_eq!(hub.wins[&73].focus.as_deref(), Some("f7"));
            // What the two before them still say does not count.
            for (win, nr) in order.into_iter().zip(before) {
                hub.focused(win, nr, false);
                hub.report(win, nr, false);
                assert!(is_painted(hub, win, true), "{win} of {order:?}");
            }
            // Opened before the loss and hidden until now; opened after it.
            hub.show(72, false);
            open(hub, 74, 0);
            assert!(is_painted(hub, 72, true) && is_painted(hub, 74, true));
            assert_eq!(told(&[71, 72, 73, 74]), [(20, 72, 1), (20, 74, 1)]);
            // Keys that go elsewhere are told as ever, and so is a failure that nothing helps against.
            hub.focused(73, hub.wins[&73].nr, false);
            fails(hub, 71);
            assert_eq!(told(&[71, 72, 73, 74]).iter().map(|t| (t.0, t.1)).collect::<Vec<_>>(), [(20, 73), (23, 71)]);
        }
    }

    #[test]
    fn an_overlay_on_a_healthy_card_stays_as_it_is() {
        let hub = &mut a_hub();
        open(hub, 81, flag::HIDDEN | flag::KEYS);
        let nr = hub.wins[&81].nr;
        hub.show(81, true);
        hub.focused(81, nr, true);
        hub.focused(81, nr, false);
        hub.hide(81);
        hub.show(81, true);
        assert!(hub.wins[&81].nr == nr && !hub.wins[&81].painted && hub.by_processor == Some(false));
        assert_eq!(told(&[81]).iter().map(|t| t.2).collect::<Vec<_>>(), [1, 3, 4, 2, 1]);
    }
}
