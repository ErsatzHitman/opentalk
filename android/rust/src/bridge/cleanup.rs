//! `cleanup` -> `core::cleanup::process_pre_llm` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn cleanup(_text: &str, _config_json: &str, _detected_lang: &str, _speech_ms: i64) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
