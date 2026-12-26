//! Encryption at rest (macOS).
use std::io;
pub fn protect(_data: &[u8]) -> io::Result<Vec<u8>> { Err(io::Error::other("stub")) }
pub fn unprotect(_data: &[u8]) -> io::Result<Vec<u8>> { Err(io::Error::other("stub")) }
