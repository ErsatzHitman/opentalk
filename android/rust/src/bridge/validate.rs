//! `validate`, `sanitize` -> `llm::providers::sanitize` (package P1).
use super::{BridgeResult, NOT_IMPLEMENTED};

pub fn validate(_kind: &str, _input: &str, _output: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}

pub fn sanitize(_output: &str, _raw: &str) -> BridgeResult {
    Err(NOT_IMPLEMENTED.into())
}
