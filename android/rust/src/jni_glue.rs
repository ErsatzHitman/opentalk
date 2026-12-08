//! JNI glue (android targets only): the 25 `Java_com_opentalk_android_OpenTalkCore_*` functions.
//!
//! Every function converts its arguments, runs the matching `bridge::*` function inside
//! `catch_unwind(AssertUnwindSafe(..))` and returns a UTF-8 JSON envelope as a Java string:
//! `{"ok":true,"value":<json>}` or `{"ok":false,"error":"<message>"}`. A Rust panic therefore never
//! reaches Kotlin. If building the Java string itself fails the function returns null, which the
//! Kotlin side treats as an error. Nothing here ever logs argument values (they are dictated text).
//!
//! The symbol names are the contract with `com.opentalk.android.OpenTalkCore` (a Kotlin `object` with
//! `@JvmStatic external fun`), so they must not be renamed (the R8 keep rules protect the Kotlin side).
#![allow(non_snake_case)]

use crate::bridge::{self, BridgeResult};
use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jint, jlong, jstring};
use serde_json::json;
use std::panic::{AssertUnwindSafe, catch_unwind};

fn error_envelope(message: &str) -> String {
    json!({ "ok": false, "error": message }).to_string()
}

/// The default panic hook prints the panic message before the unwind starts, and a slice or char-boundary panic in the
/// reused desktop code embeds the offending string (dictated or config text), which would end up in logcat. The hook is
/// replaced once by one that emits nothing: `catch_unwind` below already turns every panic into a fixed error envelope.
fn silence_panic_messages() {
    static ONCE: std::sync::Once = std::sync::Once::new();
    ONCE.call_once(|| std::panic::set_hook(Box::new(|_| {})));
}

/// Runs `f` panic-safely and renders the envelope.
fn envelope(f: impl FnOnce() -> BridgeResult) -> String {
    silence_panic_messages();
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(value)) => json!({ "ok": true, "value": value }).to_string(),
        Ok(Err(message)) => error_envelope(&message),
        Err(_) => error_envelope("internal error (panic)"),
    }
}

fn reply(env: &mut JNIEnv<'_>, body: String) -> jstring {
    match env.new_string(body) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn read_string(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Result<String, String> {
    env.get_string(s).map(String::from).map_err(|_| "invalid string argument".to_string())
}

/// Declares one JNI function: argument kinds are `s` (java String -> `&str`), `i` (jint) and `l` (jlong).
macro_rules! jni_fn {
    (@ty s) => { JString<'l> };
    (@ty i) => { jint };
    (@ty l) => { jlong };
    (@get s, $env:ident, $v:ident) => { match read_string(&mut $env, &$v) { Ok(v) => v, Err(e) => return reply(&mut $env, error_envelope(&e)) } };
    (@get i, $env:ident, $v:ident) => { $v };
    (@get l, $env:ident, $v:ident) => { $v };
    (@pass s, $v:ident) => { &$v };
    (@pass i, $v:ident) => { $v };
    (@pass l, $v:ident) => { $v };
    ($sym:ident => $f:ident ( $( $kind:tt $arg:ident ),* )) => {
        #[unsafe(no_mangle)]
        pub extern "system" fn $sym<'l>(mut env: JNIEnv<'l>, _class: JClass<'l> $(, $arg: jni_fn!(@ty $kind))*) -> jstring {
            $( let $arg = jni_fn!(@get $kind, env, $arg); )*
            let body = envelope(|| bridge::$f($( jni_fn!(@pass $kind, $arg) ),*));
            reply(&mut env, body)
        }
    };
}

jni_fn!(Java_com_opentalk_android_OpenTalkCore_init => init(s files_dir));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_version => version());
jni_fn!(Java_com_opentalk_android_OpenTalkCore_cleanup => cleanup(s text, s config_json, s detected_lang, l speech_ms));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_detectRewrite => detect_rewrite(s cleaned_text, s config_json, s lang));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_checkTriggerPhrase => check_trigger_phrase(s phrase, s filler_mode, s lang));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_rewriteWordCount => rewrite_word_count(s text));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_expandSnippets => expand_snippets(s text, s snippets_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_hintWords => hint_words(s dictionary_json, s snippets_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_buildSttPrompt => build_stt_prompt(s words_json, i max_chars));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_isPromptEcho => is_prompt_echo(s text, s prompt));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_cleanupSystemPrompt => cleanup_system_prompt(s custom_prompt, s lang, s hints_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_rewriteSystemPrompt => rewrite_system_prompt(s lang, s hints_json, s instructions));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_userMessage => user_message(s kind, s text));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_validate => validate(s kind, s input, s output));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_sanitize => sanitize(s output, s raw));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_registries => registries());
jni_fn!(Java_com_opentalk_android_OpenTalkCore_defaultConfigJson => default_config_json());
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictAddWords => dict_add_words(s existing_json, s input));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictFilter => dict_filter(s words_json, s query));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictBudget => dict_budget(s config_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictParseImport => dict_parse_import(s text));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictExportWords => dict_export_words(s words_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictExportSnippets => dict_export_snippets(s snippets_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictMergeSnippets => dict_merge_snippets(s list_json, s incoming_json));
jni_fn!(Java_com_opentalk_android_OpenTalkCore_dictTriggerTaken => dict_trigger_taken(s snippets_json, i skip, s trigger));
