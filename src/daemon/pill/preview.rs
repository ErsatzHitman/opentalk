//! `--render-pill` CLI, the scripted scenes behind the golden images, and a small benchmark.
//!
//! Scenes are built exactly like the live daemon would drive the model (mode changes, 60 fps ticks
//! with a synthetic microphone level), so a golden at `t_ms` is what the window shows `t_ms` after
//! the state was entered.
//!
//! The glass needs something behind it. A scene renders over the neutral flat backdrop unless it
//! names a *backdrop fixture* (`--backdrop white|black|gradient|busy-text` or a PNG path): a 640x360
//! picture of the bottom-right corner of a 1920x1080 screen (`tests/fixtures/pill_backdrops/`). The
//! window is placed in it exactly as the daemon would place it on that screen, so the refraction sees
//! the same surroundings as on a real desktop.

use super::PillMode;
use super::glass::{self, Backdrop, Cells};
use super::model::{AppBubble, Pointer, RenderState, ToastKind};
use super::render::{pixel_size, render_frame, render_into};
use super::theme::Palette;
use super::place::place_window;
use crate::core::config::PanelPosition;
use std::path::PathBuf;
use std::sync::Arc;
use tiny_skia::Pixmap;

/// Frame interval of the simulated animation clock.
const FRAME_MS: f64 = 1000.0 / 60.0;
/// How long the pre-roll recording runs before the state under test begins.
const PREROLL_MS: f64 = 5000.0;

pub const STATES: &[&str] = &[
    "idle",
    "hover",
    "tooltip",
    "preparing",
    "recording",
    "recording-tooltip",
    "thinking",
    "unavailable",
    "cancel",
    "cancel-hot",
    "cancel-out",
    "copied",
    "error",
    "error-noretry",
    "error-long",
    "rewrite-nothing",
    "rewrite-failed",
    "rewrite-nokey",
];

#[derive(Clone, Debug)]
pub struct Scene {
    pub state: String,
    pub t_ms: f64,
    pub dark: bool,
    pub scale: f32,
    /// Straight RGBA icon for the app bubble: (name, rgba, size).
    pub icon: Option<(String, Vec<u8>, u32)>,
    /// Constant display level (0 = silence, a flat 4 px line; 1 = full height) as the audio meter
    /// would publish it, or a synthetic speech-like signal when `None`.
    pub level: Option<f32>,
    pub position: PanelPosition,
    /// Backdrop fixture name (`white`, `black`, `gradient`, `busy-text`) or PNG path; `None` renders
    /// the glass over the neutral flat backdrop.
    pub backdrop: Option<String>,
}

impl Scene {
    pub fn new(state: &str, t_ms: f64) -> Scene {
        Scene { state: state.to_string(), t_ms, dark: false, scale: 1.0, icon: None, level: None, position: PanelPosition::BottomRight, backdrop: None }
    }
}

/// The fixtures directory (`tests/fixtures/pill_backdrops`).
pub fn backdrop_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests").join("fixtures").join("pill_backdrops")
}

/// Resolve a `--backdrop` argument: a bare name is a fixture, anything else is a path.
pub fn backdrop_path(arg: &str) -> PathBuf {
    if arg.contains(['/', '\\', '.']) { PathBuf::from(arg) } else { backdrop_dir().join(format!("{arg}.png")) }
}

/// Window device px of the fixture's top-left corner, relative to the scene's window (negative: the
/// fixture starts above/left of it).
fn fixture_origin(st: &RenderState, fw: usize, fh: usize) -> (i32, i32) {
    const SCREEN: (f32, f32) = glass::DEFAULT_PAGE;
    const TASKBAR: f32 = 40.0;
    let s = st.scale;
    let work = (0, 0, (SCREEN.0 * s).round() as i32, ((SCREEN.1 - TASKBAR) * s).round() as i32);
    let (w, h) = pixel_size(st);
    let win = place_window(work, (w as i32, h as i32), st.position, s);
    let crop = (((SCREEN.0 - fw as f32) * s).round() as i32, ((SCREEN.1 - fh as f32) * s).round() as i32);
    (crop.0 - win.0, crop.1 - win.1)
}

/// The fixture's frosted picture placed behind the scene's window. The fixture is the bottom-right
/// `fw x fh` corner of a 1920x1080 screen with a 40 px taskbar; the window sits where the daemon would
/// dock it, so the glass sees the same surroundings as on a real desktop. Samples beyond the fixture
/// clamp to its edge.
pub fn fixture_backdrop(st: &RenderState, png: &Pixmap) -> Option<Arc<Backdrop>> {
    let s = st.scale;
    let (fw, fh) = (png.width() as usize, png.height() as usize);
    let cells = Cells::from_rgba(&png.clone().take_demultiplied(), fw, fh, glass::CELL_LOGICAL as u32)?;
    let frosted = Arc::new(cells.with_device_cell(glass::cell_for(s)).frost(glass::FROST_SIGMA, s));
    let (ox, oy) = fixture_origin(st, fw, fh);
    Some(Arc::new(Backdrop::new(frosted, ox, oy, glass::DEFAULT_PAGE)))
}

/// The rendered window composited over the (unfrosted) fixture it sits on: what the user sees.
pub fn composite_over_fixture(st: &RenderState, window: &Pixmap, png: &Pixmap) -> Option<Pixmap> {
    let s = st.scale;
    let (ox, oy) = fixture_origin(st, png.width() as usize, png.height() as usize);
    let mut out = Pixmap::new(window.width(), window.height())?;
    let (src, bg) = (window.data(), png.data());
    let dst = out.data_mut();
    for y in 0..window.height() as i32 {
        for x in 0..window.width() as i32 {
            let fx = (((x - ox) as f32 / s) as i32).clamp(0, png.width() as i32 - 1);
            let fy = (((y - oy) as f32 / s) as i32).clamp(0, png.height() as i32 - 1);
            let (i, b) = (((y * window.width() as i32 + x) * 4) as usize, ((fy * png.width() as i32 + fx) * 4) as usize);
            let inv = 255 - src[i + 3] as u32;
            for c in 0..3 {
                dst[i + c] = (src[i + c] as u32 + (bg[b + c] as u32 * inv + 127) / 255).min(255) as u8;
            }
            dst[i + 3] = 255;
        }
    }
    Some(out)
}

/// Deterministic speech-like display level (what the audio meter publishes: 0..1, exactly 0 in the
/// pauses between phrases and syllables).
pub fn synthetic_level(t_ms: f64) -> f32 {
    let slot = (t_ms / 80.0).floor() as i64;
    // cheap integer hash -> 0..1
    let mut h = (slot as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    h ^= h >> 29;
    h = h.wrapping_mul(0xBF58_476D_1CE4_E5B9);
    h ^= h >> 32;
    let r = (h & 0xffff) as f32 / 65535.0;
    // phrase envelope: ~1.1 s phrases with short pauses (the gate is shut there)
    let phase = t_ms.rem_euclid(1100.0) as f32 / 1100.0;
    if phase >= 0.82 {
        return 0.0;
    }
    let env = (std::f32::consts::PI * phase / 0.82).sin().powf(0.6);
    // a few syllables inside a phrase dip to silence
    if r < 0.12 { 0.0 } else { (env * (0.2 + 0.8 * r)).clamp(0.0, 1.0) }
}

fn run(st: &mut RenderState, from: f64, to: f64, level: &dyn Fn(f64) -> f32) {
    let mut t = from;
    while t <= to + 1e-6 {
        st.tick_level(t, level(t));
        t += FRAME_MS;
    }
}

/// Build the model for a scene; returns it with the time at which to render.
pub fn build(scene: &Scene) -> Result<(RenderState, f64), String> {
    let pal = Palette::get(scene.dark);
    let mut st = RenderState::new(pal, scene.scale, scene.position);
    st.hotkey_label = "Ctrl + Win".into();
    let level_const = scene.level;
    let level = move |t: f64| level_const.unwrap_or_else(|| synthetic_level(t));
    let hover = Pointer { group: true, pill: false, bubble: false, cancel: false };
    let tip = Pointer { group: true, pill: true, bubble: false, cancel: false };
    let t = scene.t_ms;
    if let Some((name, rgba, size)) = &scene.icon {
        let b = AppBubble::new(name, rgba, *size, scene.scale).ok_or("bad icon")?;
        st.set_app(Some(b), -PREROLL_MS - 1.0);
    }
    match scene.state.as_str() {
        "idle" => {}
        "hover" => {
            st.set_pointer(hover, -1000.0);
            st.settle();
        }
        "tooltip" => {
            st.set_pointer(tip, -1000.0);
            st.settle();
        }
        "preparing" => st.set_mode(PillMode::Preparing, 0.0),
        "recording" => {
            st.set_mode(PillMode::Recording, 0.0);
            run(&mut st, 0.0, t, &level);
        }
        "recording-tooltip" => {
            st.set_mode(PillMode::Recording, -PREROLL_MS);
            run(&mut st, -PREROLL_MS, 0.0, &level);
            st.settle();
            st.set_pointer(tip, 0.0);
        }
        "thinking" | "unavailable" | "cancel" | "cancel-hot" | "cancel-out" => {
            st.set_mode(PillMode::Recording, -PREROLL_MS);
            run(&mut st, -PREROLL_MS, 0.0, &level);
            st.settle();
            match scene.state.as_str() {
                "thinking" => st.set_mode(PillMode::Thinking, 0.0),
                "unavailable" => st.set_mode(PillMode::Unavailable, 0.0),
                "cancel" => st.set_pointer(hover, 0.0),
                // hover settled with the button out, then the pointer leaves at t = 0: the retraction
                "cancel-out" => {
                    st.set_pointer(hover, -1000.0);
                    st.settle();
                    st.set_pointer(Pointer::default(), 0.0);
                }
                _ => st.set_pointer(Pointer { group: true, pill: false, bubble: false, cancel: true }, 0.0),
            }
        }
        // toasts: thinking, then idle with the toast popping out of the pill at t = 0
        "copied" => pop_toast(&mut st, ToastKind::Copied, "Copied", false, t),
        "error" => pop_toast(&mut st, ToastKind::Error, "Transcription failed", true, t),
        "error-noretry" => pop_toast(&mut st, ToastKind::Error, "Microphone unavailable", false, t),
        "error-long" => pop_toast(&mut st, ToastKind::Error, "Couldn't paste the transcript into the target app", true, t),
        // The voice-rewrite toasts, built from the same text the daemon shows.
        "rewrite-nothing" => {
            let (title, _) = crate::daemon::app::pipeline::nothing_to_rewrite_card(&crate::core::config::Config::default());
            pop_toast(&mut st, ToastKind::Error, title, false, t);
        }
        "rewrite-failed" | "rewrite-nokey" => {
            let err = if scene.state == "rewrite-failed" { crate::llm::LlmError::Timeout } else { crate::llm::LlmError::NotConfigured };
            let (title, _) = crate::daemon::app::pipeline::rewrite_card(&err);
            pop_toast(&mut st, ToastKind::Error, title, false, t);
        }
        other => return Err(format!("unknown state '{other}' (expected one of: {})", STATES.join(", "))),
    }
    // keep simulating the mic for states that continue after the pre-roll
    if matches!(scene.state.as_str(), "recording-tooltip") {
        run(&mut st, 0.0, t, &level);
    }
    Ok((st, t))
}

/// Thinking, then idle with a toast popping out at t = 0, simulated frame by frame up to `t`.
fn pop_toast(st: &mut RenderState, kind: ToastKind, label: &str, retry: bool, t: f64) {
    st.set_mode(PillMode::Thinking, -1000.0);
    st.settle();
    st.set_mode(PillMode::Idle, 0.0);
    let toast = super::render::make_toast(kind, label, retry, st.scale, st.position);
    st.show_toast(toast, 0.0);
    let mut now = 0.0;
    while now < t {
        now = (now + FRAME_MS).min(t);
        st.tick_level(now, 0.0);
    }
}

/// `--composite`: the rendered window over the fixture it sits on (for eyeballing).
fn composite_scene(scene: &Scene, pm: &Pixmap) -> Option<Pixmap> {
    let png = Pixmap::load_png(backdrop_path(scene.backdrop.as_ref()?)).ok()?;
    let (st, _) = build(scene).ok()?;
    composite_over_fixture(&st, pm, &png)
}

pub fn render_scene(scene: &Scene) -> Result<Pixmap, String> {
    let (mut st, t) = build(scene)?;
    if let Some(name) = &scene.backdrop {
        let path = backdrop_path(name);
        let png = Pixmap::load_png(&path).map_err(|e| format!("cannot read backdrop {}: {e}", path.display()))?;
        st.set_backdrop(fixture_backdrop(&st, &png));
    }
    render_frame(&st, t).ok_or_else(|| "pill window size is not representable".to_string())
}

// --- icons ------------------------------------------------------------------------------------

/// Load an icon for the bubble: `.png` fixture, or an exe/ico path (via `appicon`, with a local
/// fallback so the CLI works before the shared loader lands).
pub fn load_icon(path: &str, px: u32) -> Option<(String, Vec<u8>, u32)> {
    let name = std::path::Path::new(path).file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
    if path.to_ascii_lowercase().ends_with(".png") {
        let pm = Pixmap::load_png(path).ok()?;
        if pm.width() != pm.height() {
            return None;
        }
        let size = pm.width();
        let rgba = pm.take_demultiplied();
        return Some((name, rgba, size));
    }
    let shared = std::panic::catch_unwind(|| super::super::appicon::load_path(path, px)).ok().flatten();
    if let Some(a) = shared {
        return Some((a.name, a.rgba, a.size));
    }
    let (rgba, size) = extract_icon_rgba(path, px as i32)?;
    Some((name, rgba, size))
}

/// The shared loader is the only one here.
#[cfg(not(windows))]
fn extract_icon_rgba(_path: &str, _px: i32) -> Option<(Vec<u8>, u32)> {
    None
}

/// Fallback: PrivateExtractIconsW + GetDIBits -> straight RGBA.
#[cfg(windows)]
fn extract_icon_rgba(path: &str, px: i32) -> Option<(Vec<u8>, u32)> {
    use windows::Win32::Graphics::Gdi::{BITMAP, BITMAPINFO, BITMAPINFOHEADER, BI_RGB, DIB_RGB_COLORS, DeleteObject, GetDC, GetDIBits, GetObjectW, HGDIOBJ, ReleaseDC};
    use windows::Win32::UI::WindowsAndMessaging::{DestroyIcon, GetIconInfo, HICON, ICONINFO, PrivateExtractIconsW};
    let mut wpath = [0u16; 260];
    for (d, s) in wpath.iter_mut().zip(path.encode_utf16().take(259)) {
        *d = s;
    }
    let mut icons = [HICON::default(); 1];
    let mut ids = [0u32; 1];
    // SAFETY: buffers are sized for one icon; every GDI/user object is released before returning.
    unsafe {
        let n = PrivateExtractIconsW(&wpath, 0, px, px, Some(&mut icons), Some(ids.as_mut_ptr()), 0);
        if n == 0 || n == u32::MAX || icons[0].is_invalid() {
            return None;
        }
        let icon = icons[0];
        let mut info = ICONINFO::default();
        if GetIconInfo(icon, &mut info).is_err() {
            let _ = DestroyIcon(icon);
            return None;
        }
        let result = (|| {
            let mut bm = BITMAP::default();
            if GetObjectW(HGDIOBJ(info.hbmColor.0), std::mem::size_of::<BITMAP>() as i32, Some(&mut bm as *mut _ as *mut core::ffi::c_void)) == 0 {
                return None;
            }
            let (w, h) = (bm.bmWidth, bm.bmHeight);
            let mut bmi = BITMAPINFO {
                bmiHeader: BITMAPINFOHEADER {
                    biSize: std::mem::size_of::<BITMAPINFOHEADER>() as u32,
                    biWidth: w,
                    biHeight: -h,
                    biPlanes: 1,
                    biBitCount: 32,
                    biCompression: BI_RGB.0,
                    ..Default::default()
                },
                ..Default::default()
            };
            let mut buf = vec![0u8; (w * h * 4) as usize];
            let dc = GetDC(None);
            let got = GetDIBits(dc, info.hbmColor, 0, h as u32, Some(buf.as_mut_ptr() as *mut core::ffi::c_void), &mut bmi, DIB_RGB_COLORS);
            let mut mask = vec![0u8; (w * h * 4) as usize];
            let got_mask = GetDIBits(dc, info.hbmMask, 0, h as u32, Some(mask.as_mut_ptr() as *mut core::ffi::c_void), &mut bmi, DIB_RGB_COLORS);
            ReleaseDC(None, dc);
            if got == 0 || w != h {
                return None;
            }
            let has_alpha = buf.chunks_exact(4).any(|p| p[3] != 0);
            for (i, p) in buf.chunks_exact_mut(4).enumerate() {
                let (b, g, r) = (p[0], p[1], p[2]);
                let a = if has_alpha {
                    p[3]
                } else if got_mask != 0 && mask[i * 4] != 0 {
                    0
                } else {
                    255
                };
                p[0] = r;
                p[1] = g;
                p[2] = b;
                p[3] = a;
            }
            Some((buf, w as u32))
        })();
        let _ = DeleteObject(HGDIOBJ(info.hbmColor.0));
        let _ = DeleteObject(HGDIOBJ(info.hbmMask.0));
        let _ = DestroyIcon(icon);
        result
    }
}

// --- CLI --------------------------------------------------------------------------------------

fn parse_f32(args: &[String], flag: &str) -> Option<f32> {
    args.iter().position(|a| a == flag).and_then(|i| args.get(i + 1)).and_then(|v| v.parse().ok())
}

fn parse_str<'a>(args: &'a [String], flag: &str) -> Option<&'a str> {
    args.iter().position(|a| a == flag).and_then(|i| args.get(i + 1)).map(String::as_str)
}

fn composite_preview(pm: &Pixmap, up: u32, bg: Option<u32>) -> Pixmap {
    let (w, h) = (pm.width(), pm.height());
    let mut out = Pixmap::new(w * up, h * up).expect("preview size");
    let bg = bg.map(|v| [((v >> 16) & 255) as f32, ((v >> 8) & 255) as f32, (v & 255) as f32]);
    let src = pm.data();
    let dst = out.data_mut();
    for y in 0..h * up {
        for x in 0..w * up {
            let si = (((y / up) * w + (x / up)) * 4) as usize;
            let di = ((y * w * up + x) * 4) as usize;
            let a = src[si + 3] as f32 / 255.0;
            match bg {
                Some(b) => {
                    for c in 0..3 {
                        dst[di + c] = (src[si + c] as f32 + b[c] * (1.0 - a) + 0.5).min(255.0) as u8;
                    }
                    dst[di + 3] = 255;
                }
                None => dst[di..di + 4].copy_from_slice(&src[si..si + 4]),
            }
        }
    }
    out
}

/// `--render-pill <state> <t_ms> <out.png> [--dark] [--scale s] [--app-icon path] [--level 0..1]
///   [--position bottom-right|bottom-left|center] [--upscale N] [--bg RRGGBB] [--dump-icon out.png]
///   [--backdrop white|black|gradient|busy-text|path.png [--composite]]`
/// `--level` is the display level the audio meter publishes (not a raw RMS): bar height = 4 + level * 18 px.
/// `--render-pill bench 0 -` prints render timings.
pub fn cli_render(args: &[String]) -> i32 {
    if args.len() < 3 {
        eprintln!("usage: --render-pill <state> <t_ms> <out.png> [--dark] [--scale s] [--app-icon path] [--level 0..1]");
        eprintln!("states: {}, bench", STATES.join(", "));
        return 2;
    }
    let state = args[0].as_str();
    // scenes are simulated frame by frame, so bound the clock (10 min)
    let t_ms: f64 = match args[1].parse::<f64>() {
        Ok(v) if (0.0..=600_000.0).contains(&v) => v,
        _ => {
            eprintln!("invalid t_ms '{}' (expected 0..=600000)", args[1]);
            return 2;
        }
    };
    let out_path = &args[2];
    let rest = &args[3..];
    let mut scene = Scene::new(state, t_ms);
    scene.dark = rest.iter().any(|a| a == "--dark");
    scene.scale = parse_f32(rest, "--scale").unwrap_or(1.0).clamp(0.5, 8.0);
    scene.level = parse_f32(rest, "--level").map(|v| v.clamp(0.0, 1.0));
    scene.backdrop = parse_str(rest, "--backdrop").map(String::from);
    scene.position = match parse_str(rest, "--position") {
        Some("bottom-left") => PanelPosition::BottomLeft,
        Some("center") | Some("bottom-center") => PanelPosition::BottomCenter,
        _ => PanelPosition::BottomRight,
    };
    if let Some(p) = parse_str(rest, "--app-icon") {
        match load_icon(p, 48) {
            Some(icon) => {
                if let Some(dump) = parse_str(rest, "--dump-icon")
                    && let Some(mut pm) = Pixmap::new(icon.2, icon.2) {
                        for (d, s) in pm.data_mut().chunks_exact_mut(4).zip(icon.1.chunks_exact(4)) {
                            let a = s[3] as u32;
                            d[0] = ((s[0] as u32 * a + 127) / 255) as u8;
                            d[1] = ((s[1] as u32 * a + 127) / 255) as u8;
                            d[2] = ((s[2] as u32 * a + 127) / 255) as u8;
                            d[3] = s[3];
                        }
                        let _ = pm.save_png(dump);
                    }
                scene.icon = Some(icon);
            }
            None => {
                eprintln!("could not load icon '{p}'");
                return 1;
            }
        }
    }
    if state == "bench" {
        return bench(&scene);
    }
    let pm = match render_scene(&scene) {
        Ok(p) => p,
        Err(e) => {
            eprintln!("{e}");
            return 2;
        }
    };
    let pm = if rest.iter().any(|a| a == "--composite") { composite_scene(&scene, &pm).unwrap_or(pm) } else { pm };
    let pm = match parse_str(rest, "--crop") {
        Some(c) => {
            let v: Vec<f32> = c.split(',').filter_map(|p| p.trim().parse().ok()).collect();
            if v.len() == 4 {
                let s = scene.scale;
                let r = tiny_skia::IntRect::from_xywh((v[0] * s) as i32, (v[1] * s) as i32, (v[2] * s) as u32, (v[3] * s) as u32);
                r.and_then(|r| pm.clone_rect(r)).unwrap_or(pm)
            } else {
                pm
            }
        }
        None => pm,
    };
    let up = parse_str(rest, "--upscale").and_then(|v| v.parse::<u32>().ok()).unwrap_or(1).clamp(1, 16);
    let bg = parse_str(rest, "--bg").and_then(|v| u32::from_str_radix(v.trim_start_matches('#'), 16).ok());
    let img = if up > 1 || bg.is_some() { composite_preview(&pm, up, bg) } else { pm };
    match img.save_png(out_path) {
        Ok(()) => {
            println!("{}x{} -> {out_path}", img.width(), img.height());
            0
        }
        Err(e) => {
            eprintln!("cannot write {out_path}: {e}");
            1
        }
    }
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    sorted[((sorted.len() as f64 - 1.0) * p).round() as usize]
}

/// Render-time benchmark for the performance gates (use a release build).
fn bench(scene: &Scene) -> i32 {
    let mut results = Vec::new();
    for (name, dark) in [("recording light", false), ("recording dark", true)] {
        let mut sc = scene.clone();
        sc.state = "recording".into();
        sc.t_ms = 1500.0;
        sc.dark = dark;
        let (st, t) = match build(&sc) {
            Ok(v) => v,
            Err(e) => {
                eprintln!("{e}");
                return 2;
            }
        };
        let (w, h) = pixel_size(&st);
        let mut pm = Pixmap::new(w, h).unwrap();
        for _ in 0..200 {
            render_into(&st, t, &mut pm);
        }
        let mut times = Vec::new();
        for _ in 0..2000 {
            let t0 = std::time::Instant::now();
            render_into(&st, t, &mut pm);
            times.push(t0.elapsed().as_secs_f64() * 1000.0);
        }
        times.sort_by(|a, b| a.total_cmp(b));
        results.push((name, percentile(&times, 0.5), percentile(&times, 0.99)));
    }
    for state in ["thinking", "cancel", "tooltip", "error"] {
        let mut sc = scene.clone();
        sc.state = state.into();
        sc.t_ms = 800.0;
        let Ok((st, t)) = build(&sc) else { continue };
        let (w, h) = pixel_size(&st);
        let mut pm = Pixmap::new(w, h).unwrap();
        for _ in 0..50 {
            render_into(&st, t, &mut pm);
        }
        let mut times = Vec::new();
        for _ in 0..500 {
            let t0 = std::time::Instant::now();
            render_into(&st, t, &mut pm);
            times.push(t0.elapsed().as_secs_f64() * 1000.0);
        }
        times.sort_by(|a, b| a.total_cmp(b));
        let label = state.to_string();
        results.push((Box::leak(label.into_boxed_str()) as &str, percentile(&times, 0.5), percentile(&times, 0.99)));
    }
    for (n, p50, p99) in results {
        println!("{n:>18}: p50 {:.3} ms  p99 {:.3} ms", p50, p99);
    }
    0
}

#[cfg(test)]
mod golden {
    use super::*;
    use std::path::PathBuf;

    fn dir() -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests").join("golden")
    }

    /// Why the text pictures cannot match here, if they cannot (Wine without Segoe UI).
    #[cfg(windows)]
    fn wine_reason() -> Option<String> {
        crate::testenv::wine_text_skip_reason(crate::daemon::pill::text::FONT_FACE)
    }
    #[cfg(not(windows))]
    fn wine_reason() -> Option<String> {
        None
    }

    fn icon() -> Option<(String, Vec<u8>, u32)> {
        load_icon(dir().join("fixtures").join("explorer_icon.png").to_str()?, 48).map(|(_, r, s)| ("Windows Explorer".to_string(), r, s))
    }

    struct G {
        name: &'static str,
        state: &'static str,
        t: f64,
        dark: bool,
        scale: f32,
        icon: bool,
        /// Contains GDI text, so allow rasteriser differences.
        text: bool,
        /// Backdrop fixture the glass is rendered over (`None`: the neutral flat backdrop).
        backdrop: Option<&'static str>,
    }

    const fn g(name: &'static str, state: &'static str, t: f64, dark: bool, icon: bool, text: bool) -> G {
        G { name, state, t, dark, scale: 1.0, icon, text, backdrop: None }
    }

    /// A golden over a backdrop fixture.
    const fn gb(name: &'static str, state: &'static str, t: f64, dark: bool, icon: bool, text: bool, backdrop: &'static str) -> G {
        G { name, state, t, dark, scale: 1.0, icon, text, backdrop: Some(backdrop) }
    }

    fn goldens() -> Vec<G> {
        let mut v = vec![
            g("idle_light", "idle", 0.0, false, false, false),
            g("idle_dark", "idle", 0.0, true, false, false),
            g("hover_light", "hover", 0.0, false, false, false),
            g("hover_dark", "hover", 0.0, true, false, false),
            g("tooltip_light", "tooltip", 0.0, false, false, true),
            g("tooltip_dark", "tooltip", 0.0, true, false, true),
            g("preparing_light_t500", "preparing", 500.0, false, false, false),
            g("preparing_dark_t1000", "preparing", 1000.0, true, false, false),
            g("recording_tooltip_light", "recording-tooltip", 0.0, false, false, true),
            g("unavailable_light_t600", "unavailable", 600.0, false, false, false),
            g("unavailable_dark_t1000", "unavailable", 1000.0, true, false, false),
            g("cancel_light_t140", "cancel", 140.0, false, false, false),
            g("cancel_light_t600", "cancel", 600.0, false, false, false),
            g("cancel_dark_t600", "cancel", 600.0, true, false, false),
            g("cancel_hot_light_t600", "cancel-hot", 600.0, false, false, false),
            g("toast_error_light_t140", "error", 140.0, false, false, true),
            g("toast_error_light_t800", "error", 800.0, false, false, true),
            g("toast_error_dark_t800", "error", 800.0, true, false, true),
            g("toast_error_noretry_light_t800", "error-noretry", 800.0, false, false, true),
            g("toast_error_long_light_t800", "error-long", 800.0, false, false, true),
            g("toast_copied_light_t800", "copied", 800.0, false, false, true),
            g("toast_copied_dark_t800", "copied", 800.0, true, false, true),
            g("recording_icon_light_t1500", "recording", 1500.0, false, true, false),
            g("recording_icon_dark_t1500", "recording", 1500.0, true, true, false),
            g("recording_icon_light_t400", "recording", 400.0, false, true, false),
            g("thinking_icon_dark_t400", "thinking", 400.0, true, true, false),
            g("cancel_icon_light_t600", "cancel", 600.0, false, true, false),
        ];
        for (suffix, dark) in [("light", false), ("dark", true)] {
            for t in [0.0, 260.0, 560.0, 700.0, 1500.0] {
                let name: &'static str = Box::leak(format!("recording_{suffix}_t{}", t as i64).into_boxed_str());
                v.push(g(name, "recording", t, dark, false, false));
            }
            for t in [0.0, 400.0, 800.0] {
                let name: &'static str = Box::leak(format!("thinking_{suffix}_t{}", t as i64).into_boxed_str());
                v.push(g(name, "thinking", t, dark, false, false));
            }
        }
        // over the backdrop fixtures (white, black, a colour gradient, busy text), light and dark
        let leak = |s: String| -> &'static str { Box::leak(s.into_boxed_str()) };
        for bd in ["white", "black", "gradient", "busy-text"] {
            for (suffix, dark) in [("light", false), ("dark", true)] {
                v.push(gb(leak(format!("over_{bd}_idle_{suffix}")), "idle", 0.0, dark, false, false, bd));
                v.push(gb(leak(format!("over_{bd}_recording_{suffix}")), "recording", 1500.0, dark, true, false, bd));
            }
        }
        for bd in ["gradient", "busy-text"] {
            for (suffix, dark) in [("light", false), ("dark", true)] {
                v.push(gb(leak(format!("over_{bd}_thinking_{suffix}")), "thinking", 800.0, dark, true, false, bd));
                v.push(gb(leak(format!("over_{bd}_cancel_{suffix}")), "cancel", 600.0, dark, true, false, bd));
                v.push(gb(leak(format!("over_{bd}_hover_{suffix}")), "hover", 0.0, dark, false, false, bd));
                v.push(gb(leak(format!("over_{bd}_tooltip_{suffix}")), "recording-tooltip", 0.0, dark, false, true, bd));
                v.push(gb(leak(format!("over_{bd}_toast_error_{suffix}")), "error", 800.0, dark, false, true, bd));
            }
        }
        v
    }

    fn diff_stats(a: &Pixmap, b: &Pixmap) -> (usize, u8) {
        let mut count = 0;
        let mut max = 0u8;
        for (x, y) in a.data().chunks_exact(4).zip(b.data().chunks_exact(4)) {
            let d = (0..4).map(|i| x[i].abs_diff(y[i])).max().unwrap_or(0);
            if d > 6 {
                count += 1;
            }
            max = max.max(d);
        }
        (count, max)
    }

    #[test]
    fn goldens_match() {
        let update = std::env::var("UPDATE_GOLDENS").is_ok();
        let icon = icon();
        let mut failures = Vec::new();
        let mut wine_skip: Option<Option<String>> = None;
        let mut skipped = 0usize;
        for g in goldens() {
            let mut scene = Scene::new(g.state, g.t);
            scene.dark = g.dark;
            scene.scale = g.scale;
            scene.backdrop = g.backdrop.map(String::from);
            if g.icon {
                let Some(ic) = icon.clone() else {
                    eprintln!("skipping {} (icon fixture missing)", g.name);
                    continue;
                };
                scene.icon = Some(ic);
            }
            let pm = render_scene(&scene).expect("scene");
            // Text is drawn with the platform's own face, so those pictures are per platform.
            let folder = if g.text && cfg!(target_os = "macos") { dir().join("macos") } else { dir() };
            let path = folder.join(format!("{}.png", g.name));
            if update || !path.exists() {
                std::fs::create_dir_all(&folder).unwrap();
                pm.save_png(&path).unwrap();
                continue;
            }
            let want = Pixmap::load_png(&path).expect("golden png");
            if want.width() != pm.width() || want.height() != pm.height() {
                failures.push(format!("{}: size {}x{} != {}x{}", g.name, pm.width(), pm.height(), want.width(), want.height()));
                continue;
            }
            let (count, max) = diff_stats(&pm, &want);
            let total = (pm.width() * pm.height()) as usize;
            let allowed = if g.text { total * 3 / 100 } else { total / 500 };
            if count > allowed || (!g.text && max > 96) {
                // GDI text goldens are rendered with Segoe UI on Windows. Under Wine without that font
                // DrawTextW substitutes another face, so only those cases are skipped there (with the
                // reason); every non-text golden is still asserted, and on Windows nothing is skipped.
                if g.text
                    && let Some(reason) = wine_skip.get_or_insert_with(wine_reason) {
                        println!("SKIPPED (Wine: {reason}) golden {}: {count} px differ (max {max}, allowed {allowed})", g.name);
                        skipped += 1;
                        continue;
                    }
                failures.push(format!("{}: {count} px differ (max {max}, allowed {allowed})", g.name));
            }
        }
        if skipped > 0 {
            println!("goldens_match: {skipped} GDI-text golden(s) SKIPPED under Wine; all others asserted");
        }
        assert!(failures.is_empty(), "golden mismatches:\n{}", failures.join("\n"));
    }

    #[test]
    fn synthetic_level_is_deterministic_and_speechlike() {
        assert_eq!(synthetic_level(1234.0), synthetic_level(1234.0));
        let vals: Vec<f32> = (0..100).map(|i| synthetic_level(i as f64 * 80.0)).collect();
        assert!(vals.iter().all(|v| (0.0..=1.0).contains(v)));
        assert!(vals.iter().cloned().fold(0.0, f32::max) > 0.7);
        assert!(vals.contains(&0.0), "pauses are exactly silent");
    }

    /// Contact sheets of the expand (260..560 ms after the start, every 20 ms) and of the stop shrink
    /// (0..300 ms after the stop, every 20 ms), over the gradient and busy-text backdrops, light and
    /// dark, at 2x: what the user sees (the window composited over the fixture). Written only when
    /// `OPENTALK_SHOT_DIR` is set, e.g.
    /// `OPENTALK_SHOT_DIR=docs/screenshots/smooth-anim cargo test --bin opentalk transition_contact_sheets`.
    /// Also checks, with or without the directory, that the glass never pops: the picture moves by a
    /// smooth amount from frame to frame.
    #[test]
    fn transition_contact_sheets() {
        const CROP: (u32, u32, u32, u32) = (120, 80, 296, 160); // device px at 2x: x, y, w, h
        let out = std::env::var_os("OPENTALK_SHOT_DIR").map(PathBuf::from);
        let steps: Vec<(&str, f64)> = (0..=15).map(|i| ("recording", 260.0 + 20.0 * i as f64)).chain((0..=15).map(|i| ("thinking", 20.0 * i as f64))).collect();
        for dark in [false, true] {
            for bd in ["gradient", "busy-text"] {
                let mut frames: Vec<Pixmap> = Vec::new();
                for (state, t) in &steps {
                    let mut sc = Scene::new(state, *t);
                    sc.dark = dark;
                    sc.scale = 2.0;
                    sc.backdrop = Some(bd.to_string());
                    let pm = render_scene(&sc).expect("scene");
                    frames.push(composite_scene(&sc, &pm).expect("composite"));
                }
                // no popping: the mean change between neighbouring frames of one run has no outlier
                for run in frames.chunks(16) {
                    let diffs: Vec<f64> = run
                        .windows(2)
                        .map(|w| {
                            let (a, b) = (w[0].data(), w[1].data());
                            let mut sum = 0u64;
                            for y in CROP.1..CROP.1 + CROP.3 {
                                for x in CROP.0..CROP.0 + CROP.2 {
                                    let i = ((y * w[0].width() + x) * 4) as usize;
                                    sum += (0..3).map(|c| a[i + c].abs_diff(b[i + c]) as u64).sum::<u64>();
                                }
                            }
                            sum as f64 / (CROP.2 * CROP.3) as f64
                        })
                        .collect();
                    let mut sorted = diffs.clone();
                    sorted.sort_by(|a, b| a.total_cmp(b));
                    let peak = sorted[sorted.len() - 1];
                    println!("{} {bd}: frame-to-frame change, mean per px: {}", if dark { "dark" } else { "light" }, diffs.iter().map(|d| format!("{d:.2}")).collect::<Vec<_>>().join(" "));
                    // the house curve is front-loaded, so the biggest steps are the early ones; they must still
                    // be a smooth ramp: no frame changes by more than 4x its two neighbours' mean
                    for i in 1..diffs.len().saturating_sub(1) {
                        let nb = (diffs[i - 1] + diffs[i + 1]) * 0.5;
                        assert!(diffs[i] <= 4.0 * nb + 1.0, "{bd}: frame {i} pops ({:.2} vs neighbours {:.2}, peak {peak:.2})", diffs[i], nb);
                    }
                }
                if let Some(dir) = &out {
                    let (cw, ch, cols) = (CROP.2, CROP.3 + 6, 4u32);
                    let rows = (steps.len() as u32).div_ceil(cols);
                    let mut sheet = Pixmap::new(cw * cols, ch * rows).expect("sheet");
                    sheet.fill(tiny_skia::Color::from_rgba8(24, 24, 28, 255));
                    for (n, f) in frames.iter().enumerate() {
                        let (col, row) = (n as u32 % cols, n as u32 / cols);
                        let (ox, oy) = (col * cw, row * ch);
                        let dst = sheet.data_mut();
                        let sw = cw * cols;
                        for y in 0..CROP.3 {
                            for x in 0..CROP.2 {
                                let si = (((CROP.1 + y) * f.width() + CROP.0 + x) * 4) as usize;
                                let di = (((oy + y) * sw + ox + x) * 4) as usize;
                                dst[di..di + 4].copy_from_slice(&f.data()[si..si + 4]);
                            }
                        }
                        // progress bar of the run (expand: white, shrink: orange)
                        let frac = (n % 16) as f32 / 15.0;
                        let (r, g, b) = if n < 16 { (255, 255, 255) } else { (255, 140, 0) };
                        for y in CROP.3 + 1..CROP.3 + 4 {
                            for x in 0..(CROP.2 as f32 * frac) as u32 {
                                let di = (((oy + y) * sw + ox + x) * 4) as usize;
                                dst[di..di + 4].copy_from_slice(&[r, g, b, 255]);
                            }
                        }
                    }
                    std::fs::create_dir_all(dir).unwrap();
                    sheet.save_png(dir.join(format!("transition_{}_{}.png", if dark { "dark" } else { "light" }, bd))).unwrap();
                }
            }
        }
    }

    /// Contact sheets of the waveform answering to a voice, frame by frame: 600 ms of room noise, a
    /// phrase of seven syllables (onset, dips, a quiet one), a half-second pause, a second phrase,
    /// then silence. The audio runs through the real meter and the real envelope / delay line with
    /// the packet clock and the 60 Hz frame clock unrelated; every third frame (50 ms, from 250 ms to 4.75 s) is one tile,
    /// left to right and top to bottom, with a gauge over it: the display level the meter published
    /// (white) and the peak since the previous frame (orange). Written only when `OPENTALK_SHOT_DIR`
    /// is set, e.g. `OPENTALK_SHOT_DIR=docs/screenshots/waveform cargo test --bin opentalk waveform_contact_sheets`.
    /// Always checks that the room before the voice and the silence after it are exactly flat and
    /// that the lane follows the voice.
    #[test]
    fn waveform_contact_sheets() {
        use crate::daemon::audio::meter::Meter;
        const CROP: (u32, u32, u32, u32) = (190, 138, 208, 84); // device px at 2x: x, y, w, h
        let out = std::env::var_os("OPENTALK_SHOT_DIR").map(PathBuf::from);
        let mut seed = 0x1357_9BDFu64;
        let mut noise = |db: f32, ms: usize| -> Vec<i16> {
            let a = 10f32.powf(db / 20.0) * 3f32.sqrt() * 32768.0;
            (0..ms * 16)
                .map(|_| {
                    seed ^= seed << 13;
                    seed ^= seed >> 7;
                    seed ^= seed << 17;
                    ((((seed >> 11) as f64 / (1u64 << 53) as f64) as f32 * 2.0 - 1.0) * a) as i16
                })
                .collect()
        };
        let syllable = |db: f32, ms: usize| -> Vec<i16> {
            let a = 10f32.powf(db / 20.0) * 2f32.sqrt() * 32768.0;
            (0..ms * 16)
                .map(|n| {
                    // a quick onset and a softer tail, like a spoken syllable
                    let x = n as f32 / (ms * 16) as f32;
                    let env = (x * 12.0).min(1.0) * (1.0 - x).powf(0.5);
                    (a * env * (n as f32 * 2.0 * std::f32::consts::PI * 170.0 / 16_000.0).sin()) as i16
                })
                .collect()
        };
        let mut pcm = noise(-62.0, 600);
        let phrase1 = [(-22.0, 180), (-25.0, 140), (-20.0, 220), (-31.0, 130), (-24.0, 170), (-21.0, 200), (-27.0, 150)];
        for (k, &(db, ms)) in phrase1.iter().enumerate() {
            pcm.extend(syllable(db, ms));
            pcm.extend(noise(-62.0, if k == 2 { 140 } else { 60 }));
        }
        pcm.extend(noise(-62.0, 500));
        for &(db, ms) in &[(-23.0, 200), (-26.0, 160), (-21.0, 260)] {
            pcm.extend(syllable(db, ms));
            pcm.extend(noise(-62.0, 70));
        }
        pcm.extend(noise(-62.0, 2200));

        for dark in [false, true] {
            let mut st = RenderState::new(Palette::get(dark), 2.0, PanelPosition::BottomRight);
            st.set_mode(PillMode::Recording, -PREROLL_MS);
            st.settle();
            let png = Pixmap::load_png(backdrop_path("gradient")).expect("backdrop fixture");
            st.set_backdrop(fixture_backdrop(&st, &png));
            let mut meter = Meter::new();
            let (mut level, mut peak) = (0.0f32, 0.0f32);
            let mut tiles: Vec<(Pixmap, f32, f32)> = Vec::new();
            let total_ms = pcm.len() as f64 / 16.0;
            let (mut next_frame, mut frame_no) = (3.0, 0u32);
            let mut flat_before = true;
            let mut peak_h = 0.0f32;
            let mut end_flat = false;
            for (k, packet) in pcm.chunks(160).enumerate() {
                let delivered = (k + 1) as f64 * 10.0;
                while next_frame < delivered && next_frame < total_ms {
                    st.tick(next_frame, level, peak);
                    if frame_no % 3 == 0 && (250.0..=4750.0).contains(&next_frame) {
                        let win = render_frame(&st, next_frame).expect("frame");
                        tiles.push((composite_over_fixture(&st, &win, &png).expect("composite"), level, peak));
                    }
                    let hs = st.waveform().heights(next_frame);
                    let rippling = |hs: &[f32]| hs.iter().all(|&h| h <= 4.0 + crate::daemon::pill::anim::IDLE_PX + 1e-3);
                    if next_frame < 590.0 {
                        flat_before &= rippling(&hs);
                    }
                    peak_h = peak_h.max(hs.iter().cloned().fold(0.0, f32::max));
                    end_flat = rippling(&hs);
                    peak = 0.0;
                    next_frame += FRAME_MS;
                    frame_no += 1;
                }
                meter.push(packet, |h| {
                    level = h.level;
                    peak = peak.max(h.level);
                });
            }
            assert!(flat_before, "the room before the voice draws only the idle ripple");
            assert!(peak_h > 16.0, "the voice reaches near full height, got {peak_h}");
            assert!(end_flat, "the silence after the voice is back to the idle ripple");
            if let Some(dir) = &out {
                let (cw, ch, cols) = (CROP.2, CROP.3 + 10, 6u32);
                let rows = (tiles.len() as u32).div_ceil(cols);
                let mut sheet = Pixmap::new(cw * cols, ch * rows).expect("sheet");
                sheet.fill(tiny_skia::Color::from_rgba8(24, 24, 28, 255));
                let sw = cw * cols;
                for (n, (f, lvl, pk)) in tiles.iter().enumerate() {
                    let (col, row) = (n as u32 % cols, n as u32 / cols);
                    let (ox, oy) = (col * cw, row * ch);
                    let dst = sheet.data_mut();
                    for y in 0..CROP.3 {
                        for x in 0..CROP.2 {
                            let si = (((CROP.1 + y) * f.width() + CROP.0 + x) * 4) as usize;
                            let di = (((oy + y) * sw + ox + x) * 4) as usize;
                            dst[di..di + 4].copy_from_slice(&f.data()[si..si + 4]);
                        }
                    }
                    // gauges: the level the meter published (white), the peak since the last frame (orange)
                    for (yy, v, rgb) in [(CROP.3 + 1, *lvl, [255u8, 255, 255]), (CROP.3 + 5, *pk, [255, 140, 0])] {
                        for y in yy..yy + 3 {
                            for x in 0..(CROP.2 as f32 * v.clamp(0.0, 1.0)) as u32 {
                                let di = (((oy + y) * sw + ox + x) * 4) as usize;
                                dst[di..di + 4].copy_from_slice(&[rgb[0], rgb[1], rgb[2], 255]);
                            }
                        }
                    }
                }
                std::fs::create_dir_all(dir).unwrap();
                sheet.save_png(dir.join(format!("waveform_{}.png", if dark { "dark" } else { "light" }))).unwrap();
            }
        }
    }

    #[test]
    fn rewrite_toasts_render_with_their_text_and_no_retry() {
        for (state, title) in [("rewrite-nothing", "Nothing to rewrite"), ("rewrite-failed", "Rewrite timed out"), ("rewrite-nokey", "Add an AI key to rewrite")] {
            for dark in [false, true] {
                let mut scene = Scene::new(state, 800.0);
                scene.dark = dark;
                let (st, _) = build(&scene).expect(state);
                let toast = st.toast().expect("toast");
                assert_eq!((toast.kind, toast.label.as_str()), (ToastKind::Error, title));
                assert!(!toast.retry, "informational: no Retry");
                assert!(render_scene(&scene).is_ok());
            }
        }
    }

    #[test]
    fn a_label_too_wide_for_the_window_is_cut_with_an_ellipsis() {
        let scene = Scene::new("error-long", 800.0);
        let (st, _) = build(&scene).unwrap();
        let toast = st.toast().unwrap();
        assert!(toast.label.ends_with('\u{2026}') && toast.label.starts_with("Couldn't paste"), "{}", toast.label);
        assert!(toast.width <= super::super::model::win_w(st.position) - 2.0 * super::super::model::TOAST_MARGIN + 0.01);
    }

    #[test]
    fn unknown_state_is_an_error() {
        assert!(render_scene(&Scene::new("nope", 0.0)).is_err());
    }
}

/// Generator for the backdrop fixtures (`tests/fixtures/pill_backdrops/*.png`). They are committed;
/// run `cargo test gen_pill_backdrops -- --ignored` only to regenerate them.
#[cfg(test)]
mod fixtures {
    use super::*;
    use crate::daemon::pill::raster::{Canvas, Rect, sd_round_box};
    use crate::daemon::pill::text::{self, Font};
    use crate::daemon::pill::theme::Rgba;

    const W: u32 = 640;
    const H: u32 = 360;

    fn lerp3(a: [f32; 3], b: [f32; 3], t: f32) -> [f32; 3] {
        [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t]
    }

    fn fill(rgb: [u8; 3]) -> Pixmap {
        let mut pm = Pixmap::new(W, H).unwrap();
        for p in pm.data_mut().chunks_exact_mut(4) {
            p.copy_from_slice(&[rgb[0], rgb[1], rgb[2], 255]);
        }
        pm
    }

    /// Violet -> pink -> cyan -> amber left to right, dark navy at the top, soft light and dark blobs.
    fn gradient() -> Pixmap {
        let stops: [[f32; 3]; 4] = [[124.0, 58.0, 237.0], [236.0, 72.0, 153.0], [6.0, 182.0, 212.0], [245.0, 158.0, 11.0]];
        let navy = [15.0, 23.0, 42.0];
        let mut pm = Pixmap::new(W, H).unwrap();
        for y in 0..H {
            for x in 0..W {
                let u = x as f32 / (W - 1) as f32 * 3.0;
                let i = (u.floor() as usize).min(2);
                let mut c = lerp3(stops[i], stops[i + 1], u - i as f32);
                let v = y as f32 / (H - 1) as f32;
                c = lerp3(navy, c, (v * 1.6).min(1.0).powf(0.8));
                let blob = |cx: f32, cy: f32, r: f32| (1.0 - ((x as f32 - cx).hypot(y as f32 - cy) / r)).clamp(0.0, 1.0).powi(2);
                c = lerp3(c, [255.0, 255.0, 255.0], 0.6 * blob(440.0, 205.0, 150.0));
                c = lerp3(c, [10.0, 12.0, 24.0], 0.55 * blob(585.0, 300.0, 110.0));
                let i = ((y * W + x) * 4) as usize;
                pm.data_mut()[i..i + 4].copy_from_slice(&[c[0] as u8, c[1] as u8, c[2] as u8, 255]);
            }
        }
        pm
    }

    /// A document-like page: dense text in three sizes, inverted bands, colour blocks, a bar chart and
    /// a checkerboard - the worst case for text on glass.
    fn busy_text() -> Pixmap {
        let mut pm = fill([244, 245, 247]);
        let mut cv = Canvas::new(&mut pm, 1.0);
        let line = "The quick brown fox jumps over the lazy dog 0123456789 - pack my box with five dozen liquor jugs. ";
        let ink = Rgba::hex(0x111827);
        let paper = Rgba::hex(0xf4f5f7);
        let mut y = 4.0;
        let mut row = 0;
        while y < H as f32 - 8.0 {
            let (px, lh) = match row % 3 {
                0 => (11.0, 15.0),
                1 => (13.0, 18.0),
                _ => (16.0, 22.0),
            };
            let inverted = row % 5 == 4;
            if inverted {
                cv.fill_sdf(Rect::new(0.0, y - 1.0, W as f32, y + lh), Rgba::hex(0x172554), 1.0, |_, _| -1.0);
            }
            let text_line: String = line.repeat(3).chars().skip((row * 7) % 40).collect();
            if let Some(m) = text::mask(&text_line, Font::new(px, 1.0, if row % 4 == 0 { 700 } else { 400 })) {
                text::draw(&mut cv, &m, 4.0 - (row % 7) as f32 * 3.0, y, if inverted { paper } else { ink }, 1.0);
            }
            y += lh;
            row += 1;
        }
        // colour blocks and a bar chart around the dock corner
        for (i, c) in [0xdc2626u32, 0x16a34a, 0x2563eb, 0xf59e0b, 0x7c3aed].into_iter().enumerate() {
            let h = 60.0 + 34.0 * ((i * 37) % 5) as f32;
            let r = Rect::from_xywh(420.0 + i as f32 * 42.0, 330.0 - h, 30.0, h);
            cv.fill_sdf(r.inflate(1.0), Rgba::hex(c), 1.0, |x, y| sd_round_box(x, y, r.cx(), r.cy(), r.w() * 0.5, r.h() * 0.5, 3.0));
        }
        for cy in 0..8 {
            for cx in 0..8 {
                if (cx + cy) % 2 == 0 {
                    let r = Rect::from_xywh(440.0 + cx as f32 * 8.0, 170.0 + cy as f32 * 8.0, 8.0, 8.0);
                    cv.fill_sdf(r.inflate(0.5), Rgba::hex(0x000000), 1.0, |_, _| -1.0);
                }
            }
        }
        pm
    }

    #[test]
    #[ignore]
    fn gen_pill_backdrops() {
        let dir = backdrop_dir();
        std::fs::create_dir_all(&dir).unwrap();
        for (name, pm) in [("white", fill([255, 255, 255])), ("black", fill([0, 0, 0])), ("gradient", gradient()), ("busy-text", busy_text())] {
            pm.save_png(dir.join(format!("{name}.png"))).unwrap();
        }
    }
}
