//! Pure renderer: `render(state, t_ms)` -> premultiplied RGBA pixmap of the whole pill window.
//! No Win32 is touched except the (cached) GDI text masks used by the tooltip and the toasts, so
//! the output is deterministic for goldens.
//!
//! A frame is drawn in four layer groups, always in this order: the signal glow ([`L_GLOW`]), the
//! static chrome ([`L_UNDER`]: app bubble, shadow, skin, body, logo, divider), the waveform bars
//! ([`L_BARS`]) and the overlays ([`L_OVER`]: unavailable ring, cancel glyph, tooltip).
//! [`FrameCache`] exploits that split so a steady frame redraws only what moves (see its docs).

use super::anim::*;
use super::icons;
use super::glass::{self, Ctx, Params, Surface};
use super::glow::{self, GLOW_RADIUS, GlowFrame, Sprites};
use super::model::*;
use super::PillMode;
use super::raster::{Canvas, DevRect, Rect, any_alpha, clear_rect, copy_rect, cov, over_in_place, over_rect, sd_capsule, sd_round_box, sd_segment};
use super::text::{self, Font};
use super::theme::Rgba;
use std::hash::Hasher;
use std::sync::Arc;
use tiny_skia::Pixmap;

/// Layer groups (bit mask for [`render_layers`]).
pub const L_GLOW: u8 = 1;
pub const L_UNDER: u8 = 2;
pub const L_BARS: u8 = 4;
pub const L_OVER: u8 = 8;
pub const L_ALL: u8 = L_GLOW | L_UNDER | L_BARS | L_OVER;

/// Device-pixel size of the window for the current content.
pub fn pixel_size(st: &RenderState) -> (u32, u32) {
    let (w, h) = window_size(st);
    ((w * st.scale).ceil().max(1.0) as u32, (h * st.scale).ceil().max(1.0) as u32)
}

/// Render one frame into a fresh pixmap; `None` when the window size is not representable (a
/// degenerate scale), so a bad DPI/monitor query can never panic the daemon.
pub fn render_frame(st: &RenderState, t: f64) -> Option<Pixmap> {
    let (w, h) = pixel_size(st);
    let mut pm = Pixmap::new(w, h)?;
    render_into(st, t, &mut pm);
    Some(pm)
}

/// [`render_frame`] for tests and goldens, where a size failure is a bug.
#[cfg(test)]
pub fn render(st: &RenderState, t: f64) -> Pixmap {
    render_frame(st, t).expect("pill window size")
}

/// Render into an existing pixmap of exactly `pixel_size(st)`; the pixmap is cleared first.
pub fn render_into(st: &RenderState, t: f64, pm: &mut Pixmap) {
    render_layers(st, t, pm, L_ALL);
}

/// Like [`render_into`] but draws only the layer groups in `mask`.
pub fn render_layers(st: &RenderState, t: f64, pm: &mut Pixmap, mask: u8) {
    pm.data_mut().fill(0);
    let g = st.geometry(t);
    let mut cv = Canvas::new(pm, st.scale);
    if mask & L_GLOW != 0 {
        draw_glow(&mut cv, st, &g, t);
    }
    if mask & L_UNDER != 0 {
        draw_under(&mut cv, st, &g, t);
    }
    if mask & L_BARS != 0 {
        draw_bars(&mut cv, st, &g, t, &st.waveform().heights(t));
    }
    if mask & L_OVER != 0 {
        draw_over(&mut cv, st, &g, t);
    }
}

/// 1. Signal glow sits behind everything.
pub(super) fn draw_glow(cv: &mut Canvas, st: &RenderState, g: &Geometry, t: f64) {
    let glow_op = st.glow.value(t);
    if glow_op > 0.002 {
        let Some(sprites) = Sprites::get(st.scale) else { return };
        glow::draw(cv, &st.pal, &GlowFrame { pill: g.pill, opacity: glow_op, elapsed: st.glow_since.map(|s| t - s) }, &sprites);
    }
}

/// 2-5. App bubble, cancel button, pill shadow, pill body and hover gradient; then the logo and
/// the divider. The bubble, the cancel button and the pill are liquid glass over the frosted backdrop.
fn draw_under(cv: &mut Canvas, st: &RenderState, g: &Geometry, t: f64) {
    let pal = st.pal;
    let app = st.appearance_at(t);
    let backdrop = st.backdrop_or_neutral();
    let ctx = Ctx { backdrop: &backdrop, dark: pal.dark };

    // 2. app bubble
    if g.bubble_t > 0.003
        && let Some(a) = st.app() {
            draw_bubble(cv, st, &ctx, g, &app, a, t);
        }

    // 3. detached cancel button: slides out from behind the pill, so it is painted first
    if g.cancel_t > 0.003 {
        draw_cancel_button(cv, &ctx, g, &app);
    }
    // 3a. the toast rises out of the pill the same way
    if g.toast_t > 0.003 {
        draw_toast_capsule(cv, &ctx, g, &app);
    }

    // 3b. pill shadow
    let p = g.pill;
    let r = p.h().min(p.w()) * 0.5;
    let pill_sdf = move |x: f32, y: f32| sd_capsule(x, y, p.cx(), p.cy(), p.w(), p.h());
    let pill = Surface { field: p, radius: Some(r), sdf: &pill_sdf };
    glass::paint_shadow(cv, &pill, app.shadow, 1.0);

    // 5. pill body
    glass::paint(cv, &ctx, &pill, &Params { alpha: 1.0, shadow: app.shadow, shadow_alpha: 0.0, lift: app.lift, edge: app.edge, frost: None });
    let grad = st.grad.value(t);
    if grad > 0.002 {
        draw_hover_gradient(cv, p, pal.fg, grad);
    }

    // 6. contents that sit under the bars
    draw_logo_and_divider(cv, st, g, t);
}

/// Everything drawn after the waveform: unavailable ring, cancel glyph, tooltip.
fn draw_over(cv: &mut Canvas, st: &RenderState, g: &Geometry, t: f64) {
    let pal = st.pal;

    draw_unavailable_ring(cv, st, g, t);

    // 7. cancel glyph
    if g.cancel_t > 0.35 {
        let a = cancel_glyph_alpha(g.cancel_t);
        let hot = st.cancel_hot.value(t);
        let col = pal.muted_fg.lerp(pal.fg, hot);
        draw_x_glyph(cv, g.cancel.0, g.cancel.1, col, a);
    }

    // 7b. toast content
    if g.toast_t > 0.35
        && let Some(toast) = st.toast() {
            draw_toast_content(cv, st, toast, g.toast, cancel_glyph_alpha(g.toast_t));
        }

    // 8. tooltip
    if let Some((txt, r, align)) = tooltip(st, g) {
        draw_tooltip(cv, st, &txt, r, align);
    }
}

/// The tooltip showing now, if any: its text, box and alignment to the pill (or the app bubble).
pub(super) fn tooltip(st: &RenderState, g: &Geometry) -> Option<(String, Rect, Align)> {
    if !(st.pointer().pill || st.pointer().bubble) {
        return None;
    }
    let txt = tooltip_for(st)?;
    let (anchor, align) = if st.pointer().bubble && g.bubble_t > 0.3 {
        let (bx, by, br) = g.bubble;
        (Rect::new(bx - br, by - br, bx + br, by + br), Align::Center)
    } else {
        (g.pill, align_for(st.position))
    };
    let r = tooltip_box(st, &txt, anchor, align);
    Some((txt, r, align))
}

fn tooltip_for(st: &RenderState) -> Option<String> {
    if st.pointer().bubble && !st.pointer().pill {
        return st.app().map(|a| a.name.clone());
    }
    st.tooltip_text()
}

/// `bg-gradient-to-br from-foreground/10 to-transparent` clipped to the padding box.
pub(super) fn draw_hover_gradient(cv: &mut Canvas, r: Rect, fg: Rgba, opacity: f32) {
    let (cx, cy, w, h) = (r.cx(), r.cy(), r.w() - 2.0, r.h() - 2.0);
    cv.shade_sdf(
        r,
        |x, y| sd_capsule(x, y, cx, cy, w, h),
        |x, y, c| {
            let t = (0.5 + ((x - cx) * h + (y - cy) * w) / (2.0 * w * h)).clamp(0.0, 1.0);
            let a = 0.1 * (1.0 - t) * opacity * c;
            [fg.r * a, fg.g * a, fg.b * a, a]
        },
    );
}

struct Contents {
    logo_x: f32,
    cy: f32,
    lane_x: f32,
    lane_w: f32,
    div_x: f32,
    div_w: f32,
}

fn contents_layout(g: &Geometry, divider: f32) -> Contents {
    let p = g.pill;
    let c = g.compact;
    let pr = 6.0 * c;
    let dm = 3.0 * c + divider;
    let dw = divider;
    let lane_w = LANE_W * c;
    let total = LOGO_SLOT + 2.0 * dm + dw + lane_w;
    let avail = p.w() - 2.0 - pr;
    let x0 = p.l + 1.0 + (avail - total) * 0.5;
    Contents {
        logo_x: x0,
        cy: p.cy(),
        lane_x: x0 + LOGO_SLOT + 2.0 * dm + dw,
        lane_w,
        div_x: x0 + LOGO_SLOT + dm,
        div_w: dw,
    }
}

pub(super) fn draw_logo_and_divider(cv: &mut Canvas, st: &RenderState, g: &Geometry, t: f64) {
    let pal = st.pal;
    let divider = st.divider.value(t).clamp(0.0, 1.0);
    let ct = contents_layout(g, divider);

    // logo
    let logo_col = logo_color(st.look(), &pal);
    let op = st.pulse_opacity_at(t);
    draw_logo(cv, ct.logo_x, ct.cy, logo_col, op);

    // divider (bg-border/60)
    if ct.div_w > 0.02 && divider > 0.01 {
        let r = Rect::from_xywh(ct.div_x, ct.cy - 8.0, ct.div_w, 16.0);
        cv.fill_sdf(r.inflate(1.0), pal.border, 0.6 * divider, |x, y| sd_round_box(x, y, r.cx(), r.cy(), r.w() * 0.5, r.h() * 0.5, 0.0));
    }
}

/// The waveform lane: `hs` are the live bar heights (see [`Waveform::heights`]).
pub(super) fn draw_bars(cv: &mut Canvas, st: &RenderState, g: &Geometry, t: f64, hs: &[f32; WAVE_BARS]) {
    let pal = st.pal;
    let ct = contents_layout(g, st.divider.value(t).clamp(0.0, 1.0));
    if ct.lane_w > 0.5 {
        let lane = Rect::from_xywh(ct.lane_x, ct.cy - LANE_H * 0.5, ct.lane_w, LANE_H);
        let bars_left = lane.cx() - LANE_W * 0.5;
        let clip = ct.lane_w < LANE_W - 0.01;
        let live = st.wave_live.value(t);
        let rest = st.wave_rest.value(t);
        if live > 0.003 {
            for (i, &h) in hs.iter().enumerate() {
                draw_bar(cv, bars_left + i as f32 * 5.0 + 1.0, ct.cy, h, pal.fg, live, clip.then_some(lane));
            }
        }
        if rest > 0.003 {
            for (i, &h) in RESTING_WAVE.iter().enumerate() {
                draw_bar(cv, bars_left + i as f32 * 5.0 + 1.0, ct.cy, h, pal.fg, rest, clip.then_some(lane));
            }
        }
    }
}

/// Unavailable: pulsing 2 px ring just inside the border.
pub(super) fn draw_unavailable_ring(cv: &mut Canvas, st: &RenderState, g: &Geometry, t: f64) {
    if st.look() != Look::Unavailable {
        return;
    }
    let pal = st.pal;
    let op = st.pulse_opacity_at(t);
    let p = g.pill;
    let (cx, cy) = (p.cx(), p.cy());
    let (ow, oh) = (p.w() - 2.0, p.h() - 2.0);
    let s = cv.scale;
    cv.shade_sdf(
        p,
        |x, y| sd_capsule(x, y, cx, cy, ow, oh),
        |x, y, c| {
            let hole = cov(sd_capsule(x, y, cx, cy, ow - 4.0, oh - 4.0) * s);
            let a = (c - hole).max(0.0) * 0.3 * op;
            [pal.fg.r * a, pal.fg.g * a, pal.fg.b * a, a]
        },
    );
}

fn draw_bar(cv: &mut Canvas, cx: f32, cy: f32, h: f32, color: Rgba, alpha: f32, clip: Option<Rect>) {
    let bb = Rect::new(cx - 2.0, cy - h * 0.5 - 1.0, cx + 2.0, cy + h * 0.5 + 1.0);
    match clip {
        None => cv.fill_sdf(bb, color, alpha, |x, y| sd_capsule(x, y, cx, cy, 2.0, h)),
        Some(l) => cv.fill_sdf(bb, color, alpha, |x, y| {
            sd_capsule(x, y, cx, cy, 2.0, h).max(sd_round_box(x, y, l.cx(), l.cy(), l.w() * 0.5, l.h() * 0.5, 0.0))
        }),
    }
}

/// The voice logo: ring r=10 and three bars at 22 px (24-unit viewBox, stroke 2, round caps).
pub fn draw_logo(cv: &mut Canvas, x: f32, cy: f32, color: Rgba, opacity: f32) {
    let k = LOGO_SLOT / 24.0;
    let cx = x + 12.0 * k;
    let sw = 2.0 * k;
    let r = 10.0 * k;
    let bb = Rect::new(x - 1.0, cy - 12.0 * k - 1.0, x + LOGO_SLOT + 1.0, cy + 12.0 * k + 1.0);
    cv.fill_sdf(bb, color, opacity, |px, py| ((px - cx).hypot(py - cy) - r).abs() - sw * 0.5);
    for (bx, y0, y1) in [(8.75, 10.0, 14.0), (12.0, 8.0, 16.0), (15.25, 10.0, 14.0)] {
        let lx = x + bx * k;
        let ya = cy + (y0 - 12.0) * k;
        let yb = cy + (y1 - 12.0) * k;
        cv.fill_sdf(bb, color, opacity, |px, py| sd_segment(px, py, lx, ya, lx, yb) - sw * 0.5);
    }
}

/// Cancel glyph: X at 13 px (Nucleo `Xmark` 24-box, stroke 2.5).
pub(super) fn draw_x_glyph(cv: &mut Canvas, cx: f32, cy: f32, color: Rgba, alpha: f32) {
    let k = 13.0 / 24.0;
    let e = 7.0 * k;
    let sw = 2.5 * k;
    let bb = Rect::new(cx - 7.0, cy - 7.0, cx + 7.0, cy + 7.0);
    cv.fill_sdf(bb, color, alpha, |x, y| {
        sd_segment(x, y, cx - e, cy - e, cx + e, cy + e).min(sd_segment(x, y, cx - e, cy + e, cx + e, cy - e)) - sw * 0.5
    });
}

fn draw_bubble(cv: &mut Canvas, st: &RenderState, ctx: &Ctx, g: &Geometry, app: &Appearance, a: &AppBubble, t: f64) {
    let (bx, by, br) = g.bubble;
    let alpha = g.bubble_t;
    let d = br * 2.0;
    let r = Rect::new(bx - br, by - br, bx + br, by + br);
    // a glass circle: same recipe as the pill, circle radius
    let sdf = move |x: f32, y: f32| sd_capsule(x, y, bx, by, d, d);
    let surf = Surface { field: r, radius: Some(br), sdf: &sdf };
    glass::paint(cv, ctx, &surf, &Params { alpha, shadow: app.shadow, shadow_alpha: alpha, lift: app.lift, edge: app.edge, frost: None });
    // icon, snapped to whole device pixels; a replaced icon fades out while the new one fades in
    let (mix, prev) = st.icon_mix(t);
    if let Some(p) = prev {
        blit_icon(cv, p, (bx, by), st.scale, alpha * (1.0 - mix));
    }
    blit_icon(cv, &a.icon, (bx, by), st.scale, alpha * mix);
}

pub(super) fn blit_icon(cv: &mut Canvas, ic: &Pixmap, (bx, by): (f32, f32), s: f32, alpha: f32) {
    if alpha <= 0.0 {
        return;
    }
    let (iw, ih) = (ic.width() as i32, ic.height() as i32);
    let ox = (bx * s - iw as f32 * 0.5).round() as i32;
    let oy = (by * s - ih as f32 * 0.5).round() as i32;
    let d = ic.data();
    for y in 0..ih {
        for x in 0..iw {
            let i = ((y * iw + x) * 4) as usize;
            let pa = d[i + 3] as f32 / 255.0;
            if pa <= 0.0 {
                continue;
            }
            cv.blend(ox + x, oy + y, [d[i] as f32 / 255.0 * alpha, d[i + 1] as f32 / 255.0 * alpha, d[i + 2] as f32 / 255.0 * alpha, pa * alpha]);
        }
    }
}

// --- detached cancel button ---------------------------------------------------------------

/// Opacity of the button's glass while it slides out (`cancel_t` 0..1): opaque early, so the liquid
/// neck that still joins it to the pill reads as glass.
pub(super) fn cancel_alpha(t: f32) -> f32 {
    let c = (t / 0.45).clamp(0.0, 1.0);
    c * c * (3.0 - 2.0 * c)
}

/// Opacity of the X glyph: it joins in the second half of the emergence.
pub(super) fn cancel_glyph_alpha(t: f32) -> f32 {
    ((t - 0.35) / 0.65).clamp(0.0, 1.0)
}

/// Largest fillet (px) of the liquid neck between pill and button.
const NECK_K: f32 = 18.0;
/// The neck has pinched off by this emergence.
const NECK_END: f32 = 0.85;

/// Fillet of the neck at emergence `e`: none while the button is still inside the pill, strongest
/// halfway out, gone (detached) at [`NECK_END`] and through the spring's bounce after it.
pub(super) fn neck_k(e: f32) -> f32 {
    let c = (e / NECK_END).clamp(0.0, 1.0);
    NECK_K * 4.0 * c * (1.0 - c)
}

/// Polynomial smooth minimum: the union of two distance fields with a fillet of size `k`.
pub(super) fn smin(a: f32, b: f32, k: f32) -> f32 {
    if k <= 0.0 {
        return a.min(b);
    }
    let h = (0.5 + 0.5 * (b - a) / k).clamp(0.0, 1.0);
    b * (1.0 - h) + a * h - k * h * (1.0 - h)
}

/// The cancel button: a glass circle with the bubble's recipe (surface, rim, border, shadow), as tall as
/// the pill and `CANCEL_GAP` beside it. On its way out it is poured from the pill: a smooth union of
/// the two shapes whose neck stretches and pinches off; the pill is painted over its own part of it.
fn draw_cancel_button(cv: &mut Canvas, ctx: &Ctx, g: &Geometry, app: &Appearance) {
    let (cx, cy, r) = g.cancel;
    let d = r * 2.0;
    let alpha = cancel_alpha(g.cancel_t);
    let k = neck_k(g.cancel_t);
    let params = Params { alpha, shadow: app.shadow, shadow_alpha: alpha, lift: app.lift, edge: app.edge, frost: None };
    if k <= 0.05 {
        let field = Rect::new(cx - r, cy - r, cx + r, cy + r);
        let sdf = move |x: f32, y: f32| sd_capsule(x, y, cx, cy, d, d);
        glass::paint(cv, ctx, &Surface { field, radius: Some(r), sdf: &sdf }, &params);
        return;
    }
    let p = g.pill;
    let (pcx, pcy, pw, ph) = (p.cx(), p.cy(), p.w(), p.h());
    // the fused outline outside the pill (1 px under its edge, so no seam shows)
    let sdf = move |x: f32, y: f32| {
        let pill = sd_capsule(x, y, pcx, pcy, pw, ph);
        smin(sd_capsule(x, y, cx, cy, d, d), pill, k).max(-(pill + 1.0))
    };
    // the shadow is the circle's alone: the fused field's box would clip it into a hard-edged block
    // under the pill (which casts its own)
    let circle = move |x: f32, y: f32| sd_capsule(x, y, cx, cy, d, d);
    let cfield = Rect::new(cx - r, cy - r, cx + r, cy + r);
    glass::paint_shadow(cv, &Surface { field: cfield, radius: Some(r), sdf: &circle }, app.shadow, alpha);
    let field = Rect::new((p.r - ph * 0.5).min(cx - r), p.t.min(cy - r), cx + r, p.b.max(cy + r));
    glass::paint(cv, ctx, &Surface { field, radius: Some(r), sdf: &sdf }, &Params { shadow_alpha: 0.0, ..params });
}

// --- toasts ------------------------------------------------------------------------------

/// The toast: a glass capsule with the cancel button's recipe, poured out of the top of the pill
/// with the same stretching neck, so the two read as one family.
fn draw_toast_capsule(cv: &mut Canvas, ctx: &Ctx, g: &Geometry, app: &Appearance) {
    let c = g.toast;
    let (cx, cy, w, h) = (c.cx(), c.cy(), c.w(), c.h());
    let alpha = cancel_alpha(g.toast_t);
    let k = neck_k(g.toast_t);
    let params = Params { alpha, shadow: app.shadow, shadow_alpha: alpha, lift: app.lift, edge: app.edge, frost: None };
    let capsule = move |x: f32, y: f32| sd_capsule(x, y, cx, cy, w, h);
    if k <= 0.05 {
        glass::paint(cv, ctx, &Surface { field: c, radius: Some(h * 0.5), sdf: &capsule }, &params);
        return;
    }
    let p = g.pill;
    let (pcx, pcy, pw, ph) = (p.cx(), p.cy(), p.w(), p.h());
    let sdf = move |x: f32, y: f32| {
        let pill = sd_capsule(x, y, pcx, pcy, pw, ph);
        smin(capsule(x, y), pill, k).max(-(pill + 1.0))
    };
    glass::paint_shadow(cv, &Surface { field: c, radius: Some(h * 0.5), sdf: &capsule }, app.shadow, alpha);
    let field = Rect::new(c.l.min(p.l), c.t.min(p.t), c.r.max(p.r), p.cy().max(c.b));
    glass::paint(cv, ctx, &Surface { field, radius: Some(h * 0.5), sdf: &sdf }, &Params { shadow_alpha: 0.0, ..params });
}

/// The toast's label font.
fn toast_font(scale: f32) -> Font {
    Font::new(TOAST_FONT_PX, scale, TOAST_FONT_WEIGHT)
}

/// A toast for `label`, measured for the panel `position`: a label too wide for the window is cut
/// with an ellipsis so the capsule always fits.
pub fn make_toast(kind: ToastKind, label: &str, retry: bool, scale: f32, position: crate::core::config::PanelPosition) -> Toast {
    let scale = sane_scale(scale);
    let font = toast_font(scale);
    let max_w = win_w(position) - 2.0 * TOAST_MARGIN;
    let measure = |l: &str| text::measure(l, font) / scale;
    let mut label = label.trim().to_string();
    let mut width = Toast::width_for(measure(&label), retry);
    while width > max_w && label.chars().count() > 1 {
        let keep: String = label.trim_end_matches('\u{2026}').chars().collect::<Vec<_>>().split_last().map(|(_, rest)| rest.iter().collect()).unwrap_or_default();
        label = format!("{}\u{2026}", keep.trim_end());
        width = Toast::width_for(measure(&label), retry);
    }
    Toast { kind, label, retry, width: width.min(max_w) }
}

/// Error mark: a red circle outline with an exclamation point, in the check mark's slot.
fn toast_error_color(dark: bool) -> Rgba {
    if dark { Rgba::hex(0xf87171) } else { Rgba::hex(0xdc2626) }
}

/// Icon + label (+ the Retry arrow), centred in the capsule.
pub(super) fn draw_toast_content(cv: &mut Canvas, st: &RenderState, toast: &Toast, c: Rect, alpha: f32) {
    let s = st.scale;
    let font = toast_font(s);
    let tw = text::measure(&toast.label, font) / s;
    let retry_w = if toast.retry { TOAST_GAP + TOAST_RETRY } else { 0.0 };
    let x0 = c.cx() - (TOAST_ICON + TOAST_GAP + tw + retry_w) * 0.5;
    let cy = c.cy();
    let col = st.pal.fg;
    let bb = Rect::new(x0 - 2.0, cy - 6.5, x0 + TOAST_ICON + 2.0, cy + 6.5);
    match toast.kind {
        ToastKind::Copied => {
            // a rounded check, stroked like the cancel glyph
            let (a, b, d) = ((x0, cy), (x0 + 3.2, cy + 3.0), (x0 + TOAST_ICON, cy - 3.6));
            cv.fill_sdf(bb, col, alpha, |x, y| sd_segment(x, y, a.0, a.1, b.0, b.1).min(sd_segment(x, y, b.0, b.1, d.0, d.1)) - 0.8);
        }
        ToastKind::Error => {
            let red = toast_error_color(st.pal.dark);
            let (ix, r) = (x0 + TOAST_ICON * 0.5, TOAST_ICON * 0.5 + 0.6);
            cv.fill_sdf(bb, red, alpha, |x, y| ((x - ix).hypot(y - cy) - r).abs() - 0.65);
            cv.fill_sdf(bb, red, alpha, |x, y| (sd_segment(x, y, ix, cy - 2.6, ix, cy + 0.5) - 0.7).min((x - ix).hypot(y - (cy + 2.6)) - 0.75));
        }
    }
    let tx = x0 + TOAST_ICON + TOAST_GAP;
    if let Some(m) = text::mask(&toast.label, font) {
        let cell = text::content_height(font) / s;
        text::draw(cv, &m, tx, cy - cell * 0.5, col, alpha);
    }
    if toast.retry {
        let rx = tx + tw + TOAST_GAP;
        let icon = Rect::from_xywh(rx, cy - TOAST_RETRY * 0.5, TOAST_RETRY, TOAST_RETRY);
        let hot = if st.toast_hover { col } else { st.pal.muted_fg };
        icons::draw_retry_icon(cv, icon, s, hot.with_alpha(alpha));
    }
}

// --- tooltip -----------------------------------------------------------------------------

/// The tooltip's label font.
fn tooltip_font(scale: f32) -> Font {
    Font::new(10.0, scale, 400)
}

fn tooltip_box(st: &RenderState, txt: &str, anchor: Rect, align: Align) -> Rect {
    let s = st.scale;
    let tw = text::measure(txt, tooltip_font(s)) / s;
    let w = tw + 12.0 + 2.0; // px-1.5 + border
    let h = 15.0 + 8.0 + 2.0; // text-[10px] * 1.5 line-height + py-1 + border
    let bottom = anchor.t - TOOLTIP_GAP;
    let mut l = match align {
        Align::Right => anchor.r - w,
        Align::Left => anchor.l,
        Align::Center => anchor.cx() - w * 0.5,
    };
    let (ww, _) = window_size(st);
    l = l.clamp(2.0, (ww - w - 2.0).max(2.0));
    Rect::from_xywh(l, bottom - h, w, h)
}

/// `shadow-lg` under the tooltip box `r`.
pub(super) fn draw_tooltip_shadow(cv: &mut Canvas, r: Rect) {
    cv.shadow_rect(r, r.h() * 0.5, (0.0, 10.0), 15.0, -3.0, Rgba::new(0.0, 0.0, 0.0, 0.1), 1.0);
    cv.shadow_rect(r, r.h() * 0.5, (0.0, 4.0), 6.0, -4.0, Rgba::new(0.0, 0.0, 0.0, 0.1), 1.0);
}

pub(super) fn draw_tooltip_text(cv: &mut Canvas, st: &RenderState, txt: &str, r: Rect) {
    let s = st.scale;
    let font = tooltip_font(s);
    if let Some(m) = text::mask(txt, font) {
        let cell = text::content_height(font) / s;
        text::draw(cv, &m, r.l + 1.0 + 6.0, r.t + 1.0 + 4.0 + (15.0 - cell) * 0.5, st.pal.fg, 1.0);
    }
}

fn draw_tooltip(cv: &mut Canvas, st: &RenderState, txt: &str, r: Rect, align: Align) {
    let pal = st.pal;
    let s = st.scale;
    draw_tooltip_shadow(cv, r);
    // body + border: the menu tier of the glass (frosted backdrop under a wash, no refraction)
    let outer = |x: f32, y: f32| sd_capsule(x, y, r.cx(), r.cy(), r.w(), r.h());
    let backdrop = st.backdrop_or_neutral();
    let ctx = Ctx { backdrop: &backdrop, dark: pal.dark };
    glass::paint_menu(cv, &ctx, r, 1.0, &outer);
    // arrow (4x2 triangle on the bottom edge), in the colour of the body behind it
    let ax = match align {
        Align::Right => r.r - 1.0 - 12.0 - 4.0,
        Align::Left => r.l + 1.0 + 12.0,
        Align::Center => r.cx() - 2.0,
    };
    let ay = r.b - 1.0;
    cv.shade_sdf(
        Rect::new(ax - 1.0, ay, ax + 5.0, ay + 3.0),
        |x, y| arrow_sd(x, y, ax, ay),
        |x, y, c| {
            let p = glass::menu_color(&ctx, x * s, y * s);
            [p[0] * c, p[1] * c, p[2] * c, c]
        },
    );
    draw_tooltip_text(cv, st, txt, r);
}

/// Signed distance to the tooltip arrow: top edge (ax, ay)-(ax+4, ay), apex (ax+2, ay+2).
fn arrow_sd(px: f32, py: f32, ax: f32, ay: f32) -> f32 {
    let dy = py - ay;
    let r = std::f32::consts::FRAC_1_SQRT_2;
    (ay - py).max(-(px - ax - dy) * r).max(-((ax + 4.0) - px - dy) * r)
}

// --- steady-state frame cache ---------------------------------------------------------------

/// What [`FrameCache::render`] did to the pixmap.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FrameOutcome {
    /// The pixmap already shows this frame; nothing needs uploading.
    Skip,
    /// Only this rect of the pixmap changed (the whole pixmap for a full repaint).
    Dirty(DevRect),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Kind {
    /// Recording with every non-waveform animation settled: only the 52x24 lane moves.
    Lane,
    /// Thinking with the entrance settled: only the glow (a disc around the pill) moves.
    Glow,
}

/// Bars are redrawn only when one moved by more than this many pixels (1/255 of a pixel is below
/// what an 8-bit coverage value can show).
pub const BAR_EPS: f32 = 1.0 / 255.0;

/// 64-bit FNV-1a, for the cheap per-frame "did anything static change" signature.
struct Fnv(u64);

impl Hasher for Fnv {
    fn finish(&self) -> u64 {
        self.0
    }
    fn write(&mut self, bytes: &[u8]) {
        for &b in bytes {
            self.0 = (self.0 ^ b as u64).wrapping_mul(0x0000_0100_0000_01b3);
        }
    }
}

impl Fnv {
    fn new() -> Fnv {
        Fnv(0xcbf2_9ce4_8422_2325)
    }
    fn f(&mut self, v: f32) {
        self.write_u32(v.to_bits());
    }
    fn c(&mut self, c: Rgba) {
        self.f(c.r);
        self.f(c.g);
        self.f(c.b);
        self.f(c.a);
    }
}

/// Is the frame at `t` one of the two steady shapes? Everything except the lane (resp. the glow) is a
/// pure function of the state, not of `t`: no track is moving, nothing pulses, no toast.
pub(super) fn classify(st: &RenderState, t: f64) -> Option<Kind> {
    if st.pulse_since.is_some() || st.toast_showing(t) {
        return None;
    }
    let tracks = [&st.compact, &st.grad, &st.wave_live, &st.wave_rest, &st.divider, &st.glow, &st.bubble, &st.cancel_hot, &st.icon_swap];
    if tracks.iter().any(|tr| tr.is_active(t)) || st.cancel.is_active(t) || st.appearance.is_active(t) {
        return None;
    }
    let (live, rest, glow) = (st.wave_live.value(t), st.wave_rest.value(t), st.glow.value(t));
    match (st.mode(), st.look()) {
        (PillMode::Recording, Look::Recording) => {
            // a clipped lane is never steady; with `compact` settled this is only a guard
            let full_lane = contents_layout(&st.geometry(t), st.divider.value(t).clamp(0.0, 1.0)).lane_w >= LANE_W - 0.01;
            (glow <= 0.002 && live > 0.003 && rest <= 0.003 && full_lane).then_some(Kind::Lane)
        }
        (PillMode::Thinking, Look::Thinking) => (glow > 0.002 && live <= 0.003 && rest <= 0.003).then_some(Kind::Glow),
        _ => None,
    }
}

/// Is there anything in the overlay group (ring, cancel glyph, tooltip) at this instant?
fn has_overlay(st: &RenderState, g: &Geometry) -> bool {
    st.look() == Look::Unavailable || g.cancel_t > 0.35 || g.toast_t > 0.35 || ((st.pointer().pill || st.pointer().bubble) && tooltip_for(st).is_some())
}

/// Hash of everything that decides the static pixels of a steady frame.
pub(super) fn signature(st: &RenderState, t: f64, g: &Geometry, size: (u32, u32), kind: Kind) -> u64 {
    let mut h = Fnv::new();
    h.write_u8(kind as u8);
    h.write_u32(size.0);
    h.write_u32(size.1);
    h.f(st.scale);
    let p = &st.pal;
    h.write_u8(p.dark as u8);
    for c in [p.fg, p.muted_fg, p.border, p.border_hover, p.surface0, p.surface1, p.surface3, p.popover] {
        h.c(c);
    }
    h.f(p.halo_opacity);
    h.f(p.comet_opacity);
    h.write_u8(st.position as u8);
    h.write_u8(st.show_app_bubble as u8);
    h.write(st.hotkey_label.as_bytes());
    h.write_u8(st.mode() as u8);
    h.write_u8(st.look() as u8);
    let ptr = st.pointer();
    h.write_u8(ptr.group as u8 | (ptr.pill as u8) << 1 | (ptr.bubble as u8) << 2 | (ptr.cancel as u8) << 3);
    let geom = [g.compact, g.pill.l, g.pill.t, g.pill.r, g.pill.b, g.cancel_t, g.bubble_t, g.cancel.0, g.cancel.1, g.cancel.2, g.bubble.0, g.bubble.1, g.bubble.2];
    for v in geom {
        h.f(v);
    }
    let a = st.appearance_at(t);
    h.f(a.lift);
    h.f(a.edge);
    // the frosted picture under the glass (and where it sits in the window)
    h.write_u64(st.backdrop.as_ref().map_or(0, |b| b.id));
    for v in [a.shadow.dy, a.shadow.blur, a.shadow.spread, a.shadow.alpha] {
        h.f(v);
    }
    for v in [st.grad.value(t), st.cancel_hot.value(t), st.divider.value(t), st.wave_live.value(t), st.wave_rest.value(t)] {
        h.f(v);
    }
    // the icon's address identifies its pixels; the cache keeps the Arc alive so it cannot be reused
    h.write_usize(st.app().map_or(0, |a| Arc::as_ptr(&a.icon) as usize));
    h.f(st.icon_swap.value(t));
    // the bubble's tooltip shows the app name, which may change while the icon Arc is reused
    if let Some(a) = st.app() {
        h.write(a.name.as_bytes());
    }
    h.finish()
}

/// Device rect covering every pixel the waveform bars can touch (the 52x24 lane plus AA slack).
pub(super) fn lane_rect(st: &RenderState, g: &Geometry, t: f64, w: i32, h: i32) -> DevRect {
    let ct = contents_layout(g, st.divider.value(t).clamp(0.0, 1.0));
    let lane = Rect::from_xywh(ct.lane_x, ct.cy - LANE_H * 0.5, ct.lane_w, LANE_H);
    DevRect::of(lane.inflate(2.0), st.scale, w, h)
}

/// Device rect covering the halo, ring and comet. The sprites reach `GLOW_RADIUS + 16` logical px
/// from the pill's centre (scaled by its glow box, which breathes up to 1.05x); a test sweeps the
/// orbit to guard the margin.
fn glow_rect(g: &Geometry, scale: f32, w: i32, h: i32) -> DevRect {
    let box_s = (g.pill.w() + 8.0).max(g.pill.h() + 8.0) / (GLOW_RADIUS * 2.0);
    let half = (GLOW_RADIUS + 16.0) * box_s * 1.05 + 3.0;
    DevRect::of(Rect::new(g.pill.cx() - half, g.pill.cy() - half, g.pill.cx() + half, g.pill.cy() + half), scale, w, h)
}

fn ensure(slot: &mut Option<Pixmap>, w: u32, h: u32) -> Option<&mut Pixmap> {
    if slot.as_ref().is_none_or(|p| p.width() != w || p.height() != h) {
        *slot = Pixmap::new(w, h);
    }
    slot.as_mut()
}

/// Incremental renderer for the window: [`FrameCache::render`] has the same result as
/// [`render_into`] but, once an animation has settled into one of two steady shapes, it redraws only
/// what moves and says which rect changed.
///
/// - Recording: everything but the bars (shadow, body, logo, bubble) is cached in `base`. Each frame
///   restores the 52x24 lane from `base` and redraws the bars over it; an overlay that reaches into
///   the lane (the tooltip's soft shadow) is laid back over them. A frame whose bars all moved by
///   <= 1/255 px is skipped outright.
/// - Thinking: the glow is the only moving layer. The rest of the frame is cached in `base`; each
///   frame draws the glow alone into `scratch`, then composites `base` over it inside the glow's
///   bounding rect (the same as drawing in order, up to 8-bit rounding on partly covered edges).
///
/// Any change to the static inputs changes [`signature`] and any animation still running fails
/// [`classify`]; both end in a full repaint. After the target pixmap is replaced, or its content
/// stops matching the last frame (window hidden), call [`FrameCache::reset`].
pub struct FrameCache {
    kind: Option<Kind>,
    sig: u64,
    base: Option<Pixmap>,
    /// Glow layer (Glow) or the overlay layer (Lane, used only when it overlaps the lane).
    scratch: Option<Pixmap>,
    over_in_lane: bool,
    lane: DevRect,
    glow: DevRect,
    last_h: [f32; WAVE_BARS],
    /// Keeps the app icon alive so its address stays a valid signature input.
    icon: Option<Arc<Pixmap>>,
}

impl Default for FrameCache {
    fn default() -> Self {
        Self::new()
    }
}

impl FrameCache {
    pub fn new() -> FrameCache {
        let zero = DevRect::full(0, 0);
        FrameCache { kind: None, sig: 0, base: None, scratch: None, over_in_lane: false, lane: zero, glow: zero, last_h: [0.0; WAVE_BARS], icon: None }
    }

    /// Forget everything: the next frame is a full repaint.
    pub fn reset(&mut self) {
        self.kind = None;
        self.icon = None;
    }

    /// Draw the frame at `t` into `pm` (exactly `pixel_size(st)`); returns what changed in it.
    pub fn render(&mut self, st: &RenderState, t: f64, pm: &mut Pixmap) -> FrameOutcome {
        let (w, h) = (pm.width() as i32, pm.height() as i32);
        let full = FrameOutcome::Dirty(DevRect::full(w, h));
        let Some(kind) = classify(st, t) else {
            self.kind = None;
            render_into(st, t, pm);
            return full;
        };
        let g = st.geometry(t);
        let sig = signature(st, t, &g, (pm.width(), pm.height()), kind);
        if self.kind == Some(kind) && self.sig == sig {
            return match kind {
                Kind::Lane => self.update_lane(st, &g, t, pm),
                Kind::Glow => self.update_glow(st, &g, t, pm),
            };
        }
        self.rebuild(st, &g, t, pm, kind, sig);
        full
    }

    fn rebuild(&mut self, st: &RenderState, g: &Geometry, t: f64, pm: &mut Pixmap, kind: Kind, sig: u64) {
        let (w, h) = (pm.width(), pm.height());
        self.kind = None;
        self.icon = st.app().map(|a| a.icon.clone());
        let (Some(base), Some(scratch)) = (ensure(&mut self.base, w, h), ensure(&mut self.scratch, w, h)) else {
            render_into(st, t, pm);
            return;
        };
        base.data_mut().fill(0);
        scratch.data_mut().fill(0);
        let scale = st.scale;
        match kind {
            Kind::Lane => {
                draw_under(&mut Canvas::new(base, scale), st, g, t);
                // the same operations, in the same order, on the same pixels as `render_into`
                pm.data_mut().copy_from_slice(base.data());
                let hs = st.waveform().heights(t);
                {
                    let mut cv = Canvas::new(pm, scale);
                    draw_bars(&mut cv, st, g, t, &hs);
                    draw_over(&mut cv, st, g, t);
                }
                self.lane = lane_rect(st, g, t, w as i32, h as i32);
                self.last_h = hs;
                self.over_in_lane = false;
                if has_overlay(st, g) {
                    draw_over(&mut Canvas::new(scratch, scale), st, g, t);
                    self.over_in_lane = any_alpha(scratch.data(), w as i32, self.lane);
                }
            }
            Kind::Glow => {
                {
                    let mut cv = Canvas::new(base, scale);
                    draw_under(&mut cv, st, g, t);
                    draw_bars(&mut cv, st, g, t, &st.waveform().heights(t));
                    draw_over(&mut cv, st, g, t);
                }
                draw_glow(&mut Canvas::new(scratch, scale), st, g, t);
                over_rect(pm.data_mut(), base.data(), scratch.data(), w as i32, DevRect::full(w as i32, h as i32));
                self.glow = glow_rect(g, scale, w as i32, h as i32);
            }
        }
        self.sig = sig;
        self.kind = Some(kind);
    }

    fn update_lane(&mut self, st: &RenderState, g: &Geometry, t: f64, pm: &mut Pixmap) -> FrameOutcome {
        let hs = st.waveform().heights(t);
        if hs.iter().zip(&self.last_h).all(|(a, b)| (a - b).abs() <= BAR_EPS) {
            return FrameOutcome::Skip;
        }
        let (Some(base), Some(scratch)) = (self.base.as_ref(), self.scratch.as_ref()) else { return self.fallback(st, t, pm) };
        let (w, r) = (pm.width() as i32, self.lane);
        copy_rect(pm.data_mut(), base.data(), w, r);
        draw_bars(&mut Canvas::new(pm, st.scale), st, g, t, &hs);
        if self.over_in_lane {
            over_in_place(pm.data_mut(), scratch.data(), w, r);
        }
        self.last_h = hs;
        FrameOutcome::Dirty(r)
    }

    fn update_glow(&mut self, st: &RenderState, g: &Geometry, t: f64, pm: &mut Pixmap) -> FrameOutcome {
        let (Some(base), Some(scratch)) = (self.base.as_ref(), self.scratch.as_mut()) else { return self.fallback(st, t, pm) };
        let (w, r) = (pm.width() as i32, self.glow);
        clear_rect(scratch.data_mut(), w, r);
        draw_glow(&mut Canvas::new(scratch, st.scale), st, g, t);
        over_rect(pm.data_mut(), base.data(), scratch.data(), w, r);
        FrameOutcome::Dirty(r)
    }

    fn fallback(&mut self, st: &RenderState, t: f64, pm: &mut Pixmap) -> FrameOutcome {
        self.kind = None;
        render_into(st, t, pm);
        FrameOutcome::Dirty(DevRect::full(pm.width() as i32, pm.height() as i32))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::config::PanelPosition;
    use crate::daemon::pill::PillMode;
    use crate::daemon::pill::theme::Palette;

    /// macOS draws the pill's window itself (`layers.rs`): this renderer makes only previews there, so
    /// how long a frame takes does not matter.
    const NOT_LIVE: bool = cfg!(target_os = "macos");

    fn rec_state(dark: bool) -> RenderState {
        let mut s = RenderState::new(Palette::get(dark), 1.0, PanelPosition::BottomRight);
        s.set_mode(PillMode::Recording, 0.0);
        s
    }

    fn alpha_at(pm: &Pixmap, x: u32, y: u32) -> u8 {
        pm.pixel(x, y).unwrap().alpha()
    }

    /// A failed DPI/monitor query (scale 0, NaN, inf, absurd) must not panic the daemon's render path.
    #[test]
    fn degenerate_scales_render_without_panicking() {
        for scale in [0.0f32, -2.0, f32::MIN_POSITIVE, f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            for dark in [false, true] {
                for mode in [PillMode::Idle, PillMode::Preparing, PillMode::Recording, PillMode::Thinking, PillMode::Unavailable] {
                    let mut s = RenderState::new(Palette::get(dark), scale, PanelPosition::BottomRight);
                    s.set_app(AppBubble::new("App", &[200u8; 8 * 8 * 4], 8, scale), 0.0);
                    s.set_mode(mode, 0.0);
                    let pm = render_frame(&s, 1500.0).unwrap_or_else(|| panic!("scale {scale}: no frame"));
                    assert_eq!((pm.width(), pm.height()), pixel_size(&s), "scale {scale}");
                    // the incremental path too
                    let mut cache = FrameCache::new();
                    let mut target = Pixmap::new(pm.width(), pm.height()).unwrap();
                    cache.render(&s, 1500.0, &mut target);
                    cache.render(&s, 1520.0, &mut target);
                }
                // an error toast with the retry arrow
                let mut s = RenderState::new(Palette::get(dark), scale, PanelPosition::BottomCenter);
                s.set_scale(scale);
                s.show_toast(make_toast(ToastKind::Error, "Transcription failed", true, scale, PanelPosition::BottomCenter), 0.0);
                assert!(render_frame(&s, 400.0).is_some(), "scale {scale}: error toast");
            }
        }
        // an absurd scale is clamped, never allocated (not rendered: a 16x frame is slow in debug builds)
        let huge = RenderState::new(Palette::LIGHT, 1e9, PanelPosition::BottomRight);
        assert_eq!(pixel_size(&huge), pixel_size(&RenderState::new(Palette::LIGHT, 16.0, PanelPosition::BottomRight)));
        // zero sizes straight into the helpers
        let mut s = RenderState::new(Palette::LIGHT, 0.0, PanelPosition::BottomRight);
        assert_eq!(pixel_size(&s), pixel_size(&RenderState::new(Palette::LIGHT, 0.25, PanelPosition::BottomRight)), "clamped to the smallest usable scale");
        s.set_scale(f32::NAN);
        assert_eq!(s.scale, 1.0);
        let src = Pixmap::new(4, 4).unwrap();
        assert_eq!(resample(&src, 0).map(|p| p.width()), Some(1));
        assert!(Sprites::get(0.0).is_some());
        assert!(AppBubble::new("x", &[], 0, 1.0).is_none());
    }

    /// The glass body is exactly the approved capsule: opaque inside it, nothing but the soft shadow
    /// (alpha <= `shadow_max`) outside it. Skips the logo/bars (they do not change alpha inside).
    fn assert_footprint(pm: &Pixmap, cx: f32, cy: f32, w: f32, h: f32, shadow_max: u8) {
        let mut body = 0usize;
        for y in 0..pm.height() {
            for x in 0..pm.width() {
                let d = sd_capsule(x as f32 + 0.5, y as f32 + 0.5, cx, cy, w, h);
                let a = alpha_at(pm, x, y);
                if d <= -1.0 {
                    assert_eq!(a, 255, "inside the capsule at ({x},{y})");
                    body += 1;
                } else if d >= 1.0 {
                    assert!(a <= shadow_max, "outside the capsule at ({x},{y}): alpha {a}");
                }
            }
        }
        // area of the capsule shrunk by 1 px: (w - h) * (h - 2) + pi * ((h - 2) / 2)^2
        let want = (w - h) * (h - 2.0) + std::f32::consts::PI * ((h - 2.0) * 0.5).powi(2);
        assert!((body as f32 - want).abs() < want * 0.03, "body area {body}, want {want}");
    }

    #[test]
    fn idle_circle_is_40x40_at_bottom_right() {
        let s = RenderState::new(Palette::LIGHT, 1.0, PanelPosition::BottomRight);
        let pm = render(&s, 0.0);
        assert_eq!((pm.width(), pm.height()), (208, 120));
        // circle spans x 156..196, y 68..108
        assert_eq!(alpha_at(&pm, 176, 88), 255);
        assert!(alpha_at(&pm, 157, 88) > 128);
        assert_footprint(&pm, 176.0, 88.0, 40.0, 40.0, 24);
        // the glass is light in light mode, away from the logo: frost over the neutral backdrop
        let px = pm.pixel(165, 80).unwrap();
        assert!(px.red() > 0xc8 && px.green() > 0xc8 && px.blue() > 0xc8, "{px:?}");
    }

    #[test]
    fn recording_capsule_has_98x36_footprint() {
        let s = rec_state(false);
        let pm = render(&s, 1500.0);
        // capsule x 98..196, y 72..108
        assert!(alpha_at(&pm, 99, 90) > 128);
        assert_eq!(alpha_at(&pm, 150, 90), 255);
        assert_footprint(&pm, 147.0, 90.0, 98.0, 36.0, 24);
    }
    fn ink(pm: &Pixmap, x: u32, y: u32) -> bool {
        pm.pixel(x, y).unwrap().red() < 128
    }

    #[test]
    fn waveform_bars_follow_levels() {
        let mut s = rec_state(false);
        // constant full-scale display level for 1500 ms at 60 fps
        let mut t = 0.0;
        while t <= 1500.0 {
            s.tick_level(t, 1.0);
            t += 1000.0 / 60.0;
        }
        let pm = render(&s, 1500.0);
        // lane x = 132..184 (pill 98..196, logo 104..126, 6 px margins); bar i is centred at 133 + 5i
        for i in 0..11u32 {
            let x = 133 + 5 * i;
            assert!(ink(&pm, x, 80) && ink(&pm, x, 100), "bar {i} should reach max height");
            assert!(!ink(&pm, x + 2, 90), "3 px gap after bar {i}");
        }
        // silence: bars collapse to 4 px (rows 88..92)
        let mut s2 = rec_state(false);
        let mut t = 0.0;
        while t <= 1500.0 {
            s2.tick_level(t, 0.0);
            t += 1000.0 / 60.0;
        }
        let pm2 = render(&s2, 1500.0);
        for i in 0..11u32 {
            let x = 133 + 5 * i;
            assert!(ink(&pm2, x, 90), "bar {i} min height");
            assert!(!ink(&pm2, x, 85) && !ink(&pm2, x, 95), "bar {i} must not exceed 4 px");
        }
    }

    #[test]
    fn render_recording_is_fast() {
        let mut s = rec_state(true);
        let mut t = 0.0;
        while t <= 1000.0 {
            s.tick_level(t, 0.4);
            t += 1000.0 / 60.0;
        }
        let mut pm = Pixmap::new(208, 120).unwrap();
        // warm: the first paint of a shape evaluates the field inline, the second bakes its map
        render_into(&s, 1000.0, &mut pm);
        render_into(&s, 1000.0, &mut pm);
        let n = 50;
        let t0 = std::time::Instant::now();
        for _ in 0..n {
            render_into(&s, 1000.0, &mut pm);
        }
        let per = t0.elapsed().as_secs_f64() * 1000.0 / n as f64;
        // loose bound for debug builds; the release gate (<0.5 ms) is checked by `cli_render --bench`
        assert!(per < if cfg!(debug_assertions) { 20.0 } else { 0.5 }, "render {per:.3} ms");
    }

    #[test]
    fn cancel_button_is_a_separate_glass_circle_beside_the_pill() {
        let mut s = rec_state(false);
        s.settle();
        s.set_pointer(Pointer { group: true, pill: true, bubble: false, cancel: false }, 1000.0);
        let t = 2000.0;
        let g = s.geometry(t);
        let (cx, cy, r) = g.cancel;
        // as tall as the pill, 8 px to its right
        assert!((r * 2.0 - g.pill.h()).abs() < 0.01 && (cx - r - g.pill.r - 8.0).abs() < 0.01, "{g:?}");
        let pm = render(&s, t);
        // glass in the button, X glyph on top of it, and the 8 px gap between the two surfaces shows
        // (almost) nothing but the soft shadows: no neck
        assert_eq!(alpha_at(&pm, (cx - r + 3.0) as u32, cy as u32), 255);
        let mid = alpha_at(&pm, (g.pill.r + 4.0) as u32, cy as u32);
        assert!(mid < 120, "gap alpha {mid}");
        let glyph = pm.pixel(cx as u32, cy as u32).unwrap();
        assert!(glyph.red() < 0xa0, "X glyph {glyph:?}");
    }

    #[test]
    fn dark_theme_uses_dark_tokens() {
        let s = RenderState::new(Palette::DARK, 1.0, PanelPosition::BottomRight);
        let pm = render(&s, 0.0);
        // dark frost over the neutral backdrop: well below the light theme's glass, away from the logo
        let px = pm.pixel(165, 80).unwrap();
        let light = render(&RenderState::new(Palette::LIGHT, 1.0, PanelPosition::BottomRight), 0.0).pixel(165, 80).unwrap();
        assert!(px.red() < 0x50 && px.green() < 0x50 && px.blue() < 0x50, "{px:?}");
        assert!(light.red() > px.red() + 0x60);
    }

    #[test]
    fn scale_doubles_the_window() {
        let s = RenderState::new(Palette::LIGHT, 2.0, PanelPosition::BottomRight);
        let pm = render(&s, 0.0);
        assert_eq!((pm.width(), pm.height()), (416, 240));
        assert_eq!(alpha_at(&pm, 352, 176), 255);
    }

    // --- FrameCache ----------------------------------------------------------------------------

    const FRAME: f64 = 1000.0 / 60.0;

    /// Tick a state at 60 fps from `*t` up to (and including) `until`; `level` is the mic display level (0..1).
    fn run(s: &mut RenderState, t: &mut f64, until: f64, level: &dyn Fn(f64) -> f32) {
        while *t <= until {
            s.tick_level(*t, level(*t));
            *t += FRAME;
        }
    }

    fn speech(t: f64) -> f32 {
        0.1 + 0.85 * (t / 137.0).sin().abs() as f32
    }

    fn new_pm(s: &RenderState) -> Pixmap {
        let (w, h) = pixel_size(s);
        Pixmap::new(w, h).unwrap()
    }

    fn max_diff(a: &Pixmap, b: &Pixmap) -> u8 {
        a.data().iter().zip(b.data()).map(|(x, y)| x.abs_diff(*y)).max().unwrap_or(0)
    }

    /// Bytes that differ between two same-size pixmaps outside `r`.
    fn changed_outside(a: &[u8], b: &Pixmap, r: DevRect) -> usize {
        let w = b.width() as usize;
        (0..a.len() / 4).filter(|i| !r.contains_pixel((i % w) as i32, (i / w) as i32) && a[i * 4..i * 4 + 4] != b.data()[i * 4..i * 4 + 4]).count()
    }

    fn full_rect(pm: &Pixmap) -> DevRect {
        DevRect::full(pm.width() as i32, pm.height() as i32)
    }

    /// Logical lane box of the settled recording capsule at bottom-right: x 132..184, y 78..102.
    fn lane_dev(scale: f32, pm: &Pixmap) -> DevRect {
        DevRect::of(Rect::new(132.0 - 3.0, 78.0 - 3.0, 184.0 + 3.0, 102.0 + 3.0), scale, pm.width() as i32, pm.height() as i32)
    }

    #[test]
    fn steady_recording_frame_touches_only_the_lane_rect() {
        for (scale, dark) in [(1.0f32, false), (1.0, true), (1.25, false), (2.0, true)] {
            let mut s = RenderState::new(Palette::get(dark), scale, PanelPosition::BottomRight);
            s.set_mode(PillMode::Recording, 0.0);
            let mut t = 0.0;
            run(&mut s, &mut t, 1500.0, &speech);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            // the first steady frame paints everything and is the golden path byte for byte
            assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
            assert_eq!(pm.data(), render(&s, t).data(), "scale {scale} dark {dark}: first frame");
            let lane = lane_dev(scale, &pm);
            let (mut dirty, mut skipped) = (0, 0);
            for _ in 0..180 {
                s.tick_level(t, speech(t));
                let before = pm.data().to_vec();
                match cache.render(&s, t, &mut pm) {
                    FrameOutcome::Skip => {
                        skipped += 1;
                        assert_eq!(before, pm.data());
                        // a skipped frame is within rounding of the true frame
                        assert!(max_diff(&pm, &render(&s, t)) <= 2, "skipped frame drifted at {t}");
                    }
                    FrameOutcome::Dirty(r) => {
                        dirty += 1;
                        assert!(!r.is_empty() && r.x0 >= lane.x0 && r.y0 >= lane.y0 && r.x1 <= lane.x1 && r.y1 <= lane.y1, "{r:?} outside the lane {lane:?}");
                        assert!(r.area() * 10 < full_rect(&pm).area(), "dirty rect {r:?} is not small");
                        assert_eq!(changed_outside(&before, &pm, r), 0, "pixels outside {r:?} changed");
                        assert_eq!(pm.data(), render(&s, t).data(), "lane update differs from a full render at {t}");
                    }
                }
                t += FRAME;
            }
            assert!(dirty > 100, "bars moved on most frames ({dirty} dirty, {skipped} skipped)");
        }
    }

    #[test]
    fn lane_updates_match_the_full_render_at_every_dock_position() {
        for pos in [PanelPosition::BottomLeft, PanelPosition::BottomCenter, PanelPosition::BottomRight] {
            let mut s = RenderState::new(Palette::get(true), 1.5, pos);
            s.set_mode(PillMode::Recording, 0.0);
            let mut t = 0.0;
            run(&mut s, &mut t, 1500.0, &speech);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            cache.render(&s, t, &mut pm);
            for _ in 0..60 {
                s.tick_level(t, speech(t));
                if let FrameOutcome::Dirty(r) = cache.render(&s, t, &mut pm) {
                    assert!(r.area() * 10 < full_rect(&pm).area(), "{pos:?}: {r:?} is not small");
                }
                assert!(max_diff(&pm, &render(&s, t)) <= 2, "{pos:?}: drifted at {t}");
                t += FRAME;
            }
        }
    }

    /// The bubble's rectangle in device pixels.
    fn bubble_dev(s: &RenderState, t: f64, pm: &Pixmap) -> DevRect {
        let (bx, by, br) = s.geometry(t).bubble;
        DevRect::of(Rect::new(bx - br - 2.0, by - br - 2.0, bx + br + 2.0, by + br + 2.0), s.scale, pm.width() as i32, pm.height() as i32)
    }

    #[test]
    fn an_app_switch_cross_fades_inside_the_bubble_and_settles_on_the_new_icon() {
        for dark in [false, true] {
            let icon = |v: [u8; 3]| AppBubble::new("App", &[v[0], v[1], v[2], 255].repeat(16 * 16), 16, 1.0).unwrap();
            let mut s = RenderState::new(Palette::get(dark), 1.0, PanelPosition::BottomRight);
            s.set_mode(PillMode::Recording, 0.0);
            s.set_app(Some(icon([220, 40, 40])), 0.0);
            let mut t = 0.0;
            run(&mut s, &mut t, 1500.0, &speech);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            cache.render(&s, t, &mut pm);
            let before = render(&s, t);
            let t0 = t;
            s.set_app(Some(icon([40, 40, 220])), t0);
            let bubble = bubble_dev(&s, t0, &pm);
            let mut mid = None;
            while t < t0 + ICON_SWAP_MS + 4.0 * FRAME {
                s.tick_level(t, speech(t));
                cache.render(&s, t, &mut pm);
                // the cached path never drifts from a full render while the icons cross-fade
                assert!(max_diff(&pm, &render(&s, t)) <= 2, "dark {dark}: drifted at {}", t - t0);
                if (t - t0 - ICON_SWAP_MS * 0.5).abs() < FRAME * 0.6 {
                    mid = Some(pm.clone());
                }
                t += FRAME;
            }
            // settled: the only icon left is the new one (no leftover of the old, no tracks running)
            let last = t - FRAME;
            assert!(max_diff(&pm, &render(&s, last)) <= 2);
            assert!(s.icon_mix(last).1.is_none() && !s.icon_swap.is_active(last));
            // mid-way both icons are partly visible: the centre differs from both end states
            let (cx, cy) = ((bubble.x0 + bubble.x1) / 2, (bubble.y0 + bubble.y1) / 2);
            let px = |p: &Pixmap| p.pixel(cx as u32, cy as u32).unwrap();
            let mid = mid.expect("a mid-swap frame");
            if let Ok(dir) = std::env::var("OPENTALK_SHOT_DIR") {
                // eyeballing aid: the bubble before, half-way through and after the swap
                for (name, frame) in [("before", &before), ("mid", &mid), ("after", &pm)] {
                    let _ = frame.save_png(std::path::Path::new(&dir).join(format!("swap-{}-{name}.png", if dark { "dark" } else { "light" })));
                }
            }
            let (a, m, b) = (px(&before), px(&mid), px(&pm));
            assert!(a.red() > a.blue() + 100 && b.blue() > b.red() + 100, "end states: {a:?} -> {b:?}");
            assert!(m.red() > 20 && m.blue() > 20 && m.red() < a.red() && m.blue() < b.blue(), "mid frame blends both: {m:?}");
        }
    }

    /// Silence still moves the bars (the idle ripple), but only the bar lane is ever repainted.
    #[test]
    fn silent_recording_repaints_only_the_lane() {
        let mut s = rec_state(true);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &|_| 0.0);
        let mut pm = new_pm(&s);
        let mut cache = FrameCache::new();
        assert!(matches!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(_)));
        let mut moved = 0;
        for _ in 0..120 {
            t += FRAME;
            s.tick_level(t, 0.0);
            match cache.render(&s, t, &mut pm) {
                FrameOutcome::Dirty(r) => {
                    assert_ne!(r, full_rect(&pm), "silent input repaints the lane only at {t}");
                    moved += 1;
                }
                FrameOutcome::Skip => {}
            }
        }
        assert!(moved > 60, "the idle ripple keeps the lane moving ({moved})");
        assert_eq!(pm.data(), render(&s, t).data());
        // speech wakes the lane again
        let mut woke = false;
        for _ in 0..30 {
            t += FRAME;
            s.tick_level(t, 0.8);
            woke |= matches!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(_));
        }
        assert!(woke);
        assert_eq!(pm.data(), render(&s, t).data());
    }

    /// A real microphone in a quiet room is never digital zero: through the meter its noise reads as
    /// silence, so the lane shows only the idle ripple and no frame repaints more than the lane.
    #[test]
    fn a_noisy_room_through_the_meter_only_ripples() {
        use crate::daemon::audio::meter::Meter;
        let mut s = rec_state(true);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &|_| 0.0);
        let mut pm = new_pm(&s);
        let mut cache = FrameCache::new();
        assert!(matches!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(_)));
        let (mut meter, mut seed, mut level) = (Meter::new(), 0x2545_F491u32, 0.0f32);
        for _ in 0..600 {
            // 16.7 ms of room noise (about -58 dBFS), in 10 ms packets as they arrive
            let pkt: Vec<i16> = (0..267)
                .map(|_| {
                    seed ^= seed << 13;
                    seed ^= seed >> 17;
                    seed ^= seed << 5;
                    ((seed % 141) as i32 - 70) as i16
                })
                .collect();
            for p in pkt.chunks(160) {
                meter.push(p, |h| level = h.level);
            }
            t += FRAME;
            s.tick_level(t, level);
            assert_eq!(level, 0.0, "room noise is below the meter's dead zone");
            if let FrameOutcome::Dirty(r) = cache.render(&s, t, &mut pm) {
                assert_ne!(r, full_rect(&pm), "room noise repaints the lane only");
            }
            let hs = s.waveform().heights(t);
            assert!(hs.iter().all(|&h| h <= crate::daemon::pill::anim::WAVE_MIN_PX + crate::daemon::pill::anim::IDLE_PX + 1e-3));
        }
    }

    #[test]
    fn frames_that_are_not_steady_repaint_everything() {
        let mut s = rec_state(false);
        let mut pm = new_pm(&s);
        let mut cache = FrameCache::new();
        // entrance: the capsule is still growing
        for ms in [0.0, 100.0, 300.0, 450.0] {
            s.tick_level(ms, 0.5);
            assert_eq!(cache.render(&s, ms, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
            assert_eq!(pm.data(), render(&s, ms).data());
        }
        // a toast is never cached
        let mut e = rec_state(false);
        e.show_toast(Toast { kind: ToastKind::Error, label: "Title".into(), retry: true, width: 80.0 }, 0.0);
        let mut pm = new_pm(&e);
        for t in [0.0, 400.0, 800.0] {
            assert_eq!(cache.render(&e, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
        }
    }

    #[test]
    fn static_input_changes_force_a_full_repaint() {
        // ticks frames until one is incremental (a skip or a sub-rect), proving the cache is primed
        fn settle_incrementally(cache: &mut FrameCache, s: &mut RenderState, t: &mut f64, pm: &mut Pixmap) {
            for _ in 0..30 {
                *t += FRAME;
                s.tick_level(*t, speech(*t));
                match cache.render(s, *t, pm) {
                    FrameOutcome::Dirty(r) if r == full_rect(pm) => {}
                    _ => return,
                }
            }
            panic!("never became incremental");
        }
        let mut s = rec_state(false);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &speech);
        let mut pm = new_pm(&s);
        let mut cache = FrameCache::new();
        cache.render(&s, t, &mut pm);
        settle_incrementally(&mut cache, &mut s, &mut t, &mut pm);
        // palette switch snaps the chrome
        s.set_palette(Palette::DARK, t);
        assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
        assert_eq!(pm.data(), render(&s, t).data());
        // a new tooltip label, an app bubble appearing and a pointer move are static-input changes too
        settle_incrementally(&mut cache, &mut s, &mut t, &mut pm);
        s.hotkey_label = "Ctrl + Alt".into();
        assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
        settle_incrementally(&mut cache, &mut s, &mut t, &mut pm);
        s.set_pointer(Pointer { group: true, pill: true, bubble: false, cancel: false }, t);
        assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
        assert_eq!(pm.data(), render(&s, t).data());
        // an explicit reset repaints too
        let mut quiet = rec_state(false);
        let mut tq = 0.0;
        run(&mut quiet, &mut tq, 1500.0, &speech);
        let mut pmq = new_pm(&quiet);
        cache.render(&quiet, tq, &mut pmq);
        settle_incrementally(&mut cache, &mut quiet, &mut tq, &mut pmq);
        cache.reset();
        assert_eq!(cache.render(&quiet, tq, &mut pmq), FrameOutcome::Dirty(full_rect(&pmq)));
        assert_eq!(pmq.data(), render(&quiet, tq).data());
        // new pixmap size (scale change) rebuilds the layers too
        quiet.set_scale(2.0);
        let mut pm2 = new_pm(&quiet);
        assert_eq!(cache.render(&quiet, tq, &mut pm2), FrameOutcome::Dirty(full_rect(&pm2)));
        assert_eq!(pm2.data(), render(&quiet, tq).data());
    }


    #[test]
    fn a_new_backdrop_rebuilds_the_cached_base_and_a_same_one_keeps_it() {
        use crate::daemon::pill::glass::{Backdrop, DEFAULT_PAGE, Frosted};
        let flat = |rgb: [u8; 3], ox: i32| Arc::new(Backdrop::new(Arc::new(Frosted::flat(rgb)), ox, 0, DEFAULT_PAGE));
        let mut s = rec_state(false);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &speech);
        let mut pm = new_pm(&s);
        let mut cache = FrameCache::new();
        cache.render(&s, t, &mut pm);
        let incremental = |cache: &mut FrameCache, s: &mut RenderState, t: &mut f64, pm: &mut Pixmap| {
            for _ in 0..4 {
                *t += FRAME;
                s.tick_level(*t, speech(*t));
                if cache.render(s, *t, pm) != FrameOutcome::Dirty(full_rect(pm)) {
                    return true;
                }
            }
            false
        };
        assert!(incremental(&mut cache, &mut s, &mut t, &mut pm), "the lane updates incrementally");
        // a new picture under the glass: full repaint, identical to the reference renderer
        assert!(s.set_backdrop(Some(flat([30, 60, 200], 0))));
        s.tick_level(t, speech(t));
        assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
        assert_eq!(pm.data(), render(&s, t).data());
        assert!(incremental(&mut cache, &mut s, &mut t, &mut pm), "steady again after the rebuild");
        // the same picture installed again (a recapture with an unchanged hash) changes nothing
        let id = s.backdrop.as_ref().map(|b| b.id);
        assert!(!s.set_backdrop(Some(flat([30, 60, 200], 0))), "equal id: unchanged");
        assert_eq!(s.backdrop.as_ref().map(|b| b.id), id);
        assert!(incremental(&mut cache, &mut s, &mut t, &mut pm));
        // only the glass pixels follow the picture: the bar lane keeps its ink
        let (before, after) = (render(&s, t), {
            s.set_backdrop(Some(flat([240, 240, 40], 0)));
            render(&s, t)
        });
        assert!(max_diff(&before, &after) > 20, "the glass shows the new backdrop");
        // the picture's placement is part of the signature (a dragged window)
        s.set_backdrop(Some(flat([240, 240, 40], 7)));
        assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
    }

    /// Frame costs of the glass: a steady recording frame (the waveform lane only), a base rebuild
    /// when the backdrop picture changed (at most every 250 ms while recording), and a full repaint. Prints the
    /// numbers (`-- --nocapture glass_frame_cost`); the assertions are structural (which path ran)
    /// plus a very loose time ceiling, so a slow or busy machine cannot make it flaky.
    #[test]
    fn glass_frame_cost_is_measured_and_the_steady_frame_stays_incremental() {
        use crate::daemon::pill::glass::{Backdrop, Cells, DEFAULT_PAGE, FROST_SIGMA, cell_for};
        let median = |mut v: Vec<f64>| {
            v.sort_by(|a, b| a.total_cmp(b));
            v[v.len() / 2]
        };
        for scale in [1.0f32, 2.0] {
            // two different busy pictures, as the capture would deliver them (window + 96 px margin)
            let (w, h) = (((208.0 + 192.0) * scale) as usize, ((120.0 + 192.0) * scale) as usize);
            let pic = |seed: usize| {
                let raw: Vec<u8> = (0..w * h).flat_map(|i| { let (x, y) = (i % w + seed * 7, i / w); let v = if (x / 9 + y / 11) % 2 == 0 { 30 } else { 225 }; [v, v ^ (x as u8), v ^ (y as u8), 255] }).collect();
                let f = Cells::from_bgra(&raw, w, h, cell_for(scale)).unwrap().frost(FROST_SIGMA, scale);
                let o = (-96.0 * scale) as i32;
                Arc::new(Backdrop::new(Arc::new(f), o, o, DEFAULT_PAGE))
            };
            let (a, b) = (pic(0), pic(1));
            let mut s = RenderState::new(Palette::LIGHT, scale, PanelPosition::BottomRight);
            s.set_mode(PillMode::Recording, 0.0);
            s.set_backdrop(Some(a.clone()));
            let mut t = 0.0;
            run(&mut s, &mut t, 1500.0, &speech);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            cache.render(&s, t, &mut pm);
            // steady frames: 60 fps ticks, the glass stays in the cached base
            let (mut steady, mut lane_only) = (Vec::new(), 0);
            for _ in 0..90 {
                t += FRAME;
                s.tick_level(t, speech(t));
                let t0 = std::time::Instant::now();
                let out = cache.render(&s, t, &mut pm);
                steady.push(t0.elapsed().as_secs_f64() * 1000.0);
                if out != FrameOutcome::Dirty(full_rect(&pm)) {
                    lane_only += 1;
                }
            }
            assert!(lane_only >= 80, "{scale}x: only {lane_only} of 90 steady frames were incremental");
            // a new backdrop picture rebuilds the base layer (the capture cadence while recording is 250 ms)
            let mut rebuild = Vec::new();
            for i in 0..12 {
                s.set_backdrop(Some(if i % 2 == 0 { b.clone() } else { a.clone() }));
                let t0 = std::time::Instant::now();
                assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
                rebuild.push(t0.elapsed().as_secs_f64() * 1000.0);
            }
            let mut full = Vec::new();
            for _ in 0..12 {
                let t0 = std::time::Instant::now();
                render_into(&s, t, &mut pm);
                full.push(t0.elapsed().as_secs_f64() * 1000.0);
            }
            let (st, rb, fu) = (median(steady), median(rebuild), median(full));
            println!("glass frames {scale}x: steady recording frame {st:.3} ms, base rebuild {rb:.3} ms, full repaint {fu:.3} ms");
            assert!(NOT_LIVE || st < 50.0 && rb < 250.0, "{scale}x: steady {st:.1} ms, rebuild {rb:.1} ms");
        }
    }

    #[test]
    fn glass_follows_the_backdrop_in_every_surface() {
        use crate::daemon::pill::glass::{Backdrop, DEFAULT_PAGE, Frosted};
        // pill, bubble and the detached cancel button all take their colour from what is behind them
        let mut s = rec_state(false);
        s.set_app(Some(AppBubble::new("App", &[0u8; 8 * 8 * 4], 8, 1.0).unwrap()), 0.0);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &speech);
        s.set_pointer(Pointer { group: true, pill: false, bubble: false, cancel: false }, t);
        let until = t + 800.0;
        run(&mut s, &mut t, until, &speech);
        let g = s.geometry(t);
        let probe = |s: &mut RenderState, rgb: [u8; 3]| {
            s.set_backdrop(Some(Arc::new(Backdrop::new(Arc::new(Frosted::flat(rgb)), 0, 0, DEFAULT_PAGE))));
            render(s, t)
        };
        let dark = probe(&mut s, [0, 0, 0]);
        let bright = probe(&mut s, [255, 255, 255]);
        let lum = |pm: &Pixmap, x: f32, y: f32| pm.pixel(x as u32, y as u32).unwrap().red() as i32;
        for (name, x, y) in [("pill", g.pill.l + 4.0, g.pill.cy()), ("bubble", g.bubble.0 - g.bubble.2 + 3.0, g.bubble.1), ("cancel button", g.cancel.0, g.cancel.1 + g.cancel.2 - 4.0)] {
            assert!(lum(&bright, x, y) > lum(&dark, x, y) + 30, "{name}: {} vs {}", lum(&bright, x, y), lum(&dark, x, y));
        }
    }

    #[test]
    fn hovered_recording_with_cancel_bud_and_tooltip_matches_the_full_render() {
        for with_bubble in [false, true] {
            let mut s = rec_state(false);
            if with_bubble {
                let icon = AppBubble::new("Explorer", &[200u8; 16 * 16 * 4], 16, 1.0).unwrap();
                s.set_app(Some(icon), 0.0);
            }
            let mut t = 0.0;
            run(&mut s, &mut t, 1500.0, &speech);
            let over_pill = Pointer { group: true, pill: true, bubble: false, cancel: false };
            s.set_pointer(over_pill, t);
            // the button's spring has settled
            let until = t + 1500.0;
            run(&mut s, &mut t, until, &speech);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            assert!(matches!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(_)));
            let mut partial = 0;
            for _ in 0..90 {
                s.tick_level(t, speech(t));
                if let FrameOutcome::Dirty(r) = cache.render(&s, t, &mut pm) {
                    partial += (r != full_rect(&pm)) as u32;
                }
                // the cancel glyph and the tooltip are laid over the bars; rounding aside this is the full frame
                assert!(max_diff(&pm, &render(&s, t)) <= 3, "bubble {with_bubble}: frame at {t}");
                t += FRAME;
            }
            assert!(partial > 50, "hover state is still incremental ({partial})");
        }
    }

    #[test]
    fn thinking_glow_frames_match_the_full_render_and_stay_inside_the_glow_rect() {
        for (scale, with_bubble) in [(1.0f32, false), (1.0, true), (1.5, false)] {
            let mut s = RenderState::new(Palette::DARK, scale, PanelPosition::BottomRight);
            if with_bubble {
                s.set_app(Some(AppBubble::new("Explorer", &[180u8; 16 * 16 * 4], 16, scale).unwrap()), 0.0);
            }
            s.set_mode(PillMode::Recording, 0.0);
            let mut t = 0.0;
            run(&mut s, &mut t, 1200.0, &speech);
            s.set_mode(PillMode::Thinking, t);
            let until = t + 1000.0;
            run(&mut s, &mut t, until, &|_| 0.0);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            assert_eq!(cache.render(&s, t, &mut pm), FrameOutcome::Dirty(full_rect(&pm)));
            let mut worst = 0;
            for _ in 0..200 {
                t += FRAME;
                s.tick_level(t, 0.0);
                let out = cache.render(&s, t, &mut pm);
                let FrameOutcome::Dirty(r) = out else { panic!("the glow never rests") };
                assert!(r.area() < full_rect(&pm).area(), "glow update is a sub-rect: {r:?}");
                worst = worst.max(max_diff(&pm, &render(&s, t)));
            }
            assert!(worst <= 3, "scale {scale} bubble {with_bubble}: cached glow differs from the full render by {worst}");
        }
    }

    #[test]
    fn glow_rect_contains_every_glow_pixel_over_the_orbit() {
        for (scale, pos) in [(1.0f32, PanelPosition::BottomRight), (1.25, PanelPosition::BottomCenter), (2.0, PanelPosition::BottomLeft)] {
            let mut s = RenderState::new(Palette::LIGHT, scale, pos);
            s.set_mode(PillMode::Thinking, 0.0);
            s.settle();
            let mut pm = new_pm(&s);
            let (w, h) = (pm.width() as i32, pm.height() as i32);
            let mut covered = 0usize;
            for i in 0..320 {
                let t = 100.0 + i as f64 * 97.0; // sweeps both the 1.6 s orbit and the 1.9 s breathe
                render_layers(&s, t, &mut pm, L_GLOW);
                let rect = glow_rect(&s.geometry(t), scale, w, h);
                for (n, px) in pm.data().chunks_exact(4).enumerate() {
                    if px[3] != 0 {
                        covered += 1;
                        let (x, y) = ((n as i32) % w, (n as i32) / w);
                        assert!(rect.contains_pixel(x, y), "glow pixel ({x},{y}) outside {rect:?} at t={t} scale {scale}");
                    }
                }
            }
            assert!(covered > 0);
        }
    }

    #[test]
    fn bar_rect_contains_every_bar_pixel() {
        for scale in [1.0f32, 1.25, 1.5, 2.0] {
            let mut s = RenderState::new(Palette::LIGHT, scale, PanelPosition::BottomRight);
            s.set_mode(PillMode::Recording, 0.0);
            let mut t = 0.0;
            run(&mut s, &mut t, 1500.0, &|t| if (t / 80.0) as i64 % 2 == 0 { 1.0 } else { 0.3 });
            let mut pm = new_pm(&s);
            render_layers(&s, t, &mut pm, L_BARS);
            let (w, h) = (pm.width() as i32, pm.height() as i32);
            let rect = lane_rect(&s, &s.geometry(t), t, w, h);
            let painted = pm.data().chunks_exact(4).enumerate().filter(|(_, p)| p[3] != 0).collect::<Vec<_>>();
            assert!(painted.len() > 100);
            for (n, _) in painted {
                assert!(rect.contains_pixel((n as i32) % w, (n as i32) / w), "bar pixel outside {rect:?} at scale {scale}");
            }
        }
    }

    #[test]
    fn layer_groups_compose_to_the_full_frame() {
        // the split is only an ordering: drawing the groups one after another equals `render_into`
        let mut s = rec_state(true);
        s.set_app(Some(AppBubble::new("App", &[120u8; 8 * 8 * 4], 8, 1.0).unwrap()), 0.0);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &speech);
        s.set_pointer(Pointer { group: true, pill: true, bubble: false, cancel: false }, t);
        let until = t + 500.0;
        run(&mut s, &mut t, until, &speech);
        let want = render(&s, t);
        let mut pm = new_pm(&s);
        render_layers(&s, t, &mut pm, L_ALL);
        assert_eq!(pm.data(), want.data());
        // each group alone draws a subset: groups that are absent leave their pixels empty
        let mut under = new_pm(&s);
        render_layers(&s, t, &mut under, L_UNDER);
        let mut bars = new_pm(&s);
        render_layers(&s, t, &mut bars, L_BARS);
        assert!(under.data().iter().any(|b| *b != 0) && bars.data().iter().any(|b| *b != 0));
        let mut none = new_pm(&s);
        render_layers(&s, t, &mut none, 0);
        assert!(none.data().iter().all(|b| *b == 0));
    }

    #[test]
    fn steady_frame_is_much_cheaper_than_a_full_frame() {
        let mut s = rec_state(true);
        let mut t = 0.0;
        run(&mut s, &mut t, 1500.0, &speech);
        let mut pm = new_pm(&s);
        let mut cache = FrameCache::new();
        cache.render(&s, t, &mut pm);
        let n = 200;
        let mut cached = std::time::Duration::ZERO;
        let mut full = std::time::Duration::ZERO;
        for _ in 0..n {
            t += FRAME;
            s.tick_level(t, speech(t));
            let t0 = std::time::Instant::now();
            cache.render(&s, t, &mut pm);
            cached += t0.elapsed();
            let t1 = std::time::Instant::now();
            render_into(&s, t, &mut pm);
            full += t1.elapsed();
            // re-prime so the next cached frame starts from the same pixels
            cache.reset();
            cache.render(&s, t, &mut pm);
        }
        println!("steady lane frame {:?}/frame vs full frame {:?}/frame", cached / n, full / n);
        // not a timing gate (CI noise): the steady path just must not be the slower one
        assert!(cached < full, "cached {cached:?} vs full {full:?}");
    }

    // --- transitions ----------------------------------------------------------------------------

    fn busy_backdrop(scale: f32, seed: usize) -> Arc<glass::Backdrop> {
        use crate::daemon::pill::glass::{Backdrop, Cells, DEFAULT_PAGE, FROST_SIGMA, cell_for};
        let (w, h) = (((208.0 + 192.0) * scale) as usize, ((120.0 + 192.0) * scale) as usize);
        let raw: Vec<u8> = (0..w * h).flat_map(|i| { let (x, y) = (i % w + seed * 7, i / w); let v = if (x / 9 + y / 11) % 2 == 0 { 30 } else { 225 }; [v, v ^ (x as u8), v ^ (y as u8), 255] }).collect();
        let f = Cells::from_bgra(&raw, w, h, cell_for(scale)).unwrap().frost(FROST_SIGMA, scale);
        let o = (-96.0 * scale) as i32;
        Arc::new(Backdrop::new(Arc::new(f), o, o, DEFAULT_PAGE))
    }

    /// Per-frame cost of the expand (260..560 ms after the start) and of the stop shrink, as the window
    /// draws them: `FrameCache::render` once per 60 fps tick over a busy captured backdrop. Prints the
    /// numbers (`-- --nocapture transition_frame_cost`). The assertions are structural: while the capsule
    /// changes size every frame, no displacement map is baked or evicted (a bake per frame is what made
    /// these frames cost several times a steady one), and a very loose time ceiling.
    #[test]
    fn transition_frame_cost_is_measured_and_no_frame_bakes_a_map() {
        let median = |mut v: Vec<f64>| {
            v.sort_by(|a, b| a.total_cmp(b));
            v[v.len() / 2]
        };
        for scale in [1.0f32, 2.0] {
            let bd = busy_backdrop(scale, 0);
            let _ = glow::Sprites::get(scale); // the window builds them when it is created
            let mut s = RenderState::new(Palette::LIGHT, scale, PanelPosition::BottomRight);
            s.set_backdrop(Some(bd));
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            // the resting circle for a while (steady shape), then the recording starts
            let mut t = -400.0;
            while t < 0.0 {
                s.tick_level(t, 0.0);
                cache.render(&s, t, &mut pm);
                t += FRAME;
            }
            s.set_mode(PillMode::Recording, 0.0);
            let (mut expand, mut hold, mut shrink) = (Vec::new(), Vec::new(), Vec::new());
            let (bakes, held) = (glass::bake_count(), glass::disp_cache_len());
            let mut expand_bakes = 0;
            while t <= 2200.0 {
                s.tick_level(t, speech(t));
                let before = glass::bake_count();
                let t0 = std::time::Instant::now();
                cache.render(&s, t, &mut pm);
                let ms = t0.elapsed().as_secs_f64() * 1000.0;
                if (275.0..=545.0).contains(&t) {
                    expand.push(ms);
                    expand_bakes += glass::bake_count() - before;
                } else if t < 260.0 {
                    hold.push(ms);
                }
                t += FRAME;
            }
            assert_eq!(expand_bakes, 0, "{scale}x: a frame of the expand baked a displacement map");
            assert!(glass::bake_count() - bakes <= 2, "{scale}x: only the settled shapes are baked");
            assert!(glass::disp_cache_len() >= held, "{scale}x: the expand evicted a steady map");
            // stop: the shrink back to the circle and the glow fade-in
            s.set_mode(PillMode::Thinking, t);
            let t_stop = t;
            let mut shrink_bakes = 0;
            while t <= t_stop + 320.0 {
                s.tick_level(t, 0.0);
                let before = glass::bake_count();
                let t0 = std::time::Instant::now();
                cache.render(&s, t, &mut pm);
                shrink.push(t0.elapsed().as_secs_f64() * 1000.0);
                if t > t_stop + 20.0 && t < t_stop + 280.0 {
                    shrink_bakes += glass::bake_count() - before;
                }
                t += FRAME;
            }
            assert_eq!(shrink_bakes, 0, "{scale}x: a frame of the shrink baked a displacement map");
            let (e, h, k) = (median(expand.clone()), median(hold), median(shrink.clone()));
            let worst = expand.iter().chain(&shrink).cloned().fold(0.0, f64::max);
            let mut all: Vec<f64> = expand.iter().chain(&shrink).cloned().collect();
            all.sort_by(|a, b| a.total_cmp(b));
            let p95 = all[all.len() * 95 / 100];
            println!("transition frames {scale}x: expand median {e:.3} ms, hold {h:.3} ms, shrink median {k:.3} ms, p95 {p95:.3} ms, worst {worst:.3} ms");
            assert!(NOT_LIVE || e < 60.0 && k < 60.0, "{scale}x: expand {e:.1} ms, shrink {k:.1} ms");
        }
    }

    /// The detached cancel button grows and slides out over its 280 ms emerge: its glass uses the same
    /// table-driven field as the pill's resize, so no emerge or retract frame bakes a displacement map
    /// (or evicts the pill's and the bubble's), and only the settled button is baked.
    #[test]
    fn cancel_emerge_frames_use_the_table_field_and_bake_nothing() {
        let median = |mut v: Vec<f64>| {
            v.sort_by(|a, b| a.total_cmp(b));
            v[v.len() / 2]
        };
        for scale in [1.0f32, 2.0] {
            let bd = busy_backdrop(scale, 1);
            let mut s = RenderState::new(Palette::DARK, scale, PanelPosition::BottomRight);
            s.set_backdrop(Some(bd));
            s.set_app(Some(AppBubble::new("Notepad", &vec![200u8; 32 * 32 * 4], 32, scale).unwrap()), 0.0);
            s.set_mode(PillMode::Recording, 0.0);
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            let mut t = 0.0;
            while t < 1500.0 {
                s.tick_level(t, speech(t));
                cache.render(&s, t, &mut pm);
                t += FRAME;
            }
            let held = glass::disp_cache_len();
            let mut frames = Vec::new();
            let mut bakes = 0;
            for over in [true, false] {
                s.set_pointer(Pointer { group: over, pill: over, bubble: false, cancel: false }, t);
                let t_end = t + CANCEL_EMERGE_MS - 20.0;
                while t < t_end {
                    s.tick_level(t, speech(t));
                    let before = glass::bake_count();
                    let t0 = std::time::Instant::now();
                    cache.render(&s, t, &mut pm);
                    frames.push(t0.elapsed().as_secs_f64() * 1000.0);
                    if t > t_end - CANCEL_EMERGE_MS + 40.0 {
                        bakes += glass::bake_count() - before;
                    }
                    t += FRAME;
                }
                for _ in 0..6 {
                    s.tick_level(t, speech(t));
                    cache.render(&s, t, &mut pm);
                    t += FRAME;
                }
            }
            // the fused neck's field is the only new shape; a couple of maps for it, never one per frame
            assert!(bakes <= 2, "{scale}x: emerge / retract frames baked {bakes} displacement maps");
            assert!(glass::disp_cache_len() >= held, "{scale}x: the emerge evicted a steady map");
            let worst = frames.iter().cloned().fold(0.0, f64::max);
            println!("cancel emerge frames {scale}x: median {:.3} ms, worst {worst:.3} ms", median(frames.clone()));
            assert!(NOT_LIVE || median(frames) < 60.0);
        }
    }

    /// The animation is a pure function of time: however the ticks arrive (every frame, every third
    /// frame, jittered, none at all in between), the picture at the same instant is the same.
    #[test]
    fn animation_state_is_a_pure_function_of_time() {
        for dark in [false, true] {
            let mk = || {
                let mut s = RenderState::new(Palette::get(dark), 2.0, PanelPosition::BottomRight);
                s.set_mode(PillMode::Recording, 0.0);
                s
            };
            // silence, so the (tick-sampled) waveform is the same whatever the cadence
            let mut steady = mk();
            let mut t = 0.0;
            while t <= 2000.0 {
                steady.tick_level(t, 0.0);
                t += FRAME;
            }
            let mut sparse = mk();
            for (i, t) in (0..).map(|i| (i, i as f64 * 41.0 + (i % 3) as f64 * 7.0)).take_while(|(_, t)| *t <= 2000.0) {
                if i % 2 == 0 {
                    sparse.tick_level(t, 0.0);
                }
            }
            for st in [&mut steady, &mut sparse] {
                st.set_mode(PillMode::Thinking, 2000.0);
            }
            for t in (0..140).map(|i| i as f64 * 17.3) {
                let (a, b) = (render(&steady, t), render(&sparse, t));
                assert_eq!(a.data(), b.data(), "dark {dark}: the picture at {t} ms depends on how it got there");
                let (ga, gb) = (steady.geometry(t), sparse.geometry(t));
                assert_eq!((ga.pill, ga.compact), (gb.pill, gb.compact));
            }
            // and rendering the same instant twice, in any order, gives the same pixels
            let (x, y) = (render(&steady, 400.0), render(&steady, 1234.5));
            assert_eq!(x.data(), render(&steady, 400.0).data());
            assert_eq!(y.data(), render(&steady, 1234.5).data());
            assert_eq!(x.data(), render(&steady, 400.0).data());
        }
    }

    /// The expand follows `cubic-bezier(.2, 0, 0, 1)` from 40x40 to 98x36 over 300 ms starting at 260
    /// ms, and the stop shrink returns over 300 ms: sampled at any rate, width and height move
    /// monotonically, and a frame never moves the capsule by more than the curve allows.
    #[test]
    fn expand_and_shrink_progress_smoothly_at_any_frame_rate() {
        for hz in [30.0f64, 60.0, 72.0, 100.0, 144.0] {
            let mut s = RenderState::new(Palette::LIGHT, 1.0, PanelPosition::BottomRight);
            s.set_mode(PillMode::Recording, 0.0);
            let dt = 1000.0 / hz;
            let (mut prev_w, mut prev_h) = (40.0f32, 40.0f32);
            let mut t = 0.0;
            let mut max_step = 0.0f32;
            while t <= 700.0 {
                let p = s.geometry(t).pill;
                assert!(p.w() >= prev_w - 1e-4 && p.h() <= prev_h + 1e-4, "{hz} Hz: not monotonic at {t}");
                max_step = max_step.max(p.w() - prev_w);
                (prev_w, prev_h) = (p.w(), p.h());
                t += dt;
            }
            assert!((prev_w - 98.0).abs() < 1e-3 && (prev_h - 36.0).abs() < 1e-3);
            // the house curve moves 58 px in 300 ms with a steepest slope of about 4x the mean
            let steepest = 58.0 * 4.1 * (dt as f32 / 300.0);
            assert!(max_step <= steepest + 0.5, "{hz} Hz: widest step {max_step} px (curve allows {steepest:.1})");
            // nothing happens during the 260 ms hold
            assert_eq!(s.geometry(259.0).pill.w(), 40.0);
            // stop: back to the circle
            s.set_mode(PillMode::Thinking, 1000.0);
            let (mut prev_w, mut t) = (98.0f32, 1000.0);
            while t <= 1400.0 {
                let w = s.geometry(t).pill.w();
                assert!(w <= prev_w + 1e-4, "{hz} Hz: shrink not monotonic at {t}");
                prev_w = w;
                t += dt;
            }
            assert!((prev_w - 40.0).abs() < 1e-3);
        }
    }

    /// Steady frames and transition frames allocate nothing once the buffers exist.
    #[test]
    fn steady_and_transition_frames_do_not_allocate() {
        use crate::daemon::pill::allocs;
        for scale in [1.0f32, 2.0] {
            let bd = busy_backdrop(scale, 0);
            let mut s = RenderState::new(Palette::LIGHT, scale, PanelPosition::BottomRight);
            s.set_backdrop(Some(bd));
            let mut pm = new_pm(&s);
            let mut cache = FrameCache::new();
            s.set_mode(PillMode::Recording, 0.0);
            let mut t = 0.0;
            // warm: thread-local tables, the cached base, the glow sprites (built when the window is created)
            let _ = glow::Sprites::get(scale);
            while t <= 300.0 {
                s.tick_level(t, speech(t));
                cache.render(&s, t, &mut pm);
                t += FRAME;
            }
            let ((), expand) = allocs::count(|| {
                while t <= 540.0 {
                    s.tick_level(t, speech(t));
                    cache.render(&s, t, &mut pm);
                    t += FRAME;
                }
            });
            while t <= 2000.0 {
                s.tick_level(t, speech(t));
                cache.render(&s, t, &mut pm);
                t += FRAME;
            }
            let ((), steady) = allocs::count(|| {
                for _ in 0..60 {
                    s.tick_level(t, speech(t));
                    cache.render(&s, t, &mut pm);
                    t += FRAME;
                }
            });
            s.set_mode(PillMode::Thinking, t);
            let t_stop = t;
            let ((), shrink) = allocs::count(|| {
                while t <= t_stop + 250.0 {
                    s.tick_level(t, 0.0);
                    cache.render(&s, t, &mut pm);
                    t += FRAME;
                }
            });
            // the shrink also fades the signal glow in, whose two sprite blits go through tiny-skia's
            // pipeline (a handful of small allocations per blit, for 300 ms only); not asserted
            println!("allocations at {scale}x: expand {expand}, steady (60 frames) {steady}, shrink {shrink} (tiny-skia blits of the glow)");
            assert_eq!(steady, 0, "{scale}x: steady recording frames allocate");
            assert_eq!(expand, 0, "{scale}x: expand frames allocate");
        }
    }
}
