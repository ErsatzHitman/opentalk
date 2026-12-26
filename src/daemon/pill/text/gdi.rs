//! Text via GDI: each line is rasterised with `DrawTextW` (Segoe UI, `ANTIALIASED_QUALITY`) into a
//! 32-bit DIB at 4x the target size and box-filtered down, which removes GDI's small-size hinting and
//! gives browser-like grayscale text with fractional advances.

use super::{Font, Mask, char_prefixes};
use windows::Win32::Foundation::{COLORREF, RECT, SIZE};
use windows::Win32::Graphics::Gdi::{
    ANTIALIASED_QUALITY, BI_RGB, BITMAPINFO, BITMAPINFOHEADER, CLIP_DEFAULT_PRECIS, CreateCompatibleDC, CreateDIBSection,
    CreateFontW, DEFAULT_CHARSET, DEFAULT_PITCH, DIB_RGB_COLORS, DT_LEFT, DT_NOCLIP, DT_NOPREFIX, DT_SINGLELINE, DT_TOP,
    DeleteDC, DeleteObject, DrawTextW, FF_DONTCARE, GetTextExtentPoint32W, GetTextMetricsW, HGDIOBJ, OUT_TT_PRECIS,
    SelectObject, SetBkColor, SetBkMode, SetTextColor, TEXTMETRICW, TRANSPARENT,
};
use windows::core::PCWSTR;

pub const FONT_FACE: &str = "Segoe UI";
/// Supersampling factor of the GDI rasterisation.
const SS: i32 = 4;

/// RAII wrapper around a memory DC with the selected font.
struct Gdi {
    dc: windows::Win32::Graphics::Gdi::HDC,
    font: HGDIOBJ,
    old: HGDIOBJ,
}

impl Gdi {
    fn new(font: Font) -> Option<Gdi> {
        Gdi::with_face(font, FONT_FACE)
    }

    fn with_face(font: Font, face: &str) -> Option<Gdi> {
        // SAFETY: plain GDI object creation; every handle is released in Drop.
        unsafe {
            let dc = CreateCompatibleDC(None);
            if dc.is_invalid() {
                return None;
            }
            let face: Vec<u16> = face.encode_utf16().chain(std::iter::once(0)).collect();
            let f = CreateFontW(
                -font.px,
                0,
                0,
                0,
                font.weight,
                0,
                0,
                0,
                DEFAULT_CHARSET,
                OUT_TT_PRECIS,
                CLIP_DEFAULT_PRECIS,
                ANTIALIASED_QUALITY,
                (DEFAULT_PITCH.0 | FF_DONTCARE.0) as u32,
                PCWSTR(face.as_ptr()),
            );
            if f.is_invalid() {
                let _ = DeleteDC(dc);
                return None;
            }
            let font = HGDIOBJ(f.0);
            let old = SelectObject(dc, font);
            Some(Gdi { dc, font, old })
        }
    }
}

impl Drop for Gdi {
    fn drop(&mut self) {
        // SAFETY: handles were created in `new` and are released exactly once.
        unsafe {
            SelectObject(self.dc, self.old);
            let _ = DeleteObject(self.font);
            let _ = DeleteDC(self.dc);
        }
    }
}

/// The Windows icon font: Segoe Fluent Icons (Windows 11), else Segoe MDL2 Assets (Windows 10, same
/// code points for the icons used here); `None` where neither is installed (Wine), and callers draw
/// their own vector shapes.
pub fn icon_face() -> Option<&'static str> {
    static F: std::sync::OnceLock<Option<&'static str>> = std::sync::OnceLock::new();
    *F.get_or_init(|| ["Segoe Fluent Icons", "Segoe MDL2 Assets"].into_iter().find(|f| face_is_real(f)))
}

/// GDI substitutes a missing face silently; the face it actually selected says whether it exists.
fn face_is_real(face: &str) -> bool {
    let Some(g) = Gdi::with_face(Font { px: 16, weight: 400 }, face) else { return false };
    let mut buf = [0u16; 64];
    // SAFETY: valid DC with the font selected; `buf` is large enough for any face name.
    let n = unsafe { windows::Win32::Graphics::Gdi::GetTextFaceW(g.dc, Some(&mut buf)) };
    n > 0 && String::from_utf16_lossy(&buf[..(n as usize).saturating_sub(1).min(buf.len())]).trim_end_matches('\0').eq_ignore_ascii_case(face)
}

pub fn rasterize_icon(face: &str, glyph: char, px: i32) -> Option<Mask> {
    let px = px.max(4);
    let g = Gdi::with_face(Font { px: px * SS, weight: 400 }, face)?;
    let b = px * SS;
    let bmi = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: b,
            biHeight: -b,
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB.0,
            ..Default::default()
        },
        ..Default::default()
    };
    let mut bits: *mut core::ffi::c_void = std::ptr::null_mut();
    // SAFETY: standard DIB section creation; `bits` points into the section for its lifetime.
    unsafe {
        let bmp = CreateDIBSection(Some(g.dc), &bmi, DIB_RGB_COLORS, &mut bits, None, 0).ok()?;
        if bits.is_null() {
            let _ = DeleteObject(HGDIOBJ(bmp.0));
            return None;
        }
        let old_bmp = SelectObject(g.dc, HGDIOBJ(bmp.0));
        std::ptr::write_bytes(bits as *mut u8, 0, (b * b * 4) as usize);
        SetBkMode(g.dc, TRANSPARENT);
        SetTextColor(g.dc, COLORREF(0x00ff_ffff));
        let mut buf = [0u16; 2];
        let mut wt = glyph.encode_utf16(&mut buf).to_vec();
        let mut rc = RECT { left: 0, top: 0, right: b, bottom: b };
        DrawTextW(
            g.dc,
            &mut wt,
            &mut rc,
            windows::Win32::Graphics::Gdi::DT_CENTER | windows::Win32::Graphics::Gdi::DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX | DT_NOCLIP,
        );
        let src = std::slice::from_raw_parts(bits as *const u8, (b * b * 4) as usize);
        let mut data = vec![0u8; (px * px) as usize];
        let n = (SS * SS) as u32;
        for y in 0..px {
            for x in 0..px {
                let mut sum = 0u32;
                for sy in 0..SS {
                    let row = ((y * SS + sy) * b + x * SS) as usize * 4;
                    for sx in 0..SS as usize {
                        let p = &src[row + sx * 4..row + sx * 4 + 3];
                        sum += p[0].max(p[1]).max(p[2]) as u32;
                    }
                }
                data[(y * px + x) as usize] = (sum / n) as u8;
            }
        }
        SelectObject(g.dc, old_bmp);
        let _ = DeleteObject(HGDIOBJ(bmp.0));
        Some(Mask { w: px, h: px, data })
    }
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

fn big(font: Font) -> Font {
    Font { px: font.px * SS, weight: font.weight }
}

fn measure_raw(g: &Gdi, text: &str) -> i32 {
    let w = wide(text);
    let mut size = SIZE::default();
    // SAFETY: `w` outlives the call; `g.dc` is a valid DC with the font selected.
    unsafe {
        let _ = GetTextExtentPoint32W(g.dc, &w, &mut size);
    }
    size.cx
}

/// Advance width of `text` in device px, measured unhinted at 4x.
pub fn advance(text: &str, font: Font) -> Option<f32> {
    Some(measure_raw(&Gdi::new(big(font))?, text) as f32 / SS as f32)
}

/// Cumulative advance after each character of the non-empty `text`, from one `GetTextExtentExPointW`
/// call at 4x (all 0 when GDI refuses).
pub fn prefixes(text: &str, font: Font) -> Vec<f32> {
    let units = wide(text);
    let mut dx = vec![0i32; units.len()];
    let mut size = SIZE::default();
    let mut ok = false;
    if let Some(g) = Gdi::new(big(font)) {
        // SAFETY: `units` and `dx` outlive the call and are `units.len()` long; the DC is valid.
        ok = unsafe {
            let mut fit = 0i32;
            windows::Win32::Graphics::Gdi::GetTextExtentExPointW(
                g.dc,
                PCWSTR(units.as_ptr()),
                units.len() as i32,
                i32::MAX,
                Some(&mut fit),
                Some(dx.as_mut_ptr()),
                &mut size,
            )
        }
        .as_bool();
    }
    if !ok {
        dx.iter_mut().for_each(|v| *v = 0);
    }
    char_prefixes(text, &dx, SS as f32)
}

/// Ascent + descent of the font in device px.
pub fn line_height(font: Font) -> Option<f32> {
    let g = Gdi::new(big(font))?;
    let mut tm = TEXTMETRICW::default();
    // SAFETY: valid DC, valid out-pointer.
    unsafe {
        let _ = GetTextMetricsW(g.dc, &mut tm);
    }
    Some(tm.tmHeight.max(1) as f32 / SS as f32)
}

/// Coverage mask of one line.
pub fn rasterize(text: &str, font: Font) -> Option<Mask> {
    let g = Gdi::new(big(font))?;
    let adv4 = measure_raw(&g, text);
    let mut tm = TEXTMETRICW::default();
    // SAFETY: valid DC, valid out-pointer.
    unsafe {
        let _ = GetTextMetricsW(g.dc, &mut tm);
    }
    let h1 = ((tm.tmHeight.max(1) as f32) / SS as f32).ceil() as i32;
    let w1 = (adv4 as f32 / SS as f32).ceil() as i32 + 2;
    let (bw, bh) = (w1 * SS, h1 * SS);
    if w1 <= 2 || h1 <= 0 {
        return None;
    }
    let bmi = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: bw,
            biHeight: -bh,
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB.0,
            ..Default::default()
        },
        ..Default::default()
    };
    let mut bits: *mut core::ffi::c_void = std::ptr::null_mut();
    // SAFETY: standard DIB section creation; `bits` points into the section for its lifetime.
    unsafe {
        let bmp = CreateDIBSection(Some(g.dc), &bmi, DIB_RGB_COLORS, &mut bits, None, 0).ok()?;
        if bits.is_null() {
            let _ = DeleteObject(HGDIOBJ(bmp.0));
            return None;
        }
        let old_bmp = SelectObject(g.dc, HGDIOBJ(bmp.0));
        std::ptr::write_bytes(bits as *mut u8, 0, (bw * bh * 4) as usize);
        SetBkMode(g.dc, TRANSPARENT);
        SetBkColor(g.dc, COLORREF(0));
        SetTextColor(g.dc, COLORREF(0x00ff_ffff));
        let mut wt = wide(text);
        let mut rc = RECT { left: SS, top: 0, right: bw, bottom: bh };
        DrawTextW(g.dc, &mut wt, &mut rc, DT_LEFT | DT_TOP | DT_SINGLELINE | DT_NOPREFIX | DT_NOCLIP);
        let px = std::slice::from_raw_parts(bits as *const u8, (bw * bh * 4) as usize);
        let mut data = vec![0u8; (w1 * h1) as usize];
        let n = (SS * SS) as u32;
        for y in 0..h1 {
            for x in 0..w1 {
                let mut sum = 0u32;
                for sy in 0..SS {
                    let row = ((y * SS + sy) * bw + x * SS) as usize * 4;
                    for sx in 0..SS as usize {
                        let p = &px[row + sx * 4..row + sx * 4 + 3];
                        sum += p[0].max(p[1]).max(p[2]) as u32;
                    }
                }
                data[(y * w1 + x) as usize] = (sum / n) as u8;
            }
        }
        SelectObject(g.dc, old_bmp);
        let _ = DeleteObject(HGDIOBJ(bmp.0));
        Some(Mask { w: w1, h: h1, data })
    }
}
