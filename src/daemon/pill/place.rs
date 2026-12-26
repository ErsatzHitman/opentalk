//! Where the pill window goes on a display.

use crate::core::config::PanelPosition;

/// Top-left of a `w x h` window (device px) inside the work area `(l, t, r, b)`: 4 px margin to the
/// bottom, and to the docked side for corner placements; centred for `BottomCenter`.
pub fn place_window(work: (i32, i32, i32, i32), win: (i32, i32), pos: PanelPosition, scale: f32) -> (i32, i32) {
    let margin = (4.0 * scale).round() as i32;
    let (l, t, r, b) = work;
    let _ = t;
    let x = match pos {
        PanelPosition::BottomRight => r - margin - win.0,
        PanelPosition::BottomLeft => l + margin,
        PanelPosition::BottomCenter => l + (r - l - win.0) / 2,
    };
    (x, b - margin - win.1)
}
