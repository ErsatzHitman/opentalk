//! System tray icon (Shell_NotifyIconW) and the popup it opens. On macOS: the menu bar item and the
//! same popup under it (`icon_mac`, `popup_mac`).
//!
//! Activating the icon (left click, right click, keyboard Enter / Space, also from the hidden
//! overflow area) opens a small flat popup near the tray instead of a classic menu: see [`popup`]
//! (model, layout, placement), `popup_draw` (software rendering) and `popup_win` (the window). The
//! icon asks for `NOTIFYICON_VERSION_4` so it receives `NIN_SELECT` / `NIN_KEYSELECT`; on a shell
//! that refuses, the plain `WM_LBUTTONUP` / `WM_RBUTTONUP` messages are used instead.
//!
//! The icon (OpenWhispr logo: ring + three bars) is drawn at runtime at the system small-icon size,
//! white on a dark taskbar and black on a light one, so no resource file is needed. The window proc
//! of the owner must forward `callback_msg` to [`Tray::activation`] and the registered `TaskbarCreated`
//! message (see [`taskbar_created_message`]) to [`Tray::readd`], and [`WM_TRAY_POPUP_CMD`] to
//! [`command_from_popup`].
pub mod page;
mod popup;
mod popup_draw;
#[cfg_attr(target_os = "macos", path = "tray/popup_mac.rs")]
mod popup_win;

#[cfg(windows)]
#[path = "tray/icon_win.rs"]
mod icon;
#[cfg(target_os = "macos")]
#[path = "tray/icon_mac.rs"]
mod icon;

pub use icon::*;

pub use popup_draw::cli_render as cli_render_popup;
#[cfg(target_os = "macos")]
pub use popup_win::run_demo as cli_popup_demo;
pub use popup_win::{WM_TRAY_POPUP_ACT, WM_TRAY_POPUP_CMD};

use tiny_skia::{LineCap, Paint, PathBuilder, Pixmap, Stroke, Transform};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TrayCmd {
    ToggleListening,
    ToggleFloatingIcon,
    OpenSettings,
    OpenHistory,
    OpenDictionary,
    RetryLast,
    Quit,
}

/// What the popup needs to know about the daemon when the icon is activated.
#[derive(Clone, Debug, Default)]
pub struct TrayState {
    pub listening: bool,
    pub transcribing: bool,
    pub floating_icon_visible: bool,
    pub can_retry: bool,
    /// The dictation hotkey as the pill shows it, e.g. "Ctrl + Win".
    pub hotkey: String,
    /// The app theme resolved to dark / light.
    pub dark: bool,
    /// Full text of the newest dictations (empty when history is off).
    pub recent: Vec<String>,
}

impl TrayState {
    fn content(&self) -> popup::Content {
        use popup::Phase;
        popup::Content {
            phase: if self.transcribing {
                Phase::Transcribing
            } else if self.listening {
                Phase::Recording
            } else {
                Phase::Ready
            },
            floating_pill_visible: self.floating_icon_visible,
            can_retry: self.can_retry,
            hotkey: self.hotkey.clone(),
            recent: self.recent.iter().map(|t| popup::preview_line(t)).filter(|t| !t.is_empty()).take(popup::MAX_RECENT).collect(),
            #[cfg(target_os = "macos")]
            needs_setup: page::settings::setup::needed(),
        }
    }
}

/// A tray event that opens (or closes) the popup.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Activation {
    /// Triggered from the keyboard: the popup starts with its first row focused.
    pub keyboard: bool,
}

const TOOLTIP: &str = "OpenTalk - Voice Dictation";
const ICON_ID: u32 = 1;
/// Toggle the popup for an activation: open it near the tray, or close it if it is open. `owner` is
/// the daemon window the chosen row is posted back to.
pub fn activate(owner: isize, act: Activation, state: &TrayState) {
    popup_win::activate(popup_win::Request {
        owner,
        content: state.content(),
        texts: state.recent.clone(),
        icon_id: ICON_ID,
        keyboard: act.keyboard,
        dark: state.dark,
        route: page::Route::Home,
    });
}

/// Show `route` in the popup now, without toggling: navigate an open popup there, or open one.
/// `Route::Home` shows the menu. This is the entry for `--settings <page>`, a second launch, the
/// first-run Speech-to-Text page and the pill's "Open OpenTalk". `keyboard` starts with the first
/// row focused.
pub fn open_route(owner: isize, route: page::Route, keyboard: bool, state: &TrayState) {
    popup_win::open_route(popup_win::Request {
        owner,
        content: state.content(),
        texts: state.recent.clone(),
        icon_id: ICON_ID,
        keyboard,
        dark: state.dark,
        route,
    });
}

/// A provider test finished (any thread). Dropped when the popup is closed.
pub fn popup_test_done(result: page::TestResult) {
    popup_win::deliver_test(result);
}

/// Register `hotkey::begin_capture` / `end_capture` / `capture_rearm`; the popup calls them when
/// a hotkey field starts, ends or restarts capturing (and on close, so a capture can never outlive
/// the popup).
pub fn set_hotkey_capture_hooks(begin: fn(), end: fn(), rearm: fn()) {
    popup_win::set_capture_hooks(begin, end, rearm);
}

/// Is the popup open right now?
pub fn popup_is_open() -> bool {
    popup_win::is_open()
}

/// Close the popup if it is open; returns whether it was. Main thread.
#[cfg(target_os = "macos")]
pub fn close_popup() -> bool {
    let open = popup_win::is_open();
    popup_win::close();
    open
}

/// Show `state` in the open popup (no-op when it is closed).
pub fn refresh_popup(state: &TrayState) {
    popup_win::refresh(state.content(), state.recent.clone());
}

// ---------------------------------------------------------------------------------------------
// Host bridge. The daemon host talks to the popup only through these functions and the page
// mailbox (drained on [`WM_TRAY_POPUP_ACT`]).
// ---------------------------------------------------------------------------------------------

static LATEST_CONFIG: std::sync::Mutex<Option<crate::core::config::Config>> = std::sync::Mutex::new(None);

/// The daemon's applied config, pushed by the host before the popup opens and after every apply.
/// A page's `Cx::cfg` working copy starts from it, and an open page is handed the new copy at once
/// (its theme follows, a rejected hotkey snaps back).
pub fn sync_config(cfg: &crate::core::config::Config) {
    *LATEST_CONFIG.lock().unwrap_or_else(|e| e.into_inner()) = Some(cfg.clone());
    if popup_is_open() {
        popup_win::set_config(cfg.clone());
    }
}

/// The last config passed to [`sync_config`] (`None` before the host pushed one).
pub fn latest_config() -> Option<crate::core::config::Config> {
    LATEST_CONFIG.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

/// Hotkey capture progress for the focused hotkey field (from the daemon's keyboard hook), on the
/// UI thread. A finished or cancelled capture ends the hook's capture mode unless the page starts
/// a new one (a rejected combination).
pub fn popup_capture(msg: crate::daemon::hotkey::CaptureMsg) {
    use crate::daemon::hotkey::CaptureMsg;
    match msg {
        CaptureMsg::Update(text) => popup_win::capture_update(text),
        CaptureMsg::Done(accel) => popup_win::capture_done(accel),
        CaptureMsg::Cancelled => popup_win::capture_done(String::new()),
    }
}

/// Show `text` in the open page's status strip (e.g. "Could not save the key"). Logged only when
/// no page is showing.
pub fn popup_toast(text: &str) {
    if !popup_win::toast(text) {
        crate::log_info!("tray popup: {text}");
    }
}

// ---------------------------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------------------------

/// Command ids carried by [`WM_TRAY_POPUP_CMD`] are the 1-based position of the command in this table.
const CMDS: [TrayCmd; 7] = [
    TrayCmd::ToggleListening,
    TrayCmd::ToggleFloatingIcon,
    TrayCmd::OpenSettings,
    TrayCmd::OpenHistory,
    TrayCmd::OpenDictionary,
    TrayCmd::RetryLast,
    TrayCmd::Quit,
];

fn cmd_id(cmd: TrayCmd) -> usize {
    CMDS.iter().position(|c| *c == cmd).map_or(0, |i| i + 1)
}

fn cmd_from_id(id: u32) -> Option<TrayCmd> {
    (id as usize).checked_sub(1).and_then(|i| CMDS.get(i).copied())
}

/// The command a [`WM_TRAY_POPUP_CMD`] message carries (`wparam`).
pub fn command_from_popup(wparam: usize) -> Option<TrayCmd> {
    cmd_from_id(wparam as u32)
}

// ---------------------------------------------------------------------------------------------
// Icon
// ---------------------------------------------------------------------------------------------

/// The OpenWhispr logo (24-unit viewBox: ring r=10, three bars, stroke 2, round caps) as straight
/// RGBA, `size` x `size`, single colour. Empty for a zero size.
pub(crate) fn render_logo(size: u32, light_glyph: bool) -> Vec<u8> {
    let Some(mut pm) = Pixmap::new(size, size) else { return Vec::new() };
    let mut paint = Paint::default();
    let c = if light_glyph { 255 } else { 0 };
    paint.set_color_rgba8(c, c, c, 255);
    paint.anti_alias = true;
    let stroke = Stroke { width: 2.0, line_cap: LineCap::Round, ..Stroke::default() };
    let ts = Transform::from_scale(size as f32 / 24.0, size as f32 / 24.0);

    if let Some(ring) = PathBuilder::from_circle(12.0, 12.0, 10.0) {
        pm.stroke_path(&ring, &paint, &stroke, ts, None);
    }
    let mut pb = PathBuilder::new();
    for (x, y0, y1) in [(8.75, 10.0, 14.0), (12.0, 8.0, 16.0), (15.25, 10.0, 14.0)] {
        pb.move_to(x, y0);
        pb.line_to(x, y1);
    }
    if let Some(bars) = pb.finish() {
        pm.stroke_path(&bars, &paint, &stroke, ts, None);
    }

    // tiny-skia stores premultiplied RGBA; icons want straight alpha.
    let mut out = Vec::with_capacity((size * size * 4) as usize);
    for p in pm.pixels() {
        let d = p.demultiply();
        out.extend_from_slice(&[d.red(), d.green(), d.blue(), d.alpha()]);
    }
    out
}

/// The page that walks through the macOS permissions (microphone and control of the Mac).
#[cfg(target_os = "macos")]
pub fn setup_route() -> page::Route {
    page::Route::Setup
}

/// A permission was granted or taken away: show that in the open popup (the setup page, or the Home
/// row that leads to it). Call on the UI thread.
#[cfg(target_os = "macos")]
pub fn permissions_changed() {
    popup_win::permissions_changed(page::settings::setup::needed());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn popup_content_follows_the_daemon_state() {
        use popup::Phase;
        let idle = TrayState { floating_icon_visible: true, hotkey: "Ctrl + Win".into(), ..TrayState::default() };
        let c = idle.content();
        assert_eq!((c.phase, c.floating_pill_visible, c.can_retry), (Phase::Ready, true, false));
        assert_eq!(c.hotkey, "Ctrl + Win");
        assert!(c.recent.is_empty());
        let rec = TrayState { listening: true, can_retry: true, ..idle.clone() };
        assert_eq!(rec.content().phase, Phase::Recording);
        assert!(rec.content().can_retry);
        // Transcribing wins over a still-set listening flag.
        let busy = TrayState { listening: true, transcribing: true, ..idle.clone() };
        assert_eq!(busy.content().phase, Phase::Transcribing);
        // Recent entries are collapsed to one line, blanks dropped, at most two kept.
        let many = TrayState { recent: vec!["  one\n two ".into(), "   ".into(), "three".into(), "four".into()], ..idle };
        assert_eq!(many.content().recent, ["one two", "three"]);
    }

    #[test]
    fn popup_commands_reach_the_daemon_window_by_id() {
        for c in CMDS {
            assert_eq!(command_from_popup(cmd_id(c)), Some(c));
        }
        assert_eq!(command_from_popup(0), None);
        assert_eq!(WM_TRAY_POPUP_CMD, crate::core::ipc::WM_OT_INTERNAL_BASE + 0x40);
    }

    #[test]
    fn command_ids_round_trip() {
        for c in CMDS {
            assert_eq!(cmd_from_id(cmd_id(c) as u32), Some(c));
        }
        assert_eq!(cmd_from_id(0), None);
        assert_eq!(cmd_from_id(99), None);
    }

    #[test]
    fn logo_is_drawn_in_requested_colour() {
        for (size, light) in [(16u32, true), (32, false), (24, true)] {
            let px = render_logo(size, light);
            assert_eq!(px.len(), (size * size * 4) as usize);
            let opaque: Vec<&[u8]> = px.chunks_exact(4).filter(|p| p[3] > 200).collect();
            assert!(opaque.len() > 10, "{size}: ring and bars drawn");
            let want = if light { 255 } else { 0 };
            assert!(opaque.iter().all(|p| p[0] == want && p[1] == want && p[2] == want));
            // The corners stay transparent (ring inside a 24-unit box).
            assert_eq!(px[3], 0);
            // The centre bar covers the middle of the icon.
            let c = size as usize / 2;
            let strongest = (c - 1..=c)
                .flat_map(|y| (c - 1..=c).map(move |x| (y, x)))
                .map(|(y, x)| px[(y * size as usize + x) * 4 + 3])
                .max()
                .unwrap();
            assert!(strongest > 150, "{size}: centre alpha {strongest}");
        }
    }

    /// Dumps the tray glyph (white on dark, 8x nearest-neighbour) for eyeballing.
    #[test]
    fn logo_preview_png() {
        let size = 32u32;
        let rgba = render_logo(size, true);
        let scale = 8u32;
        let mut pm = Pixmap::new(size * scale, size * scale).unwrap();
        pm.fill(tiny_skia::Color::from_rgba8(32, 32, 32, 255));
        for y in 0..size * scale {
            for x in 0..size * scale {
                let i = (((y / scale) * size + x / scale) * 4) as usize;
                let a = rgba[i + 3] as u32;
                let bg = 32u32;
                let v = ((rgba[i] as u32 * a + bg * (255 - a)) / 255) as u8;
                let px = tiny_skia::ColorU8::from_rgba(v, v, v, 255).premultiply();
                pm.pixels_mut()[(y * size * scale + x) as usize] = px;
            }
        }
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("target");
        let _ = std::fs::create_dir_all(&dir);
        pm.save_png(dir.join("tray_logo.png")).unwrap();
    }
}
