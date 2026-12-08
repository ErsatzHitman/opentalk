//! Android shim for the desktop `src/core/paths.rs`: `config.rs` calls `super::paths::config_file()`
//! from its `load()` / `save()`, which the Android bridge never uses but which must still compile.
use std::path::PathBuf;
use std::sync::OnceLock;

static APP_DIR: OnceLock<PathBuf> = OnceLock::new();

/// Set once by `init(filesDir)`; later calls are ignored.
pub fn set_app_dir(p: PathBuf) {
    let _ = APP_DIR.set(p);
}

pub fn app_dir() -> PathBuf {
    APP_DIR.get().cloned().unwrap_or_else(|| PathBuf::from("."))
}

/// `<app dir>/config.json`.
pub fn config_file() -> PathBuf {
    app_dir().join("config.json")
}
