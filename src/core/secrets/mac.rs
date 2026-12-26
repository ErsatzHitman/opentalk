//! Encryption at rest on macOS: every value is sealed with XChaCha20-Poly1305 under one random
//! master key, and that key is a single item in the login keychain.
//!
//! One item, because macOS asks for the user's password when a different build reads an item, and an
//! update signed without an Apple certificate is a different build: one key means one question.
//!
//! No thread of the daemon ever waits for such a question. Every read is first tried with keychain
//! dialogs switched off; if macOS wants to ask, a thread of its own does the asking, and meanwhile
//! the values count as unreadable ([`waiting`]). The command line tools, which have nothing else to
//! do, wait for the answer.
//!
//! With `OPENTALK_HOME` set the key is a file in that folder: a scratch home must neither use nor
//! create the user's keychain item.
use std::io;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, MutexGuard, OnceLock};

use chacha20poly1305::aead::{Aead, Payload};
use chacha20poly1305::{Key as CipherKey, KeyInit, XChaCha20Poly1305, XNonce};
use objc2_core_foundation::{CFBoolean, CFData, CFDictionary, CFRetained, CFString, CFType};
use objc2_security::{
    SecItemAdd, SecItemCopyMatching, SecKeychain, kSecAttrAccount, kSecAttrLabel, kSecAttrService, kSecClass,
    kSecClassGenericPassword, kSecReturnData, kSecValueData,
};

use crate::core::{mac::BUNDLE_ID, paths};
use crate::{log_info, log_warn};

type MasterKey = [u8; 32];

/// First byte of a sealed value: the format.
const VERSION: u8 = 1;
/// Bound into every value, so a blob from elsewhere does not open.
const AAD: &[u8] = b"OpenTalk";
const NONCE_LEN: usize = 24;

const ITEM_ACCOUNT: &str = "secrets.json master key";

const ERR_NOT_FOUND: i32 = -25300;
const ERR_DUPLICATE: i32 = -25299;
/// What macOS answers when it would have to show a dialog (locked keychain, another build's item) or
/// when the user said no to one: canceled, authorization failed, interaction not allowed / required.
const NEEDS_USER: [i32; 4] = [-128, -25293, -25308, -25315];

/// What we know about the master key.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum State {
    Unread,
    /// The keychain has no key yet; the first saved value creates it.
    Missing,
    /// A dialog is (or is about to be) on screen.
    Asking,
    /// The user said no, or did not answer.
    Refused,
    Ready(MasterKey),
}

static STATE: Mutex<State> = Mutex::new(State::Unread);
/// Set by the daemon: ask on a thread of its own instead of making the caller wait.
static IN_BACKGROUND: AtomicBool = AtomicBool::new(false);
static ON_ANSWER: OnceLock<fn()> = OnceLock::new();

fn state() -> MutexGuard<'static, State> {
    STATE.lock().unwrap_or_else(|e| e.into_inner())
}

/// Encrypt for the current user.
pub fn protect(data: &[u8]) -> io::Result<Vec<u8>> {
    seal(&master_key(true)?, data)
}

/// Decrypt a value sealed by [`protect`] under the same user.
pub fn unprotect(data: &[u8]) -> io::Result<Vec<u8>> {
    open(&master_key(false)?, data)
}

/// Saved values exist but cannot be read until the user lets macOS hand out the key.
pub fn waiting() -> bool {
    matches!(*state(), State::Asking | State::Refused)
}

/// Ask again if the user turned the last dialog down. No-op in every other state.
pub fn request_access() {
    let mut st = state();
    if *st == State::Refused {
        ask_in_background(&mut st, false);
    }
}

/// Daemon start: from now on nothing waits for a keychain dialog; `on_answer` runs (on some thread)
/// when the user has answered one. Reads the key ahead of the first dictation, but only if there is
/// something it could open: a fresh install must not meet a dialog.
pub fn open_in_background(on_answer: fn()) {
    let _ = ON_ANSWER.set(on_answer);
    IN_BACKGROUND.store(true, Ordering::Relaxed);
    let spawned = std::thread::Builder::new().name("keychain".into()).spawn(|| {
        if !super::list().is_empty()
            && let Err(e) = master_key(false)
        {
            log_warn!("keychain: saved keys are unreadable: {e}");
        }
    });
    if let Err(e) = spawned {
        log_warn!("keychain: cannot start a thread: {e}");
    }
}

/// The key, from the cache, the keychain, or a file for an isolated home. `create`: a value is being
/// saved, so make a key if there is none, and ask the user again if he said no before.
fn master_key(create: bool) -> io::Result<MasterKey> {
    // Unit tests run in the user's real home and must not touch the real item (it has its own test).
    if cfg!(test) {
        return Ok([0x42; 32]);
    }
    if let Some(home) = paths::home_override() {
        return file_key(&home, create);
    }
    let mut st = state();
    match *st {
        State::Ready(key) => return Ok(key),
        State::Missing if !create => return Err(missing()),
        State::Asking => return Err(blocked()),
        State::Refused if !create => return Err(blocked()),
        State::Refused | State::Missing | State::Unread => {}
    }
    let mut got = quietly(|| keychain_key(BUNDLE_ID, create));
    if got.is_err_and(|s| NEEDS_USER.contains(&s)) {
        if IN_BACKGROUND.load(Ordering::Relaxed) {
            ask_in_background(&mut st, create);
            return Err(blocked());
        }
        got = keychain_key(BUNDLE_ID, create);
    }
    settle(&mut st, got)
}

/// Remember what the keychain said.
fn settle(st: &mut State, got: Result<Option<MasterKey>, i32>) -> io::Result<MasterKey> {
    let (next, result) = match got {
        Ok(Some(key)) => (State::Ready(key), Ok(key)),
        Ok(None) => (State::Missing, Err(missing())),
        Err(s) if NEEDS_USER.contains(&s) => (State::Refused, Err(blocked())),
        // Not an answer from the user (keychain service busy, no default keychain): try again next time.
        Err(s) => (State::Unread, Err(io::Error::other(format!("keychain error {s}")))),
    };
    *st = next;
    result
}

/// Let macOS show its dialog on a thread that has all the time in the world.
fn ask_in_background(st: &mut State, create: bool) {
    log_info!("keychain: macOS wants to ask the user before it hands out the key");
    *st = State::Asking;
    let spawned = std::thread::Builder::new().name("keychain-ask".into()).spawn(move || {
        let got = keychain_key(BUNDLE_ID, create);
        match got {
            Ok(_) => log_info!("keychain: access granted"),
            Err(s) => log_warn!("keychain: no access (status {s}); saved keys stay unreadable"),
        }
        let _ = settle(&mut state(), got);
        if let Some(f) = ON_ANSWER.get() {
            f();
        }
    });
    if let Err(e) = spawned {
        log_warn!("keychain: cannot start a thread: {e}");
        *st = State::Refused;
    }
}

fn blocked() -> io::Error {
    io::Error::new(io::ErrorKind::PermissionDenied, "macOS wants you to confirm access to the keychain first. Choose Always Allow, then try again")
}

fn missing() -> io::Error {
    io::Error::new(io::ErrorKind::NotFound, "the keychain has no key for the saved values")
}

/// Run `f` with the keychain's dialogs switched off for this process: a read that would need one
/// fails instead. (The per-query option for this does not cover the login keychain's items.)
fn quietly<T>(f: impl FnOnce() -> T) -> T {
    struct Restore;
    impl Drop for Restore {
        fn drop(&mut self) {
            // SAFETY: a process-wide flag without preconditions.
            #[allow(deprecated)]
            unsafe {
                SecKeychain::set_user_interaction_allowed(true)
            };
        }
    }
    // SAFETY: as above. Deprecated with the whole file keychain, which an app without a provisioning
    // profile still has to use.
    #[allow(deprecated)]
    unsafe {
        SecKeychain::set_user_interaction_allowed(false)
    };
    let _restore = Restore;
    f()
}

/// The key stored under `service`, created first if `create` and there is none. `Err` is the
/// `OSStatus`. Shows (and waits for) a dialog when macOS wants one, except inside [`quietly`].
fn keychain_key(service: &str, create: bool) -> Result<Option<MasterKey>, i32> {
    if let Some(key) = read_item(service)? {
        return Ok(Some(key));
    }
    if !create {
        return Ok(None);
    }
    let key: MasterKey = random().map_err(|e| e.raw_os_error().unwrap_or(-1))?;
    match add_item(service, &key) {
        Ok(()) => Ok(Some(key)),
        // Another process (a command line tool) was faster: its key is the one.
        Err(ERR_DUPLICATE) => read_item(service),
        Err(s) => Err(s),
    }
}

/// The attributes that name our item, plus `extra`.
fn item(service: &str, extra: &[(&CFString, &CFType)]) -> CFRetained<CFDictionary<CFString, CFType>> {
    let (service, account) = (CFString::from_str(service), CFString::from_str(ITEM_ACCOUNT));
    // SAFETY: immutable constants of Security.framework.
    let mut keys: Vec<&CFString> = unsafe { vec![kSecClass, kSecAttrService, kSecAttrAccount] };
    // SAFETY: as above.
    let mut values: Vec<&CFType> = vec![unsafe { kSecClassGenericPassword }.as_ref(), service.as_ref(), account.as_ref()];
    for (k, v) in extra {
        keys.push(k);
        values.push(v);
    }
    CFDictionary::from_slices(&keys, &values)
}

fn read_item(service: &str) -> Result<Option<MasterKey>, i32> {
    // SAFETY: an immutable constant.
    let query = item(service, &[(unsafe { kSecReturnData }, CFBoolean::new(true).as_ref())]);
    let mut out: *const CFType = std::ptr::null();
    // SAFETY: a valid query; on success `out` receives a reference that we own.
    let status = unsafe { SecItemCopyMatching(query.as_opaque(), &mut out) };
    match status {
        0 => {}
        ERR_NOT_FOUND => return Ok(None),
        s => return Err(s),
    }
    let Some(out) = std::ptr::NonNull::new(out.cast_mut()) else { return Ok(None) };
    // SAFETY: the reference handed out above, taken over exactly once.
    let data = unsafe { CFRetained::from_raw(out) }.downcast::<CFData>().ok();
    // Anything but 32 bytes is not our key; -26275 is errSecDecode.
    data.and_then(|d| d.to_vec().try_into().ok()).map(Some).ok_or(-26275)
}

fn add_item(service: &str, key: &MasterKey) -> Result<(), i32> {
    let (data, label) = (CFData::from_bytes(key), CFString::from_str("OpenTalk"));
    // SAFETY: immutable constants.
    let (value_key, label_key) = unsafe { (kSecValueData, kSecAttrLabel) };
    let attributes = item(service, &[(value_key, data.as_ref()), (label_key, label.as_ref())]);
    // SAFETY: valid attributes, and no result is asked for.
    match unsafe { SecItemAdd(attributes.as_opaque(), std::ptr::null_mut()) } {
        0 => Ok(()),
        s => Err(s),
    }
}

/// The key of an isolated home, readable by the user only.
fn file_key(home: &Path, create: bool) -> io::Result<MasterKey> {
    use std::io::Write;
    use std::os::unix::fs::OpenOptionsExt;
    let path = home.join("master.key");
    let parse = |b: Vec<u8>| b.try_into().map_err(|_| io::Error::other("master.key is damaged"));
    match std::fs::read(&path) {
        Ok(bytes) => return parse(bytes),
        Err(e) if e.kind() == io::ErrorKind::NotFound && create => {}
        Err(e) => return Err(e),
    }
    let key: MasterKey = random()?;
    match std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&path) {
        Ok(mut f) => f.write_all(&key).map(|()| key),
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => parse(std::fs::read(&path)?),
        Err(e) => Err(e),
    }
}

fn random<const N: usize>() -> io::Result<[u8; N]> {
    let mut buf = [0u8; N];
    // SAFETY: fills exactly the buffer; every N used here is far below the 256 byte limit.
    if unsafe { libc::getentropy(buf.as_mut_ptr().cast(), N) } == 0 { Ok(buf) } else { Err(io::Error::last_os_error()) }
}

/// `VERSION | nonce | ciphertext + tag`.
fn seal(key: &MasterKey, data: &[u8]) -> io::Result<Vec<u8>> {
    let nonce: [u8; NONCE_LEN] = random()?;
    let sealed = XChaCha20Poly1305::new(&CipherKey::from(*key))
        .encrypt(&XNonce::from(nonce), Payload { msg: data, aad: AAD })
        .map_err(|_| io::Error::other("cannot encrypt"))?;
    Ok([&[VERSION][..], &nonce, &sealed].concat())
}

fn open(key: &MasterKey, blob: &[u8]) -> io::Result<Vec<u8>> {
    let bad = || io::Error::new(io::ErrorKind::InvalidData, "not a value sealed with this key");
    let (nonce, sealed) = blob.strip_prefix(&[VERSION]).and_then(|b| b.split_first_chunk::<NONCE_LEN>()).ok_or_else(bad)?;
    XChaCha20Poly1305::new(&CipherKey::from(*key)).decrypt(&XNonce::from(*nonce), Payload { msg: sealed, aad: AAD }).map_err(|_| bad())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sealed_values_open_only_with_their_key_and_unchanged() {
        let key: MasterKey = random().unwrap();
        let a = seal(&key, b"sk-test-123").unwrap();
        assert_eq!(a.len(), 1 + NONCE_LEN + 11 + 16);
        assert_eq!(open(&key, &a).unwrap(), b"sk-test-123");
        assert_ne!(a, seal(&key, b"sk-test-123").unwrap(), "a fresh nonce every time");
        assert!(open(&random().unwrap(), &a).is_err(), "another key");
        for i in 0..a.len() {
            let mut b = a.clone();
            b[i] ^= 1;
            assert!(open(&key, &b).is_err(), "byte {i} changed");
        }
        for n in 0..a.len() {
            assert!(open(&key, &a[..n]).is_err(), "cut to {n} bytes");
        }
    }

    #[test]
    fn the_keychain_answer_decides_what_happens_next() {
        let key = [7; 32];
        let after = |got| {
            let mut st = State::Unread;
            let ok = settle(&mut st, got).is_ok();
            (st, ok)
        };
        assert_eq!(after(Ok(Some(key))), (State::Ready(key), true));
        assert_eq!(after(Ok(None)), (State::Missing, false));
        for s in NEEDS_USER {
            assert_eq!(after(Err(s)), (State::Refused, false), "status {s}");
        }
        assert_eq!(after(Err(-25291)), (State::Unread, false), "a system hiccup is tried again");
    }

    #[test]
    fn an_isolated_home_keeps_its_key_in_a_private_file() {
        use std::os::unix::fs::PermissionsExt;
        let home = std::env::temp_dir().join(format!("opentalk-key-{}", std::process::id()));
        std::fs::create_dir_all(&home).unwrap();
        assert_eq!(file_key(&home, false).unwrap_err().kind(), io::ErrorKind::NotFound, "reading never creates");
        let key = file_key(&home, true).unwrap();
        assert_eq!(file_key(&home, false).unwrap(), key);
        assert_eq!(file_key(&home, true).unwrap(), key, "an existing key is never replaced");
        let path = home.join("master.key");
        assert_eq!(std::fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        std::fs::write(&path, b"short").unwrap();
        assert!(file_key(&home, true).is_err(), "nor is a damaged one");
        std::fs::remove_dir_all(&home).unwrap();
    }

    /// The real login keychain, under a service name of our own and with dialogs off, so a locked
    /// keychain fails the test instead of hanging it.
    #[test]
    #[ignore = "desktop: adds and removes an item in the login keychain"]
    fn desktop_login_keychain_round_trip() {
        struct Cleanup(String);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                // SAFETY: a valid query that names only the test's own item.
                let s = quietly(|| unsafe { objc2_security::SecItemDelete(item(&self.0, &[]).as_opaque()) });
                if s != 0 && !std::thread::panicking() {
                    panic!("cannot delete the test item: status {s}");
                }
            }
        }
        let service = format!("{BUNDLE_ID}.test.{}", std::process::id());
        assert_eq!(quietly(|| keychain_key(&service, false)), Ok(None), "reading never creates (a status here: no unlocked login keychain)");
        let key = quietly(|| keychain_key(&service, true)).expect("create the key").expect("a key");
        let _cleanup = Cleanup(service.clone());
        assert_ne!(key, [0; 32]);
        assert_eq!(quietly(|| keychain_key(&service, false)), Ok(Some(key)), "read back");
        assert_eq!(quietly(|| keychain_key(&service, true)), Ok(Some(key)), "an existing key is never replaced");
        assert_eq!(add_item(&service, &[1; 32]), Err(ERR_DUPLICATE));
    }
}
