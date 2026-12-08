//! Contract test shared with Kotlin's `CoreConfigContractTest`: `testdata/core_config_full.json` is
//! `OtConfig.toCoreJson()` of `Fixtures.fullyPopulatedConfig()`. Here the SAME file must parse with the
//! STRICT `serde_json::from_str::<Config>` (no lenient recovery) and every non-default value must land,
//! so a renamed or retyped key breaks one side of the contract loudly.
use opentalk_android::core::config::{
    ActivationMode, Config, FillerMode, LlmProviderId, Snippet, SttEngine, SttProviderId, Theme,
};

const FIXTURE: &str = include_str!("../../testdata/core_config_full.json");

fn parsed() -> Config {
    serde_json::from_str::<Config>(FIXTURE).expect("the golden core config must parse strictly")
}

#[test]
fn golden_fixture_parses_strictly() {
    let _ = parsed();
}

#[test]
fn top_level_values_land() {
    let c = parsed();
    assert_eq!(c.version, 2);
    assert_eq!(c.theme, Theme::Dark);
    assert!(!c.audio_cues);
    assert!(!c.pause_media);
    assert!(!c.auto_paste);
    assert!(c.keep_in_clipboard);
    assert!(!c.smart_spacing);
    assert!(!c.show_app_bubble);
    assert_eq!(c.language, "de");
    assert_eq!(c.activation_mode, ActivationMode::Hold);
    assert_eq!(c.filler_mode, FillerMode::Aggressive);
    assert!(!c.fuzzy_dictionary);
    assert!(c.spoken_line_breaks);
    assert_eq!(c.rewrite_trigger, "make it shorter");
    assert_eq!(c.dictionary, vec!["OpenTalk", "Kubernetes", "Zo\u{eb}"]);
    assert_eq!(
        c.snippets,
        vec![
            Snippet { trigger: "my email".into(), replacement: "me@example.com".into() },
            Snippet { trigger: "sig".into(), replacement: "Best,\nAlex".into() },
        ]
    );
    assert!(!c.history_enabled);
    assert_eq!(c.history_retention_days, 30);
    assert!(!c.keep_failed_audio);
    assert!(c.save_discarded);
}

#[test]
fn stt_values_land() {
    let s = parsed().stt;
    assert_eq!(s.engine, SttEngine::Local);
    assert_eq!(s.local_model, "base.en");
    assert_eq!(s.provider, SttProviderId::Groq);
    assert_eq!(s.models.get(&SttProviderId::Openai).map(String::as_str), Some("gpt-4o-transcribe"));
    assert_eq!(s.models.get(&SttProviderId::Groq).map(String::as_str), Some("whisper-large-v3"));
    assert!(s.prefer_streaming);
    assert_eq!(s.custom_base_url, "https://stt.example.com/v1");
    assert_eq!(s.custom_model, "my-whisper");
    assert_eq!(s.corti_environment, "eu");
    assert_eq!(s.corti_tenant, "acme");
    assert_eq!(s.timeout_ms, 45_000);
}

#[test]
fn ai_cleanup_values_land() {
    let a = parsed().ai_cleanup;
    assert!(a.enabled);
    assert_eq!(a.provider, LlmProviderId::Anthropic);
    assert_eq!(a.models.get(&LlmProviderId::Anthropic).map(String::as_str), Some("claude-haiku-4-5"));
    assert_eq!(a.models.get(&LlmProviderId::Openai).map(String::as_str), Some("gpt-4o-mini"));
    assert_eq!(a.rewrite_models.get(&LlmProviderId::Anthropic).map(String::as_str), Some("claude-sonnet-4-5"));
    assert_eq!(a.rewrite_azure_deployment, "rw-deploy");
    assert_eq!(a.custom_base_url, "http://localhost:11434/v1");
    assert_eq!(a.custom_prompt, "Fix grammar only.");
    assert_eq!(a.timeout_ms, 6_000);
    assert!(!a.rewrite_enabled);
    assert_eq!(a.rewrite_timeout_ms, 20_000);
    assert_eq!(a.azure_endpoint, "https://res.openai.azure.com");
    assert_eq!(a.azure_deployment, "gpt-deploy");
    assert_eq!(a.azure_api_version, "2025-04-01-preview");
    assert_eq!(a.azure_model, "gpt-5-mini");
    assert_eq!(a.bedrock_region, "eu-west-1");
    assert_eq!(a.vertex_project, "proj-1");
    assert_eq!(a.vertex_location, "europe-west4");
}

#[test]
fn fixture_has_no_android_only_keys() {
    let v: serde_json::Value = serde_json::from_str(FIXTURE).unwrap();
    let obj = v.as_object().unwrap();
    for key in ["bubble", "mic_device_android", "mic_device_android_key"] {
        assert!(!obj.contains_key(key), "android-only key {key} must not reach Rust");
    }
}

#[test]
fn every_fixture_key_is_a_real_desktop_key() {
    // Round-trips through the desktop struct: any key the struct does not know would be silently dropped
    // by serde, so compare key sets at every level the fixture populates.
    let fixture: serde_json::Value = serde_json::from_str(FIXTURE).unwrap();
    let back = serde_json::to_value(parsed()).unwrap();
    for (k, v) in fixture.as_object().unwrap() {
        let b = back.get(k).unwrap_or_else(|| panic!("desktop Config lacks top-level key {k}"));
        if let (Some(fo), Some(bo)) = (v.as_object(), b.as_object()) {
            for sub in fo.keys() {
                assert!(bo.contains_key(sub), "desktop Config lacks key {k}.{sub}");
            }
        }
    }
}
