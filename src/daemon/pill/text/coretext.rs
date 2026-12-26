//! Text via Core Text in the system font, icons via SF Symbols.
//!
//! Every size is the 13 pt system font scaled, instead of the font at that size: San Francisco changes
//! its spacing (and above 20 pt its shapes) with the size, while the layouts need a line twice the size
//! to be twice as wide, on every display scale.

use super::{Font, Mask};
use objc2::rc::{Retained, autoreleasepool};
use objc2_app_kit::{
    NSFont, NSFontWeightBold, NSFontWeightMedium, NSFontWeightRegular, NSFontWeightSemibold, NSGraphicsContext, NSImage, NSImageSymbolConfiguration,
};
use objc2_core_foundation::{CFAttributedString, CFBoolean, CFDictionary, CFRange, CFRetained, CFString, CFType, CGPoint, CGRect, CGSize};
use objc2_core_graphics::{CGBitmapContextCreate, CGColorSpace, CGContext, CGImageAlphaInfo};
use objc2_core_text::{CTFont, CTLine, CTRun, kCTFontAttributeName, kCTForegroundColorFromContextAttributeName};
use objc2_foundation::NSString;
use std::ptr::{NonNull, null_mut};

/// The size every line is laid out at.
const BASE_PT: f64 = 13.0;
/// Line height in ems: Segoe UI's, which the layouts are tuned for (San Francisco's own is 1.19).
const LINE_EM: f64 = 1.33;

fn system_font(weight: i32) -> Retained<NSFont> {
    // SAFETY: constants exported by AppKit.
    let w = unsafe {
        match weight {
            ..=449 => NSFontWeightRegular,
            450..=549 => NSFontWeightMedium,
            550..=649 => NSFontWeightSemibold,
            _ => NSFontWeightBold,
        }
    };
    NSFont::systemFontOfSize_weight(BASE_PT, w)
}

fn core_font(f: &NSFont) -> &CTFont {
    // SAFETY: `NSFont` and `CTFont` are toll-free bridged.
    unsafe { &*(f as *const NSFont).cast::<CTFont>() }
}

fn scale(font: Font) -> f64 {
    font.px as f64 / BASE_PT
}

/// One line at `BASE_PT`, in the fill colour of the context it is drawn into. Characters the system
/// font lacks (emoji, other scripts) fall back to the fonts the system picks for them.
fn layout(text: &str, font: &NSFont) -> Option<CFRetained<CTLine>> {
    // SAFETY: constant keys with values of the types Core Text documents for them.
    let line = unsafe {
        let attrs = CFDictionary::<CFString, CFType>::from_slices(
            &[kCTFontAttributeName, kCTForegroundColorFromContextAttributeName],
            &[core_font(font).as_ref(), CFBoolean::new(true).as_ref()],
        );
        let s = CFAttributedString::new(None, Some(&CFString::from_str(text)), Some(attrs.as_opaque()))?;
        CTLine::with_attributed_string(&s)
    };
    Some(line)
}

/// Width and descent of a line, at `BASE_PT`.
fn extent(line: &CTLine) -> (f64, f64) {
    let mut descent = 0.0;
    // SAFETY: null for the metrics not wanted, a live local for the other.
    let w = unsafe { line.typographic_bounds(null_mut(), &mut descent, null_mut()) };
    (w, descent)
}

/// Advance width of `text` in device px.
pub fn advance(text: &str, font: Font) -> Option<f32> {
    autoreleasepool(|_| {
        let line = layout(text, &system_font(font.weight))?;
        Some((extent(&line).0 * scale(font)) as f32)
    })
}

/// Cumulative width after each character, in reading order (also for right-to-left text, whose glyphs
/// are stored the other way round). A character that shares a glyph with the one before adds nothing.
pub fn prefixes(text: &str, font: Font) -> Vec<f32> {
    let mut units = vec![0.0f64; text.encode_utf16().count()];
    autoreleasepool(|_| {
        let Some(line) = layout(text, &system_font(font.weight)) else { return };
        // SAFETY: the array of a line holds `CTRun`s; each buffer has room for all glyphs of its run
        // (a zero length range means the whole run).
        unsafe {
            let runs = line.glyph_runs();
            for i in 0..runs.count() {
                let run = &*runs.value_at_index(i).cast::<CTRun>();
                let n = run.glyph_count().max(0) as usize;
                let (mut adv, mut at) = (vec![CGSize::ZERO; n], vec![0isize; n]);
                let all = CFRange { location: 0, length: 0 };
                run.advances(all, NonNull::new_unchecked(adv.as_mut_ptr()));
                run.string_indices(all, NonNull::new_unchecked(at.as_mut_ptr()));
                for (a, i) in adv.iter().zip(at) {
                    if let Some(u) = units.get_mut(i as usize) {
                        *u += a.width;
                    }
                }
            }
        }
    });
    let (k, mut x, mut rest) = (scale(font), 0.0, units.as_slice());
    text.chars()
        .map(|c| {
            let (unit, tail) = rest.split_at(c.len_utf16());
            rest = tail;
            x += unit.iter().sum::<f64>().max(0.0);
            (x * k) as f32
        })
        .collect()
}

pub fn line_height(font: Font) -> Option<f32> {
    Some((font.px as f64 * LINE_EM) as f32)
}

/// Baseline below the top of the line cell, whole device px: capitals sit in the middle of the cell,
/// because every layout centres the cell.
fn baseline(font: Font, face: &NSFont) -> f64 {
    // SAFETY: a plain metric query.
    let caps = unsafe { core_font(face).cap_height() } * scale(font);
    ((font.px as f64 * LINE_EM + caps) * 0.5).round()
}

pub fn rasterize(text: &str, font: Font) -> Option<Mask> {
    autoreleasepool(|_| {
        let face = system_font(font.weight);
        let line = layout(text, &face)?;
        let (k, base) = (scale(font), baseline(font, &face));
        let (width, descent) = extent(&line);
        let w = (width * k).ceil() as usize + 2;
        // a fallback font can reach below the cell: the mask grows downwards, the baseline stays
        let h = (font.px as f64 * LINE_EM).ceil().max(base + (descent * k).ceil()) as usize;
        let mut data = vec![0u8; w * h];
        // SAFETY: the buffer is `w * h` bytes, one per pixel, and outlives the context.
        unsafe {
            let gray = CGColorSpace::new_device_gray();
            let cx = CGBitmapContextCreate(data.as_mut_ptr().cast(), w, h, 8, w, gray.as_deref(), CGImageAlphaInfo::None.0)?;
            // plain grayscale coverage: the LCD smoothing would fatten it by the user's font setting
            CGContext::set_allows_font_smoothing(Some(&cx), false);
            CGContext::set_should_smooth_fonts(Some(&cx), false);
            CGContext::set_allows_font_subpixel_positioning(Some(&cx), true);
            CGContext::set_should_subpixel_position_fonts(Some(&cx), true);
            CGContext::set_gray_fill_color(Some(&cx), 1.0, 1.0);
            CGContext::translate_ctm(Some(&cx), 1.0, h as f64 - base);
            CGContext::scale_ctm(Some(&cx), k, k);
            CGContext::set_text_position(Some(&cx), 0.0, 0.0);
            line.draw(&cx);
        }
        Some(Mask { w: w as i32, h: h as i32, data })
    })
}

pub fn icon_face() -> Option<&'static str> {
    Some("SF Symbols")
}

/// The SF Symbol for a code point of the Windows icon font (the shared icon ids).
fn symbol(glyph: char) -> Option<&'static str> {
    Some(match glyph {
        '\u{e720}' => "mic",
        '\u{e71a}' => "stop.fill",
        '\u{e81c}' => "clock.arrow.circlepath",
        '\u{e82d}' => "book",
        '\u{e713}' => "gearshape",
        '\u{e890}' => "eye",
        '\u{e72c}' => "arrow.clockwise",
        '\u{e7e8}' => "power",
        '\u{e8c8}' => "doc.on.doc",
        '\u{e721}' => "magnifyingglass",
        '\u{e70f}' => "pencil",
        '\u{e74d}' => "trash",
        '\u{e768}' => "play",
        '\u{e9e9}' => "slider.horizontal.3",
        '\u{e765}' => "keyboard",
        '\u{e99a}' => "sparkles",
        '\u{ea18}' => "shield",
        '\u{e946}' => "info.circle",
        '\u{e73e}' => "checkmark",
        '\u{e711}' => "xmark",
        '\u{e8a7}' => "arrow.up.right.square",
        '\u{e896}' => "arrow.down.to.line",
        '\u{e710}' => "plus",
        _ => return None,
    })
}

/// Coverage of one symbol, centred in a `px` x `px` square; `None` when the system has no such symbol.
pub fn rasterize_icon(_face: &str, glyph: char, px: i32) -> Option<Mask> {
    let name = symbol(glyph)?;
    let n = px.max(1) as usize;
    autoreleasepool(|_| {
        let image = NSImage::imageWithSystemSymbolName_accessibilityDescription(&NSString::from_str(name), None)?;
        // symbols are drawn a little larger than their point size: this one fills the square like the
        // glyphs of the Windows icon font
        // SAFETY: a constant exported by AppKit.
        let look = NSImageSymbolConfiguration::configurationWithPointSize_weight(n as f64 * 0.8, unsafe { NSFontWeightRegular });
        let image = image.imageWithSymbolConfiguration(&look)?;
        let size = image.size();
        if !(size.width > 0.0 && size.height > 0.0) {
            return None;
        }
        let k = (n as f64 / size.width.max(size.height)).min(1.0);
        let (w, h) = (size.width * k, size.height * k);
        let rect = CGRect::new(CGPoint::new((n as f64 - w) * 0.5, (n as f64 - h) * 0.5), CGSize::new(w, h));
        let mut rgba = vec![0u8; n * n * 4];
        // SAFETY: the buffer is `n * n` RGBA pixels and outlives the context.
        unsafe {
            let rgb = CGColorSpace::new_device_rgb();
            let cx = CGBitmapContextCreate(rgba.as_mut_ptr().cast(), n, n, 8, n * 4, rgb.as_deref(), CGImageAlphaInfo::PremultipliedLast.0)?;
            NSGraphicsContext::saveGraphicsState_class();
            NSGraphicsContext::setCurrentContext(Some(&NSGraphicsContext::graphicsContextWithCGContext_flipped(&cx, false)));
            image.drawInRect(rect);
            NSGraphicsContext::restoreGraphicsState_class();
        }
        Some(Mask { w: px, h: px, data: rgba.chunks_exact(4).map(|p| p[3]).collect() })
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Rows holding any ink.
    fn ink(m: &Mask) -> (i32, i32) {
        let row = |y: i32| m.data[(y * m.w) as usize..((y + 1) * m.w) as usize].iter().any(|&c| c > 40);
        let rows: Vec<i32> = (0..m.h).filter(|&y| row(y)).collect();
        (rows[0], rows[rows.len() - 1] + 1)
    }

    #[test]
    fn capitals_sit_in_the_middle_of_the_line_cell() {
        for px in [10, 11, 13, 20, 26, 40] {
            for weight in [400, 500, 600, 700] {
                let font = Font { px, weight };
                let (top, bottom) = ink(&rasterize("HEX", font).unwrap());
                let off = (top + bottom) as f32 * 0.5 - line_height(font).unwrap() * 0.5;
                assert!(off.abs() <= 1.0, "{px} px, weight {weight}: capitals are {off} px off centre");
            }
        }
    }

    #[test]
    fn width_scales_with_the_size() {
        for s in ["Retry", "Ctrl + Win", "Recording\u{2026}"] {
            let w = |px| advance(s, Font { px, weight: 500 }).unwrap();
            assert!((w(26) - 2.0 * w(13)).abs() < 0.01 && (w(44) - 4.0 * w(11)).abs() < 0.02, "{s}");
        }
    }

    #[test]
    fn heavier_text_is_heavier() {
        let sum = |weight| rasterize("Settings", Font { px: 26, weight }).unwrap().data.iter().map(|&c| c as u64).sum::<u64>();
        assert!(sum(400) < sum(500) && sum(500) < sum(600) && sum(600) < sum(700));
    }

    #[test]
    fn carets_survive_emoji_ligatures_and_right_to_left_text() {
        for s in ["", "a", "a\u{1f469}\u{200d}\u{1f4bb}b", "\u{5e9}\u{5dc}\u{5d5}\u{5dd} abc", "\u{627}\u{644}\u{633}\u{644}\u{627}\u{645}", "\u{4f60}\u{597d}", "e\u{301}x", "office fi", "a\tb", "a\nb"] {
            let font = Font { px: 20, weight: 400 };
            let p = prefixes(s, font);
            assert_eq!(p.len(), s.chars().count(), "{s:?}");
            assert!(p.windows(2).all(|w| w[1] >= w[0]) && p.iter().all(|x| x.is_finite() && *x >= 0.0), "{s:?}: {p:?}");
            let full = advance(s, font).unwrap();
            assert!((p.last().copied().unwrap_or(0.0) - full).abs() < 0.6, "{s:?}: {p:?} against {full}");
        }
    }

    #[test]
    fn fallback_fonts_leave_ink() {
        for s in ["\u{1f600}", "\u{4f60}\u{597d}", "\u{5e9}\u{5dc}\u{5d5}\u{5dd}", "\u{e2a}\u{e38}\u{e02}"] {
            let m = rasterize(s, Font { px: 22, weight: 400 }).unwrap();
            assert!(m.data.iter().filter(|&&c| c > 60).count() > 20, "{s} drew nothing");
        }
    }

    #[test]
    fn every_shared_icon_has_a_symbol_that_fits_its_square() {
        for code in [
            0xe720, 0xe71a, 0xe81c, 0xe82d, 0xe713, 0xe890, 0xe72c, 0xe7e8, 0xe8c8, 0xe721, 0xe70f, 0xe74d, 0xe768, 0xe9e9, 0xe765, 0xe99a, 0xea18,
            0xe946, 0xe73e, 0xe711, 0xe8a7, 0xe896, 0xe710,
        ] {
            let glyph = char::from_u32(code).unwrap();
            for px in [16, 32] {
                let m = rasterize_icon("", glyph, px).unwrap_or_else(|| panic!("U+{code:04X} has no symbol"));
                assert_eq!((m.w, m.h, m.data.len()), (px, px, (px * px) as usize));
                let (top, bottom) = ink(&m);
                assert!(bottom - top >= px / 3, "U+{code:04X} at {px} px is only {} px tall", bottom - top);
                assert!(((top + bottom) as f32 * 0.5 - px as f32 * 0.5).abs() <= px as f32 * 0.12 + 1.0, "U+{code:04X} at {px} px is off centre");
            }
        }
        assert!(rasterize_icon("", 'A', 16).is_none());
    }
}
