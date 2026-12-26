//! Launch at login (macOS).
use std::io;

pub fn is_enabled() -> bool { false }
pub fn set_enabled(_enabled: bool) -> io::Result<()> { Ok(()) }
pub fn sync() -> io::Result<bool> { Ok(false) }
