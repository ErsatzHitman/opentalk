//! End-to-end tests that drive the real executable.
//!
//! - `transcribe_file_*`: headless pipeline against the in-repo mock STT server (no network). The
//!   same mock answers `/chat/completions`, so the voice rewrite runs end to end without a provider.
//! - `live_*` (ignored): OpenRouter, `:free` models only, key via `OPENTALK_SECRET_OPENROUTER`.
//!   They print VERIFIED / UNVERIFIED / FAILED; `OPENTALK_LIVE_REQUIRE=1` turns UNVERIFIED into a failure.
//! - `desktop_cancel_*` (ignored): the real daemon, cancelled at awkward moments.
//! - `desktop_e2e_notepad*` (ignored, Windows): `tests/e2e.ps1` - daemon + injected WAV + paste into Notepad.
//! - `desktop_e2e_textedit*`, `desktop_e2e_no_text_field` (ignored, macOS): the same with the real
//!   hotkey and TextEdit (`tests/common/e2e_mac.rs`).
//!
//! `OPENTALK_E2E_EXE` tests another build (an installed or signed one) instead of cargo's.
use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};

#[allow(dead_code)]
#[path = "common/live.rs"]
mod live;
use live::{Live, report_live, try_model};

#[cfg(target_os = "macos")]
#[path = "common/e2e_mac.rs"]
mod desktop;
#[cfg(windows)]
#[path = "common/e2e_win.rs"]
mod desktop;
use desktop::{daemon_ready, post_to_daemon};

/// The executable under test.
fn exe() -> &'static str {
    static PATH: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    PATH.get_or_init(|| std::env::var("OPENTALK_E2E_EXE").unwrap_or_else(|_| env!("CARGO_BIN_EXE_opentalk").into()))
}

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures").join(name)
}

/// A scratch `OPENTALK_HOME` that is removed on drop.
struct Home(PathBuf);

impl Home {
    fn new(tag: &str) -> Home {
        let dir = std::env::temp_dir().join(format!("opentalk-e2e-{tag}-{}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("temp home");
        Home(dir)
    }

    /// Write a (partial) config.json; unspecified settings keep their defaults.
    fn config(&self, json: &str) {
        std::fs::write(self.0.join("config.json"), json).expect("write config");
    }
}

impl Drop for Home {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// `opentalk --bench mock-stt`, killed on drop.
struct Mock {
    child: Child,
    url: String,
}

impl Mock {
    fn start() -> Mock {
        Mock::start_with(&[])
    }

    /// `extra`: more `--bench mock-stt` flags (`--text`, `--llm-text`, `--llm-status`, `--delay-ms`).
    fn start_with(extra: &[&str]) -> Mock {
        let mut child = Command::new(exe())
            .args(["--bench", "mock-stt", "--port", "0"])
            .args(extra)
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .expect("start mock");
        let mut line = String::new();
        BufReader::new(child.stdout.as_mut().expect("piped stdout")).read_line(&mut line).expect("mock banner");
        let url = line.trim().strip_prefix("listening ").unwrap_or_else(|| panic!("unexpected banner: {line:?}")).to_string();
        Mock { child, url }
    }
}

impl Drop for Mock {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

fn transcribe(home: &Home, args: &[&str], env: &[(&str, &str)]) -> (i32, serde_json::Value) {
    let mut cmd = Command::new(exe());
    cmd.arg("--transcribe-file").args(args).env("OPENTALK_HOME", &home.0).stdout(Stdio::piped()).stderr(Stdio::piped());
    for (k, v) in env {
        cmd.env(k, v);
    }
    let out = cmd.output().expect("run opentalk");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let json = stdout.lines().rev().find(|l| l.trim_start().starts_with('{')).unwrap_or("{}");
    (out.status.code().unwrap_or(-1), serde_json::from_str(json).unwrap_or_else(|e| panic!("bad JSON {json:?}: {e}")))
}

#[test]
fn transcribe_file_runs_the_whole_pipeline_against_a_mock() {
    let mock = Mock::start();
    let home = Home::new("tf");
    let wav = fixture("tts_fillers.wav");
    let (code, v) = transcribe(
        &home,
        &[wav.to_str().unwrap(), "--provider", "openai", "--model", "whisper-1", "--no-llm"],
        &[("OPENTALK_STT_BASE_URL", &mock.url), ("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456")],
    );
    assert_eq!(code, 0, "{v}");
    assert!(v["raw"].as_str().unwrap().starts_with("Um, so I think"), "{v}");
    let text = v["text"].as_str().unwrap();
    assert!(text.contains("ship the new release on Friday"), "{text}");
    let low = text.to_lowercase();
    for filler in ["um,", " uh,", "you know", "the the"] {
        assert!(!low.contains(filler), "'{filler}' survived: {text}");
    }
    assert_eq!(v["provider"], "openai");
    assert_eq!(v["model"], "whisper-1");
    assert_eq!(v["ai_cleaned"], false);
    for k in ["stt_ms", "cleanup_ms", "total_ms"] {
        assert!(v[k].is_number(), "{k} missing in {v}");
    }
}

#[test]
fn transcribe_file_reports_failures_as_json_with_a_nonzero_exit() {
    let home = Home::new("tf-err");
    let (code, v) = transcribe(&home, &["definitely-missing.wav"], &[]);
    assert_eq!(code, 1);
    assert!(v["error"].as_str().unwrap().contains("definitely-missing.wav"), "{v}");

    let (code, v) = transcribe(&home, &[fixture("tts_clean.wav").to_str().unwrap(), "--provider", "nope"], &[]);
    assert_eq!(code, 1);
    assert!(v["error"].as_str().unwrap().contains("unknown provider"), "{v}");
}

#[test]
fn silence_is_rejected_without_a_request() {
    let home = Home::new("tf-silence");
    // The base URL points nowhere: a network attempt would surface as a different error.
    let (code, v) = transcribe(
        &home,
        &[fixture("silence_2s.wav").to_str().unwrap(), "--provider", "openai"],
        &[("OPENTALK_STT_BASE_URL", "http://127.0.0.1:9"), ("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456")],
    );
    assert_eq!(code, 1);
    assert!(v["error"].as_str().unwrap().contains("no speech"), "{v}");
}

#[test]
fn bench_summary_of_an_empty_log_is_valid_json() {
    let home = Home::new("bench");
    let out = Command::new(exe()).args(["--bench", "latency"]).env("OPENTALK_HOME", &home.0).output().expect("run");
    let v: serde_json::Value = serde_json::from_str(String::from_utf8_lossy(&out.stdout).trim()).expect("json");
    assert_eq!(v["count"], 0);
}

// ---- voice rewrite, end to end against the mock ---------------------------------------------

const WORDY: &str = "So I was thinking that maybe we could possibly move the meeting from Thursday to Friday afternoon if that works for everyone because the client is out on Thursday.";

/// `--transcribe-file` on tts_fillers.wav with the STT and the LLM both served by `mock`.
fn rewrite_run(home: &Home, mock: &Mock, extra: &[&str]) -> (i32, serde_json::Value) {
    let wav = fixture("tts_fillers.wav");
    let mut args = vec![wav.to_str().unwrap(), "--provider", "openai", "--model", "whisper-1", "--no-llm"];
    args.extend_from_slice(extra);
    transcribe(
        home,
        &args,
        &[
            ("OPENTALK_STT_BASE_URL", &mock.url),
            ("OPENTALK_LLM_BASE_URL", &mock.url),
            ("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456"),
            ("OPENTALK_SECRET_OPENROUTER", "e2e-dummy-key-123456"),
        ],
    )
}

#[test]
fn transcribe_file_rewrites_when_the_phrase_ends_the_dictation() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said]);
    let home = Home::new("rw-ok");
    let (code, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(code, 0, "{v}");
    let (raw, text) = (v["raw"].as_str().unwrap(), v["text"].as_str().unwrap());
    assert!(raw.ends_with("Rewrite this concisely."), "raw keeps the phrase: {raw}");
    assert_eq!((v["rewritten"].clone(), v["rewrite"].clone()), (true.into(), "done".into()), "{v}");
    assert!(v["rewrite_error"].is_null());
    assert!(!text.to_lowercase().contains("rewrite") && !text.to_lowercase().contains("concisely"), "{text}");
    // The mock's deterministic rewrite keeps the first 60% of the BODY, so it is clearly shorter.
    assert!(text.split_whitespace().count() < WORDY.split_whitespace().count() * 7 / 10, "{text}");
    assert!(text.starts_with("So I was thinking"), "{text}");
    assert!(v["original"].as_str().unwrap().ends_with("Thursday."), "original is the deterministic body: {v}");
    assert_eq!(v["ai_cleaned"], false, "a rewrite is not an AI cleanup");
}

#[test]
fn transcribe_file_uses_the_fixed_llm_reply_and_ignores_the_cleanup_toggle() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said, "--llm-text", "Can we move the meeting from Thursday to Friday afternoon? The client is out on Thursday."]);
    let home = Home::new("rw-fixed");
    // `--no-llm` (AI cleanup off) is in rewrite_run's args: the rewrite still goes out.
    let (code, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(code, 0, "{v}");
    assert_eq!(v["text"], "Can we move the meeting from Thursday to Friday afternoon? The client is out on Thursday.");
    assert_eq!(v["rewritten"], true);
}

#[test]
fn transcribe_file_pastes_the_text_as_dictated_when_the_rewrite_fails() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said, "--llm-status", "500"]);
    let home = Home::new("rw-500");
    let (code, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(code, 0, "a failed rewrite never fails the dictation: {v}");
    assert_eq!(v["text"], WORDY.trim_end_matches('.').to_string() + ".", "the body, phrase removed: {v}");
    assert_eq!((v["rewritten"].clone(), v["rewrite"].clone()), (false.into(), "failed".into()));
    assert!(v["rewrite_error"].as_str().unwrap().contains("500"), "{v}");
}

#[test]
fn transcribe_file_falls_back_on_a_refusal_or_a_longer_answer() {
    let said = format!("{WORDY} Rewrite this concisely.");
    for reply in ["I'm sorry, but I can't help with that.", "Sure."] {
        let mock = Mock::start_with(&["--text", &said, "--llm-text", reply]);
        let home = Home::new("rw-bad");
        let (code, v) = rewrite_run(&home, &mock, &[]);
        assert_eq!(code, 0, "{v}");
        assert_eq!((v["rewritten"].clone(), v["rewrite"].clone()), (false.into(), "failed".into()), "{reply}: {v}");
        assert!(v["rewrite_error"].as_str().unwrap().contains("InvalidOutput"), "{v}");
        assert!(v["text"].as_str().unwrap().starts_with("So I was thinking"), "{v}");
    }
}

#[test]
fn transcribe_file_times_out_a_slow_rewrite_and_pastes_the_original() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said, "--delay-ms", "2000"]);
    let home = Home::new("rw-slow");
    home.config(r#"{"ai_cleanup":{"rewrite_timeout_ms":300}}"#);
    let started = std::time::Instant::now();
    let (code, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(code, 0, "{v}");
    assert_eq!((v["rewritten"].clone(), v["rewrite"].clone()), (false.into(), "failed".into()), "{v}");
    assert!(v["rewrite_error"].as_str().unwrap().contains("Timeout"), "{v}");
    assert!(v["text"].as_str().unwrap().starts_with("So I was thinking"), "{v}");
    // STT took 2 s; the rewrite gave up after ~0.3 s instead of waiting the 2 s for the mock.
    assert!(started.elapsed().as_millis() < 4_500, "{} ms", started.elapsed().as_millis());
}

#[test]
fn transcribe_file_without_the_phrase_is_unchanged() {
    let mock = Mock::start();
    let home = Home::new("rw-none");
    let (code, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(code, 0, "{v}");
    assert_eq!((v["rewritten"].clone(), v["rewrite"].clone()), (false.into(), "none".into()));
    assert!(v["text"].as_str().unwrap().contains("ship the new release on Friday"), "{v}");
}

#[test]
fn transcribe_file_no_rewrite_keeps_the_phrase_in_the_text() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said]);
    let home = Home::new("rw-off");
    let (code, v) = rewrite_run(&home, &mock, &["--no-rewrite"]);
    assert_eq!(code, 0, "{v}");
    assert_eq!(v["rewrite"], "none");
    assert!(v["text"].as_str().unwrap().ends_with("Rewrite this concisely."), "{v}");
    // The same switch lives in config.json.
    let home = Home::new("rw-off-cfg");
    home.config(r#"{"ai_cleanup":{"rewrite_enabled":false}}"#);
    let (_, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(v["rewrite"], "none");
    // An explicitly empty phrase turns it off as well.
    let home = Home::new("rw-empty");
    home.config(r#"{"rewrite_trigger":""}"#);
    let (_, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(v["rewrite"], "none");
}

#[test]
fn transcribe_file_custom_phrase() {
    let said = format!("{WORDY} Make it short.");
    let mock = Mock::start_with(&["--text", &said]);
    let home = Home::new("rw-custom");
    let (_, v) = rewrite_run(&home, &mock, &["--rewrite-trigger", "make it short"]);
    assert_eq!(v["rewritten"], true, "{v}");
    assert!(!v["text"].as_str().unwrap().to_lowercase().contains("make it short"), "{v}");
    // The stock phrase no longer fires when another one is configured.
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said]);
    let (_, v) = rewrite_run(&home, &mock, &["--rewrite-trigger", "make it short"]);
    assert_eq!(v["rewrite"], "none", "{v}");
}

#[test]
fn transcribe_file_only_the_phrase_pastes_nothing() {
    let mock = Mock::start_with(&["--text", "Rewrite this concisely."]);
    let home = Home::new("rw-only");
    let (code, v) = rewrite_run(&home, &mock, &[]);
    assert_eq!(code, 0, "{v}");
    assert_eq!((v["text"].clone(), v["rewrite"].clone(), v["rewritten"].clone()), ("".into(), "nothing".into(), false.into()), "{v}");
}

#[test]
fn transcribe_file_short_body_needs_no_llm() {
    // No LLM base override and no key: reaching the network would show up as a failed rewrite.
    let mock = Mock::start_with(&["--text", "Send it Friday. Rewrite this concisely."]);
    let home = Home::new("rw-short");
    let wav = fixture("tts_fillers.wav");
    let (code, v) = transcribe(
        &home,
        &[wav.to_str().unwrap(), "--provider", "openai", "--model", "whisper-1", "--no-llm"],
        &[("OPENTALK_STT_BASE_URL", &mock.url), ("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456"), ("OPENTALK_LLM_BASE_URL", "http://127.0.0.1:9")],
    );
    assert_eq!(code, 0, "{v}");
    assert_eq!((v["text"].clone(), v["rewrite"].clone()), ("Send it Friday.".into(), "skipped".into()), "{v}");
}

#[test]
fn transcribe_file_without_a_key_reports_not_configured_and_keeps_the_text() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said]);
    let home = Home::new("rw-nokey");
    let wav = fixture("tts_fillers.wav");
    let (code, v) = transcribe(
        &home,
        &[wav.to_str().unwrap(), "--provider", "openai", "--model", "whisper-1"],
        &[("OPENTALK_STT_BASE_URL", &mock.url), ("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456"), ("OPENTALK_LLM_BASE_URL", &mock.url)],
    );
    assert_eq!(code, 0, "{v}");
    assert_eq!(v["rewrite"], "failed", "{v}");
    assert!(v["rewrite_error"].as_str().unwrap().contains("NotConfigured"), "{v}");
    assert!(v["text"].as_str().unwrap().starts_with("So I was thinking"), "{v}");
}

/// Live rewrite through the real executable: the STT is the mock, the LLM is OpenRouter with a
/// `:free` text model (never Groq, never a paid model). Without `OPENTALK_SECRET_OPENROUTER` or
/// network it is UNVERIFIED; `OPENTALK_LIVE_REQUIRE=1` turns that into a failure.
#[test]
#[ignore = "live: OpenRouter free text model (needs OPENTALK_SECRET_OPENROUTER)"]
fn live_rewrite_openrouter_free() {
    const TEST: &str = "live_rewrite_openrouter_free";
    let Ok(key) = std::env::var("OPENTALK_SECRET_OPENROUTER") else {
        return report_live(TEST, Live::Unverified("OPENTALK_SECRET_OPENROUTER not set".into()));
    };
    let models = std::env::var("OPENTALK_LIVE_MODEL")
        .unwrap_or_else(|_| "nvidia/nemotron-3-super-120b-a12b:free,google/gemma-4-31b-it:free,nvidia/nemotron-3.5-lightning:free".into());
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said]);
    let wav = fixture("tts_fillers.wav");
    let mut notes = Vec::new();
    for model in models.split(',').map(str::trim).filter(|m| !m.is_empty()) {
        assert!(model.ends_with(":free"), "live tests may only use :free models");
        let home = Home::new("rw-live");
        home.config(&format!(r#"{{"ai_cleanup":{{"provider":"openrouter","models":{{"openrouter":"{model}"}},"rewrite_timeout_ms":30000}}}}"#));
        for attempt in 0..3u64 {
            let (code, v) = transcribe(
                &home,
                &[wav.to_str().unwrap(), "--provider", "openai", "--model", "whisper-1", "--no-llm"],
                &[("OPENTALK_STT_BASE_URL", &mock.url), ("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456"), ("OPENTALK_SECRET_OPENROUTER", &key)],
            );
            assert_eq!(code, 0, "{v}");
            if v["rewritten"] == true {
                let text = v["text"].as_str().unwrap_or_default();
                let ok = text.split_whitespace().count() < WORDY.split_whitespace().count() && text.contains("Thursday") && text.contains("Friday");
                if ok {
                    return report_live(TEST, Live::Verified(format!("{model}: {text}")));
                }
                notes.push(format!("{model}: unexpected rewrite {text:?}"));
                break;
            }
            let err = v["rewrite_error"].as_str().unwrap_or("no error").to_string();
            if err.contains("401") || err.contains("403") || err.contains("NotConfigured") {
                return report_live(TEST, Live::Failed(format!("{model}: {err}")));
            }
            if err.contains("429") || err.contains("Timeout") {
                std::thread::sleep(std::time::Duration::from_secs(2 << attempt));
                continue;
            }
            notes.push(format!("{model}: {err}"));
            break;
        }
    }
    report_live(TEST, Live::Unverified(notes.join("; ")));
}

/// Live OpenRouter smoke test (`:free` models only; `OPENTALK_LIVE_MODEL` may list several,
/// comma separated). Prints `VERIFIED`, `UNVERIFIED` or `FAILED`: upstream limits (429/5xx,
/// gated models, a free endpoint that drops the audio, see PLAN section 10) are `UNVERIFIED`,
/// never a green pass with `OPENTALK_LIVE_REQUIRE=1`; a bad key or request is `FAILED`.
/// Only rate limits, capacity errors and timeouts are retried; a "No audio detected" or
/// "denied access" answer gets one attempt per model.
#[test]
#[ignore = "live: OpenRouter free model (needs OPENTALK_SECRET_OPENROUTER)"]
fn live_transcribe_file_openrouter_free() {
    const TEST: &str = "live_transcribe_file_openrouter_free";
    if std::env::var_os("OPENTALK_SECRET_OPENROUTER").is_none() {
        report_live(TEST, Live::Unverified("OPENTALK_SECRET_OPENROUTER not set".into()));
        return;
    }
    let models = std::env::var("OPENTALK_LIVE_MODEL").unwrap_or_else(|_| "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free".into());
    let home = Home::new("live");
    let wav = fixture("tts_fillers.wav");
    let mut notes = Vec::new();
    for model in models.split(',').map(str::trim).filter(|m| !m.is_empty()) {
        assert!(model.ends_with(":free"), "live tests may only use :free models");
        let verdict = try_model(
            model,
            &["friday", "release"],
            &[0, 6, 12, 18],
            || {
                let (code, v) = transcribe(&home, &[wav.to_str().unwrap(), "--provider", "openrouter", "--model", model, "--no-llm"], &[]);
                match code {
                    0 => Ok(v["text"].as_str().unwrap_or_default().to_string()),
                    _ => Err(v["error"].as_str().unwrap_or_default().to_string()),
                }
            },
            std::thread::sleep,
        );
        match verdict {
            Live::Unverified(why) => notes.push(why),
            done => return report_live(TEST, done),
        }
    }
    report_live(TEST, Live::Unverified(notes.join("; ")));
}

/// The IPC messages the cancel tests send to a running daemon.
#[derive(Clone, Copy, Debug)]
enum Msg {
    Toggle,
    Cancel,
}

/// Stop then Esc/cancel while the microphone is still coming up must drop the dictation: before
/// the fix the recorder arrived after the cancel, started the job anyway and reported (and, with
/// speech, pasted) a result the user had cancelled.
#[test]
#[ignore = "desktop: starts the real daemon (single-instance lock), injected WAV, local mock STT"]
fn desktop_cancel_while_the_mic_starts_drops_the_dictation() {
    let mock = Mock::start();
    let home = Home::new("cancel-pending");
    let cfg = serde_json::json!({
        "audio_cues": false, "auto_paste": false, "keep_in_clipboard": true, "history_enabled": true,
        "save_discarded": true, "show_app_bubble": false, "start_minimized": true, "stt": { "provider": "openai" }
    });
    std::fs::write(home.0.join("config.json"), cfg.to_string()).expect("config");
    let mut daemon = Command::new(exe())
        .arg("--hidden")
        .env("OPENTALK_HOME", &home.0)
        .env("OPENTALK_INJECT_WAV", fixture("tts_fillers.wav"))
        .env("OPENTALK_INJECT_START_MS", "500")
        .env("OPENTALK_STT_BASE_URL", &mock.url)
        .env("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456")
        .spawn()
        .expect("start daemon");
    let ready = daemon_ready(&home);
    let posted = ready && post_to_daemon(&home, &daemon, &[Msg::Toggle, Msg::Toggle, Msg::Cancel]);
    std::thread::sleep(std::time::Duration::from_secs(3));
    let history = std::fs::read_to_string(home.0.join("history.jsonl")).unwrap_or_default();
    let log = std::fs::read_to_string(home.0.join("logs").join("daemon.log")).unwrap_or_default();
    let _ = Command::new(exe()).args(["--bench", "quit"]).env("OPENTALK_HOME", &home.0).status();
    if daemon.wait_timeout_ms(5000).is_none() {
        let _ = daemon.kill();
        let _ = daemon.wait();
    }
    assert!(ready && posted, "the daemon never became ready (another daemon running?)");
    assert!(log.contains("recording #1 cancelled"), "the pending recording was not cancelled:\n{log}");
    assert!(!log.contains("recording #1 stopped"), "a cancelled recording reached the worker:\n{log}");
    assert!(history.trim().is_empty(), "a cancelled dictation wrote history: {history}");
}

/// Esc while the rewrite call is in flight (the pill is in Thinking): nothing is pasted or
/// stored, even after the slow mock LLM finally answers.
#[test]
#[ignore = "desktop: starts the real daemon (single-instance lock), injected WAV, local mock STT + slow mock LLM"]
fn desktop_cancel_during_rewrite() {
    let said = format!("{WORDY} Rewrite this concisely.");
    let mock = Mock::start_with(&["--text", &said, "--llm-delay-ms", "5000"]);
    let home = Home::new("cancel-rewrite");
    let cfg = serde_json::json!({
        "audio_cues": false, "auto_paste": false, "keep_in_clipboard": true, "history_enabled": true,
        "save_discarded": true, "show_app_bubble": false, "start_minimized": true, "stt": { "provider": "openai" }
    });
    std::fs::write(home.0.join("config.json"), cfg.to_string()).expect("config");
    let mut daemon = Command::new(exe())
        .arg("--hidden")
        .env("OPENTALK_HOME", &home.0)
        .env("OPENTALK_INJECT_WAV", fixture("tts_fillers.wav"))
        .env("OPENTALK_STT_BASE_URL", &mock.url)
        .env("OPENTALK_LLM_BASE_URL", &mock.url)
        .env("OPENTALK_SECRET_OPENAI", "e2e-dummy-key-123456")
        .env("OPENTALK_SECRET_OPENROUTER", "e2e-dummy-key-123456")
        .spawn()
        .expect("start daemon");
    let log_path = home.0.join("logs").join("daemon.log");
    let read_log = || std::fs::read_to_string(&log_path).unwrap_or_default();
    let ready = daemon_ready(&home);
    let mut posted = ready && post_to_daemon(&home, &daemon, &[Msg::Toggle]);
    std::thread::sleep(std::time::Duration::from_secs(5)); // the injected WAV plays
    posted = posted && post_to_daemon(&home, &daemon, &[Msg::Toggle]);
    // Wait until the worker is inside the rewrite call, then press Esc.
    let in_rewrite = (0..200).any(|_| {
        std::thread::sleep(std::time::Duration::from_millis(50));
        read_log().contains("rewrite matched")
    });
    let cancelled = in_rewrite && post_to_daemon(&home, &daemon, &[Msg::Cancel]);
    std::thread::sleep(std::time::Duration::from_secs(8)); // past the mock's 5 s answer
    let history = std::fs::read_to_string(home.0.join("history.jsonl")).unwrap_or_default();
    let log = read_log();
    let _ = Command::new(exe()).args(["--bench", "quit"]).env("OPENTALK_HOME", &home.0).status();
    if daemon.wait_timeout_ms(5000).is_none() {
        let _ = daemon.kill();
        let _ = daemon.wait();
    }
    assert!(ready && posted, "the daemon never became ready (another daemon running?)");
    assert!(in_rewrite && cancelled, "the dictation never reached the rewrite call:\n{log}");
    assert!(log.contains("dictation #1 cancelled"), "Esc did not cancel the job:\n{log}");
    assert!(history.trim().is_empty(), "a cancelled rewrite wrote history: {history}");
}

trait WaitTimeout {
    fn wait_timeout_ms(&mut self, ms: u64) -> Option<std::process::ExitStatus>;
}

impl WaitTimeout for Child {
    fn wait_timeout_ms(&mut self, ms: u64) -> Option<std::process::ExitStatus> {
        let t0 = std::time::Instant::now();
        while t0.elapsed().as_millis() < u128::from(ms) {
            if let Ok(Some(s)) = self.try_wait() {
                return Some(s);
            }
            std::thread::sleep(std::time::Duration::from_millis(20));
        }
        None
    }
}
