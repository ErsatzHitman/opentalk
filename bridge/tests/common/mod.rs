//! An X server of its own for each test, and the few commands the tests send.
#![allow(dead_code)]
use std::io::{BufRead, BufReader};
use std::process::{Child, Command, Stdio};

/// Killed with the test, however it ends.
pub struct Running(pub Child);
impl Drop for Running {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

/// Xvfb, and the display it has chosen.
pub fn server() -> (Running, String) {
    let server = Command::new("Xvfb").args(["-displayfd", "1"]).stdout(Stdio::piped()).stderr(Stdio::null()).spawn();
    let mut server = Running(server.expect("this test needs Xvfb"));
    let mut number = String::new();
    BufReader::new(server.0.stdout.take().unwrap()).read_line(&mut number).unwrap();
    (server, format!(":{}", number.trim()))
}

/// This test program again, with `name` set to `value`, on that display.
pub fn again(name: &str, value: &str, display: &str) -> Command {
    let mut c = Command::new(std::env::current_exe().unwrap());
    c.env(name, value).env("DISPLAY", display).env_remove("WAYLAND_DISPLAY");
    // So GLib starts a bus that ends with this server, at which it sends SIGTERM.
    c.env_remove("DBUS_SESSION_BUS_ADDRESS");
    c
}

pub fn submit(batch: &[u8]) {
    assert_eq!(unsafe { runebridge::rb_submit(batch.as_ptr(), batch.len()) }, 0);
}

pub fn text(b: &mut Vec<u8>, t: &str) {
    b.extend((t.len() as u32).to_le_bytes());
    b.extend(t.as_bytes())
}

pub fn floats(b: &mut Vec<u8>, v: &[f32]) {
    v.iter().for_each(|v| b.extend(v.to_le_bytes()))
}

/// The command `open`, in the middle of the screen. `kind` 0 window, 1 overlay.
pub fn open(win: u32, kind: u8, title: &str, size: (f32, f32), flags: u32) -> Vec<u8> {
    let mut b = vec![1];
    b.extend(win.to_le_bytes());
    b.push(kind);
    text(&mut b, title);
    floats(&mut b, &[size.0, size.1, 0.0, 0.0]);
    b.extend(flags.to_le_bytes());
    b.push(3);
    b.extend([0; 17]);
    b
}

/// Runs the UI on this thread and gives what `rb_run` gave.
pub fn run() -> i32 {
    let mut o = runebridge::rb_abi_version().to_le_bytes().to_vec();
    o.extend([0; 3]);
    for name in ["com.example.test", "Test", "", ""] {
        text(&mut o, name)
    }
    o.extend([0; 4]);
    unsafe { runebridge::rb_run(o.as_ptr(), o.len()) }
}

/// The next event, or nothing after this time or when the UI has ended.
pub fn next(ms: i64) -> Option<Vec<u8>> {
    let mut event = vec![0; 65536];
    let n = unsafe { runebridge::rb_next_event(event.as_mut_ptr(), event.len(), ms) };
    event.truncate(usize::try_from(n).ok()?);
    (n > 0).then_some(event)
}
