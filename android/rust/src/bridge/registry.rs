//! `registries`, `default_config_json` -> `stt::registry`, `llm::registry`, `Config::default()`.
use super::{BridgeResult, to_value};
use crate::core::config::{Config, LlmProviderId, SttProviderId};
use crate::{llm, stt};
use serde_json::{Value, json};

/// The wire (kebab-case) id of a provider enum value.
fn wire<T: serde::Serialize>(id: &T) -> Value {
    serde_json::to_value(id).unwrap_or(Value::Null)
}

/// Both provider catalogues in the JSON shape of PLAN 5.5.
pub fn registries() -> BridgeResult {
    let stt: Vec<Value> = stt::registry::PROVIDERS
        .iter()
        .map(|p| {
            let models: Vec<Value> = p
                .models
                .iter()
                .map(|m| json!({ "id": m.id, "name": m.name, "desc": m.description, "streaming": m.streaming, "streamingOnly": m.streaming_only }))
                .collect();
            json!({
                "id": wire::<SttProviderId>(&p.id),
                "name": p.name,
                "secret": p.secret,
                "keyUrl": p.key_url,
                "defaultModel": stt::registry::default_model(p.id),
                "models": models,
            })
        })
        .collect();
    let llm: Vec<Value> = llm::registry::PROVIDERS
        .iter()
        .map(|p| {
            let models: Vec<Value> = p.models.iter().map(|m| json!({ "id": m, "name": m })).collect();
            json!({
                "id": wire::<LlmProviderId>(&p.id),
                "name": p.name,
                "baseUrl": p.base_url,
                "secret": p.secret,
                "keyUrl": p.key_url,
                "enterprise": p.enterprise,
                "defaultModel": llm::registry::default_model(p.id),
                "models": models,
            })
        })
        .collect();
    Ok(json!({ "stt": stt, "llm": llm }))
}

/// The object `serde_json::to_value(Config::default())`.
pub fn default_config_json() -> BridgeResult {
    to_value(&Config::default())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ids(v: &Value, key: &str) -> Vec<String> {
        v[key].as_array().unwrap().iter().map(|p| p["id"].as_str().unwrap().to_string()).collect()
    }

    #[test]
    fn all_provider_ids_are_present() {
        let v = registries().unwrap();
        let stt = ids(&v, "stt");
        assert_eq!(stt.len(), 11, "{stt:?}");
        for id in ["openai", "groq", "xai", "mistral", "gemini", "deepgram", "assemblyai", "openrouter", "corti", "tinfoil", "custom"] {
            assert!(stt.iter().any(|s| s == id), "missing stt provider {id}: {stt:?}");
        }
        let llm = ids(&v, "llm");
        assert_eq!(llm.len(), 9, "{llm:?}");
        for id in ["openai", "anthropic", "gemini", "groq", "openrouter", "custom", "azure-openai", "bedrock", "vertex"] {
            assert!(llm.iter().any(|s| s == id), "missing llm provider {id}: {llm:?}");
        }
    }

    #[test]
    fn stt_entries_carry_every_field() {
        let v = registries().unwrap();
        let openai = v["stt"].as_array().unwrap().iter().find(|p| p["id"] == "openai").unwrap();
        assert_eq!(openai["name"], "OpenAI");
        assert_eq!(openai["secret"], "openai");
        assert_eq!(openai["keyUrl"], "https://platform.openai.com/api-keys");
        let models = openai["models"].as_array().unwrap();
        assert!(!models.is_empty());
        assert_eq!(openai["defaultModel"], models[0]["id"]);
        for m in models {
            for key in ["id", "name", "desc"] {
                assert!(m[key].is_string(), "{m}");
            }
            for key in ["streaming", "streamingOnly"] {
                assert!(m[key].is_boolean(), "{m}");
            }
        }
    }

    #[test]
    fn streaming_only_models_are_flagged() {
        let v = registries().unwrap();
        let assembly = v["stt"].as_array().unwrap().iter().find(|p| p["id"] == "assemblyai").unwrap();
        assert!(assembly["models"].as_array().unwrap().iter().all(|m| m["streamingOnly"] == true));
        let any_streaming_only = v["stt"].as_array().unwrap().iter().flat_map(|p| p["models"].as_array().unwrap()).any(|m| m["streamingOnly"] == true);
        assert!(any_streaming_only);
    }

    #[test]
    fn llm_entries_carry_every_field() {
        let v = registries().unwrap();
        let azure = v["llm"].as_array().unwrap().iter().find(|p| p["id"] == "azure-openai").unwrap();
        assert_eq!(azure["enterprise"], true);
        assert_eq!(azure["baseUrl"], "");
        assert_eq!(azure["defaultModel"], "");
        assert_eq!(azure["models"], json!([]));
        let anthropic = v["llm"].as_array().unwrap().iter().find(|p| p["id"] == "anthropic").unwrap();
        assert_eq!(anthropic["baseUrl"], "https://api.anthropic.com/v1");
        assert_eq!(anthropic["defaultModel"], "claude-haiku-4-5");
        assert_eq!(anthropic["models"][0], json!({ "id": "claude-haiku-4-5", "name": "claude-haiku-4-5" }));
        assert_eq!(anthropic["enterprise"], false);
    }

    #[test]
    fn default_config_is_the_desktop_default_object() {
        let v = default_config_json().unwrap();
        assert!(v.is_object());
        assert_eq!(v["language"], "auto");
        assert_eq!(v["filler_mode"], "standard");
        assert_eq!(serde_json::from_value::<Config>(v).unwrap(), Config::default());
    }
}
