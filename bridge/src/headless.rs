//! The same windows and trees without a screen, on a clock the test moves. The desktop is one
//! display of 1440 x 900 points at scale 2 with a 40 point panel at the bottom.
use crate::live::{flag, no_symbols, no_window, stores};
use crate::place::{self, Area, Ask};
use crate::view::{Mover, Spot, Win, left_over, view};
use crate::wire::{Able, Cmd, Ev, Options, Place, Test};
use crate::{lock, push, push_record, wait_cmds};
use rune::render::{Gpu, OFFSCREEN_FORMAT, Offscreen, Renderer};
use rune::*;
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

const FRAME: f64 = 1.0 / 60.0;
/// Where the pointer and the tray icon are, in pixels.
const ICON: [i32; 4] = [2600, 1740, 48, 48];
const ABLE: Able = Able { tray: 1, overlay: 1, position: 1, blur: 0 };

fn desktop() -> Area {
    let at = [0.0, 0.0, 2880.0, 1800.0];
    Area { id: None, at, unit: 2.0, work: [0.0, 0.0, 1440.0, 860.0], scale: 2.0, primary: true }
}

struct Page {
    rt: Runtime<Win>,
    size: (f32, f32),
}

/// Overlays that were dragged, for the desktop to move.
type Moves = Arc<Mutex<Vec<(u32, Spot)>>>;

struct Desk {
    pages: BTreeMap<u32, Page>,
    env: Env,
    /// What the shortcuts of a field read and write as well.
    clip: clipboard::MemoryClipboard,
    /// Whose shortcuts the fields know.
    keyboard: KeyPlatform,
    menu: Option<u32>,
    tray: bool,
    gpu: Option<(Gpu, Renderer)>,
    fonts: (String, String),
    moves: Moves,
}

type Answer = Result<String, String>;

pub fn run(o: Options) -> Result<(), String> {
    place::set_areas(vec![desktop()]);
    push(Ev::Able { win: 0, able: ABLE });
    let mut d = Desk {
        pages: BTreeMap::new(),
        env: Env::new(false, 2.0),
        clip: clipboard::memory(),
        keyboard: KeyPlatform::current(),
        menu: None,
        tray: false,
        gpu: None,
        fonts: (o.sans, o.mono),
        moves: Arc::default(),
    };
    loop {
        for c in wait_cmds() {
            if matches!(c, Cmd::Quit) {
                return Ok(());
            }
            d.apply(c)
        }
        for p in d.pages.values_mut() {
            p.rt.frame(0.0);
        }
        d.follow_drags();
    }
}

fn state(win: u32, state: u8) {
    push(Ev::Window { win, state, note: String::new() })
}

fn origin(place: Place, display: u8, size: (f32, f32)) -> (f32, f32) {
    let all = [desktop()];
    let ask = Ask {
        all: &all,
        place,
        display,
        size,
        pointer: Some(0),
        icon: Some(ICON),
        follow: false,
        from_work_area: false,
    };
    place::corner_on(&all[0], place::resolve(ask).at, size, (ICON[0] as f32 / 2.0, ICON[1] as f32 / 2.0))
}

fn put(p: &mut Page, at: (f32, f32)) {
    p.rt.set_window_origin(at);
    p.rt.update(move |w, _| w.moved_to(at, None));
}

impl Desk {
    fn with(&mut self, win: u32, f: impl FnOnce(&mut Page)) {
        match self.pages.get_mut(&win) {
            None => no_window(win),
            Some(p) => {
                f(p);
                p.rt.frame(0.0);
            }
        }
    }

    fn open(&mut self, win: u32, overlay: bool, size: (f32, f32), at: (f32, f32)) {
        let mut state = Win::new(win);
        if overlay {
            let moves = self.moves.clone();
            let mover: Mover = Arc::new(move |win, to, _| lock(&moves).push((win, to)));
            state.mover = Some(mover);
        }
        let mut rt = Runtime::new(state, view, size, self.env);
        rt.set_key_platform(self.keyboard);
        rt.use_clipboard(&self.clip);
        rt.on_key = Some(left_over);
        let (sans, mono) = self.fonts.clone();
        if !sans.is_empty() || !mono.is_empty() {
            rt.update(move |_, tx| tx.set_font_families(sans, mono))
        }
        let scale = self.env.scale;
        rt.update(move |w, _| {
            w.moved(|s| (s.size, s.scale) = (size, scale));
            w.moved_to(at, None)
        });
        rt.set_window_origin(at);
        rt.frame(0.0);
        self.pages.insert(win, Page { rt, size });
        if overlay {
            push(Ev::Able { win, able: ABLE })
        }
    }

    fn apply(&mut self, cmd: Cmd) {
        match cmd {
            Cmd::Open { win, .. } if self.pages.contains_key(&win) => {
                push(Ev::Refused { at: win, why: format!("window {win} is open") })
            }
            Cmd::Open { win, kind, size, flags, place, display, .. } => {
                self.open(win, kind != 0, size, origin(place, display, size));
                if flags & flag::HIDDEN == 0 {
                    state(win, 1)
                }
            }
            Cmd::Tree { win, serial, instant, root } => {
                self.with(win, |p| p.rt.update(|w, tx| w.set_tree(serial, instant, root, tx)))
            }
            Cmd::Show { win, focus } if self.pages.contains_key(&win) => {
                state(win, 1);
                if focus {
                    state(win, 3)
                }
            }
            Cmd::Hide { win } if self.pages.contains_key(&win) => state(win, 2),
            Cmd::Close { win } if self.pages.remove(&win).is_some() => state(win, 0),
            Cmd::Show { win, .. } | Cmd::Hide { win } | Cmd::Close { win } => self.with(win, |_| {}),
            Cmd::Move { win, place, display } => self.with(win, |p| put(p, origin(place, display, p.size))),
            Cmd::Resize { win, size } => {
                let scale = self.env.scale;
                self.with(win, |p| {
                    p.size = size;
                    p.rt.set_viewport(size, scale);
                    p.rt.update(move |w, _| w.moved(|s| (s.size, s.scale) = (size, scale)))
                })
            }
            Cmd::Focus { win, key } => self.with(win, |p| p.rt.update(|_, tx| tx.focus_when_shown(key, false))),
            Cmd::ScrollTo { win, key } => self.with(win, |p| p.rt.update(|_, tx| tx.scroll_into_view(key))),
            Cmd::Input { win, .. } | Cmd::Title { win, .. } | Cmd::Announce { win, .. } => self.with(win, |_| {}),
            Cmd::ClipSet { text, .. } => self.clip.set_text(&text),
            Cmd::ClipGet { req } => {
                push(Ev::Clipboard { req, text: self.clip.text().map(|t| t.to_string()).filter(|t| !t.is_empty()) })
            }
            Cmd::Displays { req } => push(Ev::Displays { req, json: DISPLAYS.into() }),
            Cmd::Tray { .. } => self.tray = true,
            Cmd::Menu { win, .. } => self.menu = Some(win),
            Cmd::Symbols => no_symbols(),
            Cmd::Test(t) => self.test(t),
            Cmd::RowsReset { .. } | Cmd::RowPut { .. } => {
                stores(cmd);
                for p in self.pages.values_mut() {
                    p.rt.update(|_, _| {})
                }
            }
            other => stores(other),
        }
    }

    fn follow_drags(&mut self) {
        for (win, to) in std::mem::take(&mut *lock(&self.moves)) {
            if let Some(p) = self.pages.get_mut(&win) {
                put(p, to.at)
            }
        }
    }

    fn test(&mut self, t: Test) {
        let (req, answer) = match t {
            Test::Step { req, seconds } => {
                let frames = (seconds.clamp(0.0, 600.0) * 60.0).ceil() as u32;
                for p in self.pages.values_mut() {
                    for _ in 0..frames {
                        p.rt.frame(FRAME);
                    }
                }
                (req, Ok(String::new()))
            }
            Test::Press { req, win, key, button } => (req, self.at(win, &key, |rt, x, y| press(rt, x, y, button))),
            Test::Hover { req, win, key } => (req, self.at(win, &key, |rt, x, y| rt.pointer_move(x, y))),
            Test::Drag { req, win, key, dx, dy } => (req, self.at(win, &key, |rt, x, y| drag(rt, x, y, dx, dy))),
            Test::Wheel { req, win, key, dy } => (req, self.at(win, &key, |rt, x, y| rt.wheel(x, y, dy))),
            Test::Text { req, win, text } => (req, self.type_text(win, &text)),
            Test::KeyDown { req, win, key, mods } => (req, self.key(win, &key, mods)),
            Test::Dump { req, win } => (req, self.page(win).map(|p| p.rt.accessibility_json().to_string())),
            Test::Env { req, dark, scale, reduced } => {
                self.env = Env::new(dark, scale);
                for p in self.pages.values_mut() {
                    p.rt.set_viewport(p.size, scale);
                    p.rt.set_system_dark(dark);
                    p.rt.set_system_reduced_motion(reduced);
                    p.rt.update(move |w, _| w.moved(|s| s.scale = scale));
                    p.rt.frame(0.0);
                }
                (req, Ok(String::new()))
            }
            Test::TrayPress { req, item } => {
                match (item, self.menu.take()) {
                    (0, None) if self.tray => push(Ev::TrayActivate { rect: ICON }),
                    (id, menu) => push(Ev::MenuItem { win: menu.unwrap_or(0), id }),
                }
                (req, Ok(String::new()))
            }
            Test::Png { req, win, path } => {
                let written = self.png(win).and_then(|b| std::fs::write(&path, b).map_err(|e| e.to_string()));
                (req, written.map(|_| path))
            }
            Test::Keyboard { req, of } => {
                self.keyboard = of.unwrap_or(KeyPlatform::current());
                for p in self.pages.values_mut() {
                    p.rt.set_key_platform(self.keyboard)
                }
                (req, Ok(String::new()))
            }
            Test::Event { req, record } => {
                push_record(record);
                (req, Ok(String::new()))
            }
        };
        self.follow_drags();
        push(Ev::Test { req, ok: answer.is_ok(), text: answer.unwrap_or_else(|e| e) })
    }

    fn page(&mut self, win: u32) -> Result<&mut Page, String> {
        self.pages.get_mut(&win).ok_or(format!("no window {win}"))
    }

    /// Does something at the middle of the node with this key.
    fn at(&mut self, win: u32, key: &str, f: impl FnOnce(&mut Runtime<Win>, f32, f32)) -> Answer {
        let p = self.page(win)?;
        let (x, y) = p.rt.find(key).ok_or_else(|| format!("nothing keyed {key:?}"))?;
        f(&mut p.rt, x, y);
        p.rt.frame(FRAME);
        Ok(String::new())
    }

    fn type_text(&mut self, win: u32, text: &str) -> Answer {
        let p = self.page(win)?;
        for ch in text.chars() {
            p.rt.key(KeyEvent { key: Key::Text(ch.into()), mods: Mods::NONE });
            p.rt.frame(0.0);
        }
        Ok(String::new())
    }

    fn key(&mut self, win: u32, key: &str, m: u8) -> Answer {
        let on = self.keyboard;
        let p = self.page(win)?;
        let key = parse_key(key).ok_or(format!("no key {key:?}"))?;
        p.rt.key(pressed(key, m, on));
        p.rt.frame(FRAME);
        // What is pasted comes in the frame after.
        p.rt.frame(0.0);
        Ok(String::new())
    }

    fn png(&mut self, win: u32) -> Result<Vec<u8>, String> {
        let p = self.pages.get_mut(&win).ok_or(format!("no window {win}"))?;
        if self.gpu.is_none() {
            let gpu = crate::guard(None, || Some(Gpu::headless())).ok_or("no graphics driver to draw with")?;
            let r = Renderer::new(&gpu.device, OFFSCREEN_FORMAT);
            self.gpu = Some((gpu, r))
        }
        let (gpu, r) = self.gpu.as_mut().ok_or("no graphics")?;
        let px = |v: f32| (v * self.env.scale).round() as u32;
        let (w, h) = (px(p.size.0), px(p.size.1));
        let t = Offscreen::new(&gpu.device, w, h);
        r.render_runtime_to_offscreen(&gpu.device, &gpu.queue, &t, &mut p.rt);
        encode_png_rgba8(w, h, &t.read(&gpu.device)).map_err(|e| format!("{e:?}"))
    }
}

const DISPLAYS: &str =
    r#"[{"name":"Virtual","x":0,"y":0,"w":2880,"h":1800,"scale":2,"primary":true,"work":[0,0,2880,1720]}]"#;

fn press(rt: &mut Runtime<Win>, x: f32, y: f32, button: u8) {
    rt.pointer_move(x, y);
    if button == 1 {
        rt.secondary_down(x, y);
        rt.secondary_up(x, y);
        return;
    }
    rt.pointer_down(x, y);
    rt.frame(0.0);
    rt.pointer_up(x, y);
}

fn drag(rt: &mut Runtime<Win>, x: f32, y: f32, dx: f32, dy: f32) {
    const STEPS: u8 = 8;
    rt.pointer_move(x, y);
    rt.pointer_down(x, y);
    for i in 1..=STEPS {
        let f = f32::from(i) / f32::from(STEPS);
        rt.pointer_move(x + dx * f, y + dy * f);
        rt.frame(FRAME);
    }
    rt.pointer_up(x + dx, y + dy);
}

/// `key` with the keys of `held` down, in the words a window of the system `on` has for it.
pub fn pressed(key: Key, held: u8, on: KeyPlatform) -> KeyEvent {
    const HERE: KeyPlatform = KeyPlatform::current();
    let is = |bits: u8| held & bits != 0;
    // Command and the Windows key are one key by two names.
    let (shift, ctrl, alt, logo) = (is(1), is(2), is(4), is(8 | 16));
    let mac = on == KeyPlatform::Mac;
    // Rune takes `cmd` for this system's key. Of another system it understands `cmd` alone for the
    // Command key, and `logo` beside Ctrl.
    let mods = if mac {
        Mods { shift, ctrl, alt, cmd: logo, logo: logo && (HERE == KeyPlatform::Mac || ctrl) }
    } else {
        Mods { shift, ctrl, alt, cmd: ctrl && HERE != KeyPlatform::Mac, logo }
    };
    let command = if mac { logo } else { ctrl && !(alt && on == KeyPlatform::Windows) };
    let key = match key {
        Key::Text(t) if command && t != " " => {
            Key::Command(t.chars().next().expect("one character").to_ascii_lowercase())
        }
        other => other,
    };
    KeyEvent { key, mods }
}

pub fn parse_key(s: &str) -> Option<Key> {
    Some(match s {
        "Enter" => Key::Enter,
        "Escape" => Key::Escape,
        "Tab" => Key::Tab,
        "Backspace" => Key::Backspace,
        "Delete" => Key::Delete,
        "Left" => Key::Left,
        "Right" => Key::Right,
        "Up" => Key::Up,
        "Down" => Key::Down,
        "Home" => Key::Home,
        "End" => Key::End,
        "Insert" => Key::Insert,
        "PageUp" => Key::PageUp,
        "PageDown" => Key::PageDown,
        _ if s.starts_with('F') && s.len() > 1 => Key::Function(s[1..].parse().ok()?),
        _ if s.chars().count() == 1 => Key::Text(s.into()),
        _ => return None,
    })
}
