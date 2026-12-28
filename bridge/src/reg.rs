//! What trees refer to by number: live values, icons, pictures, long lists.
use crate::{lock, wire::Node};
use rune::{Live, LiveShape, LiveText, OwnedIcon, Pixels};
use std::collections::HashMap;
use std::ops::RangeInclusive;
use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

/// A property reads one number of the pair or both, so both are kept.
#[derive(Clone)]
pub struct LiveSlot {
    pub one: Live<f32>,
    pub two: Live<[f32; 2]>,
}

impl LiveSlot {
    pub fn set(&self, a: f32, b: f32) {
        self.one.set(a);
        self.two.set([a, b]);
    }
}

#[derive(Default)]
pub struct Rows {
    pub count: u32,
    pub version: u64,
    pub rows: HashMap<u32, (Arc<str>, Arc<Node>)>,
}

#[derive(Default)]
struct Reg {
    live: HashMap<u32, LiveSlot>,
    text: HashMap<u32, LiveText>,
    shape: HashMap<u32, LiveShape>,
    icons: HashMap<u32, OwnedIcon>,
    pixels: HashMap<u32, Pixels>,
    lists: HashMap<u32, Arc<Mutex<Rows>>>,
}

fn reg() -> MutexGuard<'static, Reg> {
    static R: OnceLock<Mutex<Reg>> = OnceLock::new();
    lock(R.get_or_init(Default::default))
}

pub fn live(id: u32) -> LiveSlot {
    reg().live.entry(id).or_insert_with(|| LiveSlot { one: Live::new(0.0), two: Live::new([0.0; 2]) }).clone()
}

pub fn text(id: u32) -> LiveText {
    reg().text.entry(id).or_insert_with(|| LiveText::new("")).clone()
}

pub fn shape(id: u32) -> LiveShape {
    reg().shape.entry(id).or_default().clone()
}

pub fn list(id: u32) -> Arc<Mutex<Rows>> {
    reg().lists.entry(id).or_default().clone()
}

pub fn icon(id: u32) -> Option<OwnedIcon> {
    reg().icons.get(&id).cloned()
}

pub fn pixels(id: u32) -> Option<Pixels> {
    reg().pixels.get(&id).cloned()
}

pub fn set_icon(id: u32, svg: &str) -> Result<(), String> {
    let i = OwnedIcon::from_restricted_svg(format!("rb{id}"), svg).map_err(|e| format!("icon {id}: {e:?}"))?;
    reg().icons.insert(id, i);
    Ok(())
}

pub fn set_pixels(id: u32, w: u32, h: u32, rgba: Vec<u8>) {
    let mut r = reg();
    match r.pixels.get(&id) {
        Some(p) => p.set(w, h, rgba),
        None => drop(r.pixels.insert(id, Pixels::from_rgba(w, h, rgba))),
    }
}

/// Drops the entries of one store. An element that is on screen keeps what it has; the next tree
/// that names the number finds it new. `what`: 0 live values, 1 texts, 2 shapes, 3 icons,
/// 4 pictures, 5 lists.
pub fn forget(what: u8, ids: RangeInclusive<u32>) {
    let mut r = reg();
    match what {
        0 => r.live.retain(|id, _| !ids.contains(id)),
        1 => r.text.retain(|id, _| !ids.contains(id)),
        2 => r.shape.retain(|id, _| !ids.contains(id)),
        3 => r.icons.retain(|id, _| !ids.contains(id)),
        4 => r.pixels.retain(|id, _| !ids.contains(id)),
        _ => r.lists.retain(|id, _| !ids.contains(id)),
    }
}

pub fn clear() {
    *reg() = Reg::default()
}

/// `PROTOCOL.md` has the ops. Fill and stroke paint the path so far and begin a new one.
pub fn set_shape(id: u32, ops: &[u8]) -> Result<(), String> {
    let s = read_shape(&mut crate::wire::Rd::new(ops)).map_err(|at| format!("shape {id}: byte {at}"))?;
    shape(id).set(s);
    Ok(())
}

fn read_shape(r: &mut crate::wire::Rd) -> crate::wire::R<rune::Shape> {
    use rune::{Color, LineCap, Path, Shape};
    let (mut s, mut p) = (Shape::new(), Path::new());
    while !r.done() {
        let at = r.at;
        match r.u8()? {
            1 => p = p.move_to([r.f32()?, r.f32()?]),
            2 => p = p.line_to([r.f32()?, r.f32()?]),
            3 => p = p.cubic_to([r.f32()?, r.f32()?], [r.f32()?, r.f32()?], [r.f32()?, r.f32()?]),
            4 => p = p.close(),
            5 => {
                s = s.fill_path(&p, Color::srgba(r.u32()?));
                p = Path::new()
            }
            6 => {
                let w = r.f32()?;
                s = s.stroke_path(&p, w, LineCap::Round, Color::srgba(r.u32()?));
                p = Path::new()
            }
            _ => return Err(at),
        }
    }
    Ok(s)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn forgets_only_what_is_named() {
        for id in [900, 901, 902] {
            live(id).set(id as f32, 0.0);
            text(id).set("x");
            set_icon(id, r#"<svg viewBox="0 0 8 8"><path d="M1 1h6v6z"/></svg>"#).unwrap();
            set_pixels(id, 1, 1, vec![0; 4]);
        }
        forget(0, 901..=901);
        forget(3, 900..=901);
        forget(4, 0..=u32::MAX);
        assert_eq!([900, 901, 902].map(|id| live(id).one.get()), [900.0, 0.0, 902.0]);
        assert_eq!([900, 901, 902].map(|id| icon(id).is_some()), [false, false, true]);
        assert!(pixels(902).is_none());
        assert_eq!(&*text(901).get(), "x");
    }

    #[test]
    fn a_shape_says_which_byte_is_wrong() {
        let mut ops = vec![1];
        ops.extend([0; 8]);
        assert!(set_shape(950, &ops).is_ok());
        ops.push(9);
        assert_eq!(set_shape(950, &ops), Err("shape 950: byte 9".into()));
    }
}
