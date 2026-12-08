//! Public-API tests of the 25 bridge functions (PLAN 5.5): the documented examples, the shared contract
//! fixture through the config-taking calls, and "malformed non-config input is `Err`, never a panic".
use opentalk_android::bridge::{self, BridgeResult};
use serde_json::{Value, json};

const FIXTURE: &str = include_str!("../../testdata/core_config_full.json");

fn s(r: BridgeResult) -> String {
    r.expect("ok").as_str().expect("a string value").to_string()
}

#[test]
fn version_and_init() {
    assert_eq!(bridge::version().unwrap(), json!("0.1.0"));
    assert_eq!(bridge::init("/data/data/app/files").unwrap(), json!(true));
}

#[test]
fn cleanup_example_strips_fillers() {
    let out = s(bridge::cleanup("um so uh hello world", "{}", "", -1));
    assert!(!out.contains("um ") && !out.contains("uh"), "{out}");
    assert!(out.to_lowercase().contains("hello world"));
}

#[test]
fn cleanup_example_short_speech_hallucination_is_empty() {
    assert_eq!(s(bridge::cleanup("Thank you for watching", "{}", "", 300)), "");
}

#[test]
fn cleanup_accepts_the_golden_fixture_and_applies_its_dictionary() {
    let out = s(bridge::cleanup("ask kubernetes about zoe", FIXTURE, "", -1));
    assert!(out.contains("Kubernetes"), "{out}");
}

#[test]
fn detect_rewrite_examples() {
    let cfg = r#"{"ai_cleanup":{"rewrite_enabled":true},"rewrite_trigger":"rewrite this concisely"}"#;
    let m = bridge::detect_rewrite("send it tomorrow rewrite this concisely", cfg, "en").unwrap();
    assert_eq!((m["kind"].as_str(), m["body"].as_str()), (Some("match"), Some("send it tomorrow")));
    assert!(m["instructions"].is_null() && m["phraseProblem"].is_null());
    let only = bridge::detect_rewrite("rewrite this concisely", cfg, "en").unwrap();
    assert_eq!(only["kind"], "only_phrase");
    let guided = bridge::detect_rewrite("ship it friday rewrite this concisely and add a greeting", cfg, "en").unwrap();
    assert_eq!(guided["kind"], "match");
    assert_eq!(guided["body"], "ship it friday");
    assert_eq!(guided["instructions"], "add a greeting");
}

#[test]
fn detect_rewrite_respects_the_fixtures_disabled_rewrite() {
    let v = bridge::detect_rewrite("x y rewrite this concisely", FIXTURE, "").unwrap();
    assert_eq!(v["kind"], "no_match");
}

#[test]
fn check_trigger_phrase_and_word_count() {
    assert_eq!(s(bridge::check_trigger_phrase("rewrite this concisely", "standard", "en")), "");
    assert_eq!(s(bridge::check_trigger_phrase("shorten", "standard", "en")), "Use at least two words (six letters).");
    assert_eq!(bridge::rewrite_word_count("one two three").unwrap(), json!(3));
}

#[test]
fn dictionary_functions() {
    let snippets = r#"[{"trigger":"my email","replacement":"me@example.com"}]"#;
    assert_eq!(s(bridge::expand_snippets("mail my email now", snippets)), "mail me@example.com now");
    assert_eq!(bridge::hint_words(r#"["Zoe"]"#, snippets).unwrap(), json!(["Zoe", "my email"]));
    assert_eq!(s(bridge::build_stt_prompt(r#"["a","b"]"#, 50)), "a, b");
    assert_eq!(bridge::is_prompt_echo("alpha beta", "alpha, beta").unwrap(), json!(true));
}

#[test]
fn prompt_functions() {
    assert!(s(bridge::cleanup_system_prompt("", "en", "[]")).contains("transcript cleanup engine"));
    assert!(s(bridge::rewrite_system_prompt("en", "[]", "be formal")).contains("be formal"));
    assert!(s(bridge::user_message("cleanup", "hi")).contains("<transcript>\nhi\n</transcript>"));
}

#[test]
fn validate_and_sanitize() {
    let ok = bridge::validate("cleanup", "hello there friend", "Hello there, friend.").unwrap();
    assert_eq!(ok["ok"], true);
    let bad = bridge::validate("rewrite", "hello there friend", "").unwrap();
    assert_eq!(bad, json!({ "ok": false, "error": "empty rewrite" }));
    assert_eq!(s(bridge::sanitize("<think>x</think>Hi", "hi")), "Hi");
}

#[test]
fn registries_and_default_config() {
    let r = bridge::registries().unwrap();
    assert_eq!(r["stt"].as_array().unwrap().len(), 11);
    assert_eq!(r["llm"].as_array().unwrap().len(), 9);
    let d = bridge::default_config_json().unwrap();
    assert_eq!(d["language"], "auto");
}

#[test]
fn dict_budget_over_the_fixture_uses_the_groq_limit() {
    let v = bridge::dict_budget(FIXTURE).unwrap();
    assert_eq!(v["provider"], "Groq");
    assert_eq!(v["maxChars"], 890);
    assert_eq!(v["unused"], false);
    // dictionary (3) + snippet triggers "my email", "sig"
    assert_eq!(v["total"], 5);
    assert_eq!(v["fitting"], 5);
    assert!(v["warning"].is_null());
}

#[test]
fn dict_roundtrip_functions() {
    let added = bridge::dict_add_words(r#"["Alpha"]"#, "alpha, Beta").unwrap();
    assert_eq!(added, json!({ "words": ["Alpha", "Beta"], "added": 1 }));
    assert_eq!(bridge::dict_filter(r#"["Alpha","Beta"]"#, "et").unwrap(), json!([1]));
    let imported = bridge::dict_parse_import(&s(bridge::dict_export_words(r#"["Alpha","Beta"]"#))).unwrap();
    assert_eq!(imported["words"], json!(["Alpha", "Beta"]));
    let sn = r#"[{"trigger":"sig","replacement":"Best"}]"#;
    let exported = s(bridge::dict_export_snippets(sn));
    assert_eq!(bridge::dict_parse_import(&exported).unwrap()["snippets"], serde_json::from_str::<Value>(sn).unwrap());
    let merged = bridge::dict_merge_snippets(sn, r#"[{"trigger":"SIG","replacement":"x"},{"trigger":"new","replacement":"y"}]"#).unwrap();
    assert_eq!(merged["added"], 1);
    assert_eq!(bridge::dict_trigger_taken(sn, 0, "sig").unwrap(), json!(false));
    assert_eq!(bridge::dict_trigger_taken(sn, -1, "SIG").unwrap(), json!(true));
}

/// Every function that takes a non-config JSON argument answers `Err` for garbage, and never panics.
#[test]
fn malformed_non_config_input_is_an_error_everywhere() {
    let garbage = ["", "{", "not json", "[1,2", "{\"a\":", "null", "42", "\"str\""];
    for g in garbage {
        let results: Vec<(&str, BridgeResult)> = vec![
            ("expand_snippets", bridge::expand_snippets("t", g)),
            ("hint_words/dictionary", bridge::hint_words(g, "[]")),
            ("hint_words/snippets", bridge::hint_words("[]", g)),
            ("build_stt_prompt", bridge::build_stt_prompt(g, 10)),
            ("cleanup_system_prompt", bridge::cleanup_system_prompt("", "", g)),
            ("rewrite_system_prompt", bridge::rewrite_system_prompt("", g, "")),
            ("dict_add_words", bridge::dict_add_words(g, "a")),
            ("dict_filter", bridge::dict_filter(g, "a")),
            ("dict_export_words", bridge::dict_export_words(g)),
            ("dict_export_snippets", bridge::dict_export_snippets(g)),
            ("dict_merge_snippets/list", bridge::dict_merge_snippets(g, "[]")),
            ("dict_merge_snippets/incoming", bridge::dict_merge_snippets("[]", g)),
            ("dict_trigger_taken", bridge::dict_trigger_taken(g, 0, "a")),
        ];
        for (name, r) in results {
            assert!(r.is_err(), "{name} accepted {g:?}: {r:?}");
        }
    }
    assert!(bridge::user_message("bogus", "x").is_err());
    assert!(bridge::validate("bogus", "a", "b").is_err());
    assert!(bridge::check_trigger_phrase("some phrase here", "bogus", "en").is_err());
}

/// Config-taking calls never fail on a bad config: they fall back to the defaults.
#[test]
fn config_taking_calls_are_lenient() {
    for g in ["", "{", "garbage", "[]", "{\"stt\":{\"provider\":\"nope\"}}", "{\"dictionary\":5}"] {
        assert!(bridge::cleanup("hello world", g, "", -1).is_ok(), "cleanup {g:?}");
        assert!(bridge::detect_rewrite("hello world", g, "").is_ok(), "detect_rewrite {g:?}");
        assert!(bridge::dict_budget(g).is_ok(), "dict_budget {g:?}");
    }
}

/// A bad config argument must not appear in the error text of a bad non-config argument.
#[test]
fn error_text_never_echoes_dictated_content() {
    let err = bridge::dict_filter("[\"my secret dictated words\"", "x").unwrap_err();
    assert!(!err.contains("secret"), "{err}");
}
