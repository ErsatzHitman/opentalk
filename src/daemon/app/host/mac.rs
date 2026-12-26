//! macOS shell of the host.
pub fn post(_hwnd: isize, _msg: u32, _wparam: usize) {}
pub fn set_timer(_hwnd: isize, _id: usize, _ms: u32) {}
pub fn kill_timer(_hwnd: isize, _id: usize) {}
pub fn quit_loop() {}
pub fn init_process() {}
pub fn create_window() -> Result<isize, String> { Ok(1) }
pub fn destroy_window(_hwnd: isize) {}
pub fn run_loop() {}
pub fn dispatch_system(_msg: u32, _wparam: usize, _lparam: isize) -> Option<bool> { None }
