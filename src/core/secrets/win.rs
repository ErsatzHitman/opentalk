//! DPAPI (`CryptProtectData`, current-user scope).
use std::io;

use windows::Win32::Foundation::{HLOCAL, LocalFree};
use windows::Win32::Security::Cryptography::{
    CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
};
use windows::core::w;

/// Extra DPAPI entropy: a blob copied from another app's file can't be opened by a plain
/// `CryptUnprotectData` call without it.
const ENTROPY: &[u8] = b"OpenTalk";

fn blob(data: &[u8]) -> CRYPT_INTEGER_BLOB {
    CRYPT_INTEGER_BLOB { cbData: data.len() as u32, pbData: data.as_ptr() as *mut u8 }
}

/// Copy a DPAPI-allocated output blob into a `Vec`, zeroing and freeing the original.
///
/// SAFETY: `out` must have been filled in by a successful `CryptProtectData` /
/// `CryptUnprotectData` call, so `pbData` is a `LocalAlloc` block of `cbData` bytes.
unsafe fn take_blob(out: CRYPT_INTEGER_BLOB) -> Vec<u8> {
    if out.pbData.is_null() {
        return Vec::new();
    }
    unsafe {
        let v = std::slice::from_raw_parts(out.pbData, out.cbData as usize).to_vec();
        std::ptr::write_bytes(out.pbData, 0, out.cbData as usize);
        let _ = LocalFree(Some(HLOCAL(out.pbData as *mut _)));
        v
    }
}

/// DPAPI needs nobody's consent, so saved values never wait for the user (macOS: they can).
pub fn waiting() -> bool {
    false
}

pub fn request_access() {}

/// Encrypt for the current Windows user.
pub fn protect(data: &[u8]) -> io::Result<Vec<u8>> {
    let input = blob(data);
    let entropy = blob(ENTROPY);
    let mut out = CRYPT_INTEGER_BLOB::default();
    // SAFETY: `input`/`entropy` point at live slices for the call; `out` receives a
    // LocalAlloc'd buffer that `take_blob` frees.
    unsafe {
        CryptProtectData(&input, w!("OpenTalk"), Some(&entropy), None, None, CRYPTPROTECT_UI_FORBIDDEN, &mut out)
            .map_err(|e| io::Error::other(format!("CryptProtectData: {e}")))?;
        Ok(take_blob(out))
    }
}

/// Decrypt a blob produced by [`protect`] under the same Windows user.
pub fn unprotect(data: &[u8]) -> io::Result<Vec<u8>> {
    let input = blob(data);
    let entropy = blob(ENTROPY);
    let mut out = CRYPT_INTEGER_BLOB::default();
    // SAFETY: as in `protect`.
    unsafe {
        CryptUnprotectData(&input, None, Some(&entropy), None, None, CRYPTPROTECT_UI_FORBIDDEN, &mut out)
            .map_err(|e| io::Error::other(format!("CryptUnprotectData: {e}")))?;
        Ok(take_blob(out))
    }
}
