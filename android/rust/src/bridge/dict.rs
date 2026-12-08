//! `hint_words`, `build_stt_prompt`, `is_prompt_echo`, `expand_snippets` -> `core::dictionary`.
use super::{BridgeResult, parse_arg, to_value};
use crate::core::config::Snippet;
use crate::core::dictionary;
use serde_json::Value;

/// Dictionary words plus snippet triggers, trimmed and deduplicated case-insensitively.
pub fn hint_words(dictionary_json: &str, snippets_json: &str) -> BridgeResult {
    let words: Vec<String> = parse_arg("dictionary_json", dictionary_json)?;
    let snippets: Vec<Snippet> = parse_arg("snippets_json", snippets_json)?;
    to_value(&dictionary::hint_words(&words, &snippets))
}

/// `words.join(", ")` trimmed at the last comma within `max_chars` (negative counts as 0).
pub fn build_stt_prompt(words_json: &str, max_chars: i32) -> BridgeResult {
    let words: Vec<String> = parse_arg("words_json", words_json)?;
    Ok(Value::String(dictionary::build_prompt(&words, usize::try_from(max_chars).unwrap_or(0))))
}

/// True when the recognizer echoed the prompt back instead of transcribing.
pub fn is_prompt_echo(text: &str, prompt: &str) -> BridgeResult {
    Ok(Value::Bool(dictionary::is_prompt_echo(text, prompt)))
}

/// Replaces spoken snippet triggers with their replacement text.
pub fn expand_snippets(text: &str, snippets_json: &str) -> BridgeResult {
    let snippets: Vec<Snippet> = parse_arg("snippets_json", snippets_json)?;
    Ok(Value::String(dictionary::expand_snippets(text, &snippets)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn hint_words_merges_triggers_and_dedupes() {
        let v = hint_words(r#"["OpenTalk","  Priya ","opentalk"]"#, r#"[{"trigger":"my email","replacement":"a@b.c"},{"trigger":"PRIYA","replacement":"x"},{"trigger":" ","replacement":"y"}]"#).unwrap();
        assert_eq!(v, json!(["OpenTalk", "Priya", "my email"]));
    }

    #[test]
    fn hint_words_empty_inputs() {
        assert_eq!(hint_words("[]", "[]").unwrap(), json!([]));
    }

    #[test]
    fn hint_words_malformed_input_is_an_error() {
        assert!(hint_words("{", "[]").is_err());
        assert!(hint_words("[]", "{\"trigger\":1}").is_err());
        assert!(hint_words("[1,2]", "[]").is_err());
        assert!(hint_words("null", "[]").is_err());
    }

    #[test]
    fn build_stt_prompt_joins_and_trims_at_a_comma() {
        assert_eq!(build_stt_prompt(r#"["alpha","beta"," ","gamma"]"#, 100).unwrap(), json!("alpha, beta, gamma"));
        assert_eq!(build_stt_prompt(r#"["alpha","beta","gamma"]"#, 12).unwrap(), json!("alpha, beta"));
        assert_eq!(build_stt_prompt("[]", 100).unwrap(), json!(""));
    }

    #[test]
    fn build_stt_prompt_negative_budget_is_empty() {
        assert_eq!(build_stt_prompt(r#"["alpha"]"#, -5).unwrap(), json!(""));
        assert_eq!(build_stt_prompt(r#"["alpha"]"#, 0).unwrap(), json!(""));
    }

    #[test]
    fn build_stt_prompt_malformed_input_is_an_error() {
        assert!(build_stt_prompt("alpha, beta", 100).is_err());
        assert!(build_stt_prompt(r#"{"a":1}"#, 100).is_err());
    }

    #[test]
    fn prompt_echo_is_detected() {
        assert_eq!(is_prompt_echo("OpenTalk, Kubernetes, Zoe", "OpenTalk, Kubernetes, Zoe").unwrap(), json!(true));
        assert_eq!(is_prompt_echo("please send the report to Zoe tomorrow morning", "OpenTalk, Kubernetes").unwrap(), json!(false));
        assert_eq!(is_prompt_echo("", "").unwrap(), json!(false));
    }

    #[test]
    fn expand_snippets_replaces_triggers() {
        let s = r#"[{"trigger":"my email","replacement":"me@example.com"}]"#;
        assert_eq!(expand_snippets("send it to my email please", s).unwrap(), json!("send it to me@example.com please"));
        assert_eq!(expand_snippets("nothing here", s).unwrap(), json!("nothing here"));
        assert_eq!(expand_snippets("my email", "[]").unwrap(), json!("my email"));
    }

    #[test]
    fn expand_snippets_malformed_snippets_are_an_error() {
        assert!(expand_snippets("hello", "not json").is_err());
        assert!(expand_snippets("hello", r#"[{"trigger":"x"}]"#).is_err());
        assert!(expand_snippets("hello", "").is_err());
    }
}
