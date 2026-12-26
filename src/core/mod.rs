//! Platform-light core shared by the daemon and the settings UI (tray pages).
#[cfg_attr(target_os = "macos", path = "autostart_mac.rs")]
pub mod autostart;
pub mod cleanup;
pub mod config;
pub mod dictionary;
pub mod dictview;
pub mod history;
#[cfg(target_os = "macos")]
pub mod mac;
pub mod histview;
pub mod http;
pub mod ipc;
pub mod logging;
pub mod nav;
pub mod paths;
pub mod rewrite;
pub mod secrets;
pub mod settings_logic;
pub mod timefmt;
pub mod timing;
