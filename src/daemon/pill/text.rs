//! Text for the software renderer: measuring, the coverage-mask caches and compositing. The platform
//! backend turns one line into a grayscale coverage mask with fractional advances (GDI on Windows,
//! Core Text on macOS); the mask is cached and composited with the theme colour. Wrapping and line
//! boxes follow the CSS the web pill uses (`leading-snug` = 1.375).

use super::raster::Canvas;
use super::theme::Rgba;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
#[cfg(windows)]
#[path = "text/gdi.rs"]
mod sys;
#[cfg(target_os = "macos")]
#[path = "text/coretext.rs"]
mod sys;

pub use sys::icon_face;
#[cfg(all(test, windows))]
pub use sys::FONT_FACE;

/// Device-pixel font request.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Font {
    /// Em height in device pixels.
    pub px: i32,
    pub weight: i32,
}

impl Font {
    pub fn new(logical_px: f32, scale: f32, weight: i32) -> Font {
        Font { px: (logical_px * scale).round().max(1.0) as i32, weight }
    }
}

/// Coverage bitmap of one line of text (1 px of padding on the left, 1 on the right).
#[derive(Debug)]
pub struct Mask {
    pub w: i32,
    pub h: i32,
    pub data: Vec<u8>,
}

// --- system icon font ---------------------------------------------------------------------

type IconCache = Mutex<HashMap<(char, i32), Option<Arc<Mask>>>>;

/// Coverage mask of one icon-font glyph in a `px` x `px` device-pixel square, centred (cached).
pub fn icon_mask(glyph: char, px: i32) -> Option<Arc<Mask>> {
    static C: std::sync::OnceLock<IconCache> = std::sync::OnceLock::new();
    let face = icon_face()?;
    let c = C.get_or_init(|| Mutex::new(HashMap::new()));
    let key = (glyph, px);
    if let Some(m) = c.lock().unwrap_or_else(|e| e.into_inner()).get(&key) {
        return m.clone();
    }
    let m = sys::rasterize_icon(face, glyph, px).map(Arc::new);
    c.lock().unwrap_or_else(|e| e.into_inner()).insert(key, m.clone());
    m
}

/// Blend an icon mask from [`icon_mask`] with its top-left at logical (x, y); no padding column.
pub fn draw_icon_mask(canvas: &mut Canvas, m: &Mask, x: f32, y: f32, color: Rgba, alpha: f32) {
    draw(canvas, m, x + 1.0 / canvas.scale, y, color, alpha);
}

fn metric_cache() -> &'static Mutex<HashMap<(String, Font), f32>> {
    static C: std::sync::OnceLock<Mutex<HashMap<(String, Font), f32>>> = std::sync::OnceLock::new();
    C.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Advance width of `text` in device px (fractional, measured unhinted at 4x; cached).
pub fn measure(text: &str, font: Font) -> f32 {
    if text.is_empty() {
        return 0.0;
    }
    let key = (text.to_string(), font);
    if let Some(v) = metric_cache().lock().unwrap_or_else(|e| e.into_inner()).get(&key) {
        return *v;
    }
    let Some(v) = sys::advance(text, font) else { return 0.0 };
    let mut c = metric_cache().lock().unwrap_or_else(|e| e.into_inner());
    if c.len() > 2048 {
        c.clear();
    }
    c.insert(key, v);
    v
}

/// Cumulative advance in device px before each character of `text` (`chars + 1` entries: 0 first,
/// the full width last), from ONE platform text-layout call. This is what places a text
/// caret or a click without measuring O(n) prefixes (which would flood the `measure` cache).
pub fn prefix_widths(text: &str, font: Font) -> Vec<f32> {
    let mut out = vec![0.0f32];
    if !text.is_empty() {
        out.extend(sys::prefixes(text, font));
    }
    out
}

/// Per-char cumulative widths from per-UTF-16-unit cumulative extents `dx` (a surrogate pair takes
/// the extent of its second unit), divided by `div`. `text.chars().count()` entries.
pub fn char_prefixes(text: &str, dx: &[i32], div: f32) -> Vec<f32> {
    let mut out = Vec::with_capacity(text.chars().count());
    let mut unit = 0usize;
    for ch in text.chars() {
        unit += ch.len_utf16();
        let v = dx.get(unit.wrapping_sub(1)).copied().unwrap_or_else(|| dx.last().copied().unwrap_or(0));
        out.push(v as f32 / div);
    }
    out
}

/// Ascent + descent of the font in device px (cached).
pub fn content_height(font: Font) -> f32 {
    static H: std::sync::OnceLock<Mutex<HashMap<Font, f32>>> = std::sync::OnceLock::new();
    let m = H.get_or_init(|| Mutex::new(HashMap::new()));
    if let Some(v) = m.lock().unwrap_or_else(|e| e.into_inner()).get(&font) {
        return *v;
    }
    let Some(v) = sys::line_height(font) else { return font.px as f32 };
    m.lock().unwrap_or_else(|e| e.into_inner()).insert(font, v);
    v
}

type Cache = Mutex<HashMap<(String, Font), Option<Arc<Mask>>>>;

fn cache() -> &'static Cache {
    static C: std::sync::OnceLock<Cache> = std::sync::OnceLock::new();
    C.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Cached coverage mask for one line.
pub fn mask(text: &str, font: Font) -> Option<Arc<Mask>> {
    let key = (text.to_string(), font);
    let mut c = cache().lock().unwrap_or_else(|e| e.into_inner());
    if let Some(m) = c.get(&key) {
        return m.clone();
    }
    if c.len() > 256 {
        c.clear();
    }
    let m = sys::rasterize(text, font).map(Arc::new);
    c.insert(key, m.clone());
    m
}

/// Blend a mask at logical position (x, y) = top-left of the glyph cell, rounded to whole device px.
pub fn draw(canvas: &mut Canvas, m: &Mask, x: f32, y: f32, color: Rgba, alpha: f32) {
    let ox = (x * canvas.scale).round() as i32 - 1; // mask has 1px left padding
    let oy = (y * canvas.scale).round() as i32;
    let a = color.a * alpha;
    if a <= 0.0 {
        return;
    }
    for j in 0..m.h {
        let row = &m.data[(j * m.w) as usize..((j + 1) * m.w) as usize];
        for (i, &c) in row.iter().enumerate() {
            if c == 0 {
                continue;
            }
            let k = c as f32 / 255.0 * a;
            canvas.blend(ox + i as i32, oy + j, [color.r * k, color.g * k, color.b * k, k]);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn measure_grows_with_text_and_size() {
        let f10 = Font::new(10.0, 1.0, 400);
        let f20 = Font::new(10.0, 2.0, 400);
        let a = measure("Ctrl + Win", f10);
        let b = measure("Ctrl + Win + Shift", f10);
        assert!(a > 20.0 && b > a, "{a} {b}");
        let c = measure("Ctrl + Win", f20);
        assert!((c - a * 2.0).abs() < 1.0, "{a} {c}");
        assert_eq!(measure("", f10), 0.0);
    }

    #[test]
    fn char_prefixes_map_utf16_units_to_chars() {
        // "a" + U+1F600 (two units) + "b": extents per unit 10, 20, 30, 40.
        let dx = [10, 20, 30, 40];
        assert_eq!(char_prefixes("a\u{1F600}b", &dx, 1.0), vec![10.0, 30.0, 40.0]);
        assert_eq!(char_prefixes("ab", &[8, 16], 4.0), vec![2.0, 4.0]);
        assert!(char_prefixes("", &[], 4.0).is_empty());
        // A short extents array (GDI refused) never panics.
        assert_eq!(char_prefixes("ab", &[], 4.0), vec![0.0, 0.0]);
    }

    #[test]
    fn prefix_widths_are_monotonic_and_end_at_the_full_width() {
        let f = Font::new(13.0, 1.0, 400);
        let w = prefix_widths("Hello world", f);
        assert_eq!(w.len(), 12);
        assert_eq!(w[0], 0.0);
        assert!(w.windows(2).all(|p| p[1] >= p[0]));
        assert!(w[11] > 30.0);
        assert!((w[11] - measure("Hello world", f)).abs() < 1.5, "{} vs {}", w[11], measure("Hello world", f));
        assert_eq!(prefix_widths("", f), vec![0.0]);
        // One entry per character, not per UTF-16 unit.
        assert_eq!(prefix_widths("a\u{1F600}b", f).len(), 4);
    }

    #[test]
    fn mask_has_ink() {
        let m = mask("Recording...", Font::new(10.0, 1.0, 400)).expect("gdi mask");
        assert!(m.w > 30 && m.h >= 10);
        assert!(m.data.iter().filter(|&&v| v > 128).count() > 10);
        // supersampling yields intermediate coverage values, not just 0/255
        assert!(m.data.iter().any(|&v| v > 20 && v < 235));
    }
}
