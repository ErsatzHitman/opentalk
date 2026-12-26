//! The real daemon on a real Mac, from start to end: ready, answering, single, and ending with its
//! teardown when it is told to quit, by us or by the system. (libtest runs no test on the main
//! thread, where AppKit has to live, so the host can only be tested from outside.)
#![cfg(target_os = "macos")]

use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

const EXE: &str = env!("CARGO_BIN_EXE_opentalk");

/// A daemon in a home of its own, which it must not leave behind however the test ends.
struct Daemon {
    child: Child,
    home: PathBuf,
}

fn command(home: &Path, args: &[&str]) -> Command {
    let mut c = Command::new(EXE);
    c.args(args).env("OPENTALK_HOME", home).stdin(Stdio::null());
    c
}

impl Daemon {
    fn start(name: &str) -> Daemon {
        let home = std::env::temp_dir().join(format!("opentalk-host-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&home).unwrap();
        let child = command(&home, &["--hidden"]).spawn().expect("start the daemon");
        let mut d = Daemon { child, home };
        let end = Instant::now() + Duration::from_secs(20);
        while !d.is_idle() {
            assert!(d.child.try_wait().unwrap().is_none(), "the daemon ended early (is OpenTalk already running?)\n{}", d.log());
            assert!(Instant::now() < end, "the daemon did not get ready\n{}", d.log());
            std::thread::sleep(Duration::from_millis(50));
        }
        d
    }

    fn is_idle(&self) -> bool {
        let out = command(&self.home, &["--bench", "phase"]).output().expect("ask for the phase");
        String::from_utf8_lossy(&out.stdout).contains("\"idle\"")
    }

    fn log(&self) -> String {
        std::fs::read_to_string(self.home.join("logs/daemon.log")).unwrap_or_default()
    }

    /// Wait for the daemon to end by itself, with success and after its whole teardown.
    fn ends_cleanly(mut self) {
        let end = Instant::now() + Duration::from_secs(10);
        let status = loop {
            if let Some(s) = self.child.try_wait().unwrap() {
                break s;
            }
            assert!(Instant::now() < end, "the daemon does not end\n{}", self.log());
            std::thread::sleep(Duration::from_millis(20));
        };
        let log = self.log();
        assert!(status.success(), "{status}\n{log}");
        assert!(log.contains("quit requested") && log.contains("exited"), "no clean teardown\n{log}");
        assert!(!log.to_lowercase().contains("panic"), "{log}");
    }
}

impl Drop for Daemon {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        let _ = std::fs::remove_dir_all(&self.home);
    }
}

#[test]
#[ignore = "desktop: runs the real app in the login session"]
fn desktop_host_starts_once_and_quits() {
    let d = Daemon::start("quit");
    let mut second = command(&d.home, &["--hidden"]).spawn().unwrap();
    assert!(second.wait().unwrap().success(), "a second launch leaves at once");
    assert!(d.is_idle(), "and does not disturb the first");
    assert!(command(&d.home, &["--bench", "quit"]).status().unwrap().success());
    d.ends_cleanly();
}

#[test]
#[ignore = "desktop: runs the real app in the login session"]
fn desktop_host_tears_down_on_a_signal() {
    for signal in ["-TERM", "-INT"] {
        let d = Daemon::start("signal");
        assert!(Command::new("/bin/kill").args([signal, &d.child.id().to_string()]).status().unwrap().success());
        d.ends_cleanly();
    }
}
