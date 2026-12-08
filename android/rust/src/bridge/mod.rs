//! Bridge between the JNI glue and the desktop text core. One `pub fn` per JNI function, each returning
//! `Result<serde_json::Value, String>`; `jni_glue.rs` wraps the result in the `{ok,value|error}` envelope.
//!
//! Argument rules: the config argument is parsed leniently ([`config::parse_config`], it never fails);
//! every other JSON argument is parsed strictly and a malformed one returns `Err` (`ok:false`), never a
//! panic. Error messages never contain argument content (dictated text, snippets, keys): only the name
//! of the argument and the position of the syntax problem.
use serde::de::DeserializeOwned;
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

/// Parses one non-config JSON argument. The error names the argument and the kind and position of the
/// problem only: serde's own message can quote the offending value, which may be dictated text.
pub(crate) fn parse_arg<T: DeserializeOwned>(name: &str, json: &str) -> Result<T, String> {
    serde_json::from_str::<T>(json).map_err(|e| {
        let what = match e.classify() {
            serde_json::error::Category::Io => "unreadable",
            serde_json::error::Category::Syntax => "not valid JSON",
            serde_json::error::Category::Data => "has the wrong shape",
            serde_json::error::Category::Eof => "ends unexpectedly",
        };
        format!("invalid {name}: {what} (line {}, column {})", e.line(), e.column())
    })
}

/// Serialises a result value; the types used here always serialise, so a failure is an internal error.
pub(crate) fn to_value<T: serde::Serialize>(v: &T) -> BridgeResult {
    serde_json::to_value(v).map_err(|_| "internal error (serialisation)".to_string())
}

/// The language the pipeline uses: the detected one only when the configured language is "auto" and
/// a detection exists (desktop `pipeline.rs:136-140`).
pub(crate) fn effective_language<'a>(configured: &'a str, detected: &'a str) -> &'a str {
    if configured.trim().eq_ignore_ascii_case("auto") && !detected.trim().is_empty() { detected } else { configured }
}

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

    #[test]
    fn parse_arg_errors_never_quote_the_input() {
        let secret = "dictated-secret-text";
        let err = parse_arg::<Vec<String>>("words_json", &format!("{{\"{secret}\": 1}}")).unwrap_err();
        assert!(err.starts_with("invalid words_json"), "{err}");
        assert!(!err.contains(secret), "{err}");
        let err = parse_arg::<Vec<String>>("words_json", &format!("[1, \"{secret}\"")).unwrap_err();
        assert!(!err.contains(secret), "{err}");
    }

    #[test]
    fn effective_language_prefers_detection_only_for_auto() {
        assert_eq!(effective_language("auto", "de"), "de");
        assert_eq!(effective_language(" AUTO ", "de"), "de");
        assert_eq!(effective_language("auto", ""), "auto");
        assert_eq!(effective_language("fr", "de"), "fr");
    }
}
