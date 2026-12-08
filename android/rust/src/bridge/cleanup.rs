//! `cleanup` -> `core::cleanup::process_pre_llm` (the deterministic stage of desktop `pipeline.rs:136-225`).
use super::{BridgeResult, config::parse_config, effective_language};
use crate::core::cleanup::{CleanupCtx, process_pre_llm};
use serde_json::Value;

/// Cleans one transcript. `detected_lang` "" = none; `speech_ms < 0` = unknown (no hallucination guard).
pub fn cleanup(text: &str, config_json: &str, detected_lang: &str, speech_ms: i64) -> BridgeResult {
    let cfg = parse_config(config_json);
    let ctx = CleanupCtx {
        language: effective_language(&cfg.language, detected_lang),
        filler_mode: cfg.filler_mode,
        dictionary: &cfg.dictionary,
        snippets: &cfg.snippets,
        speech_ms: u64::try_from(speech_ms).ok(),
        fuzzy_dictionary: cfg.fuzzy_dictionary,
        spoken_line_breaks: cfg.spoken_line_breaks,
    };
    Ok(Value::String(process_pre_llm(text, &ctx)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(text: &str, cfg: &str, lang: &str, ms: i64) -> String {
        cleanup(text, cfg, lang, ms).unwrap().as_str().unwrap().to_string()
    }

    #[test]
    fn strips_fillers() {
        let out = run("um so uh hello world", "{}", "", -1);
        assert!(!out.contains("um") && !out.contains("uh"), "{out}");
        assert!(out.to_lowercase().contains("hello world"), "{out}");
    }

    #[test]
    fn short_speech_drops_known_hallucinations() {
        assert_eq!(run("Thank you for watching", "{}", "", 300), "");
    }

    #[test]
    fn unknown_speech_length_keeps_the_text() {
        assert!(run("Thank you for watching", "{}", "", -1).to_lowercase().contains("thank you"));
        assert!(run("Thank you for watching", "{}", "", 5000).to_lowercase().contains("thank you"));
    }

    #[test]
    fn filler_mode_off_keeps_fillers() {
        let off = run("um hello there", r#"{"filler_mode":"off"}"#, "", -1);
        assert!(off.to_lowercase().contains("um"), "{off}");
    }

    #[test]
    fn dictionary_case_fix_applies() {
        let out = run("we deploy on kubernetes today", r#"{"dictionary":["Kubernetes"]}"#, "", -1);
        assert!(out.contains("Kubernetes"), "{out}");
    }

    #[test]
    fn detected_language_only_counts_for_auto() {
        // "um" is a hesitation in English but an ordinary word in German, so the cleaned text depends on the language
        // that reaches `CleanupCtx` (desktop tests.rs `language_specific_fillers`).
        let text = "Um, hallo.";
        let de = run(text, r#"{"language":"de"}"#, "", -1);
        let en = run(text, r#"{"language":"en"}"#, "", -1);
        assert_eq!(de, "Um, hallo.");
        assert_eq!(en, "Hallo.");
        // auto + a detection behaves like that language; the detection is applied by the bridge.
        assert_eq!(run(text, r#"{"language":"auto"}"#, "de", -1), de);
        assert_eq!(run(text, "{}", "de", -1), de);
        assert_eq!(run(text, r#"{"language":"auto"}"#, "en", -1), en);
        // a configured language wins over the detection
        assert_eq!(run(text, r#"{"language":"en"}"#, "de", -1), en);
        assert_ne!(run(text, r#"{"language":"en"}"#, "de", -1), de);
        assert_eq!(run(text, r#"{"language":"de"}"#, "en", -1), de);
        // the helper agrees
        assert_eq!(effective_language("auto", "de"), "de");
        assert_eq!(effective_language("en", "de"), "en");
    }

    #[test]
    fn lenient_config_still_cleans() {
        let out = run("um hello world", r#"{"mic_device_id":5,"filler_mode":"standard"}"#, "", -1);
        assert!(!out.contains("um "), "{out}");
    }

    #[test]
    fn garbage_config_uses_defaults() {
        let out = run("um hello world", "not json at all", "", -1);
        assert!(out.to_lowercase().contains("hello world"), "{out}");
    }

    #[test]
    fn unicode_and_empty_input() {
        assert_eq!(run("", "{}", "", -1), "");
        assert_eq!(run("   ", "{}", "", -1), "");
        let out = run("caf\u{e9} \u{1f600} hello", "{}", "", -1);
        assert_eq!(out, "Caf\u{e9} \u{1f600} hello");
    }
}
