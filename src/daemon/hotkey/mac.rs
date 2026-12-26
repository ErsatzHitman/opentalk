//! macOS shell of the hotkey matcher.
pub fn key_is_down(_vk: u32) -> bool { false }
pub fn post_message(_hwnd: isize, _msg: u32, _wparam: usize, _lparam: isize) {}
pub fn hook_thread_main(ready: std::sync::mpsc::Sender<Result<(), String>>) { let _ = ready.send(Err("stub".into())); }
pub fn quit_hook_thread() {}
