//! Mute the default output device (CoreAudio).
use super::Backend;
pub struct Device;
pub fn init_thread() {}
impl Backend for Device {
    fn default_render(&mut self) -> Option<String> { None }
    fn muted(&mut self, _id: &str) -> Option<bool> { None }
    fn set_muted(&mut self, _id: &str, _muted: bool) -> bool { false }
    fn marker_write(&mut self, id: &str) { super::marker_write(id); }
    fn marker_read(&mut self) -> Option<String> { super::marker_read() }
    fn marker_clear(&mut self) { super::marker_clear(); }
}
