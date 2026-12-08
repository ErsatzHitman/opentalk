//! Mirror of desktop `crate::llm`: only the pure parts (prompts, registry, output sanitising).
#[path = "../../../../src/llm/prompt.rs"]
pub mod prompt;
#[path = "../../../../src/llm/registry.rs"]
pub mod registry;
pub mod providers;

use crate::core::config::{Config, DEFAULT_REWRITE_TIMEOUT_MS};

/// Verbatim copy of the desktop `LlmError` (`src/llm/mod.rs:18-32`): `sanitize.rs` returns it.
#[derive(Clone, Debug, PartialEq)]
pub enum LlmError {
    /// No key / endpoint / model configured.
    NotConfigured,
    /// The provider did not answer in time.
    Timeout,
    Http { status: u16, detail: String },
    Network(String),
    /// The model answered, but the answer failed validation.
    InvalidOutput(String),
}

impl std::fmt::Display for LlmError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

const REWRITE_TIMEOUT_MIN_MS: u64 = 250;
const REWRITE_TIMEOUT_MAX_MS: u64 = 60_000;

/// Copy of desktop `llm::rewrite_timeout_ms` (`src/llm/mod.rs:103-108`); the `config.rs` tests call it.
pub fn rewrite_timeout_ms(cfg: &Config) -> u64 {
    match cfg.ai_cleanup.rewrite_timeout_ms {
        0 => DEFAULT_REWRITE_TIMEOUT_MS,
        ms => ms.clamp(REWRITE_TIMEOUT_MIN_MS, REWRITE_TIMEOUT_MAX_MS),
    }
}
