//! Named mutex shared with the other OpenTalk process.
use windows::Win32::Foundation::{CloseHandle, HANDLE, WAIT_ABANDONED, WAIT_OBJECT_0};
use windows::Win32::System::Threading::{CreateMutexW, ReleaseMutex, WaitForSingleObject};
use windows::core::HSTRING;

/// Cross-process name: the daemon appends while the settings process may rewrite the file.
const CROSS_PROCESS_MUTEX: &str = r"Local\OpenTalk.History";

/// Held while `Some`. `HANDLE` is `!Send`, which keeps acquire and release on one thread.
pub struct ProcessLock(Option<HANDLE>);

impl ProcessLock {
    /// Wait up to 2 s for the lock; an empty guard on timeout or failure.
    pub fn acquire() -> ProcessLock {
        // SAFETY: the HSTRING outlives the call; the handle is closed in `Drop`, on this same thread
        // (mutex ownership is thread-affine).
        let held = unsafe {
            match CreateMutexW(None, false, &HSTRING::from(CROSS_PROCESS_MUTEX)) {
                Ok(h) => {
                    let r = WaitForSingleObject(h, 2000);
                    if r == WAIT_OBJECT_0 || r == WAIT_ABANDONED {
                        Some(h)
                    } else {
                        let _ = CloseHandle(h);
                        None
                    }
                }
                Err(_) => None,
            }
        };
        ProcessLock(held)
    }
}

impl Drop for ProcessLock {
    fn drop(&mut self) {
        if let Some(h) = self.0.take() {
            // SAFETY: `h` is the mutex we waited on, owned by this thread, released once.
            unsafe {
                let _ = ReleaseMutex(h);
                let _ = CloseHandle(h);
            }
        }
    }
}
