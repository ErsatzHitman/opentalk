//! Generates `assets/opentalk.ico` (and optionally a PNG preview) from the OpenWhispr-style logo:
//! a ring with three vertical bars, white on a charcoal rounded square. Also writes the Mac icon for
//! macOS 13 to 15, `assets/macos/OpenTalk.iconset` (`tools/macos/bundle.sh` packs it into an .icns);
//! macOS 26 and later draw the layered `assets/macos/OpenTalk.icon` instead, whose SVG layers hold
//! the same geometry.
//!
//! Run: `cargo run --example make_icon` (writes both; add a path argument to write a 256 px PNG
//! preview of the .ico as well). Pure tiny-skia, no other tooling.
use tiny_skia::{
    FillRule, GradientStop, LineCap, LinearGradient, Mask, Paint, PathBuilder, Pixmap, Point, PremultipliedColorU8, Shader, SpreadMode,
    Stroke, Transform,
};

const SIZES: [u32; 7] = [16, 24, 32, 48, 64, 128, 256];

fn render(size: u32) -> Pixmap {
    let mut pm = Pixmap::new(size, size).expect("pixmap");
    let s = size as f32;

    // Charcoal rounded square.
    let r = s * 0.22;
    let mut bg = PathBuilder::new();
    let (x0, y0, x1, y1) = (0.0, 0.0, s, s);
    bg.move_to(x0 + r, y0);
    bg.line_to(x1 - r, y0);
    bg.quad_to(x1, y0, x1, y0 + r);
    bg.line_to(x1, y1 - r);
    bg.quad_to(x1, y1, x1 - r, y1);
    bg.line_to(x0 + r, y1);
    bg.quad_to(x0, y1, x0, y1 - r);
    bg.line_to(x0, y0 + r);
    bg.quad_to(x0, y0, x0 + r, y0);
    bg.close();
    let mut fill = Paint::default();
    fill.set_color_rgba8(0x17, 0x17, 0x17, 255);
    fill.anti_alias = true;
    if let Some(path) = bg.finish() {
        pm.fill_path(&path, &fill, FillRule::Winding, Transform::identity(), None);
    }
    // Logo: 24-unit viewBox (ring r=10, three bars, stroke 2, round caps) at 70% of the icon.
    let scale = s * 0.70 / 24.0;
    let offset = s * 0.15;
    let ts = Transform::from_scale(scale, scale).post_translate(offset, offset);
    let mut ink = Paint::default();
    ink.set_color_rgba8(255, 255, 255, 255);
    ink.anti_alias = true;
    let stroke = Stroke { width: 2.0, line_cap: LineCap::Round, ..Stroke::default() };
    if let Some(ring) = PathBuilder::from_circle(12.0, 12.0, 10.0) {
        pm.stroke_path(&ring, &ink, &stroke, ts, None);
    }
    let mut bars = PathBuilder::new();
    for (x, ya, yb) in [(8.75, 10.0, 14.0), (12.0, 8.0, 16.0), (15.25, 10.0, 14.0)] {
        bars.move_to(x, ya);
        bars.line_to(x, yb);
    }
    if let Some(path) = bars.finish() {
        pm.stroke_path(&path, &ink, &stroke, ts, None);
    }
    pm
}

/// The Mac icon body: Apple's grid puts an 824 px continuous-corner square on a 1024 px canvas.
/// `(offset, side)` for a canvas of `n` px, snapped to whole pixels so small sizes keep sharp edges.
fn mac_body(n: u32) -> (f32, f32) {
    let off = match n {
        16 => 1,
        32 => 2,
        64 => 5,
        _ => (n as f32 * 100.0 / 1024.0).round() as u32,
    };
    (off as f32, (n - 2 * off) as f32)
}

/// A square with Apple's continuous ("squircle") corners, radius 185.4 on 824.
fn squircle(x: f32, y: f32, side: f32) -> tiny_skia::Path {
    let r = side * 185.4 / 824.0;
    // One corner in units of r, from the horizontal edge to the vertical one: (dx, dy) from the corner.
    const C: [[(f32, f32); 3]; 3] = [
        [(1.08849, 0.0), (0.86841, 0.0), (0.63149, 0.07491)],
        [(0.37282, 0.16906), (0.16906, 0.37282), (0.07491, 0.63149)],
        [(0.0, 0.86841), (0.0, 1.08849), (0.0, 1.52866)],
    ];
    const START: (f32, f32) = (1.52866, 0.0);
    let mut p = PathBuilder::new();
    let at = |corner: usize, (a, b): (f32, f32)| match corner {
        0 => (x + side - a * r, y + b * r),        // top right
        1 => (x + side - b * r, y + side - a * r), // bottom right
        2 => (x + a * r, y + side - b * r),        // bottom left
        _ => (x + b * r, y + a * r),               // top left
    };
    for corner in 0..4 {
        let (sx, sy) = at(corner, START);
        if corner == 0 { p.move_to(sx, sy) } else { p.line_to(sx, sy) }
        for [c1, c2, end] in C {
            let ((x1, y1), (x2, y2), (ex, ey)) = (at(corner, c1), at(corner, c2), at(corner, end));
            p.cubic_to(x1, y1, x2, y2, ex, ey);
        }
    }
    p.close();
    p.finish().expect("squircle")
}

fn vertical<'a>(y0: f32, y1: f32, top: [u8; 3], bottom: [u8; 3]) -> Paint<'a> {
    let color = |c: [u8; 3]| tiny_skia::Color::from_rgba8(c[0], c[1], c[2], 255);
    let stops = vec![GradientStop::new(0.0, color(top)), GradientStop::new(1.0, color(bottom))];
    let shader = LinearGradient::new(Point::from_xy(0.0, y0), Point::from_xy(0.0, y1), stops, SpreadMode::Pad, Transform::identity());
    Paint { shader: shader.unwrap_or(Shader::SolidColor(color(bottom))), anti_alias: true, ..Paint::default() }
}

/// Soft drop shadow of `path`: `alpha` black, blurred by three box passes (close to a Gaussian).
fn shadow(pm: &mut Pixmap, path: &tiny_skia::Path, dy: f32, radius: usize, alpha: f32) {
    let (w, h) = (pm.width() as usize, pm.height() as usize);
    let mut mask = Mask::new(w as u32, h as u32).expect("mask");
    mask.fill_path(path, FillRule::Winding, true, Transform::from_translate(0.0, dy));
    let mut a: Vec<f32> = mask.data().iter().map(|&v| f32::from(v)).collect();
    let win = (2 * radius + 1) as f32;
    for _ in 0..3 {
        for (count, len, step, line) in [(h, w, 1, w), (w, h, w, 1)] {
            for i in 0..count {
                let src: Vec<f32> = (0..len).map(|k| a[i * line + k * step]).collect();
                let get = |k: isize| if k >= 0 && (k as usize) < len { src[k as usize] } else { 0.0 };
                let mut sum: f32 = (-(radius as isize)..=radius as isize).map(get).sum();
                for k in 0..len {
                    a[i * line + k * step] = sum / win;
                    sum += get((k + radius + 1) as isize) - get(k as isize - radius as isize);
                }
            }
        }
    }
    for (px, v) in pm.pixels_mut().iter_mut().zip(a) {
        *px = PremultipliedColorU8::from_rgba(0, 0, 0, (v * alpha).round().clamp(0.0, 255.0) as u8).expect("black");
    }
}

/// The Mac icon at `n` px. From 64 px up it is the logo as drawn; below that the strokes sit on
/// whole pixels, because the scaled logo would be a grey smudge.
fn render_mac(n: u32) -> Pixmap {
    let mut pm = Pixmap::new(n, n).expect("pixmap");
    let (off, side) = mac_body(n);
    let body = squircle(off, off, side);
    let unit = n as f32 / 1024.0;
    if n >= 64 {
        shadow(&mut pm, &body, 10.0 * unit, (12.0 * unit).round().max(1.0) as usize, 0.34);
    }
    pm.fill_path(&body, &vertical(off, off + side, [0x3c, 0x3c, 0x40], [0x14, 0x14, 0x16]), FillRule::Winding, Transform::identity(), None);
    if n >= 128 {
        // A hairline of light along the top edge, inside the body.
        let w = (2.5 * unit).max(1.0);
        let mut light = vertical(off, off + side * 0.5, [0x74, 0x74, 0x7a], [0x24, 0x24, 0x27]);
        light.anti_alias = true;
        let stroke = Stroke { width: w, ..Stroke::default() };
        pm.stroke_path(&squircle(off + w / 2.0, off + w / 2.0, side - w), &light, &stroke, Transform::identity(), None);
    }
    let ink = vertical(off + side * 0.2, off + side * 0.8, [0xff, 0xff, 0xff], [0xe6, 0xe6, 0xea]);
    let c = n as f32 / 2.0;
    // Ring radius and width, bar width, then each bar's (dx of its centre, half height with caps).
    let (r, ring_w, bar_w, bars) = match n {
        16 => (5.5, 1.15, 1.0, vec![(-2.5, 2.0), (-0.5, 3.0), (0.5, 3.0), (2.5, 2.0)]),
        32 => (10.0, 2.0, 2.0, vec![(-4.0, 3.0), (0.0, 5.0), (4.0, 3.0)]),
        _ => {
            let u = side * 0.70 / 24.0;
            (10.0 * u, 2.0 * u, 2.0 * u, vec![(-3.25 * u, 3.0 * u), (0.0, 5.0 * u), (3.25 * u, 3.0 * u)])
        }
    };
    if let Some(ring) = PathBuilder::from_circle(c, c, r) {
        pm.stroke_path(&ring, &ink, &Stroke { width: ring_w, ..Stroke::default() }, Transform::identity(), None);
    }
    let (cap, inset) = if n == 16 { (LineCap::Butt, 0.0) } else { (LineCap::Round, bar_w / 2.0) };
    for (dx, half) in bars {
        let mut b = PathBuilder::new();
        b.move_to(c + dx, c - half + inset);
        b.line_to(c + dx, c + half - inset);
        if let Some(path) = b.finish() {
            pm.stroke_path(&path, &ink, &Stroke { width: bar_w, line_cap: cap, ..Stroke::default() }, Transform::identity(), None);
        }
    }
    pm
}

/// `iconutil` wants exactly these names: 16 to 512 pt at 1x and 2x.
fn write_iconset(dir: &std::path::Path) {
    std::fs::create_dir_all(dir).expect("create iconset");
    for pt in [16u32, 32, 128, 256, 512] {
        for (px, suffix) in [(pt, ""), (pt * 2, "@2x")] {
            let png = render_mac(px).encode_png().expect("png");
            std::fs::write(dir.join(format!("icon_{pt}x{pt}{suffix}.png")), png).expect("write icon");
        }
    }
    println!("wrote {}", dir.display());
}

fn main() {
    let pngs: Vec<(u32, Vec<u8>)> = SIZES.iter().map(|&n| (n, render(n).encode_png().expect("png"))).collect();

    // ICONDIR + ICONDIRENTRY[] + PNG blobs (PNG-compressed frames are valid since Vista).
    let mut ico = Vec::new();
    ico.extend_from_slice(&[0, 0, 1, 0]);
    ico.extend_from_slice(&(pngs.len() as u16).to_le_bytes());
    let mut offset = 6 + 16 * pngs.len() as u32;
    for (n, png) in &pngs {
        let dim = if *n >= 256 { 0 } else { *n as u8 };
        ico.extend_from_slice(&[dim, dim, 0, 0]);
        ico.extend_from_slice(&1u16.to_le_bytes()); // planes
        ico.extend_from_slice(&32u16.to_le_bytes()); // bpp
        ico.extend_from_slice(&(png.len() as u32).to_le_bytes());
        ico.extend_from_slice(&offset.to_le_bytes());
        offset += png.len() as u32;
    }
    for (_, png) in &pngs {
        ico.extend_from_slice(png);
    }
    let out = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("assets").join("opentalk.ico");
    std::fs::create_dir_all(out.parent().expect("assets dir")).expect("create assets");
    std::fs::write(&out, &ico).expect("write ico");
    println!("wrote {} ({} bytes, {} sizes)", out.display(), ico.len(), pngs.len());
    write_iconset(&std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("assets/macos/OpenTalk.iconset"));
    if let Some(preview) = std::env::args().nth(1) {
        std::fs::write(&preview, &pngs.last().expect("sizes").1).expect("write preview");
        println!("preview {preview}");
    }
}
