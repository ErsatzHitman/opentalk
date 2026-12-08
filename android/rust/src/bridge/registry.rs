//! `registries`, `default_config_json` -> `stt::registry`, `llm::registry`, `Config::default()` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn registries() -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn default_config_json() -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
