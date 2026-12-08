//! `detect_rewrite`, `check_trigger_phrase`, `rewrite_word_count` -> `core::rewrite` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn detect_rewrite(_cleaned: &str, _config_json: &str, _lang: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn check_trigger_phrase(_phrase: &str, _filler_mode: &str, _lang: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn rewrite_word_count(_text: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
