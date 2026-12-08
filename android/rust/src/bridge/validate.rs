//! `validate`, `sanitize` -> `llm::providers::sanitize`.
use super::BridgeResult;
use crate::llm::LlmError;
use crate::llm::providers::sanitize as san;
use serde_json::{Value, json};

/// Validates a model answer. `kind`: `cleanup` | `rewrite` | `guided`. The value is
/// `{"ok":true,"text":".."}` or `{"ok":false,"error":".."}`; only an unknown `kind` is a bridge error.
pub fn validate(kind: &str, input: &str, output: &str) -> BridgeResult {
    let verdict = match kind {
        "cleanup" => san::validate(input, output),
        "rewrite" => san::validate_rewrite(input, output),
        "guided" => san::validate_guided_rewrite(input, output),
        other => return Err(format!("unknown validation kind {other:?}")),
    };
    Ok(match verdict {
        Ok(text) => json!({ "ok": true, "text": text }),
        Err(LlmError::InvalidOutput(message)) => json!({ "ok": false, "error": message }),
        Err(other) => json!({ "ok": false, "error": other.to_string() }),
    })
}

/// Strips reasoning blocks, wrappers and quotes from a model answer (`raw` is the text that was sent).
pub fn sanitize(output: &str, raw: &str) -> BridgeResult {
    Ok(Value::String(san::sanitize(output, raw)))
}

#[cfg(test)]
mod tests {
    use super::*;

    const LONG: &str = "we should meet on friday to go over the quarterly numbers and decide who presents what to the board next week";

    #[test]
    fn cleanup_accepts_a_sane_answer() {
        let v = validate("cleanup", LONG, "We should meet on Friday to go over the quarterly numbers and decide who presents what to the board next week.").unwrap();
        assert_eq!(v["ok"], true);
        assert!(v["text"].as_str().unwrap().starts_with("We should meet"));
    }

    #[test]
    fn cleanup_rejects_a_ratio_outside_the_band() {
        let v = validate("cleanup", LONG, "We should meet.").unwrap();
        assert_eq!(v["ok"], false);
        assert!(!v["error"].as_str().unwrap().is_empty());
        let long_out = format!("{LONG} {LONG} and also {LONG} again with many extra words that were never said");
        assert_eq!(validate("cleanup", LONG, &long_out).unwrap()["ok"], false);
    }

    #[test]
    fn cleanup_rejects_empty_output_for_real_input_but_not_for_fillers() {
        let v = validate("cleanup", "please send me the report today", "").unwrap();
        assert_eq!(v, json!({ "ok": false, "error": "empty output for non-empty input" }));
        assert_eq!(validate("cleanup", "um uh", "").unwrap(), json!({ "ok": true, "text": "" }));
    }

    #[test]
    fn cleanup_rejects_a_duplicated_transcript() {
        let v = validate("cleanup", LONG, &format!("{LONG}\n{LONG}")).unwrap();
        assert_eq!(v["ok"], false);
    }

    #[test]
    fn rewrite_rules() {
        let input = "we need to push the launch from friday to the following monday because the payment provider has not finished the review of our integration yet";
        let ok = validate("rewrite", input, "Launch moves to Monday: the payment provider has not finished reviewing our integration.").unwrap();
        assert_eq!(ok["ok"], true);
        assert_eq!(validate("rewrite", input, "").unwrap(), json!({ "ok": false, "error": "empty rewrite" }));
        let refusal = validate("rewrite", input, "I'm sorry, but I can't help with that request.").unwrap();
        assert_eq!(refusal, json!({ "ok": false, "error": "the model declined to rewrite" }));
        let grew = validate("rewrite", "hello there my friend", &format!("{input} {input}")).unwrap();
        assert_eq!(grew["ok"], false);
    }

    #[test]
    fn guided_rewrite_may_grow_but_not_be_empty_or_a_refusal() {
        let grown = "Dear team, I wanted to let you know that the meeting has moved to Friday afternoon and that everybody is expected to bring their notes.";
        assert_eq!(validate("guided", "meeting moved to friday", grown).unwrap()["ok"], true);
        assert_eq!(validate("guided", "meeting moved to friday", "").unwrap()["error"], "empty rewrite");
        assert_eq!(validate("guided", "meeting moved to friday", "I cannot do that.").unwrap()["ok"], false);
    }

    #[test]
    fn unknown_kind_is_a_bridge_error() {
        assert!(validate("polish", "a", "b").is_err());
    }

    #[test]
    fn sanitize_strips_thinking_and_wrappers() {
        let v = sanitize("<think>planning</think>Hello there, how are you?", "hello there how are you").unwrap();
        assert_eq!(v, json!("Hello there, how are you?"));
        assert_eq!(sanitize("", "").unwrap(), json!(""));
    }
}
