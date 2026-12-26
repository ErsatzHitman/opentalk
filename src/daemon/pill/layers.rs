//! The pill's picture for a window whose glass the system draws (macOS). The same shapes, shadows and
//! contents as [`super::render`], minus its software glass body, split into what goes below the glass,
//! what goes above it and the waveform bars on top:
//!
//! - `below`: the signal glow and the drop shadows, with the glass shapes cut out (glass samples what
//!   lies under it and would turn grey), and in the hole the *scrim*: a wash of the theme's frost
//!   colour. Real glass has no lower bound on contrast (white text on it over a white window is
//!   unreadable); pulling its backdrop towards the theme gives one, and leaves the rim, the lensing and
//!   the highlights, which are all drawn over it, untouched.
//! - `above`: app icon, hover gradient, logo, divider, ring, cancel glyph, all text.
//! - `mask`: the outline of the body, for the systems without glass, where one blurred view is cut to
//!   it. The body's wash, rim and border are then painted into `above`.
//!
//! No AppKit here, so it is tested like the renderer.

use super::anim::WAVE_BARS;
use super::glass::{self, Surface, tokens};
use super::model::{AppBubble, Geometry, RenderState};
use super::raster::{Canvas, DevRect, Rect, any_alpha, cov, over_in_place, sd_capsule};
use super::render::{
    BAR_EPS, Kind, blit_icon, cancel_alpha, cancel_glyph_alpha, classify, draw_bars, draw_glow, draw_hover_gradient, draw_logo_and_divider,
    draw_toast_content, draw_tooltip_shadow, draw_tooltip_text, draw_unavailable_ring, draw_x_glyph, lane_rect, neck_k, signature, smin, tooltip,
};
use super::theme::Rgba;
use tiny_skia::Pixmap;

/// What the body is made of and what the accessibility settings ask of it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Finish {
    /// The system's Liquid Glass (macOS 26); otherwise a plain blur whose finish is painted here.
    pub glass: bool,
    /// Reduce Transparency.
    pub opaque: bool,
    /// Increase Contrast.
    pub contrast: bool,
}

/// Scrim alpha under real glass, light and dark. The glass itself keeps to its theme (light glass over
/// black stays above 160 of 255, dark glass over white below 100), which leaves the foreground 4.5:1. So the scrim only calms a busy desktop a
/// little; more of it would hide what makes the glass look like glass. The desktop test measures it.
const SCRIM_LIGHT: f32 = 0.10;
const SCRIM_DARK: f32 = 0.15;
/// Wash over the blur, which already carries the theme's own tone.
const WASH: f32 = 0.5;
/// Either one with Reduce Transparency on.
const OPAQUE: f32 = 0.92;

/// The glass surfaces of a frame: pill, cancel button, app bubble, toast, tooltip. All are capsules.
pub const SURFACES: usize = 5;
pub type Surfaces = [Option<Rect>; SURFACES];

/// How far apart two glass shapes flow together, as `NSGlassEffectContainerView.spacing`: they join
/// below half of it, so a shape 8 px away at rest is separate and one leaving the pill has a neck.
pub const GLASS_SPACING: f32 = 12.0;

/// The surfaces showing at `t`, from the renderer's geometry. They are never faded (glass cannot be):
/// each one emerges from inside the pill, so it is hidden there until it moves.
pub fn surfaces(st: &RenderState, g: &Geometry) -> Surfaces {
    let circle = |(cx, cy, r): (f32, f32, f32)| Rect::new(cx - r, cy - r, cx + r, cy + r);
    [
        Some(g.pill),
        (g.cancel_t > 0.003).then(|| circle(g.cancel)),
        (g.bubble_t > 0.003).then(|| circle(g.bubble)),
        (g.toast_t > 0.003).then_some(g.toast),
        tip(st, g).map(|(_, r)| r),
    ]
}

/// The tooltip's text and box. It waits while a toast is out: they share a place, and two glass
/// capsules there would melt into one.
fn tip(st: &RenderState, g: &Geometry) -> Option<(String, Rect)> {
    if g.toast_t > 0.003 {
        return None;
    }
    tooltip(st, g).map(|(s, r, _)| (s, r))
}

/// Neck fillets per surface: the approved necks of the software glass where the outline is ours. The
/// glass container grows its own, a little differently; under those the plain shapes are used, because
/// a scrim that reached beyond the glass would show as a smudge on the desktop.
fn necks(g: &Geometry, glass: bool) -> [f32; SURFACES] {
    if glass { [0.0; SURFACES] } else { [0.0, neck_k(g.cancel_t), 0.0, neck_k(g.toast_t), 0.0] }
}

/// Signed distance to the union of the surfaces, joined by liquid necks.
fn outline(s: Surfaces, k: [f32; SURFACES]) -> impl Fn(f32, f32) -> f32 + Copy {
    move |x, y| {
        let mut d = f32::MAX;
        for (r, k) in s.iter().zip(k) {
            if let Some(r) = r {
                let c = sd_capsule(x, y, r.cx(), r.cy(), r.w(), r.h());
                d = if d == f32::MAX { c } else { smin(c, d, k) };
            }
        }
        d
    }
}

/// Everything the outline can touch.
fn bounds(s: &Surfaces) -> Rect {
    let it = || s.iter().flatten();
    let edge = |f: fn(f32, f32) -> f32, of: fn(&Rect) -> f32, start: f32| it().map(of).fold(start, f);
    Rect::new(edge(f32::min, |r| r.l, f32::MAX), edge(f32::min, |r| r.t, f32::MAX), edge(f32::max, |r| r.r, 0.0), edge(f32::max, |r| r.b, 0.0)).inflate(4.0)
}

/// Which layers a frame changed.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Changed {
    pub below: bool,
    pub above: bool,
    /// The bars moved: this part of `bars` is theirs.
    pub bars: Option<DevRect>,
    /// The surfaces moved.
    pub shape: bool,
}

impl Changed {
    pub fn nothing(&self) -> bool {
        *self == Changed::default()
    }
}

/// The layers of one window size, redrawn incrementally: once an animation has settled into one of the
/// two steady shapes (see `render::FrameCache`) only the bars, or only the glow, are drawn again.
pub struct Layers {
    pub below: Pixmap,
    pub above: Pixmap,
    pub bars: Pixmap,
    /// Alpha of the body's outline; only without real glass.
    pub mask: Option<Pixmap>,
    /// Where the surfaces of the last drawn frame are.
    pub surfaces: Surfaces,
    /// `below` without the glow.
    base: Pixmap,
    steady: Option<(Kind, u64)>,
    last_h: [f32; WAVE_BARS],
    /// Keeps the app icon alive: its address is part of the signature.
    app: Option<AppBubble>,
}

impl Layers {
    pub fn new(w: u32, h: u32, finish: Finish) -> Option<Layers> {
        let pm = || Pixmap::new(w, h);
        Some(Layers {
            below: pm()?,
            above: pm()?,
            bars: pm()?,
            mask: if finish.glass { None } else { Some(pm()?) },
            surfaces: [None; SURFACES],
            base: pm()?,
            steady: None,
            last_h: [0.0; WAVE_BARS],
            app: None,
        })
    }

    pub fn size(&self) -> (u32, u32) {
        (self.below.width(), self.below.height())
    }

    /// Forget everything: the next frame draws all layers.
    pub fn reset(&mut self) {
        self.steady = None;
        self.app = None;
    }

    /// Draw the frame at `t`.
    pub fn render(&mut self, st: &RenderState, t: f64, finish: Finish) -> Changed {
        let g = st.geometry(t);
        let s = surfaces(st, &g);
        let hs = st.waveform().heights(t);
        let now = classify(st, t).map(|k| (k, signature(st, t, &g, self.size(), k)));
        if now.is_some() && now == self.steady {
            return match now {
                Some((Kind::Lane, _)) if hs.iter().zip(&self.last_h).all(|(a, b)| (a - b).abs() <= BAR_EPS) => Changed::default(),
                Some((Kind::Lane, _)) => Changed { bars: Some(self.draw_lane(st, &g, t, &hs)), ..Changed::default() },
                _ => {
                    self.draw_below(st, &g, t, &s, finish);
                    Changed { below: true, ..Changed::default() }
                }
            };
        }
        self.steady = now;
        self.surfaces = s;
        self.app = st.app().cloned();
        draw_base(&mut self.base, st, &g, t, &s, finish);
        self.draw_below(st, &g, t, &s, finish);
        draw_above(&mut self.above, st, &g, t, &s, finish);
        if let Some(m) = &mut self.mask {
            m.data_mut().fill(0);
            Canvas::new(m, st.scale).fill_sdf(bounds(&s), Rgba::new(0.0, 0.0, 0.0, 1.0), 1.0, outline(s, necks(&g, finish.glass)));
        }
        let bars = self.draw_lane(st, &g, t, &hs);
        Changed { below: true, above: true, bars: Some(bars), shape: true }
    }

    fn draw_lane(&mut self, st: &RenderState, g: &Geometry, t: f64, hs: &[f32; WAVE_BARS]) -> DevRect {
        let (w, h) = (self.bars.width() as i32, self.bars.height() as i32);
        self.bars.data_mut().fill(0);
        draw_bars(&mut Canvas::new(&mut self.bars, st.scale), st, g, t, hs);
        self.last_h = *hs;
        let r = lane_rect(st, g, t, w, h);
        if any_alpha(self.bars.data(), w, r) { r } else { DevRect::full(0, 0) }
    }

    fn draw_below(&mut self, st: &RenderState, g: &Geometry, t: f64, s: &Surfaces, finish: Finish) {
        let (w, h) = (self.below.width() as i32, self.below.height() as i32);
        self.below.data_mut().fill(0);
        let mut cv = Canvas::new(&mut self.below, st.scale);
        if st.glow.value(t) > 0.002 {
            draw_glow(&mut cv, st, g, t);
            cv.erase_sdf(bounds(s), outline(*s, necks(g, finish.glass)));
        }
        over_in_place(self.below.data_mut(), self.base.data(), w, DevRect::full(w, h));
    }
}

/// The shadows with the body cut out, and the scrim in the hole.
fn draw_base(pm: &mut Pixmap, st: &RenderState, g: &Geometry, t: f64, s: &Surfaces, finish: Finish) {
    pm.data_mut().fill(0);
    let mut cv = Canvas::new(pm, st.scale);
    let shadow = st.appearance_at(t).shadow;
    // the emerging shapes' shadows fade in with them, as they do around the software glass
    let alphas = [1.0, cancel_alpha(g.cancel_t), g.bubble_t, cancel_alpha(g.toast_t)];
    for (r, alpha) in s.iter().zip(alphas).rev() {
        if let Some(r) = *r {
            let sdf = move |x: f32, y: f32| sd_capsule(x, y, r.cx(), r.cy(), r.w(), r.h());
            glass::paint_shadow(&mut cv, &Surface { field: r, radius: None, sdf: &sdf }, shadow, alpha);
        }
    }
    if let Some(r) = s[4] {
        draw_tooltip_shadow(&mut cv, r);
    }
    let (bb, sdf) = (bounds(s), outline(*s, necks(g, finish.glass)));
    cv.erase_sdf(bb, sdf);
    if finish.glass {
        let [r, gr, b] = tokens(st.pal.dark).frost;
        let alpha = if finish.opaque { OPAQUE } else if st.pal.dark { SCRIM_DARK } else { SCRIM_LIGHT };
        // half a pixel inside the glass, so none of it shows around the edge
        cv.fill_sdf(bb, Rgba::new(r, gr, b, 1.0), alpha, move |x, y| sdf(x, y) + 0.5);
    }
}

fn draw_above(pm: &mut Pixmap, st: &RenderState, g: &Geometry, t: f64, s: &Surfaces, finish: Finish) {
    pm.data_mut().fill(0);
    let mut cv = Canvas::new(pm, st.scale);
    let (pal, p) = (st.pal, g.pill);
    // the app icon slides out from behind the pill
    if g.bubble_t > 0.003
        && let Some(a) = st.app() {
            let (at, (mix, prev)) = ((g.bubble.0, g.bubble.1), st.icon_mix(t));
            if let Some(prev) = prev {
                blit_icon(&mut cv, prev, at, st.scale, g.bubble_t * (1.0 - mix));
            }
            blit_icon(&mut cv, &a.icon, at, st.scale, g.bubble_t * mix);
            cv.erase_sdf(p.inflate(1.0), |x, y| sd_capsule(x, y, p.cx(), p.cy(), p.w(), p.h()));
        }
    let (bb, sdf) = (bounds(s), outline(*s, necks(g, finish.glass)));
    if !finish.glass {
        paint_body(&mut cv, st, t, bb, &sdf, finish);
    }
    if finish.contrast {
        cv.fill_sdf(bb, pal.fg, 0.6, |x, y| (sdf(x, y) + 0.5).abs() - 0.5);
    }
    let grad = st.grad.value(t);
    if grad > 0.002 {
        draw_hover_gradient(&mut cv, p, pal.fg, grad);
    }
    draw_logo_and_divider(&mut cv, st, g, t);
    draw_unavailable_ring(&mut cv, st, g, t);
    if g.cancel_t > 0.35 {
        let col = pal.muted_fg.lerp(pal.fg, st.cancel_hot.value(t));
        draw_x_glyph(&mut cv, g.cancel.0, g.cancel.1, col, cancel_glyph_alpha(g.cancel_t));
    }
    if g.toast_t > 0.35
        && let Some(toast) = st.toast() {
            draw_toast_content(&mut cv, st, toast, g.toast, cancel_glyph_alpha(g.toast_t));
        }
    if let Some((txt, r)) = tip(st, g) {
        draw_tooltip_text(&mut cv, st, &txt, r);
    }
}

/// The body's finish over the plain blur, painted *under* what is already drawn: the wash, the rim
/// highlights and the 1 px border of the software glass (`glass::paint`), without its refraction.
fn paint_body(cv: &mut Canvas, st: &RenderState, t: f64, bb: Rect, sdf: &dyn Fn(f32, f32) -> f32, finish: Finish) {
    let tk = tokens(st.pal.dark);
    let look = st.appearance_at(t);
    let (s, inv) = (cv.scale, 1.0 / cv.scale);
    let wash = if finish.opaque { OPAQUE } else { WASH };
    let lift = (tk.tint_alpha_hover - tk.tint_alpha) * look.lift.clamp(0.0, 1.0);
    let range = DevRect::of(bb, s, cv.w, cv.h);
    for y in range.y0..range.y1 {
        for x in range.x0..range.x1 {
            let (lx, ly) = ((x as f32 + 0.5) * inv, (y as f32 + 0.5) * inv);
            let d = sdf(lx, ly);
            let c = cov(d * s);
            if c <= 0.0 {
                continue;
            }
            let mut px = [tk.frost[0] * wash, tk.frost[1] * wash, tk.frost[2] * wash, wash];
            let mut lay = |rgb: [f32; 3], a: f32| {
                for (p, v) in px.iter_mut().zip([rgb[0], rgb[1], rgb[2], 1.0]) {
                    *p = v * a + *p * (1.0 - a);
                }
            };
            lay([1.0; 3], lift);
            let pad = cov((d + 1.0) * s);
            if d > -3.0 {
                // light on the upper and lower inside edges, a hairline all round, then the border
                let edge = |dy: f32| pad * (1.0 - cov((sdf(lx, ly + dy) + 1.0) * s));
                lay([1.0; 3], tk.rim_top * edge(-1.0));
                lay([1.0; 3], tk.rim_hairline * pad * (1.0 - cov((d + 2.0) * s)));
                lay([1.0; 3], tk.rim_bottom * edge(1.0));
                lay([tk.border.r, tk.border.g, tk.border.b], tk.border.a * look.edge * (c - pad).max(0.0) / c);
            }
            let i = ((y * cv.w + x) * 4) as usize;
            let dst = &mut cv.data[i..i + 4];
            let k = c * (1.0 - dst[3] as f32 / 255.0);
            for (d, p) in dst.iter_mut().zip(px) {
                *d = (*d as f32 + p * k * 255.0 + 0.5).min(255.0) as u8;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::config::PanelPosition;
    use crate::daemon::pill::PillMode;
    use crate::daemon::pill::model::{Pointer, ToastKind};
    use crate::daemon::pill::render::{make_toast, pixel_size};
    use crate::daemon::pill::theme::Palette;

    const GLASS: Finish = Finish { glass: true, opaque: false, contrast: false };
    const BLUR: Finish = Finish { glass: false, opaque: false, contrast: false };
    const ON_PILL: Pointer = Pointer { group: true, pill: true, bubble: false, cancel: false };

    fn icon() -> Option<AppBubble> {
        AppBubble::new("App", &[200, 40, 40, 255].repeat(16 * 16), 16, 2.0)
    }

    /// Every state the pill can be in, with a time at which it has settled.
    fn states(dark: bool, position: PanelPosition) -> Vec<(&'static str, RenderState, f64)> {
        let new = || {
            let mut st = RenderState::new(Palette::get(dark), 2.0, position);
            st.hotkey_label = "Right Command".into();
            st
        };
        let mut v = vec![("idle", new(), 0.0)];
        let mut st = new();
        st.set_pointer(ON_PILL, 0.0);
        v.push(("tooltip", st, 2000.0));
        for (name, mode, hover) in [
            ("recording", PillMode::Recording, false),
            ("cancel", PillMode::Recording, true),
            ("thinking", PillMode::Thinking, false),
            ("unavailable", PillMode::Unavailable, false),
        ] {
            let mut st = new();
            st.set_mode(mode, 0.0);
            st.set_app(icon(), 0.0);
            if hover {
                st.set_pointer(ON_PILL, 1000.0);
            }
            v.push((name, st, 3000.0));
        }
        let mut st = new();
        st.show_toast(make_toast(ToastKind::Error, "No microphone", true, 2.0, position), 0.0);
        st.set_pointer(ON_PILL, 0.0);
        v.push(("error", st, 1000.0));
        v
    }

    fn layers(st: &RenderState, t: f64, f: Finish) -> Layers {
        let (w, h) = pixel_size(st);
        let mut l = Layers::new(w, h, f).unwrap();
        l.render(st, t, f);
        l
    }

    /// Premultiplied RGBA at a logical point.
    fn at(pm: &Pixmap, x: f32, y: f32) -> [u8; 4] {
        let i = (((y * 2.0) as u32 * pm.width() + (x * 2.0) as u32) * 4) as usize;
        pm.data()[i..i + 4].try_into().unwrap()
    }

    fn all_states() -> impl Iterator<Item = (&'static str, RenderState, f64)> {
        [false, true].into_iter().flat_map(|dark| {
            [PanelPosition::BottomRight, PanelPosition::BottomLeft, PanelPosition::BottomCenter].into_iter().flat_map(move |p| states(dark, p))
        })
    }

    #[test]
    fn surfaces_stay_inside_the_window_and_rest_apart() {
        for (name, st, t) in all_states() {
            let (w, h) = crate::daemon::pill::model::window_size(&st);
            let s: Vec<Rect> = surfaces(&st, &st.geometry(t)).into_iter().flatten().collect();
            for (i, a) in s.iter().enumerate() {
                assert!(a.l >= 0.0 && a.t >= 0.0 && a.r <= w && a.b <= h, "{name}: {a:?}");
                for b in &s[i + 1..] {
                    let gap = (a.l.max(b.l) - a.r.min(b.r)).max(a.t.max(b.t) - a.b.min(b.b));
                    assert!(gap > GLASS_SPACING * 0.5, "{name}: {a:?} and {b:?} would melt together");
                }
            }
        }
    }

    #[test]
    fn a_toast_takes_the_place_of_the_tooltip() {
        for (name, st, t) in all_states() {
            let s = surfaces(&st, &st.geometry(t));
            assert_eq!(s[4].is_some(), matches!(name, "tooltip" | "cancel"), "{name}");
            assert_eq!(s[3].is_some(), name == "error", "{name}");
        }
    }

    #[test]
    fn under_the_glass_lies_only_the_scrim() {
        for (name, st, t) in all_states() {
            let l = layers(&st, t, GLASS);
            let want = ((if st.pal.dark { SCRIM_DARK } else { SCRIM_LIGHT }) * 255.0).round() as i32;
            for r in surfaces(&st, &st.geometry(t)).iter().flatten() {
                for (x, y) in [(r.cx(), r.cy()), (r.l + 2.0, r.cy()), (r.cx(), r.t + 2.0), (r.cx(), r.b - 2.0)] {
                    let a = at(&l.below, x, y)[3] as i32;
                    assert!((a - want).abs() <= 2, "{name}: alpha {a} under {r:?}, expected {want}");
                }
            }
            assert!(l.mask.is_none());
        }
    }

    /// The estimate behind the scrim values; the desktop test checks it against the real glass.
    #[test]
    fn foreground_stays_legible_over_white_and_black() {
        let lin = |v: f32| if v <= 0.04045 { v / 12.92 } else { ((v + 0.055) / 1.055).powf(2.4) };
        let lum = |r: f32, g: f32, b: f32| 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
        // Regular glass over a grey (0..1), measured on macOS 26 from the pictures of the desktop test.
        let glass_over = |dark: bool, v: f32| if dark { 0.25 * v + 29.0 / 255.0 } else { 0.33 * v + 167.0 / 255.0 };
        for dark in [false, true] {
            let st = RenderState::new(Palette::get(dark), 2.0, PanelPosition::BottomRight);
            let l = layers(&st, 0.0, GLASS);
            let p = st.geometry(0.0).pill;
            let under = at(&l.below, p.l + 4.0, p.cy());
            for desktop in [0.0, 1.0] {
                let glass = |c: usize| glass_over(dark, under[c] as f32 / 255.0 + desktop * (1.0 - under[3] as f32 / 255.0));
                let (bg, fg) = (lum(glass(0), glass(1), glass(2)), lum(st.pal.fg.r, st.pal.fg.g, st.pal.fg.b));
                let ratio = (bg.max(fg) + 0.05) / (bg.min(fg) + 0.05);
                assert!(ratio >= 4.5, "dark {dark}, desktop {desktop}: {ratio}");
            }
        }
    }

    #[test]
    fn a_blurred_body_brings_its_own_outline() {
        for (name, st, t) in all_states() {
            let l = layers(&st, t, BLUR);
            let mask = l.mask.as_ref().unwrap();
            for r in surfaces(&st, &st.geometry(t)).iter().flatten() {
                assert_eq!(at(mask, r.cx(), r.cy())[3], 255, "{name}");
                assert_eq!(at(mask, r.l + 0.5, r.t + 0.5)[3], 0, "{name}: the corner of {r:?} is not cut");
                assert_eq!(at(&l.below, r.cx(), r.cy())[3], 0, "{name}: something is under the blur");
                assert!(at(&l.above, r.l + 5.0, r.cy())[3] >= 120, "{name}: no wash over the blur");
            }
        }
    }

    #[test]
    fn accessibility_settings_change_the_body() {
        let st = RenderState::new(Palette::DARK, 2.0, PanelPosition::BottomRight);
        let p = st.geometry(0.0).pill;
        let solid = |f: Finish| {
            let l = layers(&st, 0.0, Finish { opaque: true, ..f });
            at(if f.glass { &l.below } else { &l.above }, p.l + 5.0, p.cy())[3]
        };
        assert!(solid(GLASS) >= 230 && solid(BLUR) >= 230);
        let edge = |contrast| at(&layers(&st, 0.0, Finish { contrast, ..GLASS }).above, p.l + 0.5, p.cy())[3];
        assert!(edge(false) == 0 && edge(true) >= 120, "{} {}", edge(false), edge(true));
    }

    /// A frame drawn incrementally is the frame drawn from scratch, and says what it changed.
    #[test]
    fn incremental_frames_equal_full_ones() {
        for f in [GLASS, BLUR] {
            let mut st = RenderState::new(Palette::DARK, 1.0, PanelPosition::BottomRight);
            let (w, h) = pixel_size(&st);
            let mut l = Layers::new(w, h, f).unwrap();
            let (mut bars_only, mut glow_only) = (0, 0);
            for i in 0..260 {
                let t = i as f64 * 16.0;
                match i {
                    1 => st.set_mode(PillMode::Recording, t),
                    130 => st.set_mode(PillMode::Thinking, t),
                    220 => st.set_mode(PillMode::Idle, t),
                    _ => {}
                }
                st.tick_level(t, if i < 100 { (i % 17) as f32 / 17.0 } else { 0.0 });
                let before = (l.below.data().to_vec(), l.above.data().to_vec(), l.bars.data().to_vec());
                let c = l.render(&st, t, f);
                assert!(c.below || before.0 == l.below.data(), "frame {i}: below changed unannounced");
                assert!(c.above || before.1 == l.above.data(), "frame {i}: above changed unannounced");
                assert!(c.bars.is_some() || before.2 == l.bars.data(), "frame {i}: bars changed unannounced");
                bars_only += (c.bars.is_some() && !c.shape) as u32;
                glow_only += (c.below && !c.shape) as u32;
                if !c.nothing() {
                    let mut fresh = Layers::new(w, h, f).unwrap();
                    fresh.render(&st, t, f);
                    assert!(fresh.below == l.below && fresh.above == l.above && fresh.bars == l.bars && fresh.mask == l.mask, "frame {i} differs from a full one");
                }
                if c.bars.is_some() && !c.shape {
                    assert!(l.render(&st, t, f).nothing(), "frame {i}: an unchanged frame is drawn again");
                }
            }
            assert!(bars_only > 40 && glow_only > 30, "{bars_only} {glow_only}");
            st.set_mode(PillMode::Thinking, 5000.0);
            assert!(l.render(&st, 9000.0, f).shape && !l.render(&st, 9016.0, f).shape);
            l.reset();
            assert!(l.render(&st, 9032.0, f).shape, "a reset draws every layer again");
        }
    }

    #[test]
    fn the_bars_stay_in_the_part_reported() {
        let mut st = RenderState::new(Palette::LIGHT, 2.0, PanelPosition::BottomRight);
        st.set_mode(PillMode::Recording, 0.0);
        for i in 0..100 {
            st.tick_level(i as f64 * 16.0, 1.0);
        }
        let (w, h) = pixel_size(&st);
        let mut l = Layers::new(w, h, GLASS).unwrap();
        let r = l.render(&st, 1600.0, GLASS).bars.unwrap();
        assert!(!r.is_empty());
        let outside = |x: i32, y: i32| x < r.x0 || x >= r.x1 || y < r.y0 || y >= r.y1;
        for (i, p) in l.bars.data().chunks_exact(4).enumerate() {
            let (x, y) = (i as i32 % w as i32, i as i32 / w as i32);
            assert!(p[3] == 0 || !outside(x, y), "ink at {x},{y} outside {r:?}");
        }
    }
}
