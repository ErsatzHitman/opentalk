//! The menu bar item (NSStatusItem).
use super::{Activation, popup_win};
pub struct Tray;
impl Tray {
    pub fn create(_hwnd: isize, _callback_msg: u32) -> Result<Tray, String> { Ok(Tray) }
    pub fn activation(&self, lparam: isize) -> Option<Activation> { Some(Activation { keyboard: lparam == 1 }) }
    pub fn readd(&mut self) {}
    pub fn remove(&mut self) { popup_win::close(); }
}
