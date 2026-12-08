//! The `dict*` JNI functions over `core::dictview` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn dict_add_words(_existing_json: &str, _input: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_filter(_words_json: &str, _query: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_budget(_config_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_parse_import(_text: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_export_words(_words_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_export_snippets(_snippets_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_merge_snippets(_list_json: &str, _incoming_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn dict_trigger_taken(_snippets_json: &str, _skip: i32, _trigger: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
