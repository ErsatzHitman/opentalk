//! The `dict*` JNI functions over `core::dictview` (the logic the desktop tray pages use).
use super::{BridgeResult, config::parse_config, parse_arg, to_value};
use crate::core::config::Snippet;
use crate::core::dictview as dv;
use serde_json::{Value, json};

/// `parse_words(input)` then `add_words`: `{"words":[..],"added":n}`.
pub fn dict_add_words(existing_json: &str, input: &str) -> BridgeResult {
    let mut words: Vec<String> = parse_arg("existing_json", existing_json)?;
    let added = dv::add_words(&mut words, &dv::parse_words(input));
    Ok(json!({ "words": words, "added": added }))
}

/// Indexes of the words containing `query` (case-insensitive); all of them for an empty query.
pub fn dict_filter(words_json: &str, query: &str) -> BridgeResult {
    let words: Vec<String> = parse_arg("words_json", words_json)?;
    to_value(&dv::filter_words(&words, query))
}

/// Prompt budget of the active STT provider over the hint words (dictionary plus snippet triggers).
pub fn dict_budget(config_json: &str) -> BridgeResult {
    let cfg = parse_config(config_json);
    let b = dv::budget(&cfg);
    let words = dv::hint_words(&cfg.dictionary, &cfg.snippets);
    Ok(json!({
        "provider": b.provider,
        "maxChars": b.max_chars,
        "maxTerms": b.max_terms,
        "unused": b.unused,
        "warning": dv::budget_warning(&cfg),
        "fitting": dv::fitting_count(&words, &b),
        "total": words.len(),
    }))
}

/// Imported file: JSON array / object / bare snippet array, or plain text.
pub fn dict_parse_import(text: &str) -> BridgeResult {
    let (words, snippets) = dv::parse_import(text);
    Ok(json!({ "words": words, "snippets": snippets }))
}

pub fn dict_export_words(words_json: &str) -> BridgeResult {
    let words: Vec<String> = parse_arg("words_json", words_json)?;
    Ok(Value::String(dv::export_words_json(&words)))
}

pub fn dict_export_snippets(snippets_json: &str) -> BridgeResult {
    let snippets: Vec<Snippet> = parse_arg("snippets_json", snippets_json)?;
    Ok(Value::String(dv::export_snippets_json(&snippets)))
}

/// Appends `incoming` to `list`, skipping blank and already-used triggers: `{"snippets":[..],"added":n}`.
pub fn dict_merge_snippets(list_json: &str, incoming_json: &str) -> BridgeResult {
    let mut list: Vec<Snippet> = parse_arg("list_json", list_json)?;
    let incoming: Vec<Snippet> = parse_arg("incoming_json", incoming_json)?;
    let added = dv::merge_snippets(&mut list, incoming);
    Ok(json!({ "snippets": list, "added": added }))
}

/// True when another snippet (not index `skip`; a negative `skip` skips none) already uses `trigger`.
pub fn dict_trigger_taken(snippets_json: &str, skip: i32, trigger: &str) -> BridgeResult {
    let snippets: Vec<Snippet> = parse_arg("snippets_json", snippets_json)?;
    Ok(Value::Bool(dv::trigger_taken(&snippets, usize::try_from(skip).unwrap_or(usize::MAX), trigger)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn budget_for(stt: &str, words: &[&str]) -> Value {
        let cfg = json!({ "stt": stt_json(stt), "dictionary": words });
        dict_budget(&cfg.to_string()).unwrap()
    }

    fn stt_json(spec: &str) -> Value {
        let (provider, model) = spec.split_once(':').unwrap_or((spec, ""));
        if model.is_empty() { json!({ "provider": provider }) } else { json!({ "provider": provider, "models": { provider: model } }) }
    }

    #[test]
    fn add_words_parses_and_dedupes() {
        let v = dict_add_words(r#"["OpenAI"]"#, " openai, Priya ;kubectl\n\nPRIYA , ").unwrap();
        assert_eq!(v, json!({ "words": ["OpenAI", "Priya", "kubectl"], "added": 2 }));
        let v = dict_add_words("[]", " , ;\n").unwrap();
        assert_eq!(v, json!({ "words": [], "added": 0 }));
    }

    #[test]
    fn add_words_malformed_existing_is_an_error() {
        assert!(dict_add_words("nope", "a").is_err());
        assert!(dict_add_words(r#"{"a":1}"#, "a").is_err());
    }

    #[test]
    fn filter_is_case_insensitive_substring() {
        let w = r#"["OpenWhispr","Priya","whisper"]"#;
        assert_eq!(dict_filter(w, "WHISP").unwrap(), json!([0, 2]));
        assert_eq!(dict_filter(w, "").unwrap(), json!([0, 1, 2]));
        assert_eq!(dict_filter(w, "  ").unwrap(), json!([0, 1, 2]));
        assert_eq!(dict_filter(w, "zzz").unwrap(), json!([]));
        assert!(dict_filter("[", "a").is_err());
    }

    #[test]
    fn budget_warning_text_for_openai_whisper() {
        let many: Vec<String> = (0..200).map(|i| format!("wordnumber{i:03}")).collect();
        let refs: Vec<&str> = many.iter().map(String::as_str).collect();
        let v = budget_for("openai:whisper-1", &refs);
        assert_eq!(v["provider"], "OpenAI");
        assert_eq!(v["maxChars"], 900);
        assert!(v["maxTerms"].is_null());
        assert_eq!(v["unused"], false);
        assert_eq!(v["total"], 200);
        let fitting = v["fitting"].as_u64().unwrap();
        assert!(fitting < 200 && fitting > 0);
        assert_eq!(
            v["warning"].as_str().unwrap(),
            format!("OpenAI accepts about 900 characters of hints, so only the first {fitting} of 200 words are sent. Remove rarely used words to stay under the limit.")
        );
    }

    #[test]
    fn budget_for_gpt4o_is_larger_and_warns_less() {
        let many: Vec<String> = (0..200).map(|i| format!("wordnumber{i:03}")).collect();
        let refs: Vec<&str> = many.iter().map(String::as_str).collect();
        let v = budget_for("openai:gpt-4o-transcribe", &refs);
        assert_eq!(v["maxChars"], 8000);
        assert_eq!(v["fitting"], 200);
        assert!(v["warning"].is_null());
    }

    #[test]
    fn budget_for_corti_ignores_the_dictionary() {
        let v = budget_for("corti", &["alpha", "beta"]);
        assert_eq!(v["provider"], "Corti");
        assert_eq!(v["unused"], true);
        assert_eq!(v["fitting"], 0);
        assert_eq!(v["total"], 2);
        assert_eq!(v["warning"], "Corti does not use a custom dictionary, so these words only help the local cleanup step.");
    }

    #[test]
    fn budget_counts_terms_for_term_limited_providers_and_snippet_triggers() {
        let cfg = json!({
            "stt": { "provider": "deepgram" },
            "dictionary": ["alpha", "ALPHA", "beta"],
            "snippets": [{ "trigger": "my email", "replacement": "x" }, { "trigger": "Beta", "replacement": "y" }],
        });
        let v = dict_budget(&cfg.to_string()).unwrap();
        assert_eq!(v["maxTerms"], 100);
        assert!(v["maxChars"].is_null());
        assert_eq!(v["total"], 3); // alpha, beta, my email
        assert_eq!(v["fitting"], 3);
        assert!(v["warning"].is_null());
    }

    #[test]
    fn budget_without_words_has_no_warning_and_garbage_config_means_defaults() {
        let v = dict_budget("garbage").unwrap();
        assert_eq!(v["provider"], "OpenAI");
        assert_eq!(v["total"], 0);
        assert!(v["warning"].is_null());
    }

    #[test]
    fn import_of_a_word_array_splits_and_dedupes() {
        let v = dict_parse_import(r#"["x","y, z"]"#).unwrap();
        assert_eq!(v, json!({ "words": ["x", "y", "z"], "snippets": [] }));
    }

    #[test]
    fn import_of_an_object_with_dictionary_and_snippets() {
        let v = dict_parse_import(r#"{"dictionary":["Priya"],"snippets":[{"trigger":"sig","replacement":"Best, A"}]}"#).unwrap();
        assert_eq!(v, json!({ "words": ["Priya"], "snippets": [{ "trigger": "sig", "replacement": "Best, A" }] }));
    }

    #[test]
    fn import_of_bare_snippets() {
        let v = dict_parse_import(r#"[{"trigger":"t","replacement":"r"}]"#).unwrap();
        assert_eq!(v, json!({ "words": [], "snippets": [{ "trigger": "t", "replacement": "r" }] }));
    }

    #[test]
    fn import_of_plain_text_bom_and_broken_json() {
        assert_eq!(dict_parse_import("a, b\nc").unwrap(), json!({ "words": ["a", "b", "c"], "snippets": [] }));
        assert_eq!(dict_parse_import("\u{feff}a;b").unwrap(), json!({ "words": ["a", "b"], "snippets": [] }));
        assert_eq!(dict_parse_import("[oops").unwrap(), json!({ "words": ["[oops"], "snippets": [] }));
        assert_eq!(dict_parse_import("").unwrap(), json!({ "words": [], "snippets": [] }));
    }

    #[test]
    fn exports_round_trip_through_import() {
        let words = dict_export_words(r#"["Priya","Zoë"]"#).unwrap();
        let text = words.as_str().unwrap();
        assert!(text.contains("\"dictionary\""));
        assert_eq!(dict_parse_import(text).unwrap()["words"], json!(["Priya", "Zoë"]));
        let snips = dict_export_snippets(r#"[{"trigger":"sig","replacement":"Best,\nA"}]"#).unwrap();
        assert!(snips.as_str().unwrap().contains("\"snippets\""));
        assert_eq!(dict_parse_import(snips.as_str().unwrap()).unwrap()["snippets"], json!([{ "trigger": "sig", "replacement": "Best,\nA" }]));
    }

    #[test]
    fn exports_reject_malformed_input() {
        assert!(dict_export_words("x").is_err());
        assert!(dict_export_snippets(r#"["a"]"#).is_err());
    }

    #[test]
    fn merge_skips_blank_and_duplicate_triggers() {
        let list = r#"[{"trigger":"my email","replacement":"a@b.c"}]"#;
        let incoming = r#"[
            {"trigger":" MY EMAIL ","replacement":"dup"},
            {"trigger":"  sig  ","replacement":"Best"},
            {"trigger":"","replacement":"blank trigger"},
            {"trigger":"empty","replacement":"   "},
            {"trigger":"sig","replacement":"second sig"}
        ]"#;
        let v = dict_merge_snippets(list, incoming).unwrap();
        assert_eq!(v, json!({ "snippets": [{ "trigger": "my email", "replacement": "a@b.c" }, { "trigger": "sig", "replacement": "Best" }], "added": 1 }));
    }

    #[test]
    fn merge_rejects_malformed_input() {
        assert!(dict_merge_snippets("[", "[]").is_err());
        assert!(dict_merge_snippets("[]", r#"[{"trigger":1}]"#).is_err());
    }

    #[test]
    fn trigger_taken_honours_skip() {
        let s = r#"[{"trigger":"a b","replacement":"1"},{"trigger":"My Email","replacement":"2"}]"#;
        assert_eq!(dict_trigger_taken(s, 1, " my email ").unwrap(), json!(false), "a snippet may keep its own trigger");
        assert_eq!(dict_trigger_taken(s, 0, " my email ").unwrap(), json!(true));
        assert_eq!(dict_trigger_taken(s, -1, "A B").unwrap(), json!(true), "a negative skip skips nothing");
        assert_eq!(dict_trigger_taken(s, 0, "   ").unwrap(), json!(false));
        assert!(dict_trigger_taken("x", 0, "a").is_err());
    }
}
