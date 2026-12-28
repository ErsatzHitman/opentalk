//! The byte protocol: little-endian, no padding. Strings are `u32 len` + UTF-8, colours `u32`
//! 0xRRGGBBAA (straight sRGB), lengths and coordinates `f32` points, times `f32` seconds.
use std::sync::Arc;

/// Goes up with every number added below; `PROTOCOL.md` has the tables and a test compares them.
pub const ABI: u32 = 3;

pub struct Rd<'a> {
    pub b: &'a [u8],
    pub at: usize,
}
pub type R<T> = Result<T, usize>; // Err(byte offset)

impl<'a> Rd<'a> {
    pub fn new(b: &'a [u8]) -> Self {
        Self { b, at: 0 }
    }
    pub fn done(&self) -> bool {
        self.at >= self.b.len()
    }
    pub fn take(&mut self, n: usize) -> R<&'a [u8]> {
        let end = self.at.checked_add(n).filter(|e| *e <= self.b.len()).ok_or(self.at)?;
        let s = &self.b[self.at..end];
        self.at = end;
        Ok(s)
    }
    fn arr<const N: usize>(&mut self) -> R<[u8; N]> {
        Ok(self.take(N)?.try_into().unwrap())
    }
    pub fn u8(&mut self) -> R<u8> {
        Ok(self.take(1)?[0])
    }
    pub fn u32(&mut self) -> R<u32> {
        Ok(u32::from_le_bytes(self.arr()?))
    }
    pub fn u64(&mut self) -> R<u64> {
        Ok(u64::from_le_bytes(self.arr()?))
    }
    /// Non-finite numbers are refused here so that nothing below has to think about them.
    pub fn f32(&mut self) -> R<f32> {
        let at = self.at;
        let v = f32::from_le_bytes(self.arr()?);
        if v.is_finite() { Ok(v) } else { Err(at) }
    }
    pub fn f4(&mut self) -> R<[f32; 4]> {
        Ok([self.f32()?, self.f32()?, self.f32()?, self.f32()?])
    }
    pub fn bytes(&mut self) -> R<&'a [u8]> {
        let n = self.u32()? as usize;
        self.take(n)
    }
    pub fn str(&mut self) -> R<&'a str> {
        let at = self.at;
        std::str::from_utf8(self.bytes()?).map_err(|_| at)
    }
}

/// What `rb_run` gets.
#[derive(Debug, Default, PartialEq)]
pub struct Options {
    pub headless: bool,
    /// macOS: no Dock icon and no menu bar.
    pub accessory: bool,
    /// Wayland without layer-shell (GNOME): overlays that take no keys use the X server there is.
    pub x11_overlays: bool,
    pub app_id: String,
    pub name: String,
    /// CSS family lists; empty keeps Rune's own.
    pub sans: String,
    pub mono: String,
    pub fonts: Vec<Vec<u8>>,
}

/// The version is read first: another one may lay out the rest differently.
pub fn options(b: &[u8]) -> Result<Options, String> {
    let mut r = Rd::new(b);
    let abi = r.u32().map_err(|_| "rb_run needs options".to_string())?;
    if abi != ABI {
        return Err(format!("this library speaks protocol {ABI}, the program {abi}"));
    }
    let mut rest = || -> R<Options> {
        let (headless, accessory, x11_overlays) = (r.u8()? != 0, r.u8()? != 0, r.u8()? != 0);
        let mut o = Options { headless, accessory, x11_overlays, ..Options::default() };
        for name in [&mut o.app_id, &mut o.name, &mut o.sans, &mut o.mono] {
            *name = r.str()?.into()
        }
        for _ in 0..r.u32()? {
            o.fonts.push(r.bytes()?.to_vec())
        }
        if r.done() { Ok(o) } else { Err(r.at) }
    };
    rest().map_err(|at| format!("the options for rb_run are wrong at byte {at}"))
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Kind {
    Row,
    Col,
    Box,
    Text,
    Icon,
    Image,
    Input,
    List,
    Shape,
}

/// How a value gets to its new target.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Motion {
    Spring {
        dur: f32,
        bounce: f32,
    },
    /// A CSS transition. `proportional`: turning back half way takes half the time.
    Curve {
        dur: f32,
        delay: f32,
        ease: [f32; 4],
        proportional: bool,
    },
}

#[derive(Debug, Clone, PartialEq)]
pub enum Prop {
    // layout
    W(f32),
    H(f32),
    WFull,
    HFull,
    Grow(f32),
    Shrink,
    MinW(f32),
    MaxW(f32),
    MinH(f32),
    MaxH(f32),
    Pad([f32; 4]),
    Margin([f32; 4]),
    Gap(f32),
    Items(u8),
    Justify(u8),
    SelfAlign(u8),
    Pin(u8, [f32; 4]),
    FlexWrap,
    WFrac(f32),
    // paint
    Fill(u32),
    Border(f32, u32),
    Radius(f32),
    Smooth,
    Shadow([f32; 4], u32),
    Gradient(u32, u32),
    Opacity(f32),
    Clip,
    Material(u8),
    BackdropBlur(f32),
    Blur(f32),
    Conic(f32, Arc<[(f32, u32)]>),
    Spin(f32),
    Pulse(f32, f32, f32),
    Origin(f32, f32),
    Rotate(f32),
    Radial {
        at: [f32; 2],
        radius: [f32; 2],
        stops: Arc<[(f32, u32)]>,
    },
    InnerShadow([f32; 4], u32),
    Scale(f32),
    Offset(f32, f32),
    // text
    Font {
        size: f32,
        weight: f32,
        line: f32,
        tracking: f32,
        mono: bool,
        italic: bool,
    },
    Color(u32),
    Truncate,
    Wrap,
    MaxLines(u32),
    TextAlign(u8),
    Selectable,
    // interaction look
    HoverFill(u32),
    PressFill(u32),
    HoverBorder(u32),
    PressScale(f32),
    FocusRing(f32, f32, u32),
    Cursor(u8),
    // identity and accessibility
    Key(Arc<str>),
    Role(&'static str),
    Label(Arc<str>),
    Help(Arc<str>),
    Checked(bool),
    Expanded(bool),
    Range([f32; 3]),
    Live,
    Heading,
    // events: an opaque token that comes back in the event
    OnPress(u64),
    OnSecondary(u64),
    OnHover(u64),
    OnDrag(u64),
    OnSubmit(u64),
    OnEdit(u64),
    OnFocus(u64),
    OnEscape(u64),
    OnKey(u64, bool),
    OnDouble(u64),
    OnStep(u64),
    OnVisible(u64),
    // behaviour
    Disabled(bool),
    Focusable,
    Scroll,
    WindowDrag,
    Hit,
    Modal(u64),
    Anchor {
        key: Arc<str>,
        side: u8,
        align: u8,
        gap: f32,
    },
    DefaultButton,
    Autofocus,
    NoTab,
    KeepFocus,
    StickyTop,
    Inert,
    // motion
    Motion(Motion),
    Curve(Motion),
    /// From one look to another and back, for ever. A look is opacity, scale, x, y.
    Swing {
        period: f32,
        delay: f32,
        ease: [f32; 4],
        from: [f32; 4],
        to: [f32; 4],
    },
    Transition {
        kind: u8,
        x: f32,
        y: f32,
        scale: f32,
        enter: Motion,
        exit: Motion,
    },
    Instant,
    // live values: (property, id, smoothing)
    LiveBind(u8, u32, Option<Motion>),
    // input
    Placeholder(Arc<str>, u32),
    Secure,
    SingleLine,
    ReturnNewline,
    Rev(u32),
    MaxLen(u32),
}

#[derive(Debug, Clone, PartialEq)]
pub struct Node {
    pub kind: Kind,
    pub text: Arc<str>,
    pub id: u32,  // icon, image, list store or live shape
    pub num: f32, // icon size, estimated row height
    pub props: Vec<Prop>,
    pub kids: Vec<Node>,
}

impl Node {
    pub fn key(&self) -> Option<&Arc<str>> {
        self.props.iter().find_map(|p| if let Prop::Key(k) = p { Some(k) } else { None })
    }
    pub fn has_input(&self) -> bool {
        self.kind == Kind::Input || self.kids.iter().any(Node::has_input)
    }
}

pub const END: u8 = 0;
fn color(r: &mut Rd) -> R<u32> {
    r.u32()
}
fn spring(r: &mut Rd) -> R<Motion> {
    let at = r.at;
    let (dur, bounce) = (r.f32()?, r.f32()?);
    if (1e-6..1e4).contains(&dur) && bounce > -1.0 && bounce < 1.0 {
        Ok(Motion::Spring { dur, bounce })
    } else {
        Err(at)
    }
}
fn curve(r: &mut Rd) -> R<Motion> {
    let at = r.at;
    let (dur, delay) = (r.f32()?, r.f32()?);
    let ease = bezier(r)?;
    if (1e-6..1e4).contains(&dur) && (0.0..1e4).contains(&delay) {
        Ok(Motion::Curve { dur, delay, ease, proportional: r.u8()? & 1 != 0 })
    } else {
        Err(at)
    }
}
/// The two inner points of a cubic bezier, as CSS writes them: x stays in 0..1, or time would run backwards.
fn bezier(r: &mut Rd) -> R<[f32; 4]> {
    let at = r.at;
    let e = r.f4()?;
    if [e[0], e[2]].iter().all(|x| (0.0..=1.0).contains(x)) && [e[1], e[3]].iter().all(|y| y.abs() <= 10.0) {
        Ok(e)
    } else {
        Err(at)
    }
}
fn stops(r: &mut Rd) -> R<Arc<[(f32, u32)]>> {
    let n = r.u8()?;
    let mut v = Vec::with_capacity(n as usize);
    for _ in 0..n {
        v.push((r.f32()?, color(r)?))
    }
    Ok(v.into())
}
/// Rune asserts these ranges, and a panic ends the UI: refuse them here instead.
fn period(r: &mut Rd) -> R<f32> {
    let at = r.at;
    let v = r.f32()?;
    if v >= 1e-3 { Ok(v) } else { Err(at) }
}
fn unit(r: &mut Rd) -> R<f32> {
    let at = r.at;
    let v = r.f32()?;
    if (0.0..=1.0).contains(&v) { Ok(v) } else { Err(at) }
}
fn positive(r: &mut Rd) -> R<f32> {
    let at = r.at;
    let v = r.f32()?;
    if v >= 0.0 { Ok(v) } else { Err(at) }
}
fn look(r: &mut Rd) -> R<[f32; 4]> {
    let at = r.at;
    let l = r.f4()?;
    if l[1] >= 0.0 { Ok(l) } else { Err(at) }
}
/// ARIA names Rune knows; `El::role` wants `&'static str`.
const ROLES: &[&str] = &[
    "button",
    "link",
    "heading",
    "switch",
    "checkbox",
    "radio",
    "radiogroup",
    "tab",
    "tablist",
    "tabpanel",
    "list",
    "listitem",
    "listbox",
    "option",
    "menu",
    "menuitem",
    "slider",
    "progressbar",
    "textbox",
    "dialog",
    "alert",
    "status",
    "group",
    "img",
    "combobox",
    "toolbar",
    "search",
    "separator",
    "note",
    "none",
];

pub const MAX_DEPTH: usize = 128;

/// Reads one node, whose opening byte is next.
pub fn node(r: &mut Rd, depth: usize) -> R<Node> {
    let at = r.at;
    if depth > MAX_DEPTH {
        return Err(at);
    }
    let mut n = Node { kind: Kind::Box, text: Arc::from(""), id: 0, num: 0.0, props: Vec::new(), kids: Vec::new() };
    match r.u8()? {
        1 => n.kind = Kind::Row,
        2 => n.kind = Kind::Col,
        3 => n.kind = Kind::Box,
        4 => {
            n.kind = Kind::Text;
            n.text = r.str()?.into()
        }
        5 => {
            n.kind = Kind::Icon;
            n.id = r.u32()?;
            n.num = r.f32()?
        }
        6 => {
            n.kind = Kind::Image;
            n.id = r.u32()?
        }
        7 => {
            n.kind = Kind::Input;
            n.text = r.str()?.into()
        }
        8 => {
            n.kind = Kind::List;
            n.id = r.u32()?;
            n.num = r.f32()?
        }
        9 => {
            n.kind = Kind::Shape;
            n.id = r.u32()?
        }
        _ => return Err(at),
    }
    loop {
        let at = r.at;
        let op = r.u8()?;
        if op == END {
            // An editable field keeps its text, caret and undo in the bridge under its key.
            if n.kind == Kind::Input && n.key().is_none() {
                return Err(at);
            }
            // A list builds its rows from its store.
            if n.kind == Kind::List && !n.kids.is_empty() {
                return Err(at);
            }
            return Ok(n);
        }
        if op < 16 {
            r.at = at;
            n.kids.push(node(r, depth + 1)?);
            continue;
        }
        n.props.push(prop(r, op, at)?);
    }
}

fn prop(r: &mut Rd, op: u8, at: usize) -> R<Prop> {
    use Prop::*;
    Ok(match op {
        16 => W(r.f32()?),
        17 => H(r.f32()?),
        18 => WFull,
        19 => HFull,
        20 => Grow(r.f32()?),
        21 => Shrink,
        22 => MinW(r.f32()?),
        23 => MaxW(r.f32()?),
        24 => MinH(r.f32()?),
        25 => MaxH(r.f32()?),
        26 => Pad(r.f4()?),
        27 => Margin(r.f4()?),
        28 => Gap(r.f32()?),
        29 => Items(r.u8()?),
        30 => Justify(r.u8()?),
        31 => SelfAlign(r.u8()?),
        32 => Pin(r.u8()?, r.f4()?),
        33 => FlexWrap,
        34 => WFrac(r.f32()?),
        40 => Fill(color(r)?),
        41 => Border(r.f32()?, color(r)?),
        42 => Radius(r.f32()?),
        43 => Smooth,
        44 => Shadow(r.f4()?, color(r)?),
        45 => Gradient(color(r)?, color(r)?),
        46 => Opacity(r.f32()?),
        47 => Clip,
        48 => Material(r.u8()?),
        49 => BackdropBlur(r.f32()?),
        50 => Blur(r.f32()?),
        51 => Conic(r.f32()?, stops(r)?),
        52 => Spin(period(r)?),
        53 => Pulse(period(r)?, unit(r)?, unit(r)?),
        54 => Origin(r.f32()?, r.f32()?),
        55 => Rotate(r.f32()?),
        56 => Radial { at: [r.f32()?, r.f32()?], radius: [r.f32()?, r.f32()?], stops: stops(r)? },
        57 => InnerShadow(r.f4()?, color(r)?),
        58 => Scale(r.f32()?),
        59 => Offset(r.f32()?, r.f32()?),
        60 => {
            let (size, weight, line, tracking) = (r.f32()?, r.f32()?, r.f32()?, r.f32()?);
            let f = r.u8()?;
            Font { size, weight, line, tracking, mono: f & 1 != 0, italic: f & 2 != 0 }
        }
        61 => Color(color(r)?),
        62 => Truncate,
        63 => Wrap,
        64 => MaxLines(r.u32()?),
        65 => TextAlign(r.u8()?),
        66 => Selectable,
        70 => HoverFill(color(r)?),
        71 => PressFill(color(r)?),
        72 => HoverBorder(color(r)?),
        73 => PressScale(r.f32()?),
        74 => FocusRing(r.f32()?, r.f32()?, color(r)?),
        75 => Cursor(r.u8()?),
        80 => Key(r.str()?.into()),
        81 => {
            let s = r.str()?;
            Role(ROLES.iter().copied().find(|x| *x == s).ok_or(at)?)
        }
        82 => Label(r.str()?.into()),
        83 => Help(r.str()?.into()),
        84 => Checked(r.u8()? != 0),
        85 => Expanded(r.u8()? != 0),
        86 => Range([r.f32()?, r.f32()?, r.f32()?]),
        87 => Live,
        88 => Heading,
        90 => OnPress(r.u64()?),
        91 => OnSecondary(r.u64()?),
        92 => OnHover(r.u64()?),
        93 => OnDrag(r.u64()?),
        94 => OnSubmit(r.u64()?),
        95 => OnEdit(r.u64()?),
        96 => OnFocus(r.u64()?),
        97 => OnEscape(r.u64()?),
        98 => OnKey(r.u64()?, r.u8()? != 0),
        99 => OnDouble(r.u64()?),
        100 => OnStep(r.u64()?),
        101 => OnVisible(r.u64()?),
        110 => Disabled(r.u8()? != 0),
        111 => Focusable,
        112 => Scroll,
        113 => WindowDrag,
        114 => Hit,
        115 => Modal(r.u64()?),
        116 => Anchor { key: r.str()?.into(), side: r.u8()?, align: r.u8()?, gap: r.f32()? },
        117 => DefaultButton,
        118 => Autofocus,
        119 => NoTab,
        120 => KeepFocus,
        121 => StickyTop,
        122 => Inert,
        130 => Motion(spring(r)?),
        131 => {
            Transition { kind: r.u8()?, x: r.f32()?, y: r.f32()?, scale: r.f32()?, enter: spring(r)?, exit: spring(r)? }
        }
        132 => Instant,
        133 => Curve(curve(r)?),
        134 => {
            Transition { kind: r.u8()?, x: r.f32()?, y: r.f32()?, scale: r.f32()?, enter: curve(r)?, exit: curve(r)? }
        }
        135 => Swing { period: period(r)?, delay: positive(r)?, ease: bezier(r)?, from: look(r)?, to: look(r)? },
        140 => {
            let p = r.u8()?;
            let id = r.u32()?;
            let at = r.at;
            LiveBind(
                p,
                id,
                match r.u8()? {
                    0 => None,
                    1 => Some(spring(r)?),
                    2 => Some(curve(r)?),
                    _ => return Err(at),
                },
            )
        }
        150 => Placeholder(r.str()?.into(), color(r)?),
        151 => Secure,
        152 => SingleLine,
        153 => ReturnNewline,
        154 => Rev(r.u32()?),
        155 => MaxLen(r.u32()?),
        _ => return Err(at),
    })
}

/// Where a window goes. All numbers are points; `display` 0 = primary, 1 = under the pointer,
/// 2 and up = that entry of the `displays` list, counted from 2.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Place {
    /// `edge` 0 top 1 bottom, `align` 0 centre 1 start 2 end.
    Edge {
        edge: u8,
        margin: f32,
        align: u8,
        inset: f32,
    },
    /// Points from the display's top-left.
    At {
        x: f32,
        y: f32,
    },
    /// Beside the tray icon (popup windows), else the work area's top or bottom right.
    Tray {
        gap: f32,
    },
    Center,
    /// At the pointer, kept on its display: a menu drawn by the app.
    Pointer {
        dx: f32,
        dy: f32,
    },
}

#[derive(Debug)]
pub enum Cmd {
    Open {
        win: u32,
        kind: u8,
        title: String,
        size: (f32, f32),
        min: (f32, f32),
        flags: u32,
        place: Place,
        display: u8,
    },
    Tree {
        win: u32,
        serial: u32,
        instant: bool,
        root: Arc<Node>,
    },
    Show {
        win: u32,
        focus: bool,
    },
    Hide {
        win: u32,
    },
    Close {
        win: u32,
    },
    Move {
        win: u32,
        place: Place,
        display: u8,
    },
    Resize {
        win: u32,
        size: (f32, f32),
    },
    Input {
        win: u32,
        mode: u8,
    },
    Focus {
        win: u32,
        key: String,
    },
    ScrollTo {
        win: u32,
        key: String,
    },
    Title {
        win: u32,
        title: String,
    },
    RowsReset {
        list: u32,
        count: u32,
    },
    RowPut {
        list: u32,
        index: u32,
        key: Arc<str>,
        root: Arc<Node>,
    },
    IconDef {
        id: u32,
        svg: String,
    },
    Pixels {
        id: u32,
        w: u32,
        h: u32,
        rgba: Vec<u8>,
    },
    LiveText {
        id: u32,
        text: String,
    },
    LiveShape {
        id: u32,
        ops: Vec<u8>,
    },
    /// Drops what is kept under `from..=to` in one of the stores.
    Forget {
        what: u8,
        from: u32,
        to: u32,
    },
    Tray {
        w: u32,
        h: u32,
        rgba: Vec<u8>,
        template: bool,
        tooltip: String,
        menu: Vec<(u32, String, u8)>,
        primary_menu: bool,
    },
    TrayHighlight(bool),
    /// An ordinary chord held down, system-wide; an empty `chord` gives it back. The app's own hook does the rest.
    HoldShortcut {
        id: u32,
        chord: String,
        desktop_id: String,
        description: String,
    },
    ClipSet {
        text: String,
        secret: bool,
    },
    ClipGet {
        req: u32,
    },
    Displays {
        req: u32,
    },
    OpenUrl {
        url: String,
    },
    Notify {
        id: String,
        title: String,
        body: String,
        sound: bool,
    },
    Menu {
        win: u32,
        at: (f32, f32),
        items: Vec<(u32, String, u8)>,
    },
    Scheme(u8),
    Quit,
    Announce {
        win: u32,
        text: String,
    },
    Symbols,
    Test(Test),
}

/// Headless only; each answers with one event carrying `req`.
#[derive(Debug)]
pub enum Test {
    Step {
        req: u32,
        seconds: f32,
    },
    Press {
        req: u32,
        win: u32,
        key: String,
        button: u8,
    },
    Text {
        req: u32,
        win: u32,
        text: String,
    },
    KeyDown {
        req: u32,
        win: u32,
        key: String,
        mods: u8,
    },
    Wheel {
        req: u32,
        win: u32,
        key: String,
        dy: f32,
    },
    Hover {
        req: u32,
        win: u32,
        key: String,
    },
    Png {
        req: u32,
        win: u32,
        path: String,
    },
    Dump {
        req: u32,
        win: u32,
    },
    Drag {
        req: u32,
        win: u32,
        key: String,
        dx: f32,
        dy: f32,
    },
    Env {
        req: u32,
        dark: bool,
        scale: f32,
        reduced: bool,
    },
    TrayPress {
        req: u32,
        item: u32,
    },
    /// Which system's shortcuts the keys of `KeyDown` are; `None`: this one's.
    Keyboard {
        req: u32,
        of: Option<rune::KeyPlatform>,
    },
    /// Queues one event record as it stands: what no test can bring about, such as a log-out.
    Event {
        req: u32,
        record: Vec<u8>,
    },
}

fn place(r: &mut Rd) -> R<Place> {
    let at = r.at;
    let (k, a) = (r.u8()?, r.f4()?);
    Ok(match k {
        0 => Place::Edge { edge: a[0] as u8, margin: a[1], align: a[2] as u8, inset: a[3] },
        1 => Place::At { x: a[0], y: a[1] },
        2 => Place::Tray { gap: a[0] },
        3 => Place::Center,
        4 => Place::Pointer { dx: a[0], dy: a[1] },
        _ => return Err(at),
    })
}
fn items(r: &mut Rd) -> R<Vec<(u32, String, u8)>> {
    let n = r.u32()?;
    let mut v = Vec::new();
    for _ in 0..n {
        v.push((r.u32()?, r.str()?.into(), r.u8()?))
    }
    Ok(v)
}
fn rgba(r: &mut Rd) -> R<(u32, u32, Vec<u8>)> {
    let at = r.at;
    let (w, h) = (r.u32()?, r.u32()?);
    let b = r.bytes()?;
    if (w as u64) * (h as u64) * 4 != b.len() as u64 {
        return Err(at);
    }
    Ok((w, h, b.to_vec()))
}

pub fn batch(b: &[u8]) -> R<Vec<Cmd>> {
    let mut r = Rd::new(b);
    let r = &mut r;
    let mut out = Vec::new();
    while !r.done() {
        let at = r.at;
        out.push(match r.u8()? {
            1 => Cmd::Open {
                win: r.u32()?,
                kind: r.u8()?,
                title: r.str()?.into(),
                size: (r.f32()?, r.f32()?),
                min: (r.f32()?, r.f32()?),
                flags: r.u32()?,
                place: place(r)?,
                display: r.u8()?,
            },
            2 => Cmd::Tree { win: r.u32()?, serial: r.u32()?, instant: r.u8()? != 0, root: Arc::new(node(r, 0)?) },
            3 => Cmd::Show { win: r.u32()?, focus: r.u8()? != 0 },
            4 => Cmd::Hide { win: r.u32()? },
            5 => Cmd::Close { win: r.u32()? },
            6 => Cmd::Move { win: r.u32()?, place: place(r)?, display: r.u8()? },
            7 => Cmd::Resize { win: r.u32()?, size: (r.f32()?, r.f32()?) },
            8 => Cmd::Input { win: r.u32()?, mode: r.u8()? },
            9 => Cmd::Focus { win: r.u32()?, key: r.str()?.into() },
            10 => Cmd::ScrollTo { win: r.u32()?, key: r.str()?.into() },
            11 => Cmd::Title { win: r.u32()?, title: r.str()?.into() },
            20 => Cmd::RowsReset { list: r.u32()?, count: r.u32()? },
            21 => {
                let c =
                    Cmd::RowPut { list: r.u32()?, index: r.u32()?, key: r.str()?.into(), root: Arc::new(node(r, 0)?) };
                // Rows come and go with scrolling, so a field in one would lose its text.
                if matches!(&c, Cmd::RowPut { root, .. } if root.has_input()) {
                    return Err(at);
                }
                c
            }
            30 => Cmd::IconDef { id: r.u32()?, svg: r.str()?.into() },
            31 => {
                let id = r.u32()?;
                let (w, h, rgba) = rgba(r)?;
                Cmd::Pixels { id, w, h, rgba }
            }
            32 => Cmd::LiveText { id: r.u32()?, text: r.str()?.into() },
            33 => Cmd::LiveShape { id: r.u32()?, ops: r.bytes()?.to_vec() },
            34 => {
                let at = r.at;
                let what = r.u8()?;
                if what > 5 {
                    return Err(at);
                }
                Cmd::Forget { what, from: r.u32()?, to: r.u32()? }
            }
            40 => {
                let (w, h, rgba) = rgba(r)?;
                Cmd::Tray {
                    w,
                    h,
                    rgba,
                    template: r.u8()? != 0,
                    tooltip: r.str()?.into(),
                    menu: items(r)?,
                    primary_menu: r.u8()? != 0,
                }
            }
            41 => Cmd::TrayHighlight(r.u8()? != 0),
            42 => Cmd::HoldShortcut {
                id: r.u32()?,
                chord: r.str()?.into(),
                desktop_id: r.str()?.into(),
                description: r.str()?.into(),
            },
            50 => Cmd::ClipSet { text: r.str()?.into(), secret: r.u8()? != 0 },
            51 => Cmd::ClipGet { req: r.u32()? },
            52 => Cmd::Displays { req: r.u32()? },
            53 => Cmd::OpenUrl { url: r.str()?.into() },
            54 => {
                Cmd::Notify { id: r.str()?.into(), title: r.str()?.into(), body: r.str()?.into(), sound: r.u8()? != 0 }
            }
            55 => Cmd::Menu { win: r.u32()?, at: (r.f32()?, r.f32()?), items: items(r)? },
            56 => Cmd::Scheme(r.u8()?),
            57 => Cmd::Quit,
            58 => Cmd::Announce { win: r.u32()?, text: r.str()?.into() },
            59 => Cmd::Symbols,
            90 => Cmd::Test(Test::Step { req: r.u32()?, seconds: r.f32()? }),
            91 => Cmd::Test(Test::Press { req: r.u32()?, win: r.u32()?, key: r.str()?.into(), button: r.u8()? }),
            92 => Cmd::Test(Test::Text { req: r.u32()?, win: r.u32()?, text: r.str()?.into() }),
            93 => Cmd::Test(Test::KeyDown { req: r.u32()?, win: r.u32()?, key: r.str()?.into(), mods: r.u8()? }),
            94 => Cmd::Test(Test::Wheel { req: r.u32()?, win: r.u32()?, key: r.str()?.into(), dy: r.f32()? }),
            95 => Cmd::Test(Test::Hover { req: r.u32()?, win: r.u32()?, key: r.str()?.into() }),
            96 => Cmd::Test(Test::Png { req: r.u32()?, win: r.u32()?, path: r.str()?.into() }),
            97 => Cmd::Test(Test::Dump { req: r.u32()?, win: r.u32()? }),
            98 => {
                Cmd::Test(Test::Drag { req: r.u32()?, win: r.u32()?, key: r.str()?.into(), dx: r.f32()?, dy: r.f32()? })
            }
            99 => Cmd::Test(Test::Env { req: r.u32()?, dark: r.u8()? != 0, scale: r.f32()?, reduced: r.u8()? != 0 }),
            100 => Cmd::Test(Test::TrayPress { req: r.u32()?, item: r.u32()? }),
            101 => {
                let req = r.u32()?;
                let at = r.at;
                let record = r.bytes()?.to_vec();
                if record.len() < HEAD {
                    return Err(at);
                }
                Cmd::Test(Test::Event { req, record })
            }
            102 => {
                let req = r.u32()?;
                let at = r.at;
                let of = match r.u8()? {
                    0 => None,
                    1 => Some(rune::KeyPlatform::Windows),
                    2 => Some(rune::KeyPlatform::Mac),
                    3 => Some(rune::KeyPlatform::Linux),
                    _ => return Err(at),
                };
                Cmd::Test(Test::Keyboard { req, of })
            }
            _ => return Err(at),
        });
    }
    Ok(out)
}

/// Bytes before an event's own fields.
pub const HEAD: usize = 13;

/// 0 no, 1 yes, 2 not known yet, 3 an overlay through which nothing shows.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct Able {
    pub tray: u8,
    pub overlay: u8,
    pub position: u8,
    pub blur: u8,
}

/// Events back to the app. Frame: `u8 kind, u32 win, u64 token`, then the kind's own fields.
#[derive(Debug, Clone, PartialEq)]
pub enum Ev {
    Press {
        win: u32,
        token: u64,
        clicks: u32,
    },
    Secondary {
        win: u32,
        token: u64,
        x: f32,
        y: f32,
    },
    Hover {
        win: u32,
        token: u64,
        on: bool,
    },
    Drag {
        win: u32,
        token: u64,
        phase: u8,
        x: f32,
        y: f32,
        dx: f32,
        dy: f32,
        w: f32,
        h: f32,
    },
    Submit {
        win: u32,
        token: u64,
        text: String,
    },
    Edit {
        win: u32,
        token: u64,
        text: String,
    },
    Focus {
        win: u32,
        token: u64,
        on: bool,
    },
    Escape {
        win: u32,
        token: u64,
    },
    Key {
        win: u32,
        token: u64,
        name: String,
        mods: u8,
    },
    Step {
        win: u32,
        token: u64,
        by: i32,
    },
    Visible {
        win: u32,
        token: u64,
        from: u32,
        to: u32,
    },
    Dismiss {
        win: u32,
        token: u64,
    },
    /// `state`: 0 closed, 1 shown, 2 hidden, 3 got keys, 4 lost keys, 5 pressed outside.
    Window {
        win: u32,
        state: u8,
        note: String,
    },
    Geometry {
        win: u32,
        w: f32,
        h: f32,
        scale: f32,
        x: i32,
        y: i32,
    },
    /// What this system can do: `win` 0 for all of it, else for that overlay, once it has a surface.
    Able {
        win: u32,
        able: Able,
    },
    OverlayFailed {
        win: u32,
        why: String,
    },
    /// Where it is now: `display` an index into `displays`, `x`, `y` in points from that display's top left.
    Place {
        win: u32,
        display: u32,
        x: f32,
        y: f32,
        dragged: bool,
    },
    TrayActivate {
        rect: [i32; 4],
    },
    MenuItem {
        win: u32,
        id: u32,
    },
    TrayHost {
        shown: bool,
    },
    TrayFailed {
        why: String,
    },
    Shortcut {
        id: u32,
        down: bool,
    },
    ShortcutFailed {
        id: u32,
        why: String,
    },
    Clipboard {
        req: u32,
        text: Option<String>,
    },
    Displays {
        req: u32,
        json: String,
    },
    Theme {
        dark: bool,
        reduced: bool,
    },
    OpenUrl {
        url: String,
    },
    Notification {
        id: String,
    },
    #[cfg_attr(not(target_os = "macos"), allow(dead_code))]
    QuitRequested {
        session: bool,
    },
    Reopened {
        visible: bool,
    },
    Test {
        req: u32,
        ok: bool,
        text: String,
    },
    Refused {
        at: u32,
        why: String,
    },
}
impl Ev {
    pub fn write(&self, o: &mut Vec<u8>) {
        fn head(o: &mut Vec<u8>, k: u8, w: u32, t: u64) {
            o.push(k);
            o.extend(w.to_le_bytes());
            o.extend(t.to_le_bytes())
        }
        fn s(o: &mut Vec<u8>, t: &str) {
            o.extend((t.len() as u32).to_le_bytes());
            o.extend(t.as_bytes())
        }
        fn f(o: &mut Vec<u8>, v: &[f32]) {
            for x in v {
                o.extend(x.to_le_bytes())
            }
        }
        fn i(o: &mut Vec<u8>, v: &[i32]) {
            for x in v {
                o.extend(x.to_le_bytes())
            }
        }
        match self {
            Ev::Press { win, token, clicks } => {
                head(o, 1, *win, *token);
                i(o, &[*clicks as i32])
            }
            Ev::Secondary { win, token, x, y } => {
                head(o, 2, *win, *token);
                f(o, &[*x, *y])
            }
            Ev::Hover { win, token, on } => {
                head(o, 3, *win, *token);
                o.push(*on as u8)
            }
            Ev::Drag { win, token, phase, x, y, dx, dy, w, h } => {
                head(o, 4, *win, *token);
                o.push(*phase);
                f(o, &[*x, *y, *dx, *dy, *w, *h])
            }
            Ev::Submit { win, token, text } => {
                head(o, 5, *win, *token);
                s(o, text)
            }
            Ev::Edit { win, token, text } => {
                head(o, 6, *win, *token);
                s(o, text)
            }
            Ev::Focus { win, token, on } => {
                head(o, 7, *win, *token);
                o.push(*on as u8)
            }
            Ev::Escape { win, token } => head(o, 8, *win, *token),
            Ev::Key { win, token, name, mods } => {
                head(o, 9, *win, *token);
                o.push(*mods);
                s(o, name)
            }
            Ev::Step { win, token, by } => {
                head(o, 10, *win, *token);
                i(o, &[*by])
            }
            Ev::Visible { win, token, from, to } => {
                head(o, 11, *win, *token);
                i(o, &[*from as i32, *to as i32])
            }
            Ev::Dismiss { win, token } => head(o, 12, *win, *token),
            Ev::Window { win, state, note } => {
                head(o, 20, *win, 0);
                o.push(*state);
                s(o, note)
            }
            Ev::Geometry { win, w, h, scale, x, y } => {
                head(o, 21, *win, 0);
                f(o, &[*w, *h, *scale]);
                i(o, &[*x, *y])
            }
            Ev::Able { win, able: a } => {
                head(o, 22, *win, 0);
                o.extend([a.tray, a.overlay, a.position, a.blur])
            }
            Ev::OverlayFailed { win, why } => {
                head(o, 23, *win, 0);
                s(o, why)
            }
            Ev::Place { win, display, x, y, dragged } => {
                head(o, 24, *win, 0);
                i(o, &[*display as i32]);
                f(o, &[*x, *y]);
                o.push(*dragged as u8)
            }
            Ev::TrayActivate { rect } => {
                head(o, 30, 0, 0);
                i(o, rect)
            }
            Ev::MenuItem { win, id } => head(o, 31, *win, *id as u64),
            Ev::TrayHost { shown } => {
                head(o, 32, 0, 0);
                o.push(*shown as u8)
            }
            Ev::Shortcut { id, down } => {
                head(o, 34, *id, 0);
                o.push(*down as u8)
            }
            Ev::ShortcutFailed { id, why } => {
                head(o, 35, *id, 0);
                s(o, why)
            }
            Ev::TrayFailed { why } => {
                head(o, 33, 0, 0);
                s(o, why)
            }
            Ev::Clipboard { req, text } => {
                head(o, 40, 0, *req as u64);
                o.push(text.is_some() as u8);
                s(o, text.as_deref().unwrap_or(""))
            }
            Ev::Displays { req, json } => {
                head(o, 41, 0, *req as u64);
                s(o, json)
            }
            Ev::Theme { dark, reduced } => {
                head(o, 42, 0, 0);
                o.push(*dark as u8);
                o.push(*reduced as u8)
            }
            Ev::OpenUrl { url } => {
                head(o, 43, 0, 0);
                s(o, url)
            }
            Ev::Notification { id } => {
                head(o, 44, 0, 0);
                s(o, id)
            }
            Ev::QuitRequested { session } => {
                head(o, 45, 0, 0);
                o.push(*session as u8)
            }
            Ev::Reopened { visible } => {
                head(o, 46, 0, 0);
                o.push(*visible as u8)
            }
            Ev::Test { req, ok, text } => {
                head(o, 90, 0, *req as u64);
                o.push(*ok as u8);
                s(o, text)
            }
            Ev::Refused { at, why } => {
                head(o, 91, 0, *at as u64);
                s(o, why)
            }
        }
    }
}

#[cfg(test)]
pub mod tests;
