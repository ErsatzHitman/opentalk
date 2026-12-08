//! `cleanup_system_prompt`, `rewrite_system_prompt`, `user_message` -> `llm::prompt`.
use super::{BridgeResult, parse_arg};
use crate::llm::prompt;
use serde_json::Value;

pub fn cleanup_system_prompt(custom_prompt: &str, lang: &str, hints_json: &str) -> BridgeResult {
    let hints: Vec<String> = parse_arg("hints_json", hints_json)?;
    Ok(Value::String(prompt::system_prompt(custom_prompt, lang, &hints)))
}

/// `instructions` "" (or blank) = none; otherwise the "EXTRA INSTRUCTIONS" block is appended.
pub fn rewrite_system_prompt(lang: &str, hints_json: &str, instructions: &str) -> BridgeResult {
    let hints: Vec<String> = parse_arg("hints_json", hints_json)?;
    let mut text = prompt::rewrite_system_prompt(lang, &hints);
    if !instructions.trim().is_empty() {
        prompt::push_rewrite_instructions(&mut text, instructions);
    }
    Ok(Value::String(text))
}

/// `kind`: `cleanup` | `rewrite` | `guided`.
pub fn user_message(kind: &str, text: &str) -> BridgeResult {
    Ok(Value::String(match kind {
        "cleanup" => prompt::user_message(text),
        "rewrite" => prompt::rewrite_user_message(text),
        "guided" => prompt::rewrite_user_message_with_instructions(text),
        other => return Err(format!("unknown message kind {other:?}")),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(v: BridgeResult) -> String {
        v.unwrap().as_str().unwrap().to_string()
    }

    #[test]
    fn cleanup_prompt_default_has_language_and_hints() {
        let p = s(cleanup_system_prompt("", "de", r#"["Kubernetes","Zoë"]"#));
        assert!(p.starts_with(prompt::DEFAULT_CLEANUP_PROMPT.replace("{{agentName}}", "Assistant").as_str()));
        assert!(p.contains(&prompt::language_instruction("de")));
        assert!(p.contains(prompt::DICTIONARY_SUFFIX.trim()));
        assert!(p.ends_with("Kubernetes, Zoë"));
    }

    #[test]
    fn cleanup_prompt_custom_replaces_the_default_and_substitutes_the_agent_name() {
        let p = s(cleanup_system_prompt("Be {{agentName}}.", "", "[]"));
        assert_eq!(p, "Be Assistant.");
        let blank = s(cleanup_system_prompt("   ", "", "[]"));
        assert!(blank.starts_with("You are a transcript cleanup engine"));
    }

    #[test]
    fn cleanup_prompt_ignores_blank_hints() {
        assert!(!s(cleanup_system_prompt("x", "", r#"["", "  "]"#)).contains(prompt::DICTIONARY_SUFFIX.trim()));
    }

    #[test]
    fn rewrite_prompt_without_and_with_instructions() {
        let plain = s(rewrite_system_prompt("en", "[]", ""));
        assert!(plain.starts_with("You are a text-rewriting engine"));
        assert!(!plain.contains("EXTRA INSTRUCTIONS"));
        assert_eq!(s(rewrite_system_prompt("en", "[]", "   ")), plain);
        let guided = s(rewrite_system_prompt("en", r#"["Zoë"]"#, " make it formal "));
        assert!(guided.contains("EXTRA INSTRUCTIONS"));
        assert!(guided.ends_with("<instructions>\nmake it formal\n</instructions>"));
        assert!(guided.contains("Zoë"));
    }

    #[test]
    fn malformed_hints_are_an_error() {
        assert!(cleanup_system_prompt("", "", "Kubernetes").is_err());
        assert!(rewrite_system_prompt("", "{", "").is_err());
        assert!(cleanup_system_prompt("", "", r#"[1]"#).is_err());
    }

    #[test]
    fn user_messages_per_kind() {
        assert_eq!(s(user_message("cleanup", "hi there")), "<transcript>\nhi there\n</transcript>\n\nOutput only the cleaned transcript.");
        assert_eq!(s(user_message("rewrite", "hi there")), "<transcript>\nhi there\n</transcript>\n\nOutput only the concise rewrite.");
        assert_eq!(
            s(user_message("guided", "hi there")),
            "<transcript>\nhi there\n</transcript>\n\nOutput only the rewrite, following the extra instructions."
        );
    }

    #[test]
    fn unknown_kind_is_an_error() {
        assert!(user_message("polish", "x").is_err());
        assert!(user_message("", "x").is_err());
    }
}
