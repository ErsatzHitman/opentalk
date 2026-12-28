//! Where windows go and where they are. Rune places a window on one display, in points from that
//! display's top left; the desktop as a whole counts in units of its own (pixels on Windows and
//! X11, points on macOS and Wayland). Only this file turns one into the other.
use crate::{lock, wire::Place};
use rune::{Align, Display, DisplayId, DisplayTarget, OverlayPlacement, ScreenEdge};
use std::sync::Mutex;

/// One display.
#[derive(Debug, Clone, PartialEq)]
pub struct Area {
    pub id: Option<DisplayId>,
    /// Left, top, width, height in the desktop's units.
    pub at: [f32; 4],
    /// Desktop units to a point.
    pub unit: f32,
    /// What panels, Dock and menu bar leave free: left, top, width, height in points from the
    /// display's top left.
    pub work: [f32; 4],
    pub scale: f32,
    pub primary: bool,
}

impl Area {
    fn size(&self) -> (f32, f32) {
        (self.at[2] / self.unit, self.at[3] / self.unit)
    }

    fn holds(&self, x: f32, y: f32) -> bool {
        let [l, t, w, h] = self.at;
        x >= l && x < l + w && y >= t && y < t + h
    }
}

/// The displays as last seen, in the order of the `displays` list.
static AREAS: Mutex<Vec<Area>> = Mutex::new(Vec::new());

pub fn areas() -> Vec<Area> {
    lock(&AREAS).clone()
}

pub fn set_areas(all: Vec<Area>) {
    *lock(&AREAS) = all
}

/// A display counts the desktop in points where the system does, else in its own pixels.
pub fn in_points() -> bool {
    cfg!(target_os = "macos") || crate::system::on_wayland()
}

pub fn area(d: &Display) -> Area {
    let scale = if d.scale > 0.0 { d.scale as f32 } else { 1.0 };
    let ((x, y), (w, h)) = d.work_area();
    let points = |v: i32, from: i32| (v - from) as f32 / scale;
    Area {
        id: d.id.clone(),
        at: d.native_bounds().map(|v| v as f32),
        unit: if in_points() { 1.0 } else { scale },
        work: [points(x, d.position.0), points(y, d.position.1), w as f32 / scale, h as f32 / scale],
        scale,
        primary: d.primary,
    }
}

pub fn displays_json(all: &[Display]) -> String {
    let one = |d: &Display| {
        let ((x, y), (w, h)) = d.work_area();
        let mut name = String::new();
        for c in d.name.as_deref().unwrap_or("").chars() {
            match c {
                '"' | '\\' => name.extend(['\\', c]),
                c if c < ' ' => name.push(' '),
                c => name.push(c),
            }
        }
        let ((l, t), (dw, dh)) = (d.position, d.size);
        format!(
            r#"{{"name":"{name}","x":{l},"y":{t},"w":{dw},"h":{dh},"scale":{},"primary":{},"work":[{x},{y},{w},{h}]}}"#,
            d.scale, d.primary
        )
    };
    format!("[{}]", all.iter().map(one).collect::<Vec<_>>().join(","))
}

/// The display a `display` byte means: 0 primary, 1 under the pointer, 2 and up by number.
fn pick(all: &[Area], display: u8, pointer: Option<usize>) -> Option<&Area> {
    let wanted = match display {
        0 => None,
        1 => pointer,
        n => Some(n as usize - 2),
    };
    wanted.and_then(|i| all.get(i)).or(all.iter().find(|a| a.primary)).or(all.first())
}

/// What a window is told, and which display was meant.
pub struct Target {
    pub display: DisplayTarget,
    pub at: OverlayPlacement,
}

/// `follow`: Rune itself moves the overlay to the pointer's display, so it must not be tied to one.
/// `from_work_area`: Rune measures edges from what the panels leave free (Windows).
/// `icon`: the tray icon in desktop pixels.
pub struct Ask<'a> {
    pub all: &'a [Area],
    pub place: Place,
    pub display: u8,
    pub size: (f32, f32),
    pub pointer: Option<usize>,
    pub icon: Option<[i32; 4]>,
    pub follow: bool,
    pub from_work_area: bool,
}

pub fn resolve(q: Ask) -> Target {
    let on = pick(q.all, q.display, q.pointer);
    let named = |a: Option<&Area>| match a.and_then(|a| a.id.clone()) {
        _ if q.follow || (q.display == 1 && q.pointer.is_none()) => DisplayTarget::UnderPointer,
        Some(id) => DisplayTarget::Id(id),
        None => DisplayTarget::Primary,
    };
    let rect = |[x, y, width, height]: [f32; 4]| OverlayPlacement::Rect { x, y, width, height };
    let corner = |gap| OverlayPlacement::Edge { edge: ScreenEdge::Top, margin: gap, align: Align::End, inset: gap };
    match q.place {
        Place::At { x, y } => Target { display: named(on), at: rect([x, y, q.size.0, q.size.1]) },
        Place::Pointer { dx, dy } => {
            Target { display: DisplayTarget::UnderPointer, at: OverlayPlacement::AtPointer { offset: (dx, dy) } }
        }
        Place::Center => {
            let (w, h) = on.map_or((1280.0, 720.0), Area::size);
            let at = rect([(w - q.size.0) / 2.0, (h - q.size.1) / 2.0, q.size.0, q.size.1]);
            Target { display: named(on), at }
        }
        Place::Edge { edge, margin, align, inset } => {
            let panels = if q.from_work_area { 0.0 } else { on.map_or(0.0, |a| taken(a, edge)) };
            let edge = if edge == 0 { ScreenEdge::Top } else { ScreenEdge::Bottom };
            let align = match align {
                1 => Align::Start,
                2 => Align::End,
                _ => Align::Center,
            };
            Target { display: named(on), at: OverlayPlacement::Edge { edge, margin: margin + panels, align, inset } }
        }
        Place::Tray { gap } => {
            let icon = q.icon.and_then(|i| Some((q.all.iter().find(|a| a.holds_pixel(i[0], i[1]))?, i)));
            let a = icon.map(|(a, _)| a).or(pick(q.all, 0, None));
            let Some(a) = a else { return Target { display: DisplayTarget::Primary, at: corner(gap) } };
            let display = a.id.clone().map_or(DisplayTarget::Primary, DisplayTarget::Id);
            Target { display, at: rect(by_tray(a, icon.map(|(a, i)| a.icon(i)), q.size, gap)) }
        }
    }
}

/// What a panel, the Dock or the menu bar takes of an edge. 0 top, else bottom.
fn taken(a: &Area, edge: u8) -> f32 {
    if edge == 0 { a.work[1].max(0.0) } else { (a.size().1 - a.work[1] - a.work[3]).max(0.0) }
}

impl Area {
    /// The tray gives pixels on every system.
    fn holds_pixel(&self, x: i32, y: i32) -> bool {
        let k = self.unit / self.scale;
        self.holds(x as f32 * k, y as f32 * k)
    }

    /// A rectangle in desktop pixels as points on this display.
    fn icon(&self, [x, y, w, h]: [i32; 4]) -> [f32; 4] {
        let s = self.scale;
        let k = s / self.unit;
        [(x as f32 - self.at[0] * k) / s, (y as f32 - self.at[1] * k) / s, w as f32 / s, h as f32 / s]
    }
}

/// Where a popup goes beside the tray icon: centred on it, inside the work area, and shorter where
/// the screen is too small.
fn by_tray(a: &Area, icon: Option<[f32; 4]>, size: (f32, f32), gap: f32) -> [f32; 4] {
    let [wx, wy, ww, wh] = a.work;
    let (w, h) = (size.0.min(ww), size.1.min(wh - 2.0 * gap));
    let (x, y) = match icon {
        Some([x, y, iw, ih]) => {
            let below = y + ih / 2.0 <= a.size().1 / 2.0;
            (x + iw / 2.0 - w / 2.0, if below { (y + ih).max(wy) + gap } else { y.min(wy + wh) - gap - h })
        }
        // Linux never says where the icon is: the corner on the panel's side.
        None => (wx + ww, if wy > 0.0 { wy } else { wy + wh }),
    };
    let within =
        |v: f32, from: f32, room: f32, len: f32| v.clamp(from + gap, (from + room - len - gap).max(from + gap));
    [within(x, wx, ww, w), within(y, wy, wh, h), w, h]
}

/// The top left corner a placement comes down to on `a`, in points from its top left.
pub fn corner_on(a: &Area, at: OverlayPlacement, size: (f32, f32), pointer: (f32, f32)) -> (f32, f32) {
    let (w, h) = a.size();
    match at {
        OverlayPlacement::Rect { x, y, .. } => (x, y),
        OverlayPlacement::Edge { edge, margin, align, inset } => {
            let x = match align {
                Align::Start => inset,
                Align::End => w - size.0 - inset,
                _ => (w - size.0) / 2.0,
            };
            (x, if edge == ScreenEdge::Top { margin } else { h - size.1 - margin })
        }
        OverlayPlacement::AtPointer { offset: (dx, dy) } => {
            ((pointer.0 + dx).min(w - size.0).max(0.0), (pointer.1 + dy).min(h - size.1).max(0.0))
        }
        _ => (0.0, 0.0),
    }
}

/// Where an overlay will be, for the one case in which nobody says it afterwards. In desktop units;
/// `None` where only the window system knows the pointer.
pub fn foreseen(q: Ask) -> Option<(f32, f32)> {
    let (all, size, a) = (q.all, q.size, pick(q.all, q.display, q.pointer)?);
    let t = resolve(q);
    let a = match &t.display {
        DisplayTarget::Id(id) => all.iter().find(|a| a.id.as_ref() == Some(id)).unwrap_or(a),
        _ => a,
    };
    if matches!(t.at, OverlayPlacement::AtPointer { .. }) {
        return None;
    }
    let (x, y) = corner_on(a, t.at, size, (0.0, 0.0));
    Some((a.at[0] + x * a.unit, a.at[1] + y * a.unit))
}

/// The corner of the display a `display` byte means, in desktop units; of the primary one where
/// only the window system knows the pointer.
pub fn corner_of(all: &[Area], display: u8) -> (f32, f32) {
    pick(all, display, None).map_or((0.0, 0.0), |a| (a.at[0], a.at[1]))
}

/// The display a window is on, by its middle, and its corner in points from that display's top
/// left. `x`, `y` in desktop units.
pub fn whereabouts(all: &[Area], x: f32, y: f32, size: (f32, f32)) -> Option<(usize, f32, f32)> {
    let far = |a: &Area| {
        let (mx, my) = (x + size.0 * a.unit / 2.0, y + size.1 * a.unit / 2.0);
        let off = |v: f32, from: f32, len: f32| (from - v).max(v - from - len).max(0.0);
        off(mx, a.at[0], a.at[2]) + off(my, a.at[1], a.at[3])
    };
    let (i, a) = all.iter().enumerate().min_by(|a, b| far(a.1).total_cmp(&far(b.1)))?;
    Some((i, (x - a.at[0]) / a.unit, (y - a.at[1]) / a.unit))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn display(at: [f32; 4], work: [f32; 4], scale: f32, primary: bool) -> Area {
        Area { id: None, at, unit: scale, work, scale, primary }
    }

    fn ask(
        all: &[Area],
        place: Place,
        display: u8,
        pointer: Option<usize>,
        icon: Option<[i32; 4]>,
    ) -> OverlayPlacement {
        let size = (380.0, 600.0);
        resolve(Ask { all, place, display, size, pointer, icon, follow: false, from_work_area: false }).at
    }

    fn rect(at: OverlayPlacement) -> [f32; 4] {
        let OverlayPlacement::Rect { x, y, width, height } = at else { panic!("{at:?}") };
        [x, y, width, height]
    }

    #[test]
    fn popup_sits_by_the_icon_and_inside_the_work_area() {
        let taskbar = [display([0.0, 0.0, 2880.0, 1800.0], [0.0, 0.0, 1440.0, 860.0], 2.0, true)];
        let menu_bar = [display([0.0, 0.0, 2880.0, 1800.0], [0.0, 25.0, 1440.0, 875.0], 2.0, true)];
        let small = [display([0.0, 0.0, 800.0, 500.0], [0.0, 0.0, 800.0, 460.0], 1.0, true)];
        let by = |all: &[Area], icon, gap| rect(ask(all, Place::Tray { gap }, 0, None, icon));
        // Above a taskbar at the bottom, centred on the icon; near the side: held inside.
        assert_eq!(by(&taskbar, Some([2000, 1740, 48, 48]), 12.0), [822.0, 248.0, 380.0, 600.0]);
        assert_eq!(by(&taskbar, Some([2820, 1740, 48, 48]), 12.0)[0], 1048.0);
        // Below a menu bar.
        assert_eq!(by(&menu_bar, Some([2000, 0, 48, 48]), 8.0)[1], 33.0);
        // No icon rect: the panel's corner. A screen too small: shorter, never outside.
        assert_eq!(by(&menu_bar, None, 8.0)[..2], [1052.0, 33.0]);
        assert_eq!(by(&small, None, 12.0), [408.0, 12.0, 380.0, 436.0]);
    }

    #[test]
    fn an_edge_leaves_out_the_panels_of_the_display_under_the_pointer() {
        let all = [
            display([0.0, 0.0, 1920.0, 1080.0], [0.0, 0.0, 1920.0, 1040.0], 1.0, true),
            display([1920.0, 0.0, 3840.0, 2160.0], [0.0, 30.0, 1920.0, 1050.0], 2.0, false),
        ];
        let margin = |display, pointer, edge| {
            let place = Place::Edge { edge, margin: 4.0, align: 0, inset: 0.0 };
            let OverlayPlacement::Edge { margin, .. } = ask(&all, place, display, pointer, None) else { panic!() };
            margin
        };
        assert_eq!(margin(0, Some(1), 1), 44.0);
        assert_eq!(margin(1, Some(1), 1), 4.0);
        assert_eq!(margin(1, Some(1), 0), 34.0);
        assert_eq!(margin(3, None, 0), 34.0); // by number
        assert_eq!(margin(200, None, 1), 44.0); // no such display: the primary
        assert_eq!(rect(ask(&all, Place::Center, 1, Some(0), None))[..2], [770.0, 240.0]);
    }

    #[test]
    fn a_window_is_on_the_display_that_holds_its_middle() {
        let all = [
            display([0.0, 0.0, 1920.0, 1080.0], [0.0, 0.0, 1920.0, 1040.0], 1.0, true),
            display([1920.0, 0.0, 3840.0, 2160.0], [0.0, 30.0, 1920.0, 1050.0], 2.0, false),
        ];
        assert_eq!(whereabouts(&all, 100.0, 50.0, (98.0, 36.0)), Some((0, 100.0, 50.0)));
        assert_eq!(whereabouts(&all, 2120.0, 100.0, (98.0, 36.0)), Some((1, 100.0, 50.0)));
        // Off every screen: the nearest one, so that it can be brought back.
        assert_eq!(whereabouts(&all, -900.0, 50.0, (98.0, 36.0)).map(|w| w.0), Some(0));
        assert_eq!(whereabouts(&[], 0.0, 0.0, (1.0, 1.0)), None);
        assert_eq!([0, 1, 2, 3, 9].map(|display| corner_of(&all, display).0), [0.0, 0.0, 0.0, 1920.0, 0.0]);
    }

    #[test]
    fn without_a_screen_an_edge_still_comes_down_to_a_corner() {
        let a = display([0.0, 0.0, 2880.0, 1800.0], [0.0, 0.0, 1440.0, 860.0], 2.0, true);
        let at =
            ask(std::slice::from_ref(&a), Place::Edge { edge: 1, margin: 4.0, align: 2, inset: 8.0 }, 0, None, None);
        assert_eq!(corner_on(&a, at, (100.0, 36.0), (0.0, 0.0)), (1332.0, 820.0));
    }
}
