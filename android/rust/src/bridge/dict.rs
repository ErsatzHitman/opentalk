//! `hint_words`, `build_stt_prompt`, `is_prompt_echo`, `expand_snippets` -> `core::dictionary` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn hint_words(_dictionary_json: &str, _snippets_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn build_stt_prompt(_words_json: &str, _max_chars: i32) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn is_prompt_echo(_text: &str, _prompt: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn expand_snippets(_text: &str, _snippets_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
