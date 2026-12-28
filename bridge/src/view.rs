//! One window's state, and its tree turned into Rune elements.
use crate::{
    lock, place, push, reg,
    wire::{Ev, Kind, Motion, Node, Prop},
};
use rune::*;
use std::{
    borrow::Cow,
    cell::Cell,
    collections::HashMap,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

pub struct Field {
    rev: u32,
    pub edit: TextEdit,
    pub secret: SecretInput,
    secure: bool,
}

impl Field {
    fn new(rev: u32, secure: bool) -> Self {
        Field { rev, edit: TextEdit::new(""), secret: SecretInput::empty(), secure }
    }
}

/// Where a window is and how big, as Rune counts it: points of its own scale from the desktop's
/// corner.
#[derive(Clone, Copy, PartialEq, Default)]
pub struct Spot {
    pub size: (f32, f32),
    pub scale: f32,
    pub at: (f32, f32),
}

/// A press that may become a move of the whole overlay.
#[derive(Clone, Copy, Default)]
struct Grab {
    /// The overlay's corner when the pointer went down; unless [`Drags::Start`] the one it has now.
    from: (f32, f32),
    moving: bool,
    /// The pointer moved and the overlay has not followed yet.
    behind: bool,
    last: Option<Instant>,
    /// When a move ended: the press it began with ends about now as well, and is none.
    ended: Option<Instant>,
}

pub struct Win {
    pub id: u32,
    pub serial: u32,
    /// Tells it from an earlier window with the same `id`.
    pub nr: u64,
    /// The `display` byte it was placed with last.
    pub display: u8,
    /// The hub has closed it and the number may be another window's: it says nothing any more.
    pub gone: Arc<AtomicBool>,
    /// Its size now, for the hub.
    pub real: Arc<Mutex<(f32, f32)>>,
    /// Moves and reports overlays; a window needs neither, a headless one has its own.
    pub mover: Option<Mover>,
    pub drags: Drags,
    root: Arc<Node>,
    fields: HashMap<Arc<str>, Field>,
    /// What comes late for a field that has gone, such as a paste, ends here.
    lost: Field,
    spot: Cell<Spot>,
    told: Cell<Option<Spot>>,
    /// Its place is known; Wayland tells it of few.
    placed: Cell<bool>,
    /// The root's corner inside the window, to tell the window's from the root's on the screen.
    root_at: (f32, f32),
    grab: Grab,
}

/// Takes the overlay's number and the corner it should have, in points as in [`Spot`].
/// The last argument is false for the steps of a drag and true for its end.
pub type Mover = Arc<dyn Fn(u32, Spot, bool) + Send + Sync>;

/// What a drag that moves its own overlay is counted from.
#[derive(Clone, Copy, PartialEq)]
pub enum Drags {
    /// From where the overlay was when the button went down.
    Start,
    /// From where it is now. The release has no place of its own and repeats the last one.
    Here,
    /// From where it is now, the release too.
    HereAndUp,
}

/// Below this many points a press stays a press.
const DRAG_STARTS: f32 = 5.0;
/// Between two moves the window system must have time to show the first: until it has, the pointer
/// is reported relative to the old place.
const DRAG_PACE: Duration = Duration::from_millis(if cfg!(target_os = "linux") { 30 } else { 0 });

impl Win {
    pub fn new(id: u32) -> Self {
        let root = Node { kind: Kind::Box, text: "".into(), id: 0, num: 0.0, props: vec![], kids: vec![] };
        Win {
            id,
            serial: 0,
            nr: 0,
            display: 0,
            gone: Arc::default(),
            real: Arc::default(),
            mover: None,
            drags: Drags::Start,
            root: Arc::new(root),
            fields: HashMap::new(),
            lost: Field::new(0, false),
            spot: Cell::default(),
            told: Cell::default(),
            placed: Cell::default(),
            root_at: (0.0, 0.0),
            grab: Grab::default(),
        }
    }
    /// Rune shows no motion for a change that no input of the user caused, unless told to.
    pub fn set_tree(&mut self, serial: u32, instant: bool, root: Arc<Node>, tx: &mut Tx) {
        let mut seen = Vec::new();
        self.sync(&root, &mut seen);
        self.fields.retain(|k, _| seen.contains(k));
        self.lost = Field::new(0, false);
        (self.serial, self.root) = (serial, root);
        if instant { tx.instant() } else { tx.animated() }
    }
    /// Tells of a new size, scale or place, once each.
    pub fn moved(&self, change: impl FnOnce(&mut Spot)) {
        let mut s = self.spot.get();
        change(&mut s);
        self.spot.set(s);
        if self.is_gone() || s.scale <= 0.0 || self.told.replace(Some(s)) == Some(s) {
            return;
        }
        let px = |v: f32| (v * s.scale).round() as i32;
        *lock(&self.real) = s.size;
        push(Ev::Geometry { win: self.id, w: s.size.0, h: s.size.1, scale: s.scale, x: px(s.at.0), y: px(s.at.1) });
        self.tell_place(false);
    }
    pub fn moved_to(&self, at: (f32, f32), size: Option<(f32, f32)>) {
        let first = !self.placed.replace(true) && self.told.get().is_some_and(|s| s.at == at);
        self.moved(|s| (s.at, s.size) = (at, size.unwrap_or(s.size)));
        if first {
            self.tell_place(false)
        }
    }
    pub fn is_gone(&self) -> bool {
        self.gone.load(Ordering::Acquire)
    }
    fn tell_place(&self, dragged: bool) {
        if self.is_gone() || !self.placed.get() {
            return;
        }
        let (s, all) = (self.spot.get(), place::areas());
        let unit = if place::in_points() { 1.0 } else { s.scale };
        if let Some((display, x, y)) = place::whereabouts(&all, s.at.0 * unit, s.at.1 * unit, s.size) {
            push(Ev::Place { win: self.id, display: display as u32, x, y, dragged })
        }
    }
    /// Whether a press that ends now moved the overlay instead.
    fn was_drag(&self) -> bool {
        self.grab.moving || self.grab.ended.is_some_and(|t| t.elapsed() < Duration::from_millis(100))
    }
    /// An overlay cannot count on the system to move it, so it follows the pointer itself.
    fn dragged(&mut self, d: &Drag) {
        let Some(mover) = self.mover.clone().filter(|_| self.placed.get()) else { return };
        if d.phase == Phase::Down {
            self.grab = Grab { from: self.spot.get().at, ..Grab::default() }
        }
        self.grab.moving |= d.dx.hypot(d.dy) >= DRAG_STARTS;
        self.grab.behind |= d.phase == Phase::Move;
        let done = d.phase == Phase::Up;
        let early = self.grab.last.is_some_and(|t| t.elapsed() < DRAG_PACE);
        if !self.grab.moving || (early && !done) {
            return;
        }
        self.grab.last = Some(Instant::now());
        let from = self.grab.from;
        let old = self.drags == Drags::Here && !self.grab.behind;
        let by = if old { (0.0, 0.0) } else { (d.dx, d.dy) };
        let to = Spot { at: (from.0 + by.0, from.1 + by.1), ..self.spot.get() };
        self.grab.behind = false;
        if self.drags != Drags::Start {
            self.grab.from = to.at
        }
        mover(self.id, to, done);
        if done {
            self.spot.set(to);
            self.tell_place(true);
            self.grab = Grab { ended: Some(Instant::now()), ..Grab::default() };
        }
    }
    /// A field starts with the tree's text and is then the user's; a higher `rev` sets it again.
    fn sync(&mut self, n: &Node, seen: &mut Vec<Arc<str>>) {
        if let (Kind::Input, Some(key)) = (n.kind, n.key()) {
            let rev = n.props.iter().find_map(|p| if let Prop::Rev(r) = p { Some(*r) } else { None }).unwrap_or(0);
            let secure = n.props.contains(&Prop::Secure);
            seen.push(key.clone());
            let stale = self.fields.get(key).is_none_or(|f| rev > f.rev || f.secure != secure);
            if stale {
                let f = self.fields.entry(key.clone()).or_insert_with(|| Field::new(rev, secure));
                (f.rev, f.secure) = (rev, secure);
                if secure { f.secret = SecretInput::new(&*n.text) } else { f.edit = TextEdit::new(&*n.text) }
            }
        }
        for k in &n.kids {
            self.sync(k, seen)
        }
    }
    fn field(&mut self, key: &str) -> &mut Field {
        self.fields.get_mut(key).unwrap_or(&mut self.lost)
    }
    pub fn text_of(&self, key: &str) -> String {
        self.fields
            .get(key)
            .map(|f| if f.secure { f.secret.expose_secret(str::to_string) } else { f.edit.text.to_string() })
            .unwrap_or_default()
    }
}

/// Dark and reduced motion, as the last window saw them: one event for all windows.
static THEME: Mutex<Option<(bool, bool)>> = Mutex::new(None);

pub fn forget_theme() {
    *lock(&THEME) = None
}

pub fn view(w: &Win, cx: &mut Cx<Win>) -> El {
    // Rune runs the view again when the system changes these: the app hears of it here.
    let now = (cx.system_dark(), cx.system_reduced_motion());
    if lock(&THEME).replace(now) != Some(now) {
        push(Ev::Theme { dark: now.0, reduced: now.1 })
    }
    if w.mover.is_some() {
        let (size, scale) = (cx.window_size(), cx.env().scale);
        w.moved(|s| (s.size, s.scale) = (size, scale));
    }
    // A node comes, goes and moves at once unless its properties say otherwise.
    cx.default_transition(Transition::none());
    build(w, &w.root, false)
        .on_layout_tx(|w: &mut Win, [x, y, ..]: [f32; 4], tx: &mut Tx| {
            w.root_at = (x, y);
            tx.live_only()
        })
        .on_screen_layout(|w: &mut Win, [x, y, ..]: [f32; 4]| {
            let (rx, ry) = w.root_at;
            let at = (x - rx, y - ry);
            // What Rune says of every window that Wayland does not place for it.
            if at != (0.0, 0.0) || !crate::system::on_wayland() {
                w.moved_to(at, None)
            }
        })
}

fn c(v: u32) -> Color {
    Color::srgba(v)
}
fn anim(m: Motion) -> Anim {
    match m {
        Motion::Spring { dur, bounce } => Spring::new(dur, bounce).into(),
        Motion::Curve { dur, delay, ease: [x1, y1, x2, y2], proportional } => {
            let e = Easing::cubic(x1, y1, x2, y2);
            if proportional {
                Curve::tween_proportional(dur, e).delay(delay)
            } else {
                Curve::tween(dur, e).delay(delay)
            }
        }
    }
}
/// Rune keeps the frames of a loop for ever, so equal loops share them.
fn swing(period: f32, ease: [f32; 4], from: [f32; 4], to: [f32; 4]) -> &'static [Beat] {
    static KEPT: Mutex<Vec<&'static [Beat]>> = Mutex::new(Vec::new());
    let beat = |at: f32, [opacity, scale, x, y]: [f32; 4]| Beat {
        easing: Easing::cubic(ease[0], ease[1], ease[2], ease[3]),
        ..Beat::new(at as f64).opacity(opacity).scale(scale).translate(x, y)
    };
    let beats = [beat(0.0, from), beat(period / 2.0, to), beat(period, from)];
    let mut kept = lock(&KEPT);
    if let Some(b) = kept.iter().find(|b| ***b == beats) {
        return b;
    }
    kept.push(Box::leak(Box::new(beats)));
    kept[kept.len() - 1]
}
/// The keys that are held, one bit for each. Rune says one of them twice: `cmd` comes with Command
/// (`logo`) on a Mac and with Ctrl elsewhere.
pub fn mods(m: &Mods, on: KeyPlatform) -> u8 {
    let (ctrl, cmd, logo) = match on {
        KeyPlatform::Mac => (m.ctrl, m.cmd || m.logo, false),
        _ => (m.ctrl || m.cmd, false, m.logo),
    };
    m.shift as u8 | (ctrl as u8) << 1 | (m.alt as u8) << 2 | (cmd as u8) << 3 | (logo as u8) << 4
}
pub fn key_name(k: &Key) -> String {
    match k {
        Key::Text(t) => t.clone(),
        Key::Command(ch) => format!("cmd:{ch}"),
        Key::Function(n) => format!("F{n}"),
        other => format!("{other:?}"),
    }
}

/// The window's own handler: what a field has no use for goes to the `OnKey` around it, innermost
/// first. Rune does that itself for every control but a field.
pub fn left_over(w: &mut Win, k: &KeyEvent, tx: &mut Tx) -> bool {
    around(w, k, tx) == Some(true)
}
/// Tells the `OnKey` around the field that has the keys. Whether one swallows it; none: nobody is
/// there, or the key is the input method's, which is writing a word in the field.
fn around(w: &Win, k: &KeyEvent, tx: &Tx) -> Option<bool> {
    fn above<'a>(n: &'a Node, field: &str, path: &mut Vec<&'a Node>) -> bool {
        let here = n.kind == Kind::Input && n.key().is_some_and(|k| **k == *field);
        let found = here || n.kids.iter().any(|k| above(k, field, path));
        if found {
            path.push(n)
        }
        found
    }
    let mut path = Vec::new();
    if let Some(field) = tx.focused() {
        if w.fields.get(field).is_some_and(|f| f.edit.is_composing()) {
            return None;
        }
        above(&w.root, field, &mut path);
    }
    let mut said = None;
    for p in path.iter().flat_map(|n| &n.props) {
        if let Prop::OnKey(token, swallow) = p {
            told(w.id, *token, k, tx);
            said = Some(*swallow);
            if *swallow {
                break;
            }
        }
    }
    said
}
/// Keys that lead out of a field, as in a form: Up on its first line, Down on its last, and off a
/// Mac Alt+Left.
fn leads_out(k: &KeyEvent, field: &str, secure: bool, tx: &Tx) -> bool {
    let held = mods(&k.mods, tx.key_platform());
    match k.key {
        Key::Up | Key::Down if held == 0 => secure || tx.input_at_visual_edge(field, k.key == Key::Up) == Some(true),
        Key::Left => held == 4 && tx.key_platform() != KeyPlatform::Mac,
        _ => false,
    }
}
fn told(win: u32, token: u64, k: &KeyEvent, tx: &Tx) {
    push(Ev::Key { win, token, name: key_name(&k.key), mods: mods(&k.mods, tx.key_platform()) })
}

/// `moves`: an ancestor lets the layout below it move.
fn build(w: &Win, n: &Node, moves: bool) -> El {
    let moves = moves || n.props.iter().any(|p| matches!(p, Prop::Motion(_)));
    let mut e = element(w, n);
    for k in &n.kids {
        e = e.child(build(w, k, moves))
    }
    if !moves {
        e = e.frame_motion(Anim::INSTANT)
    }
    let mut radius = 0.0;
    for p in &n.props {
        if let Prop::Radius(r) = p {
            radius = *r
        }
        e = property(e, w, n, p.clone(), radius)
    }
    draggable(e, w, n)
}

fn font(n: &Node) -> TextStyle {
    let wanted = n.props.iter().rev().find_map(|p| match p {
        Prop::Font { size, weight, line, tracking, mono, italic } => {
            let plain = TextStyle::new(*size, *weight);
            let t = TextStyle { line_height: *line, tracking: *tracking, italic: *italic, ..plain };
            Some(if *mono { t.family(Family::SystemMono) } else { t })
        }
        _ => None,
    });
    wanted.unwrap_or_else(|| TextStyle::new(13.0, 400.0))
}

/// The bare node. One whose icon or picture is not there yet keeps its place.
fn element(w: &Win, n: &Node) -> El {
    match n.kind {
        Kind::Row => row(),
        Kind::Col => col(),
        Kind::Box => el(),
        Kind::Text => {
            // A live text starts with its present value; it never changes the layout, so give it a width.
            let live = n.props.iter().find_map(|p| match p {
                Prop::LiveBind(20, id, _) => Some(reg::text(*id).get().to_string()),
                _ => None,
            });
            text(live.unwrap_or_else(|| n.text.to_string())).font(font(n))
        }
        Kind::Icon => match reg::icon(n.id) {
            Some(i) => icon(&i, n.num),
            None => el().size(n.num, n.num),
        },
        Kind::Image => match reg::pixels(n.id) {
            Some(p) => el().pixels(&p),
            None => el(),
        },
        Kind::Shape => canvas_live(&reg::shape(n.id)),
        Kind::Input => input(w, n),
        Kind::List => list(n),
    }
}

fn input(w: &Win, n: &Node) -> El {
    let Some((k, f)) = n.key().and_then(|k| w.fields.get(k).map(|f| (k.clone(), f))) else { return el() };
    let (name, secure) = (k.clone(), f.secure);
    let e = if secure {
        secret_input(&f.secret, font(n)).on_secret_edit(move |s: &mut Win| &mut s.field(&k).secret)
    } else {
        text_input(&f.edit, font(n)).on_edit(move |s: &mut Win| &mut s.field(&k).edit)
    };
    e.on_input_key(move |s: &mut Win, k, tx| leads_out(k, &name, secure, tx) && around(s, k, tx).is_some())
}

fn list(n: &Node) -> El {
    let list = reg::list(n.id);
    let (count, version) = {
        let l = lock(&list);
        (l.count as usize, l.version)
    };
    let (keys, rows, height) = (list.clone(), list, n.num);
    let key = move |i: usize| match lock(&keys).rows.get(&(i as u32)) {
        Some((k, _)) => k.to_string(),
        None => format!("#{i}"),
    };
    let row = move |s: &Win, i: usize| {
        let row = lock(&rows).rows.get(&(i as u32)).map(|r| r.1.clone());
        row.map_or_else(|| el().h(height), |r| build(s, &r, false))
    };
    // Rune wants the lifetime of the key spelled out, which only a closure written in place gets.
    col()
        .growth(GrowthSpec::default())
        .virtual_rows(count, height, move |_: &Win, i| Cow::Owned(key(i)), row)
        .virtual_rows_version(version)
}

/// One property. `radius` is the node's own, for the children it cuts off.
fn property(e: El, w: &Win, n: &Node, p: Prop, radius: f32) -> El {
    use Prop as P;
    let id = w.id;
    match p {
        P::W(v) => e.w(v),
        P::H(v) => e.h(v),
        P::WFull => e.w_full(),
        P::HFull => e.h_full(),
        P::Grow(v) => e.grow(v),
        P::Shrink => e.shrink(),
        P::MinW(v) => e.min_w(v),
        P::MaxW(v) => e.max_w(v),
        P::MinH(v) => e.min_h(v),
        P::MaxH(v) => e.max_h(v),
        P::Pad([l, t, r, b]) => e.pl(l).pt(t).pr(r).pb(b),
        P::Margin([l, t, r, b]) => e.ml(l).mt(t).mr(r).mb(b),
        P::Gap(v) => e.gap(v),
        P::Items(v) => match v {
            0 => e.items_start(),
            1 => e.items_center(),
            2 => e.items_end(),
            3 => e.items_stretch(),
            _ => e.items_baseline(),
        },
        P::Justify(v) => match v {
            0 => e.justify_start(),
            1 => e.justify_center(),
            2 => e.justify_end(),
            _ => e.justify_between(),
        },
        P::SelfAlign(v) => match v {
            0 => e.self_start(),
            1 => e.self_center(),
            _ => e.self_end(),
        },
        P::Pin(m, a) => {
            let s = |i: usize| (m & (1 << i) != 0).then_some(a[i]);
            e.pin(s(0), s(1), s(2), s(3))
        }
        P::FlexWrap => e.flex_wrap(),
        P::WFrac(v) => e.w_frac(v),
        P::Fill(v) => e.fill(c(v)),
        P::Border(t, v) => e.border(t, c(v)),
        P::Radius(v) => e.radius(v),
        P::Smooth => e.continuous_corners(),
        P::Shadow([x, y, blur, spread], v) => e.box_shadow(Shadow { x, y, blur, spread, color: c(v), inset: false }),
        P::Gradient(a, b) => e.gradient(c(a), c(b)),
        P::Opacity(v) => e.opacity(v),
        P::Clip => e.clip_rounded(radius),
        P::Material(v) => e.system_material(match v {
            0 => SystemMaterial::Glass,
            1 => SystemMaterial::Popover,
            2 => SystemMaterial::Sidebar,
            _ => SystemMaterial::Backdrop,
        }),
        P::BackdropBlur(v) => e.backdrop_blur(v),
        P::Blur(v) => e.blur(v),
        P::Conic(a, s) => e.conic_gradient([0.5, 0.5], a, colours(&s)),
        P::Spin(v) => e.looping(LoopSpec::conic_angle(v as f64)),
        P::Swing { period, delay, ease, from, to } => {
            e.looping(LoopSpec::sequence(Sequence::new(swing(period, ease, from, to)).delay(delay as f64).repeating()))
        }
        P::Radial { at, radius, stops } => e.radial_gradient(at, radius, colours(&stops)),
        P::InnerShadow([x, y, blur, spread], v) => {
            e.box_shadow(Shadow { x, y, blur, spread, color: c(v), inset: true })
        }
        P::Scale(v) => e.scale(v),
        P::Offset(x, y) => e.offset(x, y),
        P::Pulse(period, lo, hi) => e.looping(LoopSpec::opacity(period as f64, 0.0, lo, hi)),
        P::Origin(x, y) => e.origin(x, y),
        P::Rotate(v) => e.rotate(v),
        P::Font { .. } => e,
        P::Color(v) => e.color(c(v)),
        P::Truncate => e.truncate(),
        P::Wrap => e.wrap(),
        P::MaxLines(v) => e.max_lines(v as usize),
        P::TextAlign(v) => e.align(match v {
            0 => Align::Start,
            1 => Align::Center,
            _ => Align::End,
        }),
        P::Selectable => e.selectable(true),
        P::HoverFill(v) => e.hover_fill(c(v)),
        P::PressFill(v) => e.press_fill(c(v)),
        P::HoverBorder(v) => e.hover_border(c(v)),
        P::PressScale(v) => e.press_scale(v),
        P::FocusRing(t, o, v) => e.focus_ring(t, o, c(v)),
        P::Cursor(v) => e.cursor(
            [Cursor::Default, Cursor::Pointer, Cursor::Text, Cursor::Grab, Cursor::Grabbing, Cursor::NotAllowed]
                .get(v as usize)
                .copied()
                .unwrap_or_default(),
        ),
        P::Key(k) => e.key(k.to_string()),
        P::Role(r) => e.role(r),
        P::Label(t) => e.label(t.to_string()),
        P::Help(t) => e.help(t.to_string()),
        P::Checked(on) => e.checked(on),
        P::Expanded(on) => e.expanded(on),
        P::Range([v, lo, hi]) => e.range_value(v as f64, lo as f64, hi as f64),
        P::Live => e.live_region(LiveRegion::Polite),
        P::Heading => e.role("heading"),
        // A press that has moved the overlay is over with it.
        P::OnPress(t) => e.on_press(move |s: &mut Win, _: &mut Tx| {
            if !s.was_drag() {
                push(Ev::Press { win: id, token: t, clicks: 1 })
            }
        }),
        P::OnDouble(t) => {
            e.on_double_press(move |_: &mut Win, _: &mut Tx| push(Ev::Press { win: id, token: t, clicks: 2 }))
        }
        P::OnSecondary(t) => {
            e.on_secondary_press(move |_: &mut Win, p, _| push(Ev::Secondary { win: id, token: t, x: p.x, y: p.y }))
        }
        P::OnHover(t) => e.on_hover_change(move |_: &mut Win, on, _| push(Ev::Hover { win: id, token: t, on })),
        P::OnDrag(_) => e, // below, with `WindowDrag`
        P::OnSubmit(t) => {
            let k = n.key().cloned();
            e.on_submit(move |s: &mut Win, _| {
                push(Ev::Submit { win: id, token: t, text: k.as_ref().map(|k| s.text_of(k)).unwrap_or_default() })
            })
        }
        P::OnEdit(t) => {
            let k = n.key().cloned();
            e.on_input_change(move |s: &mut Win, _| {
                push(Ev::Edit { win: id, token: t, text: k.as_ref().map(|k| s.text_of(k)).unwrap_or_default() })
            })
        }
        P::OnFocus(t) => e.on_focus_change(move |_: &mut Win, on, _| push(Ev::Focus { win: id, token: t, on })),
        P::OnEscape(t) => e.on_escape(move |_: &mut Win, _| push(Ev::Escape { win: id, token: t })),
        P::OnKey(t, swallow) => e.on_key(move |_: &mut Win, k, tx| {
            told(id, t, k, tx);
            swallow
        }),
        P::OnStep(t) => e.on_step(move |_: &mut Win, by, _| push(Ev::Step { win: id, token: t, by })),
        P::OnVisible(t) => e.on_visible_rows(move |_: &mut Win, r| {
            push(Ev::Visible { win: id, token: t, from: r.start as u32, to: r.end as u32 });
            false
        }),
        P::Disabled(on) => e.disabled(on),
        P::Focusable => e.focusable(true),
        P::Scroll => e.scroll(ScrollSpec::default()),
        P::WindowDrag => {
            if w.mover.is_some() {
                e
            } else {
                e.window_drag()
            }
        }
        P::Hit => e.hit(),
        P::Modal(t) => e.modal(true, move |_: &mut Win| push(Ev::Dismiss { win: id, token: t })),
        P::Anchor { key, side, align, gap } => e.anchored(
            key.to_string(),
            [Side::Top, Side::Bottom, Side::Left, Side::Right][side.min(3) as usize],
            [Align::Start, Align::Center, Align::End][align.min(2) as usize],
            gap,
        ),
        P::DefaultButton => e.default_button(),
        P::Autofocus => e.autofocus(),
        P::NoTab => e.tab_index(-1),
        P::KeepFocus => e.preserve_focus_on_press(true),
        P::StickyTop => e.sticky_top(0.0),
        P::Inert => e.inert(),
        P::Motion(Motion::Spring { dur, bounce }) => e.motion(Spring::new(dur, bounce)),
        P::Motion(m) | P::Curve(m) => curved(e, anim(m)),
        P::Transition { kind, x, y, scale, enter, exit } => {
            let mut t = Transition::opacity();
            let mut fx = Effect { opacity: if kind & 1 != 0 { 0.0 } else { 1.0 }, scale, ..Effect::IDENTITY };
            (fx.offset.x, fx.offset.y) = (x, y);
            (t.insertion, t.removal, t.pop_layout) = (fx, fx, kind & 2 != 0);
            e.transition(t).transition_motion(anim(enter), anim(exit))
        }
        P::Instant => e.instant_changes(),
        P::LiveBind(prop, slot, smooth) => bind(e, prop, slot, smooth),
        P::Placeholder(t, v) => e.placeholder(t.to_string(), c(v)),
        P::Secure | P::Rev(_) => e,
        P::SingleLine => e.single_line(),
        P::ReturnNewline => e.return_inserts_newline(true).reveal_caret_on_focus(true),
        P::MaxLen(v) => e.max_len(v as usize),
    }
}

/// A node may tell of drags, move its overlay, or both, and Rune takes one handler.
fn draggable(e: El, w: &Win, n: &Node) -> El {
    let id = w.id;
    let token = n.props.iter().find_map(|p| if let Prop::OnDrag(t) = p { Some(*t) } else { None });
    let mover = w.mover.is_some() && n.props.contains(&Prop::WindowDrag);
    if token.is_none() && !mover {
        return e;
    }
    e.on_drag(move |s: &mut Win, d: &mut Drag, tx| {
        if mover {
            s.dragged(d)
        }
        if let Some(token) = token {
            let phase = match d.phase {
                Phase::Down => 0,
                Phase::Move => 1,
                Phase::Up => 2,
            };
            push(Ev::Drag { win: id, token, phase, x: d.x, y: d.y, dx: d.dx, dy: d.dy, w: d.w, h: d.h });
        }
        tx.live_only();
    })
}

fn colours(stops: &[(f32, u32)]) -> Vec<(f32, Color)> {
    stops.iter().map(|(at, v)| (*at, c(*v))).collect()
}

/// A curve for what this one node changes: its place and size, opacity, offset, scale, rotation,
/// blur, text colour, and its hover and press look.
fn curved(e: El, a: Anim) -> El {
    e.frame_motion(a)
        .opacity_motion(a)
        .offset_motion(a)
        .scale_motion(a)
        .rotate_motion(a)
        .blur_motion(a)
        .text_color_motion(a)
        .hover_motion(a, a)
        .press_motion(a, a)
}

fn bind(e: El, prop: u8, id: u32, smooth: Option<Motion>) -> El {
    if prop == 20 {
        return e.live_text(&reg::text(id));
    }
    let s = reg::live(id);
    let one = || match smooth {
        Some(m) => s.one.smooth_with(anim(m)),
        None => (&s.one).into(),
    };
    let two = || match smooth {
        Some(m) => s.two.smooth_with(anim(m)),
        None => (&s.two).into(),
    };
    match prop {
        1 => e.live_height(one()),
        2 => e.live_h_frac(one()),
        3 => e.live_w_frac(one()),
        4 => e.live_opacity(one()),
        5 => e.live_offset(two()),
        6 => e.live_rotation(one()),
        7 => e.live_scale(one()),
        8 => e.live_conic_angle(one()),
        9 => e.live_trim(two()),
        10 => e.live_range_value(one()),
        _ => e,
    }
}

#[cfg(test)]
mod tests;
