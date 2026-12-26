//! `flock` on a file next to the history, shared with the other OpenTalk process.
use std::fs::File;
use std::os::fd::AsRawFd;
use std::time::{Duration, Instant};

/// Held while `Some`; closing the descriptor releases the lock.
pub struct ProcessLock(#[allow(dead_code)] Option<File>);

impl ProcessLock {
    /// Wait up to 2 s for the lock; an empty guard on timeout or failure.
    pub fn acquire() -> ProcessLock {
        let path = crate::core::paths::app_dir().join("history.lock");
        let Ok(f) = File::options().create(true).truncate(false).write(true).open(path) else { return ProcessLock(None) };
        let until = Instant::now() + Duration::from_secs(2);
        loop {
            // SAFETY: flock on a descriptor `f` owns for the whole call.
            if unsafe { libc::flock(f.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0 {
                return ProcessLock(Some(f));
            }
            if std::io::Error::last_os_error().raw_os_error() != Some(libc::EWOULDBLOCK) || Instant::now() >= until {
                return ProcessLock(None);
            }
            std::thread::sleep(Duration::from_millis(5));
        }
    }
}
