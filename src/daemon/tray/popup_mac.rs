//! The AppKit window of the tray popup.

use super::page::{Route, TestResult};
use super::popup::Content;
use crate::core::config::Config;
use crate::core::ipc::WM_OT_INTERNAL_BASE;

pub const WM_TRAY_POPUP_CMD: u32 = WM_OT_INTERNAL_BASE + 0x40;
pub const WM_TRAY_POPUP_ACT: u32 = WM_OT_INTERNAL_BASE + 0x41;

/// Everything `open` needs, gathered by the daemon when the tray icon is activated.
pub struct Request {
    pub owner: isize,
    pub content: Content,
    /// Full text of the recent dictations, for "click to copy".
    pub texts: Vec<String>,
    pub icon_id: u32,
    pub keyboard: bool,
    pub dark: bool,
    /// What to show first: `Home` is the menu, anything else a page.
    pub route: Route,
}

pub fn is_open() -> bool {
    false
}
pub fn set_capture_hooks(_begin: fn(), _end: fn(), _rearm: fn()) {}
pub fn activate(_req: Request) {}
pub fn open_route(_req: Request) {}
pub fn navigate(_route: Route) {}
pub fn refresh(_content: Content, _texts: Vec<String>) {}
pub fn set_config(_cfg: Config) {}
pub fn deliver_test(_result: TestResult) {}
pub fn capture_update(_text: String) {}
pub fn capture_done(_accel: String) {}
pub fn toast(_text: &str) -> bool {
    false
}
pub fn close() {}
