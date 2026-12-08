//! Bridge between the JNI glue and the desktop text core. One `pub fn` per JNI function, each returning
//! `Result<serde_json::Value, String>`; `jni_glue.rs` wraps the result in the `{ok,value|error}` envelope.
//!
//! Package 0 ships compiling stubs (`Err("not implemented")`); Package 1 replaces the bodies and keeps
//! the signatures. `version` and `init` are final.
use serde_json::Value;

pub mod cleanup;
pub mod config;
pub mod dict;
pub mod dictview;
pub mod prompts;
pub mod registry;
pub mod rewrite;
pub mod validate;

pub use cleanup::cleanup;
pub use dict::{build_stt_prompt, expand_snippets, hint_words, is_prompt_echo};
pub use dictview::{
    dict_add_words, dict_budget, dict_export_snippets, dict_export_words, dict_filter, dict_merge_snippets,
    dict_parse_import, dict_trigger_taken,
};
pub use prompts::{cleanup_system_prompt, rewrite_system_prompt, user_message};
pub use registry::{default_config_json, registries};
pub use rewrite::{check_trigger_phrase, detect_rewrite, rewrite_word_count};
pub use validate::{sanitize, validate};

/// Result type of every bridge function.
pub type BridgeResult = Result<Value, String>;

/// Message of every Package 0 stub body.
pub(crate) const NOT_IMPLEMENTED: &str = "not implemented";

/// `version()`: the crate version.
pub fn version() -> BridgeResult {
    Ok(Value::String(env!("CARGO_PKG_VERSION").to_string()))
}

/// `init(files_dir)`: remembers the app files directory (`core::paths`). Idempotent.
pub fn init(files_dir: &str) -> BridgeResult {
    crate::core::paths::set_app_dir(std::path::PathBuf::from(files_dir));
    Ok(Value::Bool(true))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_is_the_crate_version() {
        assert_eq!(version().unwrap(), Value::String("0.1.0".into()));
    }

    #[test]
    fn init_succeeds_and_is_idempotent() {
        assert_eq!(init("/data/data/x/files").unwrap(), Value::Bool(true));
        assert_eq!(init("/elsewhere").unwrap(), Value::Bool(true));
    }
}
