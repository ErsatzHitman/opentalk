//! `detect_rewrite`, `check_trigger_phrase`, `rewrite_word_count` -> `core::rewrite`.
use super::{BridgeResult, config::parse_config, effective_language, parse_arg};
use crate::core::cleanup::{CleanupCtx, process_pre_llm};
use crate::core::config::FillerMode;
use crate::core::rewrite::{Detect, Trigger, detect, word_count};
use serde_json::{Value, json};

/// `process_pre_llm` as the trigger check sees dictation: filler removal only, no dictionary, snippets,
/// fuzzy matching or line breaks, no speech length (desktop `pipeline.rs:232`).
fn plain_clean<'a>(language: &'a str, filler_mode: FillerMode) -> impl Fn(&str) -> String + 'a {
    move |s: &str| {
        let ctx = CleanupCtx {
            language,
            filler_mode,
            dictionary: &[],
            snippets: &[],
            speech_ms: None,
            fuzzy_dictionary: false,
            spoken_line_breaks: false,
        };
        process_pre_llm(s, &ctx)
    }
}

/// Looks for the configured rewrite phrase in `cleaned` (already through `cleanup`). `lang` is the detected
/// language, applied only when the configured language is "auto" like in `cleanup`.
pub fn detect_rewrite(cleaned: &str, config_json: &str, lang: &str) -> BridgeResult {
    let cfg = parse_config(config_json);
    let no_match = |problem: Option<String>| {
        json!({ "kind": "no_match", "body": cleaned, "instructions": Value::Null, "phraseProblem": problem })
    };
    let Some(phrase) = cfg.rewrite_trigger_effective() else { return Ok(no_match(None)) };
    let clean = plain_clean(effective_language(&cfg.language, lang), cfg.filler_mode);
    let trigger = match Trigger::check(phrase, clean) {
        Ok(t) => t,
        Err(problem) => {
            crate::log_warn!("the rewrite phrase is not usable ({problem:?}); voice rewrite is off");
            return Ok(no_match(Some(problem.message().to_string())));
        }
    };
    Ok(match detect(cleaned, &trigger) {
        Detect::NoMatch => no_match(None),
        Detect::OnlyPhrase => json!({ "kind": "only_phrase", "body": "", "instructions": Value::Null, "phraseProblem": Value::Null }),
        Detect::Match { body, instructions } => {
            json!({ "kind": "match", "body": body, "instructions": instructions, "phraseProblem": Value::Null })
        }
    })
}

/// Collapses whitespace and drops control characters: what Settings stores as the trigger
/// (desktop `settings/cleanup.rs::normalize_trigger`).
fn normalize_trigger(s: &str) -> String {
    let cleaned: String = s.chars().map(|c| if c.is_control() { ' ' } else { c }).collect();
    cleaned.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// `""` when `phrase` is usable (or blank, which means the feature is off), else the Settings message
/// (desktop `settings/cleanup.rs::trigger_error`). `filler_mode` is the kebab-case wire value.
pub fn check_trigger_phrase(phrase: &str, filler_mode: &str, lang: &str) -> BridgeResult {
    let mode: FillerMode = parse_arg("filler_mode", &Value::String(filler_mode.to_string()).to_string())?;
    let p = normalize_trigger(phrase);
    if p.is_empty() {
        return Ok(Value::String(String::new()));
    }
    let message = Trigger::check(&p, plain_clean(lang, mode)).err().map(|e| e.message().to_string());
    Ok(Value::String(message.unwrap_or_default()))
}

/// Number of word tokens (a CJK character counts as one word).
pub fn rewrite_word_count(text: &str) -> BridgeResult {
    Ok(json!(word_count(text)))
}

#[cfg(test)]
mod tests {
    use super::*;

    const ON: &str = r#"{"ai_cleanup":{"rewrite_enabled":true},"rewrite_trigger":"rewrite this concisely"}"#;

    fn detect_json(text: &str, cfg: &str) -> Value {
        detect_rewrite(text, cfg, "").unwrap()
    }

    #[test]
    fn phrase_at_the_end_matches() {
        let v = detect_json("send it tomorrow rewrite this concisely", ON);
        assert_eq!(v["kind"], "match");
        assert_eq!(v["body"], "send it tomorrow");
        assert!(v["instructions"].is_null());
        assert!(v["phraseProblem"].is_null());
    }

    #[test]
    fn only_the_phrase_is_only_phrase() {
        let v = detect_json("rewrite this concisely", ON);
        assert_eq!(v["kind"], "only_phrase");
        assert_eq!(v["body"], "");
    }

    #[test]
    fn phrase_mid_sentence_yields_instructions() {
        let v = detect_json("we should ship friday rewrite this concisely and make it formal", ON);
        assert_eq!(v["kind"], "match");
        assert_eq!(v["body"], "we should ship friday");
        assert_eq!(v["instructions"], "make it formal");
    }

    #[test]
    fn no_phrase_is_no_match_with_the_body_echoed() {
        let v = detect_json("just a normal sentence here", ON);
        assert_eq!(v["kind"], "no_match");
        assert_eq!(v["body"], "just a normal sentence here");
    }

    #[test]
    fn disabled_or_blank_trigger_never_matches() {
        let off = r#"{"ai_cleanup":{"rewrite_enabled":false},"rewrite_trigger":"rewrite this concisely"}"#;
        assert_eq!(detect_json("a b rewrite this concisely", off)["kind"], "no_match");
        let blank = r#"{"ai_cleanup":{"rewrite_enabled":true},"rewrite_trigger":"  "}"#;
        assert_eq!(detect_json("a b rewrite this concisely", blank)["kind"], "no_match");
    }

    #[test]
    fn the_default_config_has_the_desktop_default_phrase() {
        assert_eq!(detect_json("tell them rewrite this concisely", "{}")["kind"], "match");
    }

    #[test]
    fn unusable_phrase_is_no_match_with_the_problem() {
        let cfg = r#"{"ai_cleanup":{"rewrite_enabled":true},"rewrite_trigger":"shorten"}"#;
        let v = detect_json("hello there shorten", cfg);
        assert_eq!(v["kind"], "no_match");
        assert_eq!(v["phraseProblem"], "Use at least two words (six letters).");
    }

    #[test]
    fn phrase_with_fillers_matches_a_cleaned_dictation() {
        let cfg = r#"{"ai_cleanup":{"rewrite_enabled":true},"rewrite_trigger":"rewrite um this concisely"}"#;
        assert_eq!(detect_json("tell them rewrite this concisely", cfg)["kind"], "match");
    }

    #[test]
    fn malformed_config_degrades_to_the_defaults() {
        assert_eq!(detect_json("a b rewrite this concisely", "garbage")["kind"], "match");
        assert_eq!(detect_json("a b c d", "garbage")["kind"], "no_match");
    }

    #[test]
    fn trigger_phrase_messages() {
        let msg = |p: &str| check_trigger_phrase(p, "standard", "en").unwrap().as_str().unwrap().to_string();
        assert_eq!(msg("rewrite this concisely"), "");
        assert_eq!(msg(""), "");
        assert_eq!(msg("   \t "), "");
        assert_eq!(msg("shorten"), "Use at least two words (six letters).");
        assert_eq!(msg("go on"), "Use at least two words (six letters).");
        assert_eq!(msg(&"word ".repeat(30)), "Use at most 80 characters.");
        assert_eq!(msg("um uh"), "Filler words are removed before matching; pick other words.");
        assert_eq!(msg("um rewrite"), "Filler words in the phrase are removed before matching, leaving too little.");
    }

    #[test]
    fn trigger_phrase_respects_the_filler_mode() {
        let with = |mode: &str| check_trigger_phrase("um uh", mode, "en").unwrap().as_str().unwrap().to_string();
        assert_eq!(with("off"), "Use at least two words (six letters).");
        assert_eq!(with("standard"), "Filler words are removed before matching; pick other words.");
        assert_eq!(with("aggressive"), "Filler words are removed before matching; pick other words.");
    }

    #[test]
    fn trigger_phrase_with_a_bad_filler_mode_is_an_error() {
        let err = check_trigger_phrase("rewrite this concisely", "loud", "en").unwrap_err();
        assert!(err.starts_with("invalid filler_mode"), "{err}");
    }

    #[test]
    fn word_count_counts_tokens() {
        assert_eq!(rewrite_word_count("one two  three").unwrap(), json!(3));
        assert_eq!(rewrite_word_count("").unwrap(), json!(0));
        assert_eq!(rewrite_word_count("\u{4f60}\u{597d}").unwrap(), json!(2));
    }
}
