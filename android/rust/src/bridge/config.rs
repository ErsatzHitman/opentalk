//! Lenient parsing of the projected core config JSON (PLAN 5.5).
//!
//! Kotlin sends `OtConfig.toCoreJson()`, so a clean file parses strictly. When it does not, the call is
//! still served: the text is read as a JSON object and the config is rebuilt key by key on top of the
//! defaults, keeping a top-level key only when the result still deserialises as a [`Config`]. Rejected
//! key NAMES are logged, never values (they can hold dictionary words, snippets and prompts).
use crate::core::config::Config;
use serde_json::Value;

/// Parses `json` into a [`Config`]; never fails.
pub fn parse_config(json: &str) -> Config {
    if let Ok(c) = serde_json::from_str::<Config>(json) {
        return c;
    }
    let (cfg, dropped) = recover(json);
    if dropped.is_empty() {
        crate::log_warn!("core config was not a usable JSON object; using defaults");
    } else {
        crate::log_warn!("core config: dropped unusable keys: {}", dropped.join(", "));
    }
    cfg
}

/// The key-by-key recovery. Returns the config and the names of the rejected top-level keys (empty for
/// input that is not a JSON object at all, which yields the defaults).
pub(crate) fn recover(json: &str) -> (Config, Vec<String>) {
    let Ok(Value::Object(entries)) = serde_json::from_str::<Value>(json) else {
        return (Config::default(), Vec::new());
    };
    let Ok(Value::Object(mut base)) = serde_json::to_value(Config::default()) else {
        return (Config::default(), Vec::new());
    };
    let mut dropped = Vec::new();
    for (key, value) in entries {
        let previous = base.insert(key.clone(), value);
        if serde_json::from_value::<Config>(Value::Object(base.clone())).is_ok() {
            continue;
        }
        // Reject this key: restore what was there (nothing for a key unknown to `Config`).
        match previous {
            Some(p) => {
                base.insert(key.clone(), p);
            }
            None => {
                base.remove(&key);
            }
        }
        dropped.push(key);
    }
    (serde_json::from_value::<Config>(Value::Object(base)).unwrap_or_default(), dropped)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::config::{FillerMode, SttProviderId, Theme};

    #[test]
    fn clean_input_parses_strictly() {
        let c = parse_config(r#"{"language":"de","filler_mode":"aggressive","dictionary":["a","b"]}"#);
        assert_eq!(c.language, "de");
        assert_eq!(c.filler_mode, FillerMode::Aggressive);
        assert_eq!(c.dictionary, vec!["a", "b"]);
    }

    #[test]
    fn empty_object_is_the_defaults() {
        assert_eq!(parse_config("{}"), Config::default());
    }

    #[test]
    fn mistyped_key_drops_only_that_key() {
        // The desktop `mic_device_id` is a string; a number must cost only that key.
        let json = r#"{"mic_device_id":5,"language":"fr","filler_mode":"off","dictionary":["x"]}"#;
        assert!(serde_json::from_str::<Config>(json).is_err());
        let (c, dropped) = recover(json);
        assert_eq!(dropped, vec!["mic_device_id"]);
        assert_eq!(c.mic_device_id, None);
        assert_eq!(c.language, "fr");
        assert_eq!(c.filler_mode, FillerMode::Off);
        assert_eq!(c.dictionary, vec!["x"]);
        assert_eq!(parse_config(json), c);
    }

    #[test]
    fn bad_stt_drops_only_stt() {
        let json = r#"{"stt":{"provider":"not-a-provider"},"dictionary":["Zoë"],"filler_mode":"aggressive","theme":"dark"}"#;
        let (c, dropped) = recover(json);
        assert_eq!(dropped, vec!["stt"]);
        assert_eq!(c.stt.provider, SttProviderId::default());
        assert_eq!(c.dictionary, vec!["Zoë"]);
        assert_eq!(c.filler_mode, FillerMode::Aggressive);
        assert_eq!(c.theme, Theme::Dark);
    }

    #[test]
    fn stt_with_a_mistyped_field_is_dropped_whole() {
        let (c, dropped) = recover(r#"{"stt":{"timeout_ms":"slow"},"language":"es"}"#);
        assert_eq!(dropped, vec!["stt"]);
        assert_eq!(c.stt, Config::default().stt);
        assert_eq!(c.language, "es");
    }

    #[test]
    fn several_bad_keys_are_all_dropped() {
        let (c, dropped) = recover(r#"{"theme":42,"dictionary":"nope","snippets":[1],"language":"it"}"#);
        assert_eq!(dropped, vec!["dictionary", "snippets", "theme"]); // serde_json's map is sorted
        assert_eq!(c.language, "it");
        assert!(c.dictionary.is_empty() && c.snippets.is_empty());
    }

    #[test]
    fn unknown_keys_are_harmless() {
        let (c, dropped) = recover(r#"{"bubble":{"size_dp":40},"language":"pt"}"#);
        assert!(dropped.is_empty());
        assert_eq!(c.language, "pt");
    }

    #[test]
    fn garbage_gives_defaults() {
        for input in ["", "   ", "not json", "{", "[1,2,3]", "\"str\"", "42", "null", "true"] {
            assert_eq!(parse_config(input), Config::default(), "input {input:?}");
        }
    }
}
