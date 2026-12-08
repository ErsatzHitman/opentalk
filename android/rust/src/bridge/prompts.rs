//! `cleanup_system_prompt`, `rewrite_system_prompt`, `user_message` -> `llm::prompt` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn cleanup_system_prompt(_custom_prompt: &str, _lang: &str, _hints_json: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn rewrite_system_prompt(_lang: &str, _hints_json: &str, _instructions: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn user_message(_kind: &str, _text: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
