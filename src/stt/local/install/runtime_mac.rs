//! The macOS engine.
use super::Artifact;
use std::path::{Path, PathBuf};
use std::process::{Child, Command};
pub const OFFLINE_SERVER: &str = "sherpa-onnx-offline-websocket-server";
pub const ONLINE_SERVER: &str = "sherpa-onnx-online-websocket-server";
pub const RUNTIME_DOWNLOAD_MB: u32 = 27;
pub static PACKAGES: [&Artifact; 0] = [];
pub const FILES: &[&str] = &[OFFLINE_SERVER, ONLINE_SERVER];
pub fn tar_exe() -> PathBuf { PathBuf::from("/usr/bin/tar") }
pub fn quiet(_cmd: &mut Command) {}
pub fn prepare_server(_cmd: &mut Command, _runtime: &Path) {}
pub fn finish(_staged: &Path) -> Result<(), String> { Err("stub".into()) }
pub fn ensure_isolation_in(_dir: &Path) -> Result<(), String> { Ok(()) }
pub fn tie_to_parent(_child: &Child) {}
