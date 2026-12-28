# OpenTalk for Android: implementation plan

Status: plan only (no code yet), revision 2 (applies the external review; every decision is in section 18). Branch `feat/android-bubble`. Author role: lead Android architect.
Audience: the agents that will implement the work packages in section 16 in parallel git worktrees.

Revision 2 in one paragraph: the library set is pinned to the versions that passed a full probe at compileSdk 36; Kotlin hands Rust a projected core-config JSON (never the whole `OtConfig`) and Rust parses it leniently; the microphone-FGS strategy gained silent-capture detection, non-activity promotion paths, an accessibility-overlay window host and a go/no-go device spike that runs first; text insertion can no longer double-insert and preserves spans; `core/dictview.rs` is reused through the bridge; the contracts, strings, dependencies and manifest are frozen completely in Package 0; parity gaps (streaming-only models, STT key onboarding, start timeout, 16 kHz fallback, LIVE endpointing, history retry) are closed; Robolectric golden tests and a debug audio injector replace most of the "needs a device" surface.

Contents
1. Goals, decisions and toolchain
2. Architecture
3. Repository and package layout (every file)
4. Frozen contracts (Kotlin data models and interfaces, written by Package 0)
5. JNI API (Rust and Kotlin, JSON contracts)
6. Dictation state machine and pipeline
7. Overlay bubble spec
8. Text insertion spec
9. Audio spec
10. STT provider wire formats
11. LLM provider wire formats and text pipeline
12. Permissions and foreground-service strategy (Android 14 / 15 / 16)
13. Feature parity table
14. Build steps
15. Test plan
16. WORK PACKAGES (0 to 8)
17. Device spikes (go/no-go gates first) and the device checklist
18. Review decisions

Conventions used below:
- `K/` = `android/app/src/main/kotlin/com/opentalk/android/`, `T/` = `android/app/src/test/kotlin/com/opentalk/android/`, `RES/` = `android/app/src/main/res/`, `RS/` = `android/rust/src/`.
- "Desktop source" paths (`src/...`, `docs/...`, and bare names such as `pipeline.rs` or `core/histview.rs`) name files of the desktop app as it was written in Rust. The desktop app in Blood (`app/`) replaces it. When a file is no longer in the tree, read it in the git history, for example `git show a76fe72:src/daemon/app/machine.rs`. Nothing in `android/` needs them to build or to test. This plan gives the contract and the constants that matter, not a transcription.
- The Rust files both apps used are the Android app's own copy in `android/rust/shared/`, with the layout they had below the desktop `src/` (section 5.2).

---

## 1. Goals, decisions and toolchain

### 1.1 Product
A floating bubble (system overlay) that hovers above other apps. Tap = start/stop dictation. The audio is transcribed (BYOK cloud STT or Android on-device recognizer), cleaned by the desktop deterministic pipeline (reused from Rust), optionally polished by an LLM, then inserted at the cursor of the focused text field of the app underneath, or copied to the clipboard with a "Copied" toast when that is not possible.

### 1.2 Key decisions (with reasons)

| # | Decision | Reason |
|---|---|---|
| D1 | Overlay is a plain `View` with a custom `Canvas` renderer hosted in a system overlay window (`TYPE_ACCESSIBILITY_OVERLAY` or `TYPE_APPLICATION_OVERLAY`, see D2). Settings UI is Compose. | Compose in a Service window needs hand-made Lifecycle/SavedState owners and is slow to animate per frame. The desktop pill is already a hand-drawn compositor with closed-form springs; it ports directly to `Canvas`. Pure math (snap, waveform, springs) lives in plain Kotlin and is unit-tested. |
| D2 | Window = tight bounding box of the visible parts, resized with `updateViewLayout` on layout changes only (never mid-animation; grow first, wait for the layout pass, then animate). Window is `FLAG_NOT_FOCUSABLE`. The window type is chosen by an `OverlayHost`: `TYPE_ACCESSIBILITY_OVERLAY` (created from the connected accessibility service, needs no overlay permission, trusted for the Android 12 untrusted-touch rule) when the service is connected, else `TYPE_APPLICATION_OVERLAY` (needs `SYSTEM_ALERT_WINDOW`). | A full-screen transparent window would swallow touches. NOT_FOCUSABLE keeps the target app's input focus and IME. The accessibility host removes one permission and an OEM quirk surface for users who enable the service anyway (it is needed for insertion); the application overlay stays as the fallback so the bubble also works without the service. |
| D3 | Text insertion primary path = `AccessibilityService` `ACTION_SET_TEXT` merge (span-preserving), verified by polling the node for up to 250 ms; `ACTION_PASTE` is used only when SET_TEXT is refused (returns false) or remembered as the working method for that package; it is NEVER run after a SET_TEXT that returned true. Last resort: clipboard + "Copied" toast. | Android cannot read the clipboard from the background (API 29+), so a clipboard-based insert cannot restore the user's clipboard. SET_TEXT avoids clobbering it. Chrome, Flutter and React Native apply SET_TEXT asynchronously, so "not verified" must never trigger a second insertion. |
| D4 | Text-stage logic (cleanup, dictionary, snippets, rewrite detection, prompts, sanitize/validate, registries) is reused from desktop Rust via `#[path]` includes in `android/rust` (cdylib + JNI). Everything is JSON strings across the boundary with an `{ok,value|error}` envelope. | The task requires reuse; the desktop files are pure std+serde and were verified to compile for `aarch64-linux-android` and pass 199 host tests. |
| D5 | Network (STT, LLM) is Kotlin/OkHttp. Rust never touches the network on Android. | Android TLS/DNS/proxy stacks, cleartext policy and connection pooling belong to OkHttp; desktop `ureq`+schannel does not apply. |
| D6 | Config is one JSON file `filesDir/config.json` using the desktop `Config` key names (kebab-case enums), plus Android-only keys (`bubble`, `mic_device_android`). Kotlin NEVER hands the file to Rust: `OtConfig.toCoreJson()` projects it to the core keys (Android-only keys removed) and Rust parses that leniently (bad top-level keys are dropped and logged, never fatal). A shared golden fixture proves `OtConfig` and Rust `Config` agree on every key and type (section 5.5). | serde ignores unknown keys but rejects mistyped known ones; the first version of this plan reused the desktop key `mic_device_id` (a string) for an Android int and would have turned every config-taking call into `ok:false`. |
| D7 | Secrets: AES-256-GCM, key in Android Keystore, ciphertext in `filesDir/secrets.json` `{name: base64(iv||ct)}`, AAD = secret name. Same secret names as desktop. | No dependency on the deprecated `EncryptedSharedPreferences`; testable on the JVM via an injectable key provider. |
| D8 | History = append-only JSONL `filesDir/history.jsonl`, same record as desktop (`core/history.rs`). No Room. | Parity, trivially unit-testable, no annotation processing. |
| D9 | On-device STT option = Android `SpeechRecognizer` (no key). On API 33+ it is fed our own PCM through `EXTRA_AUDIO_SOURCE` so there is a single capture path and Retry still works; on API 29-32 it owns the mic ("live" mode, no audio kept) and may end the recording itself at a silence endpoint, which the state machine models with `Input.EngineFinished`. | Gives a no-key option without shipping a model. **Revised after the final review:** the engine is labelled and recorded as on-device, so the real `AndroidOnDeviceStt.mode` is `FED` (API 33+ with `isOnDeviceRecognitionAvailable`) or `UNAVAILABLE`; the default recognition service (usually a network recognizer, `EXTRA_PREFER_OFFLINE` being only a hint) is never used. `LIVE` stays in the state machine and the controller (and `startLive` now only creates `createOnDeviceSpeechRecognizer`), but the real engine does not report it. FED runs as a segmented session (`EXTRA_SEGMENTED_SESSION`) and fails when the recognizer stops reading while speech is still unwritten. |
| D10 | Streaming STT, hold-to-talk, local sherpa-onnx models, Bedrock/Vertex are deferred (section 13). Streaming-only models (AssemblyAI, `gemini-3.5-transcribe-live`) are HIDDEN from the Android pickers, not listed-and-failing. | Batch is the desktop default (`prefer_streaming=false`), is required for Retry anyway, and keeps the first release testable without a device. |
| D11 | No emulator is available. Everything verifiable on the host is verified on the host: pure Kotlin logic, Rust, build, lint, a release/R8 build, and Robolectric (native graphics) for `BubbleRenderer` goldens and service/notification/tile/manifest wiring. Device-only behaviour is listed in section 17 and isolated behind small interfaces; a debug-only audio injector lets a device exercise the whole dictation path without speaking. | Environment constraint. |
| D12 | The first device spike (section 17, S1) is the microphone-FGS promotion on Android 14/15/16 and it is a go/no-go gate for the architecture. The Chrome accessibility-tree check (S2) is the second gate. | These two facts decide whether "tap bubble, dictate, insert" works after a reboot and in web fields; everything else is tuning. |
| D13 | User-facing strings: packages 0-5 hold English constants in Kotlin (no `Context`, JVM-testable; the app is English-only in v1 like the desktop). Packages 6, 7, 8 own one `strings_*.xml` each and MUST prefix every resource name (`bubble_`/`notif_`/`tile_`, `access_`, `ui_`). `strings.xml` (P0) is frozen. | Duplicate resource names across files break the merge; disjoint prefixes make that impossible by construction. |
| D14 | Pure/JVM-tested classes never call `android.util.Log` or read `Build.VERSION`. They use the P0 seams `OtLog` and `Sdk.int` (section 4.10). | `unitTests.isReturnDefaultValues = false` makes any framework call in a pure class fail loudly; the seams keep that rule cheap to follow. |

### 1.3 Toolchain and versions (looked up on Google Maven / Maven Central on 2026-12-08; the androidx / Compose / OkHttp set below is the one that passed a full `assembleDebug testDebugUnitTest lint` probe at compileSdk 36)

Decision (Package 0 records it in `android/README.md`): **compileSdk stays 36**, because only `platforms;android-36` is installed. The newest releases (Compose BOM 2026.08.00 to 2026.12.00, androidx.core 1.19.x, lifecycle 2.11.x, navigation-compose 2.10.x, OkHttp 5.5.x) declare `minCompileSdk 37` and fail `checkDebugAarMetadata` here, so they are NOT used. Rule for any later upgrade: raise a library only after installing `platforms;android-37.0` and raising `compileSdk` to 37 in the same commit (`targetSdk` may stay 36). If `checkDebugAarMetadata` flags any other artifact, step down to the newest version whose AAR metadata allows compileSdk 36.

| Item | Version | Notes |
|---|---|---|
| Gradle | 9.7.1 (on PATH; wrapper generated by `gradle wrapper --gradle-version 9.7.1`) | |
| AGP | 9.5.3 (latest stable on Google Maven; 9.6.0 is alpha only) | AGP 9 has built-in Kotlin: do NOT apply `org.jetbrains.kotlin.android`. Fallback if the build fights this: set `android.builtInKotlin=false` and `android.newDsl=false` in `gradle.properties` and apply the Kotlin plugin explicitly. Package 0 decides and documents which one worked. |
| Kotlin | 2.5.0 (+ `org.jetbrains.kotlin.plugin.compose` 2.5.0, `org.jetbrains.kotlin.plugin.serialization` 2.5.0) | |
| JDK | 17 (scoop openjdk17) | `jvmTarget` 17 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 29 | see the decision above |
| build-tools / NDK | 36.0.0 / 28.2.13676358 | NDK r28 links 16 KB aligned by default (every LOAD segment `0x4000`, verified on the PoC). `cargo ndk` overrides `.cargo/config.toml` rustflags, so the build does NOT depend on a `max-page-size` flag; acceptance re-checks the alignment with `llvm-readelf`. |
| Compose BOM | 2026.06.01 | Material 3 comes from the BOM |
| androidx | activity-compose 1.13.0, core-ktx 1.18.0, lifecycle (runtime-compose, viewmodel-compose, service) 2.10.0, navigation-compose 2.9.8, dynamicanimation 1.1.0 | all verified at compileSdk 36 |
| Compose extras (declared by P0) | `material-icons-extended` (BOM), `ui-tooling-preview` (implementation, needed by the `@Preview` acceptance), `ui-tooling` (debugImplementation) | |
| kotlinx | coroutines (android + test) 1.11.0, serialization-json 1.13.0 | `kotlinx-coroutines-test` is declared by P0 for every package |
| OkHttp | 5.3.2 (`com.squareup.okhttp3:okhttp`) | tests use a fake `HttpTransport`; `mockwebserver3` + `mockwebserver3-junit4` 5.3.2 (testImplementation, declared by P0) back the real `OkHttpTransport` tests |
| Test | junit 4.13.2, kotlinx-coroutines-test, Robolectric (newest 4.16.x that runs on JDK 17; P0 resolves and records the exact version), `androidx.test:core` + `androidx.test.ext:junit` (newest stable; P0 records) | `org.json` is a stub in JVM unit tests: use kotlinx.serialization only (never `org.json`). Robolectric runs at `sdk=34` (`src/test/resources/robolectric.properties`, P0) because API 36 needs JDK 21; graphics mode NATIVE; `unitTests.isIncludeAndroidResources = true` |
| Rust | stable 1.99, edition 2024 (let-chains in `llm/providers/sanitize.rs` need it), targets aarch64-linux-android, x86_64-linux-android (armv7 optional), `cargo-ndk` | host tests: `x86_64-pc-windows-gnu` with `PATH=$HOME/.cargo/bin:$OPENTALK_RUST_EXTRA_PATH:$PATH`. `android/rust/Cargo.lock` is committed |
| Rust crates | `serde`, `serde_json`, `jni 0.21` (android target only) | nothing else |

---

## 2. Architecture

```
                         +------------------------------------------------------------+
                         |                   Process: com.opentalk.android            |
                         |                                                            |
 user taps bubble        |  +-----------------------+      +-----------------------+  |
 ----------------------> |  |  BubbleService (FGS)  |      | OpenTalkAccessibility |  |
 QS tile / notif action  |  |  specialUse|microphone|      | Service               |  |
 ----------------------> |  |  owns overlay window  |      |  TargetTracker        |  |
                         |  |  BubbleView (Canvas)  |      |  TextInserter         |  |
                         |  |  drag/snap/menu/toast |      +-----------+-----------+  |
                         |  +----------+------------+                  ^              |
                         |             | Input (tap, cancel, toggle)   | insert(text) |
                         |             v                               |              |
                         |  +------------------------------------------+-----------+  |
                         |  |           DictationController (engine/)               |  |
                         |  |  Machine (pure)   seq tags   PrivacyGate   RetrySlot  |  |
                         |  +--+--------+--------+---------+---------+------------+-+  |
                         |     |        |        |         |         |            |    |
                         |     v        v        v         v         v            v    |
                         |  AudioCapture Vad  SttService TextPipeline History   Toasts  |
                         |  (AudioRecord) (P4) (P2)      (P3)        Store(P5)  UiState |
                         |  LevelMeter          |           |                           |
                         |  Cues/Haptics/Focus  |           +--> LlmClient (OkHttp, P3) |
                         |  OnDeviceStt         +--> SttProvider x N (OkHttp, P2)       |
                         |                                  |                           |
                         |                                  v                           |
                         |   TextCore (Kotlin facade)  --JNI-->  libopentalk_android.so |
                         |   cleanup, rewrite detect, prompts, validate, registries     |
                         |                                                              |
                         |  ConfigRepository  SecretStore(Keystore)  HistoryStore(JSONL)|
                         |                                                              |
                         |  MainActivity (Compose): onboarding, settings, history, ...  |
                         +--------------------------------------------------------------+
```

Threading:
- UI thread: overlay view, WindowManager, accessibility callbacks, Compose.
- `DictationController` serialises state changes on a single-threaded dispatcher (`Dispatchers.Default.limitedParallelism(1)`) and launches child jobs on `Dispatchers.IO` / `Default`. Each dictation has a monotonically increasing `seq`; results carrying a stale `seq` are dropped (port of the `dictation.rs` MAILBOX/`seq` staleness).
- AudioRecord read loop: its own high-priority thread (`Process.THREAD_PRIORITY_URGENT_AUDIO`).
- Rust calls are synchronous, sub-millisecond for cleanup, stateless except for the one-time `init(filesDir)`. If the native library cannot be loaded (`LinkageError` from `System.loadLibrary`, for example a corrupt install or an ABI the APK lacks) `OpenTalkApp.onCreate` catches it, marks `RustTextCore.available = false`, and every `TextCore` call throws `CoreException`, which the pipeline already degrades to raw text; the app, STT and insertion keep working. (Devices without a matching ABI cannot install the APK at all; the catch covers every other load failure.)
- Window host: `BubbleWindow` asks the `OverlayHostProvider` (P0 interface, implemented by P7) for an accessibility `Context`; connected gives a `TYPE_ACCESSIBILITY_OVERLAY` window, otherwise `TYPE_APPLICATION_OVERLAY` when `Settings.canDrawOverlays`, otherwise no bubble (notification explains). When the service connects or disconnects the window is removed and re-added at the same position with no animation.

Data flow of one dictation: tap -> Machine -> start (preflight, target snapshot, FGS promotion, audio focus, AudioRecord with its own start timeout, start cue; a silenced recorder is detected within 300 ms and reported as "Microphone unavailable") -> tap -> stop (stop cue, focus release) -> VAD gate -> trim 150 ms padding -> `SttService.transcribe` -> `TextPipeline.clean` (Rust deterministic, optional LLM cleanup or rewrite, snippets last) -> `TextInserter.insert` or clipboard -> `HistoryStore.append` -> Idle. Failure of STT keeps the trimmed PCM in memory for exactly one Retry.

---

## 3. Repository and package layout

New top-level directory `android/`. Only one existing desktop area gets touched (section 5.1). Files are tagged with their owning package (`P0` scaffold ... `P8`). A file tagged `P0 -> Pn` is created by the scaffold as a compiling stub and is owned exclusively by Pn afterwards (Pn replaces the body, keeps the public signature).

```
android/
  PLAN.md                                   P0 (this file; frozen after scaffold)
  README.md                                 P0 (how to build/test)
  .gitignore                                P0
  settings.gradle.kts                       P0
  build.gradle.kts                          P0
  gradle.properties                         P0
  gradle/libs.versions.toml                 P0
  gradle/wrapper/gradle-wrapper.{jar,properties}  P0
  gradlew, gradlew.bat                      P0
  scripts/build-rust.sh, build-rust.ps1     P0   (developer convenience only; Gradle does NOT call them: from PowerShell or an IDE `bash` can resolve to the WSL launcher)
  scripts/test-rust.sh                      P0   (host tests, sets PATH for mingw, runs `cargo test --lib --tests -- --test-threads=1`)
  testdata/core_config_full.json            P0   (golden: a fully populated OtConfig projected by toCoreJson(); parsed by Rust AND compared by Kotlin, section 5.5)
  testdata/languages.tsv                    (golden: the desktop language table, code and label; compared with ui/prefs/Languages.kt)
  testdata/tts_fillers.wav                  (recording for the on-device recognizer probe, README)
  rust/                                     (section 5)
    shared/core, shared/llm, shared/stt     (config, cleanup, dictionary, dictview, rewrite, prompt, registries, sanitize, with their tests)
    Cargo.toml, Cargo.lock                  P0   (Cargo.lock is committed)
    tests/config_contract.rs                P0   (strict `Config` parse of testdata/core_config_full.json)
    src/lib.rs                              P0
    src/macros.rs                           P0   (log_err/log_warn/log_info/log_debug; logcat on android)
    src/core/mod.rs                         P0   (#[path] includes of rust/shared/core, incl. dictview.rs)
    src/core/paths.rs                       P0   (shim)
    src/llm/mod.rs                          P0   (LlmError copy, rewrite_timeout_ms, includes prompt/registry)
    src/llm/providers.rs                    P0   (includes sanitize.rs)
    src/stt/mod.rs                          P0   (includes registry.rs)
    src/jni_glue.rs                         P0   (all extern "system" fns, envelope, catch_unwind; complete)
    src/bridge/mod.rs                       P0 -> P1  (pub fn per JNI function, stubs returning Err("not implemented"))
    src/bridge/cleanup.rs                   P0 -> P1
    src/bridge/rewrite.rs                   P0 -> P1
    src/bridge/prompts.rs                   P0 -> P1
    src/bridge/validate.rs                  P0 -> P1
    src/bridge/dict.rs                      P0 -> P1   (hint_words, build_prompt, is_prompt_echo, expand_snippets)
    src/bridge/dictview.rs                  P0 -> P1   (the dict* JNI functions over core/dictview.rs)
    src/bridge/registry.rs                  P0 -> P1
    src/bridge/config.rs                    P0 -> P1   (lenient Config parsing, defaults, registries helpers)
    tests/bridge_*.rs                       P1   (any extra integration tests; P1 never edits tests/config_contract.rs)
  app/
    build.gradle.kts                        P0
    proguard-rules.pro                      P0
    lint.xml                                P0
    src/main/AndroidManifest.xml            P0   (declares EVERY component up front; frozen)
    src/main/assets/sample_tts.wav          P0   (the clean spoken test sentence, for "Test transcription")
    src/main/res/values/strings.xml         P0   (frozen: app_name, a11y_service_description, tile_label, notif_channel_*; nobody else edits it)
    src/main/res/values/themes.xml          P0
    src/main/res/values/colors.xml          P0
    src/main/res/values/strings_ui.xml      P0 -> P8   (every name prefixed `ui_`)
    src/main/res/values/strings_bubble.xml  P0 -> P6   (every name prefixed `bubble_`, `notif_` or `tile_`; `notif_channel_*` and `tile_label` already exist in strings.xml, do not redefine them)
    src/main/res/values/strings_access.xml  P0 -> P7   (every name prefixed `access_`; `a11y_service_description` lives in strings.xml)
    src/main/res/xml/network_security_config.xml   P0
    src/main/res/xml/data_extraction_rules.xml     P0   (exclude everything: Keystore keys do not restore)
    src/main/res/xml/backup_rules.xml              P0
    src/main/res/xml/accessibility_service_config.xml  P0 -> P7
    src/main/res/mipmap-anydpi/ic_launcher.xml, ic_launcher_round.xml  P0
    src/main/res/drawable/ic_launcher_foreground.xml, ic_launcher_background.xml  P0
    src/main/res/drawable/ic_notification.xml, ic_tile.xml, ic_logo.xml    P0 -> P6   (logo = ring + 3 bars, 24x24 viewBox)

    src/main/kotlin/com/opentalk/android/
      OpenTalkApp.kt                        P0   (Application, builds AppGraph, calls OpenTalkNative.init)
      AppGraph.kt                           P0   (the ONLY place that wires implementations; constructor signatures frozen, section 4.9)
      OpenTalkCore.kt                       P0   (JNI externs + NativeApi interface; frozen)
      model/*.kt                            P0   (frozen data classes, section 4)
      api/*.kt                              P0   (frozen interfaces, section 4)
      util/UrlPolicy.kt                     P0   (real implementation + tests: scheme/private-host rule, section 10.2)
      util/SecretNames.kt                   P0
      util/Intents.kt                       P0   (real code: action strings, extra keys, Routes constants, `Intents.promoteMic(ctx)`, `Intents.openRoute(ctx, route)`)
      util/Logger.kt                        P0   (OtLog + LogSink, section 4.10)
      util/Sdk.kt                           P0   (Sdk.int seam, section 4.10)
      util/LogcatSink.kt                    P0   (the ONLY file that may import android.util.Log)
      api/OverlayHostProvider.kt            P0   (frozen interface, implemented by P7, consumed by P6)
      api/MicDeviceLister.kt                P0   (frozen interface, implemented by P4 `MicDevices`, consumed by P8)

      core/RustTextCore.kt                  P0 -> P1   (TextCore over NativeApi, envelope unwrap, `available` flag, uses cfg.toCoreJson())
      core/CoreJson.kt                      P0 -> P1   (shared Json instance + DTOs)

      net/OkHttpTransport.kt                P0 -> P2   (HttpTransport impl)
      stt/DefaultSttService.kt              P0 -> P2
      stt/SttErrors.kt                      P0 -> P2
      stt/SttPrompt.kt                      P0 -> P2   (base_lang, split_terms, join_prompt, percent_encode, prompt_limit)
      stt/Wav.kt                            P0 -> P2   (WavEncoder)
      stt/providers/OpenAiCompatEngine.kt   P0 -> P2   (shared multipart engine)
      stt/providers/{OpenAi,Groq,Xai,Mistral,Gemini,Deepgram,Tinfoil,OpenRouter,Custom,Corti}Provider.kt   P0 -> P2
      stt/providers/OpenRouterTranscript.kt P0 -> P2   (clean_transcript port)

      llm/DefaultLlmClient.kt               P0 -> P3
      llm/LlmErrors.kt                      P0 -> P3
      llm/LlmModelRules.kt                  P0 -> P3   (temperature/reasoning/thinking rules)
      llm/providers/{OpenAiResponses,Anthropic,GeminiGenerate,ChatCompletions,AzureOpenAi}Provider.kt   P0 -> P3
      text/DefaultTextPipeline.kt           P0 -> P3
      text/RewriteFlow.kt                   P0 -> P3

      audio/AudioRecordCapture.kt           P0 -> P4   (owns the 5 s start timeout via StartGate, 16 kHz request with fallback rates + Resampler, silence probe)
      audio/AudioSource.kt                  P0 -> P4   (hardware seam + AudioRecordSource)
      audio/WavFileAudioSource.kt           P0 -> P4   (debug-only injected audio, section 9)
      audio/StartGate.kt                    P0 -> P4   (pure port of dictation.rs start_with_timeout)
      audio/Resampler.kt                    P0 -> P4   (pure port of audio/resample.rs)
      audio/LevelMeter.kt                   P0 -> P4
      audio/DefaultVadAnalyzer.kt           P0 -> P4
      audio/CueSynth.kt                     P0 -> P4
      audio/AndroidCuePlayer.kt             P0 -> P4
      audio/AudioFocusMediaFocus.kt         P0 -> P4
      audio/AndroidHaptics.kt               P0 -> P4
      audio/MicDevices.kt                   P0 -> P4   (implements MicDeviceLister)
      ondevice/AndroidOnDeviceStt.kt        P0 -> P4

      engine/Machine.kt                     P0 -> P5
      engine/DefaultDictationController.kt  P0 -> P5
      engine/DictationJob.kt                P0 -> P5
      engine/PrivacyGate.kt                 P0 -> P5
      engine/RetrySlot.kt                   P0 -> P5
      engine/ToastCatalog.kt                P0 -> P5   (every desktop title string plus the Android ones, English constants, section 6.5 and 4.11)
      engine/MicForegroundHolder.kt         P0 -> P5   (object holding the registered MicForeground impl)
      data/FileConfigRepository.kt          P0 -> P5
      data/ConfigMigration.kt               P0 -> P5
      data/AesGcmSecretCipher.kt            P0 -> P5
      data/KeystoreSecretStore.kt           P0 -> P5   (+ KeyProvider / AndroidKeystoreKeyProvider)
      data/JsonlHistoryStore.kt             P0 -> P5
      data/HistoryQuery.kt                  P0 -> P5   (search/filter/stats, pure port of core/histview.rs, API in 4.11)

      bubble/BubbleView.kt                  P0 -> P6
      bubble/BubbleRenderer.kt              P0 -> P6
      bubble/BubbleLayout.kt                P0 -> P6
      bubble/BubbleTheme.kt                 P0 -> P6
      bubble/BubbleWindow.kt                P0 -> P6   (WindowManager wrapper: host selection, gesture exclusion, guarded API-30 calls, resize-then-callback)
      bubble/DragController.kt              P0 -> P6
      bubble/SnapMath.kt                    P0 -> P6   (pure)
      bubble/DismissTarget.kt               P0 -> P6
      bubble/QuickMenu.kt                   P0 -> P6
      bubble/ToastPainter.kt                P0 -> P6
      bubble/anim/Easing.kt                 P0 -> P6   (HOUSE etc. as pure cubic-bezier + Android PathInterpolators)
      bubble/anim/Springs.kt                P0 -> P6   (closed-form damped spring, port of pill/anim.rs)
      bubble/anim/WaveformModel.kt          P0 -> P6   (pure, port of anim.rs 331-527)
      bubble/anim/GlowMath.kt               P0 -> P6   (pure)
      bubble/anim/EntranceTimeline.kt       P0 -> P6   (pure: 260/300/660/200 ms sequence)
      service/BubbleService.kt              P0 -> P6
      service/Notifications.kt              P0 -> P6
      service/MicForegroundController.kt    P0 -> P6   (implements MicForeground)
      service/MicBootstrapActivity.kt       P0 -> P6
      service/DictationTileService.kt       P0 -> P6
      service/ActionReceiver.kt             P0 -> P6
      service/BootReceiver.kt               P0 -> P6

      access/OpenTalkAccessibilityService.kt P0 -> P7
      access/AccessibilityBridge.kt         P0 -> P7   (process-local singleton to the connected service)
      access/AccessibilityOverlayHost.kt    P0 -> P7   (implements OverlayHostProvider over AccessibilityBridge)
      access/InsertMethodMemory.kt          P0 -> P7   (per-package working method, LRU 64)
      access/SpannableMerge.kt              P0 -> P7   (SpannableStringBuilder merge; Robolectric-tested)
      access/AccessibilityTargetTracker.kt  P0 -> P7
      access/AccessibilityTextInserter.kt   P0 -> P7
      access/TextMerge.kt                   P0 -> P7   (pure String math: selection normalisation, code-point snapping, caret)
      access/SmartSpacing.kt                P0 -> P7   (pure, port of paste.rs smart spacing)
      access/NodeSafety.kt                  P0 -> P7   (password / hint / size guards)
      access/AndroidClipboard.kt            P0 -> P7   (ClipboardWriter, EXTRA_IS_SENSITIVE)
      access/PackageAppIconProvider.kt      P0 -> P7

      ui/MainActivity.kt                    P0 -> P8
      ui/OpenTalkTheme.kt                   P0 -> P8
      ui/nav/OpenTalkNavHost.kt             P0 -> P8
      ui/home/HomeScreen.kt, HomeViewModel.kt                 P0 -> P8
      ui/onboarding/OnboardingScreen.kt, PermissionState.kt   P0 -> P8
      ui/stt/SttScreen.kt, SttViewModel.kt, SttTestRunner.kt  P0 -> P8
      ui/cleanup/CleanupScreen.kt, CleanupViewModel.kt        P0 -> P8
      ui/dictionary/DictionaryScreen.kt, SnippetsScreen.kt, SnippetEditorScreen.kt, DictionaryViewModel.kt, DictionaryLogic.kt   P0 -> P8
      ui/history/HistoryScreen.kt, HistoryEntryScreen.kt, HistoryViewModel.kt, TimeFormat.kt   P0 -> P8
      ui/prefs/PreferencesScreen.kt, PrivacyScreen.kt, AboutScreen.kt, PrefsViewModel.kt, Languages.kt   P0 -> P8
      ui/components/*.kt                    P0 -> P8   (SettingRow, SecretField, ChoiceSheet, StatusBanner, ...)

    src/test/kotlin/com/opentalk/android/
      testing/FakeTextCore.kt               P0   (shared; frozen)
      testing/FakeHttpTransport.kt          P0
      testing/FakeSecretStore.kt            P0
      testing/FakeConfigRepository.kt       P0
      testing/FakeClock.kt                  P0
      testing/Fixtures.kt                   P0   (incl. `fullyPopulatedConfig()`)
      testing/FakeNativeApi.kt              P0
      testing/FakeLog.kt                    P0   (collecting LogSink)
      util/UrlPolicyTest.kt                 P0
      ScaffoldSmokeTest.kt                  P0   (AppGraph-free: constructs model classes, round-trips default OtConfig JSON)
      CoreConfigContractTest.kt             P0   (toCoreJson() of the fully populated config equals testdata/core_config_full.json; no Android-only key leaks)
      ManifestContractTest.kt               P0   (Robolectric: components, exported flags, FGS types, tile meta-data, permissions of 12.1)
      RobolectricSmokeTest.kt               P0   (proves native graphics renders a Bitmap on this host; records the outcome in the README)
    src/test/resources/robolectric.properties   P0   (sdk=34, graphicsMode=NATIVE)
    src/test/resources/golden/bubble/**     P6   (checked-in PNG goldens)
      core/ ...                             P1
      stt/ , net/ ...                       P2
      llm/ , text/ ...                      P3
      audio/ , ondevice/ ...                P4
      engine/ , data/ ...                   P5
      bubble/ ...                           P6
      access/ ...                           P7
      ui/ ...                               P8
```

Disjointness rule: a package may only create or edit files under its own tagged paths. If a package needs a shared change (a new field in a frozen model, a new interface method), it does NOT edit it; it records the request in its PR description and the integrator applies it in one commit at merge time (section 16, "Integration").

What makes the packages independently compilable (Package 0 delivers all of it, so no later package edits a shared build file):
- `app/build.gradle.kts` and `gradle/libs.versions.toml` declare EVERY dependency any package needs (section 1.3: Compose + icons + `ui-tooling-preview`, OkHttp, `mockwebserver3`, `kotlinx-coroutines-test`, Robolectric, androidx.test, dynamicanimation, lifecycle-service). No package adds a dependency.
- `AndroidManifest.xml` declares every component, permission, `<queries>`, the tile `ACTIVE_TILE` + `TOGGLEABLE_TILE` meta-data and the accessibility config reference (section 12.1). Frozen.
- Strings: section 1.2 D13. Resource names are prefix-disjoint per owning package; JVM-tested catalogue strings are Kotlin constants.
- Cross-package APIs consumed by another package are all written in section 4 (including `MicDeviceLister`, `HistoryQuery`, `ToastCatalog`, `OverlayHostProvider`, `Logger`/`Sdk`).
- Test fakes for every interface in section 4.8 live in P0's `testing/`, so a package can test against neighbours that are still stubs.

---

## 4. Frozen contracts (written by Package 0, compile from day one)

All in package `com.opentalk.android.model` or `.api`. Written here as the exact source to create. Package 0 may fix typos and add KDoc but must not change names, parameter order or types without updating this file.

### 4.1 Config (`model/OtConfig.kt`)
Mirrors desktop `src/core/config.rs` JSON key names for every key the Rust core reads. Kotlin persists it with `Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }`. It is NEVER passed to Rust as is: every `TextCore` call that takes a config sends `cfg.toCoreJson()` (below), which removes the Android-only keys. serde ignores unknown keys but REJECTS a known key with the wrong type (desktop `mic_device_id` is `Option<String>`), so an Android-only setting must never reuse a desktop key name with another type. The rule for adding a field to `OtConfig`: either it exists in desktop `Config` with the same JSON type, or it is listed in `ANDROID_ONLY_KEYS`.

```kotlin
@Serializable
data class OtConfig(
    val version: Int = 3,
    val theme: String = "auto",                       // auto|light|dark
    @SerialName("audio_cues") val audioCues: Boolean = true,
    @SerialName("pause_media") val pauseMedia: Boolean = true,        // Android default differs from desktop (false): audio focus is cheap
    @SerialName("auto_paste") val autoPaste: Boolean = true,
    @SerialName("keep_in_clipboard") val keepInClipboard: Boolean = false,
    @SerialName("smart_spacing") val smartSpacing: Boolean = true,
    @SerialName("show_app_bubble") val showAppBubble: Boolean = true,
    val language: String = "auto",
    @SerialName("mic_device_android") val micDeviceAndroid: Int? = null, // AudioDeviceInfo.id; null = default. Android-only key (the desktop key `mic_device_id` is a String and is not used here)
    @SerialName("activation_mode") val activationMode: String = "tap",// reserved; only "tap" in v1
    val stt: SttConfig = SttConfig(),
    @SerialName("filler_mode") val fillerMode: String = "standard",   // off|standard|aggressive
    @SerialName("fuzzy_dictionary") val fuzzyDictionary: Boolean = true,
    @SerialName("spoken_line_breaks") val spokenLineBreaks: Boolean = false,
    @SerialName("ai_cleanup") val aiCleanup: AiCleanupConfig = AiCleanupConfig(),
    @SerialName("rewrite_trigger") val rewriteTrigger: String = "rewrite this concisely",
    val dictionary: List<String> = emptyList(),
    val snippets: List<Snippet> = emptyList(),
    @SerialName("history_enabled") val historyEnabled: Boolean = true,
    @SerialName("history_retention_days") val historyRetentionDays: Int = 0,
    @SerialName("keep_failed_audio") val keepFailedAudio: Boolean = true,
    @SerialName("save_discarded") val saveDiscarded: Boolean = false,
    val bubble: BubblePrefs = BubblePrefs(),          // Android only, removed by toCoreJson()
)

/** Keys that exist only in the Android file; `toCoreJson()` drops them. */
val ANDROID_ONLY_KEYS: Set<String> = setOf("bubble", "mic_device_android")

@Serializable data class Snippet(val trigger: String, val replacement: String)

@Serializable
data class SttConfig(
    val engine: String = "cloud",                     // "cloud" | "local" (local == Android on-device recognizer)
    @SerialName("local_model") val localModel: String = "",
    val provider: String = "openai",                  // SttProviderId.wire; must ALWAYS be a valid desktop value (Rust enum)
    val models: Map<String, String> = emptyMap(),
    @SerialName("prefer_streaming") val preferStreaming: Boolean = false,   // reserved, ignored in v1
    @SerialName("custom_base_url") val customBaseUrl: String = "",
    @SerialName("custom_model") val customModel: String = "whisper-1",
    @SerialName("corti_environment") val cortiEnvironment: String = "us",
    @SerialName("corti_tenant") val cortiTenant: String = "base",
    @SerialName("timeout_ms") val timeoutMs: Long = 30_000,
)

@Serializable
data class AiCleanupConfig(
    val enabled: Boolean = false,
    val provider: String = "openrouter",
    val models: Map<String, String> = emptyMap(),
    @SerialName("rewrite_models") val rewriteModels: Map<String, String> = emptyMap(),
    @SerialName("rewrite_azure_deployment") val rewriteAzureDeployment: String = "",
    @SerialName("custom_base_url") val customBaseUrl: String = "",
    @SerialName("custom_prompt") val customPrompt: String = "",
    @SerialName("timeout_ms") val timeoutMs: Long = 4_000,
    @SerialName("rewrite_enabled") val rewriteEnabled: Boolean = true,
    @SerialName("rewrite_timeout_ms") val rewriteTimeoutMs: Long = 30_000,
    @SerialName("azure_endpoint") val azureEndpoint: String = "",
    @SerialName("azure_deployment") val azureDeployment: String = "",
    @SerialName("azure_api_version") val azureApiVersion: String = "2024-10-21",
    @SerialName("azure_model") val azureModel: String = "",
    @SerialName("bedrock_region") val bedrockRegion: String = "us-east-1",
    @SerialName("vertex_project") val vertexProject: String = "",
    @SerialName("vertex_location") val vertexLocation: String = "us-central1",
)

@Serializable
data class BubblePrefs(
    val enabled: Boolean = false,                     // user turned the bubble on (service should run)
    val visible: Boolean = true,                      // false after drag-to-X "hide"
    @SerialName("size_dp") val sizeDp: Int = 40,      // idle circle diameter, 32..64
    val opacity: Float = 1.0f,                        // idle-state paint alpha, 0.4..1.0
    val edge: String = "right",                       // left|right (last snapped edge)
    @SerialName("y_fraction") val yFraction: Float = 0.6f,   // vertical centre / usable screen height
    @SerialName("start_on_boot") val startOnBoot: Boolean = false,
    val haptics: Boolean = true,
    @SerialName("onboarding_done") val onboardingDone: Boolean = false,
)
```
Helpers (pure, same file, real code in Package 0 with tests): 
- `fun OtConfig.toCoreJson(json: Json = CoreJson.json): String` = encode to a `JsonObject`, remove `ANDROID_ONLY_KEYS`, stringify. This is the only way a config reaches Rust.
- `fun OtConfig.sttModel(reg: Registries): String` and `fun OtConfig.llmModel(task: LlmTask, reg: Registries): String` (same fallback rules as desktop `stt_model()` / `llm_model_for`). `sttModel` additionally NEVER returns a streaming-only model (Android has no streaming): a configured streaming-only model falls back to the provider's default, and a provider with no batch model at all is reported by `SttService.preflight` as `NOT_CONFIGURED`.
- `fun OtConfig.rewriteTriggerEffective(): String?` (null if `!aiCleanup.rewriteEnabled` or blank).
- `fun OtConfig.normalized(reg: Registries): OtConfig` (used by `ConfigMigration` on load): coerces enum-like strings (`theme`, `filler_mode`, `activation_mode`, `stt.engine`, `stt.provider`, `ai_cleanup.provider`) to a value Rust accepts, drops `stt.models` / `ai_cleanup.models` / `rewrite_models` keys that are not provider ids, clamps negative numbers to 0, so a hand-edited file can never make the core calls fail.

### 4.2 Audio and VAD (`model/Audio.kt`)
```kotlin
const val SAMPLE_RATE = 16_000
const val MIN_SPEECH_MS = 120L
const val MAX_RECORDING_MS = 5 * 60 * 1000L
const val TRIM_PAD_MS = 150L
const val START_TIMEOUT_MS = 5_000L      // AudioCapture.start deadline (desktop START_TIMEOUT)
const val SILENCE_PROBE_MS = 300L        // all-zero PCM for this long right after the recorder starts = silenced by the OS

class PcmAudio(val samples: ShortArray) {                // 16 kHz mono PCM16
    val durationMs: Long get() = samples.size * 1000L / SAMPLE_RATE
    val isEmpty: Boolean get() = samples.isEmpty()
    val wavByteSize: Int get() = samples.size * 2 + 44
}
data class VadStats(val speechMs: Long, val firstSpeechMs: Long?, val lastSpeechMs: Long?) {
    val isSilent: Boolean get() = firstSpeechMs == null || speechMs < MIN_SPEECH_MS
}
data class CapturedAudio(val pcm: PcmAudio, val deviceLost: Boolean)
```

### 4.3 STT (`model/Stt.kt`)
```kotlin
enum class SttProviderId(val wire: String, val displayName: String, val selfHosted: Boolean = false) {
    OPENAI("openai", "OpenAI"), GROQ("groq", "Groq"), XAI("xai", "xAI"), MISTRAL("mistral", "Mistral"),
    GEMINI("gemini", "Gemini"), DEEPGRAM("deepgram", "Deepgram"), ASSEMBLYAI("assemblyai", "AssemblyAI"),
    CORTI("corti", "Corti"), TINFOIL("tinfoil", "Tinfoil"), OPENROUTER("openrouter", "OpenRouter"),
    CUSTOM("custom", "Your server", selfHosted = true);
    companion object { fun fromWire(s: String): SttProviderId? = entries.firstOrNull { it.wire == s } }
}
data class SttOptions(val model: String, val language: String?, val hints: List<String>, val timeoutMs: Long)
data class SttCredentials(val apiKey: String?, val extra: Map<String, String> = emptyMap())  // Corti: apiKey = client id, extra[client_secret|environment|tenant]
data class Transcript(val text: String, val detectedLanguage: String?, val provider: String, val model: String)

enum class SttErrorCode { AUTH_FAILED, QUOTA_EXHAUSTED, ACCESS_DENIED, RATE_LIMITED, MODEL_NOT_FOUND, PAYLOAD_TOO_LARGE,
    BAD_REQUEST, TIMEOUT, UNAVAILABLE, UNREACHABLE, NO_SPEECH, STREAMING_ONLY, NOT_CONFIGURED, CANCELLED, OTHER }
class SttException(val code: SttErrorCode, val userMessage: String, val detail: String = "", val status: Int? = null) : Exception(userMessage)
```

### 4.4 LLM and text pipeline (`model/Llm.kt`, `model/Text.kt`)
```kotlin
enum class LlmProviderId(val wire: String, val displayName: String) {
    OPENAI("openai","OpenAI"), ANTHROPIC("anthropic","Anthropic"), GEMINI("gemini","Gemini"), GROQ("groq","Groq"),
    OPENROUTER("openrouter","OpenRouter"), CUSTOM("custom","Custom"), AZURE_OPENAI("azure-openai","Azure OpenAI"),
    BEDROCK("bedrock","AWS Bedrock"), VERTEX("vertex","Google Vertex AI");
    companion object { fun fromWire(s: String): LlmProviderId? = entries.firstOrNull { it.wire == s } }
}
enum class LlmTask(val wire: String) { CLEANUP("cleanup"), REWRITE("rewrite"), GUIDED_REWRITE("guided") }

sealed class LlmError {
    data object NotConfigured : LlmError()
    data object Timeout : LlmError()
    data class Http(val status: Int, val detail: String) : LlmError()
    data class Network(val message: String) : LlmError()
    data class InvalidOutput(val message: String) : LlmError()
}
class LlmException(val error: LlmError) : Exception(error.toString())

sealed class RewriteState {
    data object None : RewriteState(); data object Done : RewriteState(); data object Skipped : RewriteState()
    data class Failed(val error: LlmError) : RewriteState(); data object NothingToRewrite : RewriteState()
}
data class CleanedText(
    val raw: String, val text: String, val aiCleaned: Boolean, val cleanupError: LlmError?, val cleanupMs: Long,
    val rewrite: RewriteState, val rewriteMs: Long, val original: String?,   // original = body before rewrite
)
data class RewriteDetection(val kind: Kind, val body: String, val instructions: String?, val phraseProblem: String?) {
    enum class Kind { NO_MATCH, ONLY_PHRASE, MATCH }
}
data class ValidationResult(val ok: Boolean, val text: String?, val error: String?)
```

### 4.5 History (`model/History.kt`, port of `core/history.rs` Entry)
```kotlin
@Serializable enum class HistoryStatus { @SerialName("ok") OK, @SerialName("failed") FAILED, @SerialName("discarded") DISCARDED }
@Serializable data class HistoryEntry(
    val id: Long = 0, val ts: Long = 0, val text: String = "", val raw: String = "",
    val status: HistoryStatus = HistoryStatus.OK, val error: String? = null,
    @SerialName("app_name") val appName: String? = null, @SerialName("app_exe") val appExe: String? = null,  // Android: appExe = package name
    @SerialName("app_path") val appPath: String? = null,
    val provider: String = "", val model: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0,   // VAD speech_ms, not wall time
    @SerialName("latency_ms") val latencyMs: Long = 0,     // stop -> delivered
    @SerialName("ai_cleaned") val aiCleaned: Boolean = false,
    @SerialName("cleanup_failed") val cleanupFailed: Boolean = false,
    val rewritten: Boolean = false, val original: String? = null,
)
```

### 4.6 Dictation (`model/Dictation.kt`)
```kotlin
enum class UiPhase { IDLE, PREPARING, RECORDING, THINKING }
sealed interface ToastKind { data object Copied : ToastKind; data class Error(val canRetry: Boolean) : ToastKind }
sealed interface ToastAction {                       // what tapping an ERROR toast does (Retry arrow toasts use Retry)
    data object Retry : ToastAction
    data class OpenRoute(val route: String) : ToastAction   // opens MainActivity at a `Routes` constant (P6 executes it through Intents.openRoute)
}
data class Toast(val id: Long, val kind: ToastKind, val title: String, val detail: String?, val holdMs: Long,
                 val action: ToastAction? = null)   // Copied 1600, Error 4000
data class TargetApp(val packageName: String, val label: String?, val hasEditable: Boolean, val isSensitive: Boolean)
data class DictationUiState(
    val phase: UiPhase = UiPhase.IDLE, val toast: Toast? = null, val canRetry: Boolean = false,
    val target: TargetApp? = null, val micLive: Boolean = false, val elapsedMs: Long = 0,
)
sealed interface Input {               // port of machine.rs inputs; Arming/hold/hotkey omitted
    data object BubbleTap : Input; data object CancelTap : Input; data object Toggle : Input
    data object Start : Input; data object Stop : Input; data object Cancel : Input
    data object CapTimer : Input; data object JobDone : Input; data object StartFailed : Input
    data object RetryStart : Input
    data object CaptureSilenced : Input   // the OS zero-filled the recorder (section 12.3); RECORDING -> IDLE
    data object EngineFinished : Input    // the on-device LIVE recognizer ended the utterance itself (silence endpoint); RECORDING -> THINKING
}
data class RetryInfo(val entryId: Long?, val discarded: Boolean)   // what the RetrySlot currently holds (entryId = the FAILED / DISCARDED history row it belongs to)
fun interface LevelSource { fun current(): Float }   // 0..1 desktop bar_level, safe to call from any thread
interface Clock { fun nowMs(): Long }                 // model/Clock.kt, plus object SystemClock : Clock
/** Android-only mic outcome of `MicForeground.ensure()`. */
enum class MicEnsureResult { READY, NEEDS_APP_OPEN, NO_PERMISSION }
```

### 4.7 Insert (`model/Insert.kt`)
```kotlin
data class InsertOptions(val smartSpacing: Boolean, val keepInClipboard: Boolean, val target: TargetApp?)
enum class CopyReason { NO_TEXT_FIELD, SERVICE_DISABLED, SENSITIVE_FIELD, INSERT_FAILED, INSERT_UNVERIFIED, AUTO_PASTE_OFF }
// INSERT_UNVERIFIED: SET_TEXT returned true but the node did not change within 250 ms. The text is on the clipboard, PASTE was NOT attempted (it could double-insert).
sealed interface InsertResult {
    data class Inserted(val packageName: String?, val method: Method) : InsertResult { enum class Method { SET_TEXT, PASTE } }
    data class CopiedOnly(val reason: CopyReason) : InsertResult
    data object ClipboardFailed : InsertResult
}
```

### 4.8 Interfaces (`api/*.kt`)
```kotlin
interface TextCore {                       // facade over JNI; every method may throw CoreException. Config-taking calls send cfg.toCoreJson(), never the whole OtConfig
    val available: Boolean                 // false when the native library failed to load; every other member then throws CoreException
    fun cleanup(text: String, cfg: OtConfig, detectedLang: String?, speechMs: Long?): String          // process_pre_llm; "" for filler-only / hallucination
    fun detectRewrite(cleaned: String, cfg: OtConfig, lang: String?): RewriteDetection
    fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String?): String?                  // null = usable, else Settings message
    fun rewriteWordCount(text: String): Int
    fun expandSnippets(text: String, snippets: List<Snippet>): String
    fun hintWords(dictionary: List<String>, snippets: List<Snippet>): List<String>
    fun buildSttPrompt(words: List<String>, maxChars: Int): String
    fun isPromptEcho(text: String, prompt: String): Boolean
    fun cleanupSystemPrompt(customPrompt: String, lang: String?, hints: List<String>): String
    fun rewriteSystemPrompt(lang: String?, hints: List<String>, instructions: String?): String
    fun userMessage(task: LlmTask, text: String): String
    fun validate(task: LlmTask, input: String, output: String): ValidationResult
    fun sanitize(output: String, raw: String): String
    fun registries(): Registries
    fun defaultConfig(): OtConfig
    fun version(): String
    // Dictionary / snippet logic: Rust core/dictview.rs, the same code the desktop tray pages use (no Kotlin re-implementation)
    fun dictAddWords(existing: List<String>, input: String): DictAddResult      // parse_words(input) then add_words (case-insensitive dedupe, first spelling wins)
    fun dictFilter(words: List<String>, query: String): List<Int>                // filter_words: indexes of the matches
    fun dictBudget(cfg: OtConfig): DictBudget                                    // budget + budget_warning + fitting_count over hint_words(dictionary, snippets)
    fun dictParseImport(text: String): DictImport                                // parse_import (JSON array/object or plain text)
    fun dictExportWords(words: List<String>): String                             // export_words_json
    fun dictExportSnippets(snippets: List<Snippet>): String                      // export_snippets_json
    fun dictMergeSnippets(list: List<Snippet>, incoming: List<Snippet>): DictMerge  // merge_snippets
    fun dictTriggerTaken(snippets: List<Snippet>, skipIndex: Int, trigger: String): Boolean  // trigger_taken
}
class CoreException(message: String) : Exception(message)
data class DictAddResult(val words: List<String>, val added: Int)
data class DictBudget(val provider: String, val maxChars: Int?, val maxTerms: Int?, val unused: Boolean,
                      val warning: String?, val fitting: Int, val total: Int)
data class DictImport(val words: List<String>, val snippets: List<Snippet>)
data class DictMerge(val snippets: List<Snippet>, val added: Int)

data class SttModelInfo(val id: String, val name: String, val description: String, val streaming: Boolean, val streamingOnly: Boolean)
data class SttProviderInfo(val id: String, val name: String, val secretName: String, val keyUrl: String, val models: List<SttModelInfo>, val defaultModel: String)
data class LlmModelInfo(val id: String, val name: String)
data class LlmProviderInfo(val id: String, val name: String, val baseUrl: String, val secretName: String, val keyUrl: String, val enterprise: Boolean, val models: List<LlmModelInfo>, val defaultModel: String)
data class Registries(val stt: List<SttProviderInfo>, val llm: List<LlmProviderInfo>)

interface ConfigRepository {
    val config: StateFlow<OtConfig>
    fun snapshot(): OtConfig
    suspend fun update(transform: (OtConfig) -> OtConfig)       // atomic write config.json.tmp -> rename; emits new value
}
interface SecretStore {
    fun get(name: String): String?
    fun set(name: String, value: String)        // trims; empty value removes
    fun remove(name: String)
    fun has(name: String): Boolean
    fun mask(value: String): String             // "sk-...abcd", dots when <= 8 chars (desktop secrets::mask)
}
interface HistoryStore {
    val changes: SharedFlow<Unit>
    fun nextId(): Long
    suspend fun append(entry: HistoryEntry)
    suspend fun find(id: Long): HistoryEntry?
    suspend fun load(limit: Int = 2000): List<HistoryEntry>                    // newest first, sorted by (ts,id) desc
    suspend fun search(query: String, includeDiscarded: Boolean, limit: Int = 2000): List<HistoryEntry>
    suspend fun recentOk(n: Int): List<HistoryEntry>
    suspend fun delete(id: Long)
    suspend fun clear()
    suspend fun prune(retentionDays: Int)
}

interface HttpTransport {
    suspend fun execute(req: HttpRequest): HttpResponse          // non-2xx returned normally; transport failure -> HttpException
    fun prewarm(url: String)                                      // fire-and-forget HEAD {origin}/, 5 s, errors ignored
}
data class HttpRequest(val method: String, val url: String, val headers: Map<String, String> = emptyMap(),
                       val body: HttpBody? = null, val timeoutMs: Long = 30_000)
sealed interface HttpBody {
    class Bytes(val contentType: String, val bytes: ByteArray) : HttpBody
    class Form(val fields: List<Pair<String, String>>) : HttpBody                    // application/x-www-form-urlencoded
    class Multipart(val parts: List<Part>) : HttpBody {
        sealed interface Part { class Text(val name: String, val value: String) : Part
                                class File(val name: String, val filename: String, val contentType: String, val bytes: ByteArray) : Part }
    }
}
class HttpResponse(val status: Int, val headers: Map<String, String> /*lower-case keys*/, val body: ByteArray) { val text: String get() = body.decodeToString() }
class HttpException(val timeout: Boolean, message: String) : Exception(message)

interface SttProvider {                                               // one per cloud provider, stateless
    val id: SttProviderId
    suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript   // throws SttException
}
interface SttService {                                                 // dispatch: caps, streaming-only check, echo filter, key lookup
    suspend fun transcribe(audio: PcmAudio, cfg: OtConfig): Transcript                // throws SttException
    fun preflight(cfg: OtConfig): SttException?                                       // null = OK; NOT_CONFIGURED style failure
    fun prewarm(cfg: OtConfig)
    suspend fun testSample(cfg: OtConfig, sampleWav: ByteArray): Transcript          // Settings "Test transcription"
}
interface LlmClient {
    suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String   // throws LlmException
    fun prewarm(cfg: OtConfig) {}                                                              // default no-op
}
interface TextPipeline { suspend fun clean(raw: String, detectedLang: String?, speechMs: Long, cfg: OtConfig): CleanedText }

interface CaptureSink {
    fun onLevel(level: Float)
    fun onPcm(frame: ShortArray, count: Int) {}
    fun onSilenced() {}                                  // called at most once, from the capture thread, when the first SILENCE_PROBE_MS after the leading discard are all zero or AudioRecordingConfiguration.isClientSilenced() (API 29) is true
}
enum class CaptureFailure { START_FAILED, TIMEOUT, SILENCED, NO_PERMISSION }
class CaptureException(val failure: CaptureFailure, message: String) : Exception(message)
interface AudioCapture {
    val isActive: Boolean
    /** Returns once the recorder is delivering audio. The IMPLEMENTATION enforces [timeoutMs] on a helper thread (a blocking
     *  AudioRecord.startRecording cannot be interrupted by a coroutine timeout): on timeout it throws CaptureException(TIMEOUT)
     *  and a recorder that arrives late is stopped and released by the helper (port of desktop `start_with_timeout`). */
    suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long = START_TIMEOUT_MS)   // throws CaptureException
    suspend fun stop(): CapturedAudio                                                  // idempotent; returns what was captured
    fun cancel()                                                                       // discard, release the mic
}
interface VadAnalyzer { fun analyze(pcm: ShortArray): VadStats; fun trim(pcm: PcmAudio, padMs: Long = TRIM_PAD_MS): PcmAudio }
interface CuePlayer { val startDurationMs: Long; fun playStart(); fun playStop(); fun release() }
interface Haptics { fun start(); fun stop(); fun cancel(); fun error() }               // no-op when disabled in prefs
interface MediaFocus { fun acquire(): Boolean; fun release() }                          // AUDIOFOCUS_GAIN_TRANSIENT; abandon on release

enum class OnDeviceMode { UNAVAILABLE, FED, LIVE }                                      // FED = API 33+ with EXTRA_AUDIO_SOURCE, LIVE = recognizer owns the mic
interface OnDeviceStt {
    val mode: OnDeviceMode
    suspend fun transcribe(audio: PcmAudio, language: String?, hints: List<String>): Transcript    // FED
    /** LIVE: [onEnded] is invoked once (any thread) when the recognizer finished by itself (silence endpoint, results, or error);
     *  the controller then dispatches Input.EngineFinished. */
    suspend fun startLive(language: String?, hints: List<String>, onLevel: (Float) -> Unit, onEnded: () -> Unit)
    suspend fun stopLive(): String                                                                  // LIVE, returns the final text (already available after onEnded, else waits <= 3 s); throws SttException
    fun cancelLive()
}

interface TargetTracker {
    val target: StateFlow<TargetApp?>                  // last known foreground app + focused editable (own package / systemui / IME excluded)
    fun snapshot(): TargetApp?                         // synchronous best effort
}
interface TextInserter { suspend fun insert(text: String, opts: InsertOptions): InsertResult }
interface ClipboardWriter { fun setText(text: String, sensitive: Boolean): Boolean }
interface AppIconProvider { suspend fun icon(packageName: String, sizePx: Int): android.graphics.Bitmap?; fun label(packageName: String): String? }

interface MicForeground {                              // implemented by the service layer, called by the controller
    suspend fun ensure(): MicEnsureResult              // READY = the process may record (FGS promoted to the microphone type); NEEDS_APP_OPEN = every promotion path was refused; NO_PERMISSION = RECORD_AUDIO not granted
    fun invalidate()                                   // the controller saw a silenced recorder: forget the cached promotion so the next ensure() re-promotes
    fun release()                                      // reserved; no-op in v1
}

interface OverlayHostProvider {                        // implemented by P7 (AccessibilityOverlayHost), consumed by P6 BubbleWindow
    val connected: StateFlow<Boolean>                  // accessibility service connected
    fun accessibilityContext(): android.content.Context?   // the connected AccessibilityService (usable to add TYPE_ACCESSIBILITY_OVERLAY windows), else null
}

data class MicDevice(val id: Int, val label: String, val type: Int)     // id = AudioDeviceInfo.id, type = AudioDeviceInfo.TYPE_*
interface MicDeviceLister { fun list(): List<MicDevice> }               // implemented by P4 MicDevices (GET_DEVICES_INPUTS), consumed by P8

interface DictationController {
    val state: StateFlow<DictationUiState>
    val level: LevelSource
    val retryInfo: StateFlow<RetryInfo?>               // non-null while the RetrySlot holds audio (after an STT failure, or after a silent/empty discard when keepFailedAudio && saveDiscarded)
    fun dispatch(input: Input)
    fun retryLast()
    fun retryEntry(entryId: Long): Boolean             // history entry page: true and starts a retry only when retryInfo.entryId == entryId and the machine is IDLE
    fun dismissToast(id: Long)
    fun shutdown()                                     // cancels everything, releases mic/focus (service onDestroy)
}
```

### 4.9 `AppGraph` constructor signatures (frozen; stubs exist from Package 0)
```kotlin
class AppGraph(val app: Application) {
    val core: TextCore            = RustTextCore(OpenTalkNative)                          // P1
    val secrets: SecretStore      = KeystoreSecretStore(app.filesDir, AndroidKeystoreKeyProvider())   // P5
    val config: ConfigRepository  = FileConfigRepository(app.filesDir, core)             // P5
    val history: HistoryStore     = JsonlHistoryStore(app.filesDir)                       // P5
    val http: HttpTransport       = OkHttpTransport()                                     // P2
    val stt: SttService           = DefaultSttService(http, secrets, core)                // P2
    val llm: LlmClient            = DefaultLlmClient(http, secrets)                       // P3
    val text: TextPipeline        = DefaultTextPipeline(core, llm)                        // P3
    val capture: AudioCapture     = AudioRecordCapture(app)                               // P4
    val vad: VadAnalyzer          = DefaultVadAnalyzer()                                  // P4
    val cues: CuePlayer           = AndroidCuePlayer(app)                                 // P4
    val haptics: Haptics          = AndroidHaptics(app, config)                           // P4
    val mediaFocus: MediaFocus    = AudioFocusMediaFocus(app)                             // P4
    val onDevice: OnDeviceStt     = AndroidOnDeviceStt(app)                               // P4
    val micDevices: MicDeviceLister = MicDevices(app)                                     // P4
    val clipboard: ClipboardWriter= AndroidClipboard(app)                                 // P7
    val targets: TargetTracker    = AccessibilityTargetTracker()                          // P7  (reads AccessibilityBridge)
    val inserter: TextInserter    = AccessibilityTextInserter(clipboard)                  // P7
    val icons: AppIconProvider    = PackageAppIconProvider(app)                           // P7
    val overlayHost: OverlayHostProvider = AccessibilityOverlayHost                       // P7 (object over AccessibilityBridge)
    val controller: DictationController = DefaultDictationController(                     // P5
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default), config = config, secrets = secrets, history = history,
        stt = stt, llm = llm, text = text, capture = capture, vad = vad, cues = cues, haptics = haptics, mediaFocus = mediaFocus,
        onDevice = onDevice, targets = targets, inserter = inserter, clipboard = clipboard,
        micForeground = MicForegroundHolder, clock = SystemClock)
}
```
`MicForegroundHolder` (P5) implements `MicForeground` by delegating to `@Volatile var impl: MicForeground?`, which `BubbleService` (P6) sets in `onCreate` and clears in `onDestroy`; `ensure()` returns `NEEDS_APP_OPEN` when no service is registered. `OpenTalkApp.graph` is a `lateinit var graph: AppGraph`, reachable as `(context.applicationContext as OpenTalkApp).graph`. `OpenTalkApp.onCreate`: installs `OtLog.sink = LogcatSink`, then `try { OpenTalkNative.init(filesDir.path) } catch (e: LinkageError) { RustTextCore.markUnavailable(); OtLog.e(...) }` BEFORE building `AppGraph`, and `AppGraph` members that need the library stay lazy-safe (a missing library never crashes app start). The controller calls `llm.prewarm(cfg)` and `stt.prewarm(cfg)` at recording start.

### 4.10 Seams for JVM-testable code (P0, real code)
```kotlin
// util/Logger.kt
fun interface LogSink { fun log(level: Int, tag: String, msg: String, t: Throwable?) }     // level = android.util.Log priority numbers, but no import
object OtLog {
    @Volatile var sink: LogSink = LogSink { _, _, _, _ -> }          // tests: FakeLog; OpenTalkApp installs LogcatSink
    fun d(tag: String, msg: String) = sink.log(3, tag, msg, null)
    fun i(tag: String, msg: String) = sink.log(4, tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = sink.log(5, tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = sink.log(6, tag, msg, t)
}
// util/Sdk.kt
object Sdk { @Volatile var supplier: () -> Int = { android.os.Build.VERSION.SDK_INT }; val int: Int get() = supplier() }
```
Rules: only `LogcatSink.kt` imports `android.util.Log`; pure classes read the API level through `Sdk.int` (tests set `Sdk.supplier = { 34 }`); never dictated text, keys or node text in any log call. Robolectric-tested classes (bubble, service, access) may use the framework directly. P0 adds a Gradle task `checkNoRawLog` (grep) wired into `check`: it fails when any file other than `LogcatSink.kt` contains `android.util.Log` or `println(`.

### 4.11 Cross-package APIs that other packages consume (signatures frozen here; the owner implements them)
```kotlin
// engine/ToastCatalog.kt (P5; consumed by P5 and P8 tests). English constants only; all return Toast(id = 0, ...) and the controller assigns ids.
object ToastCatalog {
    const val COPIED = "Copied"; const val NO_SPEECH = "We didn't catch that"; const val MIC_UNAVAILABLE = "Microphone unavailable"
    const val GENERIC = "Something went wrong"; const val CANT_PASTE = "Couldn't paste"; const val LIMIT = "Recording limit reached"
    const val NOTHING_TO_REWRITE = "Nothing to rewrite"; const val OPEN_APP_FOR_MIC = "Open OpenTalk to enable the microphone"
    const val ENABLE_ACCESSIBILITY = "Turn on accessibility to paste"; const val MIC_PERMISSION = "Allow microphone access"
    fun copied(): Toast
    fun sttFailure(e: SttException, providerName: String, canRetry: Boolean): Toast   // title per 6.5; NOT_CONFIGURED and AUTH_FAILED get action = OpenRoute(Routes.STT) and no retry arrow
    fun preflightFailure(e: SttException, providerName: String): Toast                  // "Add your {Provider} key" / "Set up speech-to-text"; action = OpenRoute(Routes.STT)
    fun rewriteFallback(e: LlmError): Toast                                              // the rewrite_card titles of 6.5; action = OpenRoute(Routes.CLEANUP) for NotConfigured and HTTP 401/403
    fun captureFailure(f: CaptureFailure): Toast                                         // MIC_UNAVAILABLE + detail; NO_PERMISSION -> MIC_PERMISSION, action = OpenRoute(Routes.ONBOARDING)
    fun micEnsure(r: MicEnsureResult): Toast?                                            // null for READY; NEEDS_APP_OPEN -> OPEN_APP_FOR_MIC, action = OpenRoute(Routes.HOME)
    fun pasteProblem(reason: CopyReason): Toast?                                         // null for NO_TEXT_FIELD, INSERT_UNVERIFIED, AUTO_PASTE_OFF (those show only COPIED); SERVICE_DISABLED -> ENABLE_ACCESSIBILITY (action OpenRoute(Routes.ONBOARDING)); SENSITIVE_FIELD / INSERT_FAILED -> CANT_PASTE
    fun noSpeech(): Toast; fun nothingToRewrite(): Toast; fun recordingLimit(): Toast; fun generic(): Toast
}
// data/HistoryQuery.kt (P5; consumed by P8): pure port of core/histview.rs
data class HistoryStats(val dictations: Int, val failed: Int, val words: Int, val avgLatencyMs: Long?)
object HistoryQuery {
    fun queryWords(query: String): List<String>
    fun matches(e: HistoryEntry, words: List<String>): Boolean                            // every word in text, raw, original, app name or provider (histview::matches)
    fun visible(entries: List<HistoryEntry>, query: String, showDiscarded: Boolean): List<Int>   // indexes
    fun wordCount(s: String): Int
    fun stats(entries: List<HistoryEntry>): HistoryStats
    fun statsLine(s: HistoryStats): String                                                // "12 dictations · 1,204 words · avg 1.2 s · 2 failed"
    fun formatLatency(ms: Long): String; fun thousands(n: Int): String
    fun metaLine(e: HistoryEntry, reg: Registries): String                               // "OpenAI · gpt-4o-mini-transcribe · 840 ms"
}
// audio/MicDevices.kt (P4): class MicDevices(ctx: Context) : MicDeviceLister   (the interface is in 4.8)
// Routes (util/Intents.kt, P0): object Routes { const val HOME = "home"; ONBOARDING = "onboarding"; STT = "stt"; CLEANUP = "cleanup"; DICTIONARY = "dictionary"; SNIPPETS = "snippets"; HISTORY = "history"; PREFS = "prefs"; PRIVACY = "privacy"; ABOUT = "about"; fun snippet(i: Int); fun historyEntry(id: Long) }
```

---

## 5. JNI API and the Rust crate

### 5.1 Desktop edits (Package 0, the ONLY desktop changes; done, and past with the desktop app in Rust)
1. `git mv src/core/cleanup.rs src/core/cleanup/mod.rs` and `git mv src/core/dictionary.rs src/core/dictionary/mod.rs`. Reason: a `#[path = ".../cleanup.rs"] mod cleanup;` makes rustc look for the child modules (`fillers`, `lists`, ...) next to the including file (E0583). The `mod.rs` form is behaviour-neutral on desktop (`mod cleanup;` resolves either form; `crate::core::cleanup::...` paths are unchanged). Before moving, `grep -rn "cleanup\.rs\|dictionary\.rs"` outside `target/`: only `docs/PLAN.md:78-79` mention the old names (update those two lines to `cleanup/mod.rs` / `dictionary/mod.rs`).
2. Add to root `.gitignore`: `/android/rust/target`, `/android/.gradle`, `/android/build`, `/android/app/build`, `/android/local.properties`, `*.iml`.
3. Acceptance: desktop `cargo build` and `cargo test` pass exactly as before the move (run with `PATH=$HOME/.cargo/bin:$OPENTALK_RUST_EXTRA_PATH:$PATH`).

A proof-of-concept of this crate (199 host tests passing, `cargo ndk -t arm64-v8a -t x86_64 build --release` succeeding, every LOAD segment aligned `0x4000`, independently re-run by the reviewer) existed in a scratch directory during planning; it is not part of the repo. The layout below reproduces it.

### 5.2 Crate layout (`android/rust`, standalone; the empty `[workspace]` table keeps it out of the desktop package)
```toml
[package]  name = "opentalk_android"  version = "0.1.0"  edition = "2024"
[lib]      crate-type = ["cdylib", "rlib"]          # rlib so `cargo test --lib` runs on the host
[dependencies]
serde = { version = "1", features = ["derive"] }
serde_json = "1"
[target.'cfg(target_os = "android")'.dependencies]
jni = "0.21"
[workspace]
[profile.release]   opt-level = "s"  lto = true  strip = true  codegen-units = 1     # NOT panic = "abort": the glue uses catch_unwind
```
There is NO `.cargo/config.toml`: `cargo ndk` supplies the linker and overrides config rustflags, and NDK r28 already links 16 KB aligned, so nothing depends on a `max-page-size` flag (acceptance verifies the alignment of the built `.so`). `Cargo.lock` is committed.

`src/lib.rs`:
```rust
#[macro_use] mod macros;                 // textual order: macros first
pub mod core; pub mod llm; pub mod stt; pub mod bridge;
#[cfg(target_os = "android")] mod jni_glue;
```
`src/core/mod.rs` (the `#[path]` is relative to the file; `../../` from `rust/src/core/` is `rust/`):
```rust
#[path = "../../shared/core/config.rs"]          pub mod config;
#[path = "../../shared/core/cleanup/mod.rs"]     pub mod cleanup;
#[path = "../../shared/core/dictionary/mod.rs"]  pub mod dictionary;
#[path = "../../shared/core/dictview.rs"]        pub mod dictview;   // only deps: core::config and stt::registry
#[path = "../../shared/core/rewrite.rs"]         pub mod rewrite;
pub mod paths;                                       // shim
```
`src/llm/mod.rs`: `#[path] pub mod prompt;` (`shared/llm/prompt.rs`), `#[path] pub mod registry;` (`shared/llm/registry.rs`), `pub mod providers;` (file `src/llm/providers.rs` containing `#[path = "../../shared/llm/providers/sanitize.rs"] pub mod sanitize;`), plus a verbatim copy of `LlmError` (5 variants + `Display` as `write!(f, "{self:?}")`, desktop `llm/mod.rs:18-32`) and `pub fn rewrite_timeout_ms(cfg: &Config) -> u64` (desktop `llm/mod.rs:103-108`; needed by the `config.rs:497` test). `src/stt/mod.rs`: `#[path = "../../shared/stt/registry.rs"] pub mod registry;`.
`src/macros.rs`: `#[macro_export] macro_rules! log_err`, `log_warn`, `log_info`, `log_debug` (the desktop names, `src/core/logging.rs:34-40`; NOT `log_error`; config.rs calls `crate::log_warn!`). On `target_os = "android"` they write to logcat through `extern "C" { fn __android_log_write(prio: i32, tag: *const c_char, text: *const c_char) -> i32; }` with `#[link(name = "log")]` (no extra crate); on the host they evaluate `format_args!` and discard. Never log dictated text; config errors log key names only.
`src/core/paths.rs`: `OnceLock<PathBuf>`; `pub fn set_app_dir(p: PathBuf)`, `pub fn config_file() -> PathBuf` (= app_dir/config.json); needed because `config.rs` calls `super::paths::config_file()`.
NOT included: `core/timefmt.rs` (uses the `windows` crate on a Windows host; Kotlin uses `java.time`), `core/settings_logic.rs` (embeds a 188 KB wav and calls network code), `core/histview.rs` (depends on `core/history.rs`, which does file I/O and desktop paths; `HistoryQuery` is a Kotlin port). Its table of 61 languages is `testdata/languages.tsv`, mirrored by hand into `ui/prefs/Languages.kt` (P8). `dictview.rs` IS included: its word parsing, dedupe, budget banner, import/export and snippet merging are what P8's dictionary screens call (`dict*` bridge functions), so the budget logic is not re-implemented in Kotlin.

### 5.3 Envelope and glue
Every JNI function returns a UTF-8 JSON `String`: `{"ok":true,"value":<json>}` or `{"ok":false,"error":"<message>"}`. `jni_glue.rs` (Package 0, complete) does for each function: convert args, `std::panic::catch_unwind(AssertUnwindSafe(|| bridge::f(...)))`, map `Ok(Ok(v))` to the ok envelope, `Ok(Err(e))` or a panic to the error envelope, and build a `jstring`. If building the `jstring` itself fails it returns null, and Kotlin treats null as an error. Kotlin never sees a Rust panic.

JNI name mangling: class `com.opentalk.android.OpenTalkCore`, Kotlin `object` with `@JvmStatic external fun` gives symbols `Java_com_opentalk_android_OpenTalkCore_<name>` taking `(JNIEnv, JClass, ...)`. Method names contain no underscores (mangling `_1`).

### 5.4 Kotlin side (`K/OpenTalkCore.kt`, frozen)
```kotlin
object OpenTalkCore {
    init { System.loadLibrary("opentalk_android") }
    @JvmStatic external fun init(filesDir: String): String
    @JvmStatic external fun version(): String
    @JvmStatic external fun cleanup(text: String, configJson: String, detectedLang: String, speechMs: Long): String   // detectedLang "" = none; speechMs < 0 = unknown
    @JvmStatic external fun detectRewrite(cleanedText: String, configJson: String, lang: String): String
    @JvmStatic external fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String): String
    @JvmStatic external fun rewriteWordCount(text: String): String
    @JvmStatic external fun expandSnippets(text: String, snippetsJson: String): String
    @JvmStatic external fun hintWords(dictionaryJson: String, snippetsJson: String): String
    @JvmStatic external fun buildSttPrompt(wordsJson: String, maxChars: Int): String
    @JvmStatic external fun isPromptEcho(text: String, prompt: String): String
    @JvmStatic external fun cleanupSystemPrompt(customPrompt: String, lang: String, hintsJson: String): String
    @JvmStatic external fun rewriteSystemPrompt(lang: String, hintsJson: String, instructions: String): String   // instructions "" = none
    @JvmStatic external fun userMessage(kind: String, text: String): String            // kind: cleanup|rewrite|guided
    @JvmStatic external fun validate(kind: String, input: String, output: String): String
    @JvmStatic external fun sanitize(output: String, raw: String): String
    @JvmStatic external fun registries(): String
    @JvmStatic external fun defaultConfigJson(): String
    // core/dictview.rs (section 5.5)
    @JvmStatic external fun dictAddWords(existingJson: String, input: String): String
    @JvmStatic external fun dictFilter(wordsJson: String, query: String): String
    @JvmStatic external fun dictBudget(configJson: String): String
    @JvmStatic external fun dictParseImport(text: String): String
    @JvmStatic external fun dictExportWords(wordsJson: String): String
    @JvmStatic external fun dictExportSnippets(snippetsJson: String): String
    @JvmStatic external fun dictMergeSnippets(listJson: String, incomingJson: String): String
    @JvmStatic external fun dictTriggerTaken(snippetsJson: String, skip: Int, trigger: String): String
}
internal interface NativeApi { /* same members, non-external */ }
internal object OpenTalkNative : NativeApi { /* each member delegates to OpenTalkCore.x */ }
```
`RustTextCore(native: NativeApi)` (P1) never calls `init`; `OpenTalkApp.onCreate` calls `OpenTalkNative.init(filesDir.path)` once inside `try/catch (LinkageError)` (section 4.9). `object OpenTalkCore`'s `init { System.loadLibrary }` is what throws, so `OpenTalkNative` wraps the first access and `RustTextCore.available` reports it. Unit tests give `RustTextCore` a fake `NativeApi` (`testing/FakeNativeApi.kt`) returning canned envelopes, so no test loads the `.so`. The JNI surface is 25 functions: the 17 text functions plus the 8 `dict*` functions.

### 5.5 Rust bridge functions and JSON contracts (Package 1 implements; signatures are fixed here)
All in `RS/bridge/`, `pub fn`, returning `Result<serde_json::Value, String>`.

**Config parsing (`bridge/config.rs::parse_config(json) -> Config`, lenient):** Kotlin sends the PROJECTED core JSON (`OtConfig.toCoreJson()`), so a clean file parses strictly. If the strict `serde_json::from_str::<Config>` fails, the bridge does not fail the call: it parses the text as a `Value` object and rebuilds the config key by key (start from `Config::default()` as a `Value`; for each top-level key, merge it into a candidate and keep it only if the candidate still deserializes as `Config`), logs the rejected key NAMES with `log_warn!` (never values), and uses the result. Input that is not a JSON object at all yields `Config::default()` plus a logged warning. Only a malformed non-config argument (for example `snippets_json`) returns `ok:false`. Tests: strict parse of the golden fixture; a string `mic_device_id: 5` style type error drops only that key; a bad `stt` object drops only `stt` (dictionary and filler mode survive); garbage input gives defaults.

**Shared contract fixture:** `android/testdata/core_config_full.json` is `OtConfig.toCoreJson()` of `Fixtures.fullyPopulatedConfig()` (every field set to a non-default value, every map non-empty, every optional present, Android-only keys set). Kotlin `CoreConfigContractTest` asserts the projection equals the fixture byte for byte (after normalising whitespace) and that no `ANDROID_ONLY_KEYS` member appears; Rust `tests/config_contract.rs` (P0) does `include_str!("../../testdata/core_config_full.json")`, parses it with strict `serde_json::from_str::<Config>`, and asserts a handful of the non-default values landed (so a renamed or retyped key fails on both sides). Changing `OtConfig` without regenerating the fixture fails Kotlin; changing the fixture without a matching Rust `Config` fails Rust.

| Rust bridge fn | JNI fn | `value` JSON | Desktop source it wraps |
|---|---|---|---|
| `cleanup(text:&str, config_json:&str, detected_lang:&str, speech_ms:i64)` | `cleanup` | string. Language = `detected_lang` only when `cfg.language.trim()` equals "auto" (ASCII case-insensitive) and it is non-empty, else `cfg.language`. `speech_ms < 0` -> `speech_ms: None`. Builds `CleanupCtx{language, filler_mode, dictionary, snippets, speech_ms, fuzzy_dictionary, spoken_line_breaks}` and returns `cleanup::process_pre_llm`. | `daemon/app/pipeline.rs:136-225`, `core/cleanup/mod.rs` |
| `detect_rewrite(cleaned:&str, config_json:&str, lang:&str)` | `detectRewrite` | `{"kind":"no_match"\|"only_phrase"\|"match","body":"..","instructions":null\|"..","phraseProblem":null\|".."}`. Phrase = `cfg.rewrite_trigger_effective()` (none -> `no_match`); validated by `rewrite::Trigger::check(phrase, \|p\| process_pre_llm(p, &plain_ctx))` where `plain_ctx` has empty dictionary and snippets, `fuzzy=false`, `spoken_line_breaks=false`, `speech_ms=None`. A bad phrase gives `no_match` with `phraseProblem` set. | `core/rewrite.rs`, `pipeline.rs:232` |
| `check_trigger_phrase(phrase, filler_mode, lang)` | `checkTriggerPhrase` | string, `""` = usable, else the Settings message from `TriggerProblem::message()` | `core/rewrite.rs:85-92` |
| `rewrite_word_count(text)` | `rewriteWordCount` | number | `rewrite::word_count` |
| `expand_snippets(text, snippets_json)` | `expandSnippets` | string | `dictionary::expand_snippets` |
| `hint_words(dictionary_json, snippets_json)` | `hintWords` | `["..",".."]` | `dictionary::hint_words` (the identical function also exists in `dictview`; one is used) |
| `build_stt_prompt(words_json, max_chars:i32)` | `buildSttPrompt` | string | `dictionary::build_prompt` |
| `is_prompt_echo(text, prompt)` | `isPromptEcho` | bool | `dictionary::is_prompt_echo` |
| `cleanup_system_prompt(custom, lang, hints_json)` | `cleanupSystemPrompt` | string | `llm::prompt::system_prompt` |
| `rewrite_system_prompt(lang, hints_json, instructions)` | `rewriteSystemPrompt` | string (empty `instructions` = none; includes the "EXTRA INSTRUCTIONS" block when present) | `prompt::rewrite_system_prompt`, `push_rewrite_instructions` |
| `user_message(kind, text)` | `userMessage` | string. `cleanup` -> `user_message`, `rewrite` -> `rewrite_user_message`, `guided` -> `rewrite_user_message_with_instructions` | `llm/prompt.rs` |
| `validate(kind, input, output)` | `validate` | `{"ok":true,"text":".."}` or `{"ok":false,"error":".."}` mapping `sanitize::validate`, `validate_rewrite`, `validate_guided_rewrite` (`Err(LlmError::InvalidOutput(m))` becomes `error:m`) | `llm/providers/sanitize.rs:321-431` |
| `sanitize(output, raw)` | `sanitize` | string | `sanitize::sanitize` |
| `registries()` | `registries` | `{"stt":[{"id","name","secret","keyUrl","defaultModel","models":[{"id","name","desc","streaming","streamingOnly"}]}],"llm":[{"id","name","baseUrl","secret","keyUrl","enterprise","defaultModel","models":[{"id","name"}]}]}`. Missing desktop fields become `""` / false. | `stt/registry.rs`, `llm/registry.rs` |
| `default_config_json()` | `defaultConfigJson` | the object `serde_json::to_value(Config::default())` | `core/config.rs` |
| `dict_add_words(existing_json, input)` | `dictAddWords` | `{"words":[..],"added":n}` = `parse_words(input)` then `add_words(&mut existing, ..)` | `dictview::parse_words`, `add_words` |
| `dict_filter(words_json, query)` | `dictFilter` | `[indexes]` | `dictview::filter_words` |
| `dict_budget(config_json)` | `dictBudget` | `{"provider","maxChars":n\|null,"maxTerms":n\|null,"unused":bool,"warning":"..."\|null,"fitting":n,"total":n}` over `hint_words(cfg.dictionary, cfg.snippets)` | `dictview::budget`, `budget_warning`, `fitting_count` |
| `dict_parse_import(text)` | `dictParseImport` | `{"words":[..],"snippets":[{"trigger","replacement"}]}` | `dictview::parse_import` |
| `dict_export_words(words_json)`, `dict_export_snippets(snippets_json)` | `dictExportWords`, `dictExportSnippets` | string | `dictview::export_words_json`, `export_snippets_json` |
| `dict_merge_snippets(list_json, incoming_json)` | `dictMergeSnippets` | `{"snippets":[..],"added":n}` | `dictview::merge_snippets` |
| `dict_trigger_taken(snippets_json, skip, trigger)` | `dictTriggerTaken` | bool | `dictview::trigger_taken` |
| `version()` | `version` | `"0.1.0"` (`env!("CARGO_PKG_VERSION")`) | |
| `init(files_dir)` | `init` | `true`; calls `core::paths::set_app_dir` | shim |

Rewrite orchestration (`clean_with_calls`) is NOT in Rust (it imports `stt`, `timing`, `daemon::audio::vad`). It is re-implemented in Kotlin (`text/DefaultTextPipeline.kt`, section 11.4) using these primitives, including its guard that rewrite detection is skipped when the deterministic text is empty (`pipeline.rs:156`).

Rust tests (host gate: `cargo test --lib --tests -- --test-threads=1`): all desktop inline tests of the included files run as-is (199 passed, 1 ignored in the PoC, plus the `dictview` tests, count recorded in the PR). `cleanup/tests.rs` has wall-clock asserts (`pathological_filler_runs_stay_fast` around line 418, `process_1000_words_is_fast` around line 494; the `cleanup/tests.rs:495-544` timing block) that can fail on a busy machine: single-threaded execution is part of the gate, and on a loaded host the documented escape is `-- --test-threads=1 --skip stay_fast --skip is_fast` (the skip list is allowed ONLY for the acceptance run of an unrelated package, never for P1). Package 1 adds `bridge` tests, one or more per function (golden strings), including: `cleanup("um so uh hello world", ...)` strips fillers; `speech_ms=300` + "Thank you for watching" gives `""`; `detect_rewrite` for `"send it tomorrow rewrite this concisely"`, `"rewrite this concisely"` (only_phrase), and a phrase mid-sentence followed by instructions; trigger-phrase validation messages; `validate` ratio/refusal/duplicate cases; `registries()` contains all 11 STT provider ids and 9 LLM ids; every envelope function returns `ok:false` (not a panic) on malformed non-config JSON input; the `dict*` functions reproduce the `dictview.rs` golden cases (parse/dedupe, filter, budget warning text for OpenAI whisper vs gpt-4o vs Corti, import of array / object / bare snippets / plain text, merge with duplicate triggers); lenient config parsing (above).

---

## 6. Dictation state machine and pipeline

### 6.1 Machine (`engine/Machine.kt`, pure; port of `src/daemon/app/machine.rs`)
`Phase = IDLE | RECORDING | THINKING` (no Arming: hold mode is deferred). `UiPhase.PREPARING` is `RECORDING` while `micLive == false`.

| From | Input | To | Action |
|---|---|---|---|
| IDLE | BubbleTap / Toggle / Start | RECORDING | StartRecording |
| IDLE | RetryStart | THINKING | None |
| RECORDING | BubbleTap / Toggle / Stop / CapTimer | THINKING | StopRecording |
| RECORDING | CancelTap / Cancel | IDLE | CancelRecording |
| THINKING | CancelTap / Cancel | IDLE | CancelJob |
| THINKING | JobDone | IDLE | None |
| RECORDING | StartFailed | IDLE | None |
| RECORDING | CaptureSilenced | IDLE | CancelRecording (the controller shows "Microphone unavailable" and calls `micForeground.invalidate()`) |
| RECORDING | EngineFinished | THINKING | StopRecording (LIVE on-device mode: the recognizer endpointed by itself; the job then collects `stopLive()`) |
| RECORDING | JobDone | IDLE | None ("nothing to transcribe") |
| any | any other | unchanged | None (BubbleTap during THINKING is ignored; no queueing) |

`Start` is idempotent (only from IDLE), `Stop` only from RECORDING. `CaptureSilenced` and `EngineFinished` are ignored in every other phase (a late callback after a cancel or stop must not move the machine). `CapTimer` fires at `MAX_RECORDING_MS` (5 min) and adds the "Recording limit reached" notice after delivery. Tests port the machine.rs test table.

### 6.2 Controller flow (`engine/DefaultDictationController.kt`)
`startRecording(seq)`:
1. UI phase PREPARING immediately (nothing before this may block).
2. `target = targets.snapshot()`; `stt.preflight(cfg)` for the cloud engine (skipped when `engine == "local"`; this fixes the desktop quirk where a local-engine user gets "Add your OpenAI key"); on failure `StartFailed` plus `ToastCatalog.preflightFailure(...)` ("Add your {Provider} key" / "Set up speech-to-text"); tapping that toast opens `Routes.STT`.
3. `seq += 1`; `stt.prewarm(cfg)`; `llm.prewarm(cfg)`; `MicForeground.ensure()` (section 12). `NEEDS_APP_OPEN` / `NO_PERMISSION` give `StartFailed` plus `ToastCatalog.micEnsure(r)` ("Open OpenTalk to enable the microphone" / "Allow microphone access", both tappable).
4. If `cfg.pauseMedia`, `mediaFocus.acquire()`.
5. `capture.start(cfg.micDeviceAndroid, discardLeadingMs, sink)` where `discardLeadingMs = if (cfg.audioCues) cues.startDurationMs + 40 else 0` (the start cue is played when the mic is live and would otherwise be picked up by VAD as speech). The controller does NOT wrap this in `withTimeout`: a blocking `AudioRecord.startRecording` cannot be interrupted by a coroutine, so `AudioCapture.start` enforces `START_TIMEOUT_MS` itself on a helper thread and releases a recorder that arrives late (section 9).
6. On success: if the dictation was cancelled or a stop is pending, honour it (port of `stop_pending`); else `micLive = true`, `haptics.start()`, `cues.playStart()` (only after the mic is live), UI RECORDING, start the 5 min cap timer. On `CaptureException`: release focus and show `ToastCatalog.captureFailure(e.failure)`, then `StartFailed`. Later, if `sink.onSilenced()` fires (the OS zero-fills a recorder it considers not allowed to record, which throws nothing and would otherwise surface as "We didn't catch that"), the controller dispatches `Input.CaptureSilenced`, shows "Microphone unavailable" (detail: Android blocked the microphone; open OpenTalk once to re-enable it), and calls `micForeground.invalidate()`.
7. LIVE on-device engine only: `onDevice.startLive(..., onEnded = { dispatch(Input.EngineFinished) })`. When the recognizer endpoints by itself the machine goes RECORDING -> THINKING exactly as for a tap, and the job takes the text from `stopLive()`.

`stopRecording`: kill the cap timer; UI THINKING; `cues.playStop()` (not on cancel or error), `mediaFocus.release()` after the stop cue, `haptics.stop()`; run `DictationJob`.

`DictationJob.run(seq, ...)` (port of `run_job`, `dictation.rs:898-1020`), on `Dispatchers.Default`, checks `cancelled` after STT, after cleanup, and before insertion:
1. `captured = capture.stop()`; `stats = vad.analyze(samples)`. Silent or cancelled gives outcome Nothing (toast "We didn't catch that"); when `cfg.saveDiscarded`, write a DISCARDED entry.
2. `audio = vad.trim(captured.pcm, 150)`.
3. STT: cloud engine -> `stt.transcribe(audio, cfg)`; local engine FED -> `onDevice.transcribe(audio, ...)`; LIVE -> text returned by `onDevice.stopLive()` (no audio kept, so no Retry; a user tap during LIVE calls `stopLive()` and an `EngineFinished` that follows is ignored).
4. `text.clean(transcript.text, transcript.detectedLanguage, stats.speechMs, cfg)`. Empty result: `NothingToRewrite` gives the toast "Nothing to rewrite"; otherwise Nothing (DISCARDED entry if configured).
5. Delivery: if `cfg.autoPaste`, `target = targets.snapshot()` (retarget at paste time; own package excluded) then `inserter.insert(text, opts)`. `Inserted` is done. `CopiedOnly(NO_TEXT_FIELD)` gives the "Copied" toast (1600 ms). `CopiedOnly(INSERT_UNVERIFIED)` gives the "Copied" toast only (the text may well have landed; PASTE is never tried). `CopiedOnly(SERVICE_DISABLED | SENSITIVE_FIELD | INSERT_FAILED)` gives the "Copied" toast plus `ToastCatalog.pasteProblem(reason)` ("Turn on accessibility to paste", tappable to onboarding, or "Couldn't paste"; reason in the detail/log). If `!autoPaste`: `clipboard.setText(text, sensitive = true)` and the "Copied" toast (deviation from desktop, which shows none: the Android requirement is an explicit toast).
6. History append (`Status::Ok`, fields per 4.5, `appExe = target.packageName`, `latencyMs` = stop to delivered) when `cfg.historyEnabled` and the `PrivacyGate` ticket is still valid. `Done` clears the `RetrySlot`, then at most one error card by precedence: paste problem, rewrite fallback card, recording-limit notice.
7. STT failure gives `Failed(title, message, retry = if (cfg.keepFailedAudio && ticket valid) Kept(audio, speechMs, ticket))`, a FAILED history entry, and `ToastCatalog.sttFailure(...)` (title only, with a Retry arrow if audio was kept; `NOT_CONFIGURED` and `AUTH_FAILED` have no retry arrow and open `Routes.STT` on tap). No automatic retries anywhere. The history row is written first, then the `RetrySlot` is filled with that row's id (`RetryInfo.entryId`).
8. Silent discards (VAD silent, STT `NO_SPEECH`, empty cleaned text): when `cfg.saveDiscarded` a DISCARDED entry is written, and when additionally `cfg.keepFailedAudio` (and the ticket is valid) the UNTRIMMED audio fills the `RetrySlot` with that entry's id and `discarded = true`. This is what makes the history page's "Recover recording" real (below). No toast arrow is shown for discards.

`retryLast()` (port of `retry_last`): only in IDLE with a filled `RetrySlot`; `take()`s it; `Input.RetryStart`; re-snapshots the target; always batch; VAD is not re-run. `retryEntry(id)` is the same call guarded by `retryInfo.entryId == id`. A second failure refills the slot (and writes another FAILED entry, as on desktop). The slot is cleared by: successful delivery, `keepFailedAudio` turned off, privacy epoch revoked, a newer failure or discard. `retryInfo: StateFlow<RetryInfo?>` mirrors the slot so the history entry page can show "Retry transcription" (FAILED row) or "Recover recording" (DISCARDED row) exactly when desktop does (`tray/page/history.rs:518-526`: newest row, not OK, `keep_failed_audio` on) and only when the slot really holds that row's audio.

Cancel: `cancelRecording` (cap timer off, `capture.cancel()`, focus released, no cue, IDLE) and `cancelJob` (sets the `cancelled` flag; the in-flight HTTP result is dropped; nothing inserted or stored). `shutdown()` does both.

`PrivacyGate` (port of `app/privacy.rs`): `Ticket(historyEpoch, audioEpoch, history, failedAudio)`; turning a setting off bumps the epoch so in-flight jobs cannot write history or keep audio even if the setting is turned back on; clearing history bumps `historyEpoch`. A lock is held during the write.

### 6.3 Level source
`AudioCapture` calls `sink.onLevel(level)` every 10 ms hop; the controller stores it in an `AtomicInteger` (float bits) exposed as `level: LevelSource`. The bubble renderer samples it every 80 ms (`WAVE_STEP_MS`).

### 6.4 Targets
`TargetApp` is snapshotted at start (to show the app icon during RECORDING/THINKING) and again at insertion time. If the foreground app changes during the dictation the bubble cross-fades the icon in 180 ms.

### 6.5 Toast catalogue (`engine/ToastCatalog.kt`; titles are exact desktop strings; detail text goes to the log and to content descriptions, never into the capsule)
STT code to title: AUTH_FAILED "Check your API key"; QUOTA_EXHAUSTED "Out of credits"; RATE_LIMITED "Rate limited"; ACCESS_DENIED "Access denied"; MODEL_NOT_FOUND "Model not found"; PAYLOAD_TOO_LARGE "Recording too long"; TIMEOUT/UNAVAILABLE/UNREACHABLE "Connection problem"; NOT_CONFIGURED "Set up speech-to-text"; everything else "Transcription failed". Preflight: "Add your {Provider} key" (detail "Open Settings > Speech-to-Text to add it."); custom without base URL: "Set up speech-to-text". Others: "We didn't catch that"; "Microphone unavailable"; "Something went wrong"; "Couldn't paste"; "Recording limit reached"; "Nothing to rewrite"; rewrite fallbacks: NotConfigured "Add an AI key to rewrite", Timeout "Rewrite timed out", HTTP 401/403 "Check your AI key", HTTP 429 "AI provider rate limited", other HTTP/Network "AI provider unreachable", InvalidOutput "Rewrite didn't look right". Success: "Copied". New Android strings: "Open OpenTalk to enable the microphone" (FGS promotion refused), "Allow microphone access" (RECORD_AUDIO missing), "Turn on accessibility to paste" (copied because the service is disabled). Toast titles are English constants in `ToastCatalog` (decision D13): the catalogue needs no `Context`, JVM tests assert the exact strings, and the capsule draws `Toast.title` directly. XML strings exist only for real Android UI (notification texts and menu labels in `strings_bubble.xml`, Compose screens in `strings_ui.xml`, the service description in `strings_access.xml`/`strings.xml`).

Tap targets (`Toast.action`): `NOT_CONFIGURED` and `AUTH_FAILED` ("Set up speech-to-text", "Check your API key") and the preflight toasts "Add your {Provider} key" / "Set up speech-to-text" open `Routes.STT`; rewrite fallbacks "Add an AI key to rewrite" and "Check your AI key" open `Routes.CLEANUP`; "Open OpenTalk to enable the microphone" opens `Routes.HOME` (the activity promotes the service, 12.3); "Allow microphone access" and "Turn on accessibility to paste" open `Routes.ONBOARDING`. Other error toasts keep the desktop behaviour (tap = Retry when offered, else dismiss). The service that owns the window starts the activity (`Intents.openRoute`); if Android refuses the background activity start it posts a notification whose `PendingIntent` opens the same route (device check in section 17).

---

## 7. Overlay bubble spec (Package 6)

Reuse the desktop geometry and timings verbatim (`docs/SPEC.md` pill sections, `src/daemon/pill/{model,anim,glow,render,theme}.rs`); dp equals desktop logical px.

### 7.1 Window
`WindowManager.LayoutParams(type, FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS | FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT)`, `gravity = TOP|START`, `alpha = 1f` (user opacity is paint alpha), `layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` (API 28; `ALWAYS` is API 30). `setFitInsetsTypes(0)` is API 30 and is called only inside `if (Build.VERSION.SDK_INT >= 30)` (minSdk is 29; on 29 the flags above already ignore insets). `type` comes from the `OverlayHostProvider` (D2): `TYPE_ACCESSIBILITY_OVERLAY` through the connected service's `WindowManager` when `connected`, else `TYPE_APPLICATION_OVERLAY` through the application context when `Settings.canDrawOverlays`; neither available means no window and the notification says why. Switching type removes and re-adds the window at the same coordinates without animation. The window size is the bounding box of everything currently visible or about to become visible (bubble, capsule, cancel button, app bubble, toast), recomputed by `BubbleLayout` on state change; the bubble anchor point stays fixed in screen space while the box grows or shrinks.

Resize protocol (an `updateViewLayout` takes effect one frame late): `BubbleWindow.resize(box) { applied -> ... }` calls `updateViewLayout`, waits for the next `OnLayoutChangeListener` / pre-draw of the content view, then invokes the callback. Growing: resize first, start the animation in the callback. Shrinking: start only after the animation has settled. The window is never resized while an animation runs; animations are drawn inside the already-large box. Content outside the visible parts does not exist because the window is that small, so touches elsewhere reach the app below.

System back gesture: the snapped bubble sits 8 dp from the screen edge, inside the system gesture zone. `BubbleView` calls `setSystemGestureExclusionRects(listOf(bubbleBoundsInViewCoords))` (API 29) after every layout and every bubble move, and clears it while the window is hidden; the rectangle list stays far below the 200 dp-per-edge limit. Whether the system honours exclusion for a non-focusable overlay window is a device check (S3); the fallback if it does not is to keep the 8 dp margin but make the drag handle accept the gesture-edge swipe (`ACTION_CANCEL` from the system is treated as an end of drag, never as a tap).

Side choices (the desktop only docks bottom-right): the cancel button and the app bubble go on the side facing the screen centre; the toast goes above the bubble unless that would leave the screen (then below); everything is clamped 4 dp inside the screen.

### 7.2 Geometry and timing constants (dp / ms)
Idle circle 40 (user `size_dp` scales everything proportionally: factor = size/40); recording capsule 98x36; logo slot 22; wave lane 52x24; 11 bars, 2 wide, 3 gap, min 4, max 22, `height = 4 + level*18`; cancel button diameter = pill height, gap 8, grows from 0.6; app bubble gap 8, icon 22; toast height 28, side padding 16, icon slot 9, icon-label gap 5, retry icon 12, font 11 sp weight 500, 8 above the bubble. Entrance: hold 260, expand 300 (HOUSE), waveform at 660 fading in over 200; shrink 300; glow fade 220; icon swap 180; logo pulse 2000; glow spin 1600; glow breathe 1900; wave step 80, bar ease 75, idle ripple period 1600 / amplitude 2.6 / fade 400. Copied hold 1600; error hold 4000, linger 1200 after the last touch release; max recording 300000; mic start timeout 5000. Easings: HOUSE (0.2,0,0,1), ease-out (0,0,0.58,1), tw-ease-out (0,0,0.2,1), ease-in-out (0.42,0,0.58,1), pulse (0.4,0,0.6,1). Springs (closed-form damped, port of `pill/anim.rs:98-183`): cancel pop omega 17 zeta 0.62, tuck omega 28 zeta 1.0. Colours: fg `#171717` / `#E8E8E8`, muted `#525252` / `#8F8F8F`, frost white@0.56 / `#0E0F13`@0.69, glass border `#1E212D`@0.12 / white@0.08, error red `#DC2626` / `#F87171`, glow bright `#38BDF8`, core `#2563EB`, deep `#6366F1`, head `#EAF6FF`, halo/comet alpha 0.7/0.85 light, 0.8/0.95 dark (all in `BubbleTheme.kt`). Theme follows `cfg.theme` (auto = `Configuration.uiMode`).

### 7.3 Visual states
IDLE: glass circle + logo (ring + 3 bars). PREPARING: circle, logo at 70 % pulsing, border x0.6. RECORDING: after the entrance sequence, capsule with logo + 11-bar waveform (level every 80 ms from `LevelSource`, ease 75 ms, idle ripple when silent), cancel button and app bubble visible (no hover on touch, so they show for the whole of PREPARING/RECORDING/THINKING). THINKING: shrinks to the 40 circle with the rotating comet + breathing halo. Glass: translucent fill + 1 dp border + soft shadow drawn with `Canvas` (backdrop blur is not available to an overlay; use the translucent frost tokens).
Perf: repaint only the bar lane in steady recording frames; tick 16 ms, dropping to 66 ms after 8 unchanged frames; no timers while IDLE (`Choreographer` frame callbacks only while animating).

### 7.4 Gestures (`DragController`)
- Touch slop = `max(ViewConfiguration.scaledTouchSlop, 5 dp)`. Press then move beyond slop is a drag; a tap is never emitted after a drag.
- Tap (up within slop and before the long-press timeout) emits `Input.BubbleTap`; ignored while THINKING (parity with `can_click_pill`).
- Long-press (`ViewConfiguration.getLongPressTimeout()`, no movement) opens `QuickMenu` (Settings, History, Cancel (only when busy), Hide). Hold-to-talk is deferred because long-press is the menu.
- Cancel button tap emits `Input.CancelTap`.
- Error toast: finger down holds it; tap = Retry if it offers one, else dismiss; tappable once 80 % emerged. The "Copied" toast is click-through.
- While dragging, a dismiss target "X" (circle 56 dp, bottom centre, springs in) appears. The bubble magnetises within 72 dp of it; release over it sets `bubble.visible = false` and removes the overlay (the service stays alive with a "Show bubble" notification action).
- Release: spring-snap (`SpringAnimation` from dynamicanimation, damping ratio 0.65, stiffness 300) to the nearest horizontal screen edge with an 8 dp margin (inside the back-gesture zone, hence the exclusion rect of 7.1); the bubble is always fully visible. Persist `edge` and `yFraction` (vertical centre / (screen height minus insets)) to the `bubble` prefs; rotation and fold changes re-apply the fraction.
- Pure `SnapMath` (unit-tested): `nearestEdge(centerX, screenW)`, `snappedX(edge, screenW, bubbleW, marginPx)`, `clampY(y, h, insetTop, insetBottom, screenH)`, `yToFraction` / `fractionToY`, `dismissHit(cx, cy, targetCx, targetCy, radiusPx)`, `magnet(...)`.

### 7.5 Service, notification, tile
`BubbleService` (foreground service, `foregroundServiceType="specialUse|microphone"` in the manifest) owns the window, subscribes to `controller.state`, creates the view on the main thread, and registers `MicForegroundHolder.impl`. Ongoing notification channel `bubble` (IMPORTANCE_LOW): actions Start/Stop (toggle), Cancel, Retry (when `canRetry`), Hide/Show bubble, Settings, and "Enable microphone" (shown while the microphone promotion is not in place; its `PendingIntent` is a promotion path, 12.3). `DictationTileService` (Quick Settings tile) is declared with `ACTIVE_TILE` and `TOGGLEABLE_TILE` meta-data (manifest, 12.1) so the process may update it at any time: `onClick` sends `ACTION_TOGGLE` to the service (also a promotion path); the tile state is `STATE_ACTIVE` while RECORDING/THINKING and `STATE_INACTIVE` otherwise (`STATE_UNAVAILABLE` when mic permission is missing); a collector on `controller.state` calls `TileService.requestListeningState` and `qsTile.updateTile()` while the service is alive. `ActionReceiver` handles notification actions via explicit broadcasts. `BootReceiver` (BOOT_COMPLETED) starts the service in specialUse-only mode when `bubble.enabled && bubble.startOnBoot && (Settings.canDrawOverlays || accessibility enabled)`; the first dictation after boot then relies on the promotion ladder of 12.3.

---

## 8. Text insertion spec (Package 7)

### 8.1 Accessibility service config (`RES/xml/accessibility_service_config.xml`)
`accessibilityEventTypes="typeWindowStateChanged|typeViewFocused|typeWindowsChanged"`, `accessibilityFeedbackType="feedbackGeneric"`, `accessibilityFlags="flagRetrieveInteractiveWindows"`, `canRetrieveWindowContent="true"`, `notificationTimeout="100"`, no `packageNames` filter, `description="@string/a11y_service_description"` (explains that the service is only used to find the focused text field and insert dictated text, and reads no other content), `settingsActivity` = MainActivity. No gestures, no key events, no touch exploration. Deliberately NOT requested: `typeViewTextSelectionChanged` (fires on every caret move in every app), `flagIncludeNotImportantViews` and `flagReportViewIds` (extra event load and tree size; nothing here reads view ids; the focused editable is important for accessibility in every toolkit we target). `android:isAccessibilityTool` is NOT declared (decision in section 18): on Android 14+ views marked accessibility-data-sensitive (banking, password managers) are then invisible to the service and dictation there falls back to the clipboard, which is the privacy posture we want and keeps the declaration honest for store review. If S2 (Chrome) shows that Chrome only exposes its web tree to services of another feedback type, the config flips to `feedbackSpoken|feedbackGeneric` and S2 is re-run; that change is confined to this file.

### 8.2 Target tracking
`AccessibilityBridge` is a process-local singleton holding a weak reference to the connected service and a `MutableStateFlow<TargetApp?>`. On `typeWindowStateChanged`: take `event.packageName`; ignore `com.opentalk.android`, `com.android.systemui`, and windows of type `TYPE_INPUT_METHOD` (use `service.windows`); otherwise remember it as the foreground app. On `typeViewFocused` events record whether `findFocus(FOCUS_INPUT)` is editable (`isEditable`; Compose text fields report it since API 30). `TargetApp.isSensitive = node.isPassword` or an input-type password variation. The state is a hint; the authoritative read happens at insert time.

### 8.3 Insert algorithm (`AccessibilityTextInserter.insert`)
Pure helpers live in `TextMerge.kt` and `SmartSpacing.kt`; the Spannable merge is in `SpannableMerge.kt` (framework class, Robolectric-tested); node access is isolated behind a small `NodeOps` interface (`text()`, `selection()`, `isShowingHint()`, `isPassword()`, `isEditable()`, `refresh()`, `setText(CharSequence)`, `setSelection(Int)`, `paste()`) so the algorithm is unit-testable with fakes, including fakes that apply SET_TEXT after a delay.
1. Service not connected: `clipboard.setText(text, sensitive = true)`; `CopiedOnly(SERVICE_DISABLED)`.
2. Apply smart spacing (append one trailing space unless the text ends in whitespace or an unspaced script: Han, kana, CJK punctuation, fullwidth forms; Hangul is NOT exempt, as on desktop).
3. `root = rootInActiveWindow` (the overlay is NOT_FOCUSABLE, so this is the app underneath); `node = root.findFocus(FOCUS_INPUT)`; fall back to the last known editable node's window if null. Not editable or no node: clipboard + `CopiedOnly(NO_TEXT_FIELD)`. Password field: `CopiedOnly(SENSITIVE_FIELD)` and DO NOT insert (the text is still placed on the clipboard, marked sensitive). Never log node text.
4. Method order = `InsertMethodMemory.preferred(pkg)` (LRU 64, in memory, cleared when the service reconnects), default `[SET_TEXT, PASTE]`. `opts.keepInClipboard` forces `[PASTE, SET_TEXT]` and sets the clipboard first. A method is tried only if the previous one returned `false` (it did nothing); a method that returned `true` ends the algorithm.
5. **SET_TEXT.** `before = node.text.toString()` (snapshot), `current = node.text` unless `node.isShowingHintText` (then empty); `selStart/selEnd = node.textSelectionStart/End` (if `< 0` use `current.length`; swap if reversed; snap both to code-point boundaries). Skip this method when `current.length > 100_000`. Build `merged` with a **`SpannableStringBuilder(current)`** and `replace(start, end, text)`, so mentions, links and emoji spans of the existing content survive (a plain `String` would flatten them). `ok = performAction(ACTION_SET_TEXT, bundle(ARGUMENT_SET_TEXT_CHARSEQUENCE = merged))`. `ok == false`: nothing happened, continue with PASTE. `ok == true`: `ACTION_SET_SELECTION` to `start + text.length`, then POLL up to 250 ms (every 25 ms): `node.refresh()`; if `node.text.toString() != before` the call is verified, even if the app transformed what we sent (auto-capitalise, max length, markdown): remember SET_TEXT for the package and return `Inserted(SET_TEXT)`. If nothing changed within 250 ms, do NOT run PASTE (Chrome, Flutter and React Native apply SET_TEXT asynchronously; a PASTE here would insert the dictation twice): set the clipboard (sensitive) and return `CopiedOnly(INSERT_UNVERIFIED)`; do not update the memory.
6. **PASTE** (when it is first in the order, or SET_TEXT returned false / was skipped): set the clipboard (sensitive) and `performAction(ACTION_PASTE)`; `true` gives `Inserted(PASTE)` and remembers PASTE for the package (the clipboard keeps the dictation: a documented limitation); `false` gives `CopiedOnly(INSERT_FAILED)`.
7. Clipboard writes use `ClipDescription.EXTRA_IS_SENSITIVE` (API 33+), and the same string key `android.content.extra.IS_SENSITIVE` on older versions (harmless).
Invariant (tested with fakes): PASTE is never performed after a SET_TEXT that returned `true`; a fake node that applies SET_TEXT 200 ms late ends with exactly one copy of the text.

### 8.4 App icons
`PackageAppIconProvider`: `PackageManager.getApplicationIcon(pkg)` drawn into a `Bitmap` of the requested size, LRU 16 entries / 1 MB (as desktop). Visibility needs `<queries>` with the LAUNCHER intent (declared in the manifest by P0); `QUERY_ALL_PACKAGES` is NOT used. Label via `getApplicationLabel`.

---

## 9. Audio spec (Package 4)

- `AudioRecordCapture`: opens an `AudioSource` (the seam; production impl `AudioRecordSource`) with `AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, CHANNEL_IN_MONO, ENCODING_PCM_16BIT, bufferBytes)` with fallback to `MIC` when the state is not INITIALIZED; `bufferBytes = max(getMinBufferSize, 4 * 20 ms)`; read 20 ms (320-sample) chunks on a `THREAD_PRIORITY_URGENT_AUDIO` thread; `setPreferredDevice(AudioDeviceInfo with id == deviceId)` when set (a missing device falls back to the default, logged). Samples accumulate in a growable `ShortArray` (reserve 10 s; hard cap `MAX_RECORDING_MS` x 32 bytes/ms = 9.6 MB). The first `discardLeadingMs` of audio is dropped. Everything stays in RAM; nothing is written to disk. Device lost (`AudioRecord.read` returns `ERROR_DEAD_OBJECT`): stop, `CapturedAudio.deviceLost = true`, keep what we have and transcribe it (desktop behaviour). All hardware access sits behind the `AudioSource` seam so the logic is testable.
- **Start timeout (`StartGate`, pure port of `dictation.rs:213-262 start_with_timeout`).** `AudioRecord.startRecording()` can block in the audio HAL and a coroutine `withTimeout` cannot interrupt it, so the opening runs on a helper thread (`rec-open`) and the caller waits at most `timeoutMs` (default `START_TIMEOUT_MS` = 5000). On timeout `start` throws `CaptureException(TIMEOUT)` immediately and marks the slot abandoned; if the helper later succeeds, the late recorder goes to a `discard` callback on the helper thread (stop + release), never to the caller, so the mic and the system indicator do not stay on. A result that lands exactly at the deadline still counts. `StartGate<T>(timeoutMs, starter, discard)` is generic so `StartGateTest` covers: timely success delivered, timeout with late success discarded exactly once, timeout with late failure ignored, starter exception propagated, spawn failure.
- **16 kHz fallback.** `start` asks for 16 kHz first. If the `AudioRecord` cannot be created at 16 kHz (state not INITIALIZED or `getMinBufferSize` is `ERROR_BAD_VALUE`/`ERROR`) it retries at 48000, 44100 and 32000 Hz (in that order, first one that initialises) and converts to 16 kHz with `Resampler`, the pure Kotlin port of desktop `daemon/audio/resample.rs` (streaming polyphase Blackman-windowed sinc, 8 zero crossings, cutoff 0.45 of the lower Nyquist, per-phase DC-normalised kernels, `finish()` flushes the tail). The conversion happens before the level meter, the discard counter and the sample buffer, so everything downstream still sees 16 kHz. The converted path is logged once (rate only).
- **Silence probe.** After the leading discard, the first `SILENCE_PROBE_MS` (300 ms) of PCM are inspected. If every sample is exactly 0, or `AudioManager.getActiveRecordingConfigurations()` reports `AudioRecordingConfiguration.isClientSilenced()` for this client session (API 29), the capture calls `sink.onSilenced()` once. Android zero-fills (instead of throwing) a recorder started by a process that is not currently allowed to record (the while-in-use rule of 12.3); without this probe the user would see "We didn't catch that". A genuinely muted/blocked hardware mic reads the same and gets the same, correct, message. The probe is a pure function (`SilenceProbe`) over the first frames, unit-tested with zero-filled, single-LSB-noise and normal audio.
- **Debug audio injection (device testing without speaking; the `OPENTALK_INJECT_WAV` equivalent).** `WavFileAudioSource : AudioSource` plays a PCM16 mono WAV (any rate; resampled to 16 kHz with `Resampler`) in real time in 20 ms chunks so the meter, VAD, caps and the cue-discard behave exactly as with a microphone. `AudioRecordCapture` selects it only when the app is debuggable (`ApplicationInfo.FLAG_DEBUGGABLE`) AND the file `filesDir/inject.wav` exists (push it with `adb push x.wav /data/local/tmp/inject.wav` then `adb shell run-as com.opentalk.android cp /data/local/tmp/inject.wav files/inject.wav`; `README.md` documents it). It still goes through the FGS/permission checks, but it bypasses the OS silencing, so the silence probe has its own test. The bundled `app/src/main/assets/sample_tts.wav` is the standard injection file.
- `LevelMeter`: port of `src/daemon/audio/meter.rs`: 70 Hz one-pole high-pass, 10 ms hop, 20 ms window, adaptive noise floor clamped -66..-38 dBFS, hysteresis gate (opens above `max(floor+9 dB, -48 dBFS)`, closes after 150 ms below `max(floor+5 dB, -52 dBFS)`), `bar = min(1, (rms*8)^0.75)`, exact `0.0` under the dead zone RMS 0.004. Read the Rust file for the exact floor-tracking constants.
- `DefaultVadAnalyzer`: port of `audio/vad.rs`: 20 ms frames, speech when `rms >= 0.003 && peak >= 0.02` (full scale 1.0), a hangover of up to 300 ms of silence between two speech frames counts as speech; outputs `speechMs`, `firstSpeechMs`, `lastSpeechMs`; `trim(pcm, 150)` keeps 150 ms each side and returns the input unchanged when there is no speech.
- `CueSynth` (pure): port of `daemon/sound.rs`. 44.1 kHz mono i16 sine WAV. Start cue C5 523.25 then E5 659.25; stop cue D5 587.33 then A4 440.00. Each note 90 ms, notes start 115 ms apart, 5 ms lead, gain 0.0001, linear attack to 0.2 over 15 ms, exponential decay back to 0.0001 at 90 ms, 10 ms tail. `startDurationMs` is about 220. `AndroidCuePlayer` renders once and plays with `AudioTrack` MODE_STATIC (`USAGE_ASSISTANCE_SONIFICATION`, `CONTENT_TYPE_SONIFICATION`), one play at a time; no cue on cancel or error; gated by `cfg.audioCues`.
- `AudioFocusMediaFocus`: `AudioFocusRequest.Builder(AUDIOFOCUS_GAIN_TRANSIENT)` with `AudioAttributes(USAGE_MEDIA, CONTENT_TYPE_SPEECH)`, `setAcceptsDelayedFocusGain(false)`, a listener that ignores loss; `abandonAudioFocusRequest` on release. Order on stop mirrors desktop: stop cue, then release focus (media resumes).
- `AndroidHaptics`: `VibratorManager` / `Vibrator` with predefined effects (`EFFECT_TICK`, `EFFECT_CLICK`, `EFFECT_HEAVY_CLICK`), gated by `bubble.haptics`.
- `MicDevices(ctx) : MicDeviceLister` (API in 4.8): lists `AudioManager.getDevices(GET_DEVICES_INPUTS)` as `MicDevice(id, productName or type label, type)`, built-in microphone first; used by Preferences through `AppGraph.micDevices`.
- `AndroidOnDeviceStt`: `mode` is `FED` when `SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)`, `LIVE` when `SpeechRecognizer.isRecognitionAvailable(ctx)` (API 29-32, `EXTRA_PREFER_OFFLINE`), else `UNAVAILABLE`. FED: `createOnDeviceSpeechRecognizer`, pipe our PCM through `ParcelFileDescriptor.createPipe()` using `RecognizerIntent.EXTRA_AUDIO_SOURCE` (+ `EXTRA_AUDIO_SOURCE_CHANNEL_COUNT=1`, `EXTRA_AUDIO_SOURCE_ENCODING=ENCODING_PCM_16BIT`, `EXTRA_AUDIO_SOURCE_SAMPLING_RATE=16000`), `EXTRA_BIASING_STRINGS` from hints on API 33+, `EXTRA_LANGUAGE` when set. All `SpeechRecognizer` calls are posted to the main thread and bridged to suspend with `suspendCancellableCoroutine`. LIVE: start listening, relay `onRmsChanged` (map dB to 0..1 with the same bar formula) to `onLevel`. The recognizer endpoints by itself at a silence gap (`onEndOfSpeech` / `onResults` / `onError`): the first of those calls `onEnded()` once, and the controller turns it into `Input.EngineFinished` (6.1), after which `stopLive()` returns the text that arrived (or waits at most 3 s for `onResults`, then throws `SttException`). A user tap before the engine finished calls `stopListening` and the same `stopLive()`. The pure part (language tag mapping, error code to `SttException` mapping, RMS dB to level) is unit-tested.

---

## 10. STT provider wire formats (Package 2)

Port from `src/stt/providers/*.rs` (read the file for each provider). Audio for batch is a canonical 44-byte-header PCM16 mono 16 kHz WAV.

### 10.1 Common
- `Wav.encode(samples): ByteArray`: `RIFF`, size, `WAVE`, `fmt ` 16, format 1, channels 1, rate 16000, byteRate 32000, blockAlign 2, bits 16, `data`, size, little-endian samples. `Wav.decode` is only needed for the bundled test sample (skip the header, require PCM16 mono 16 kHz).
- Size caps are checked before the network: 25 MiB (`BYOK_FILE_LIMIT`) for OpenAI, Groq, xAI, Mistral, Deepgram, Tinfoil, Custom, Corti; 14 MiB for Gemini batch and OpenRouter (base64 inlined). Failure: `PAYLOAD_TOO_LARGE`, detail `"{n} bytes exceeds the {cap} byte limit"`.
- Dispatch (`DefaultSttService`, port of `stt/mod.rs:185-217`): `cfg.sttModel(reg)` never selects a streaming-only model (section 4.1), so on Android `STREAMING_ONLY` is reachable only through a hand-edited config for AssemblyAI (no batch model at all); `preflight` reports that as `NOT_CONFIGURED` ("Set up speech-to-text") before any recording starts, and a `streamingOnly` model that still reaches `transcribe` gives `STREAMING_ONLY` without touching the network (the Android message of 10.3, which no longer tells the user to "turn on streaming"); empty audio gives `NO_SPEECH`; call the provider; trimmed empty text gives `NO_SPEECH`; echo filter (`TextCore.buildSttPrompt(hints, promptLimit)` then `TextCore.isPromptEcho`) gives `NO_SPEECH` (Corti exempt).
- Options: `model = cfg.sttModel(registries)` (custom: `custom_model`, else `whisper-1`); `language = null` if blank or "auto"; `hints = TextCore.hintWords(dictionary, snippets)`; `timeoutMs = cfg.stt.timeoutMs` (0 means 30000).
- Helpers in `SttPrompt.kt`: `baseLang` (split on `-` / `_`, first part, lower-case), `splitTerms` (split each hint on `,` `\r` `\n`, drop `<` `>`, trim, drop empties), `joinPrompt(hints, maxChars)` (join with ", "; if longer than max chars cut at the last comma inside the budget, else hard cut), `percentEncode` (keep alphanumerics and `-_.!~*'()`, uppercase `%XX` for the rest), `promptLimit(isGroq, model)`: Groq 890; model starts `gpt-4o` 8000; `gpt-transcribe` 65536; else 900.
- Multipart order (cosmetic): `file, model, language, prompt, [keywords[]...]`; the file part is `filename="audio.wav"`, `audio/wav`.
- HTTP: the per-request timeout is an overall call deadline (`callTimeout`), `connectTimeout` 10 s; shared client with `ConnectionPool(4, 30 s idle)`; a pooled connection idle longer than 30 s is not reused; POSTs are never retried (`retryOnConnectionFailure(false)`). User-Agent `OpenTalk/<version> (Android)`. Response body read cap 32 MiB. A timeout is `HttpException(timeout = true)`.

### 10.2 Providers

| Provider | Request | Auth header | Body | Response |
|---|---|---|---|---|
| OpenAI | `POST https://api.openai.com/v1/audio/transcriptions` | `Authorization: Bearer <key>` | multipart: `file`, `model`, `language`=baseLang, `prompt`=joinPrompt(hints,limit); for `gpt-transcribe` also `keywords[]` repeated = first 900 of splitTerms (overflow terms go to `prompt`, limit 65536). Do NOT send `stream` (we parse JSON only). Default model `gpt-4o-mini-transcribe`. | `$.text`. If the reply is an SSE stream anyway (content-type `text/event-stream` or body starts `data:`): `transcript.text.delta` append `delta`, `transcript.text.segment` append `text`, `transcript.text.done` -> `text` wins, `[DONE]` finalises. |
| Groq | `POST https://api.groq.com/openai/v1/audio/transcriptions` | Bearer | same multipart, no keywords, prompt limit 890. Default `whisper-large-v3-turbo` | `$.text` |
| xAI | `POST https://api.x.ai/v1/stt` | Bearer | multipart: `file`; NO `model`; if baseLang is in `ar cs da de en es fa fil fr hi id it ja ko mk ms nl pl pt ro ru sv th tr vi`: `language`, `format=true`; `keyterm` repeated: each hint trimmed and cut to 50 chars, max 100 | `$.text` |
| Mistral | `POST https://api.mistral.ai/v1/audio/transcriptions` | `x-api-key: <key>` (NOT Bearer) | multipart: `file`, `model` (default `voxtral-mini-latest`), `language`, `context_bias` repeated = splitTerms then split on whitespace, first 100 tokens | `$.text` |
| Gemini | `POST https://generativelanguage.googleapis.com/v1beta/interactions` (Interactions API) | `x-goog-api-key: <key>` | JSON `{"model":M,"input":[{"type":"audio","data":"<base64 WAV>","mime_type":"audio/wav"}],"generation_config":{"transcription_config":{"language_codes":["en"],"custom_vocabulary":[...]}}}`; `generation_config` omitted if there is neither language nor vocabulary; vocabulary = trimmed non-empty hints, no cap. Default `gemini-3.5-transcribe` | if `status` is present, non-empty and not `completed`: fail "Gemini transcription failed: {error.message}" / "...did not complete (status: X)". Text = `$.output_text` if non-blank, else join with " " the `text` of `steps[].content[]` where `type=="text"` |
| Deepgram | `POST https://api.deepgram.com/v1/listen?model={model}&smart_format=true&punctuate=true[&language={full code, percent-encoded}][&keyterm={t}...]` | `Authorization: Token <key>` | raw WAV bytes, `Content-Type: audio/wav`. Hints: `keyterm` (model starts `nova-3`) else `keywords`; each trimmed, cut to 50, max 100. Default `nova-3` | `$.results.channels[0].alternatives[0].transcript` (missing is a bad response); `detected_language` from `channels[0].detected_language` |
| Tinfoil | `POST https://inference.tinfoil.sh/v1/audio/transcriptions` | Bearer | same engine as OpenAI, no stream/keywords. Default `voxtral-small-24b`. (No enclave attestation, plain HTTPS.) | `$.text` |
| OpenRouter | `POST https://openrouter.ai/api/v1/chat/completions` | Bearer + `HTTP-Referer: https://github.com/ErsatzHitman/opentalk` + `X-Title: OpenTalk` | JSON `{"model":M,"temperature":0,"messages":[{"role":"system","content":SYSTEM},{"role":"user","content":[{"type":"text","text":"Transcribe this audio."},{"type":"input_audio","input_audio":{"data":"<base64 WAV>","format":"wav"}}]}]}`. SYSTEM = `You are a verbatim speech-to-text engine. Transcribe the audio exactly as spoken, in the language spoken; never translate. Reply with the transcript text only: no preamble, no quotation marks, no markdown, no timestamps, no speaker labels, no commentary. Use natural punctuation and capitalisation. If there is no intelligible speech, reply with nothing.` + (language set: ` The speaker is speaking the language with ISO 639-1 code "{baseLang}".`) + (vocab = joinPrompt(hints,4000) non-empty: ` Spell these names and terms exactly as written when they are spoken: {vocab}.`). Default `google/gemini-3.5-flash-lite` | check `$.error` first (it can come with HTTP 200; `code` in 400..599 is the status, else 502; classify like an HTTP error). Text = `choices[0].message.content` (string, or array of `text` parts). Then `clean_transcript` (`OpenRouterTranscript.kt`, port of `openrouter.rs:98-129`): strip code fences; strip a leading "Here is..:" / "Sure" / "Certainly" / "The transcript" intro line ending in `:`; strip a `Transcription:` / `Transcript:` label; strip wrapping quotes; empty for a placeholder (`(No output)`, `[silence]`, `*inaudible*`, `<blank>`: bracketed, at most 6 words, containing one of the placeholder keywords at `openrouter.rs:175`); empty for a short (<= 240 chars) refusal ("i'm sorry", "i can't", ...) that mentions audio |
| Custom / Azure | base from `cfg.stt.custom_base_url`, model `custom_model` | non-Azure: `Authorization: Bearer <key>` only when a key exists; Azure hosts: `api-key: <key>` | multipart as OpenAI (no stream/keywords); prompt limit 890 if the URL contains `api.groq.com`, else by model. Endpoint resolution (`custom.rs:60-117,180-194`): blank gives `NOT_CONFIGURED` "No server URL is set for the custom endpoint."; add `https://` if no scheme; strip (case-insensitive, keep `?query` / `#hash`) the suffixes `/v1/chat/completions`, `/chat/completions`, `/v1/responses`, `/responses`, `/v1/models`, `/models`, `/v1/audio/transcriptions`, `/audio/transcriptions`, `/v1/audio/translations`, `/audio/translations`; the scheme must be `https`, or `http` to a private host (`localhost`, `0.0.0.0`, `::1`, `*.local`, `*.ts.net`, 127/8, 10/8, 192.168/16, 172.16-31/12, 100.64-127/10, 169.254/16, IPv6 fc/fd/fe8-feb), else `OTHER` "The custom transcription endpoint is invalid or unsupported."; non-Azure URL is `{base}/audio/transcriptions`; Azure hosts (`*.openai.azure.com`, `*.cognitiveservices.azure.com`, `*.services.ai.azure.com`): `{origin}/openai/deployments/{percentEncode(model)}/audio/transcriptions?api-version={v}` with `v` from the user URL's `api-version` else `2024-10-21` (kept as-is if the URL already ends in `/audio/transcriptions` or `/audio/translations`). Self-hosted wording "Your server ..." | `$.text` |
| Corti (last; may slip) | token: `POST https://auth.{env}.corti.app/realms/{tenant}/protocol/openid-connect/token`, form `grant_type=client_credentials&client_id&client_secret&scope=openid`, 12 s, cached until `expires_in - 30 s` (default 300). Then with `Authorization: Bearer` + `Tenant-Name: {tenant}` at `https://api.{env}.corti.app/v2`: `POST /interactions/` `{"encounter":{"identifier":"opentalk-<unique>","status":"completed","type":"consultation"}}` gives `interactionId`; `POST /interactions/{id}/recordings/` raw WAV `application/octet-stream` gives `recordingId`; `POST /interactions/{id}/transcripts/` `{"recordingId":..,"primaryLanguage":"<baseLang or 'en'>","isDictation":true}`; text = `$.transcripts[].text` joined by " "; finally `DELETE /interactions/{id}` fire-and-forget, 10 s. The tenant must match `[A-Za-z0-9_-]+`. Secrets `corti_client_id` (apiKey) + `corti_client_secret` (extra) | see left | see left | see left |
| AssemblyAI | no batch API. Not offered on Android: `SttProviderId.ASSEMBLYAI` stays in the enum (the Rust `Config` needs it) but the picker hides it, as it hides every model with `streamingOnly` (AssemblyAI models, `gemini-3.5-transcribe-live`) via `SttModelInfo.streamingOnly` from `registries()` | | | |

`UrlPolicy` (P0, real code + tests) implements the scheme/private-host rule; P2 (custom STT) and P3 (custom LLM base URL; `http://localhost:11434/v1` must work) both call it. Cleartext is permitted at the manifest level (`network_security_config.xml` base-config `cleartextTrafficPermitted="true"`); enforcement is in code via `UrlPolicy`, because network-security-config cannot express CIDR ranges.

### 10.3 Errors (`SttErrors.kt`, port of `stt/errors.rs`)
HTTP status to code (body lower-cased for signals): 401 AUTH_FAILED; 400/403 + invalid-key signal (`incorrect api key`, `api_key_invalid`, `authentication_error`, `unauthorized`, regex `invalid[ _-]?(x-)?api[ _-]?key`) AUTH_FAILED; 402 QUOTA_EXHAUSTED; 400/403/429 + quota signal (`insufficient_quota`, `credit balance`, `insufficient credits`, `insufficient balance`, `insufficient funds`, `out of credits`, `payment required`) QUOTA_EXHAUSTED; 403 ACCESS_DENIED; 429 RATE_LIMITED; 404 MODEL_NOT_FOUND (self-hosted: only with a model signal in the body, else OTHER, since that is usually a wrong URL); 400 + model signal (`model_not_found`, `unknown|invalid|unsupported model`, `model ... (not found|does not exist|not available|is not supported)` within 80 chars in one sentence) MODEL_NOT_FOUND; 413 PAYLOAD_TOO_LARGE; 400/415/422 BAD_REQUEST; 408/504 TIMEOUT; 5xx UNAVAILABLE; else OTHER. Transport: timeout gives TIMEOUT, anything else UNREACHABLE.

Messages (`{P}` = display name, `{M}` = model, curly quotes around the model): AUTH_FAILED "{P} rejected your API key."; ACCESS_DENIED "{P} denied access. Your key may not include this model."; QUOTA_EXHAUSTED "Your {P} account is out of credit."; RATE_LIMITED "{P} rate-limited the request. Wait a moment and try again."; MODEL_NOT_FOUND "{P} doesn't recognize the model “{M}”." (no model: "...the selected model."); PAYLOAD_TOO_LARGE "This recording is too large for {P}."; BAD_REQUEST "{P} couldn't process this request."; UNAVAILABLE "{P} is having problems right now. Try again shortly."; TIMEOUT "{P} took too long to respond."; UNREACHABLE "Couldn't reach {P}. Check your connection."; NOT_CONFIGURED "No API key is set for {P}. Add it in Settings."; NO_SPEECH "No audio detected"; CANCELLED "Transcription cancelled."; STREAMING_ONLY (Android wording; the desktop text says "Turn on streaming", which does not exist here) "{P} {M} only supports live transcription, which isn't available in this app. Choose another model." (no model: "{P} only supports live transcription, which isn't available in this app. Choose another provider."); OTHER "{P} returned an unexpected error."; a 2xx with an unusable body "{P} returned an unexpected response." Self-hosted uses "Your server" (for example "Your server rejected the API key.", "Couldn't reach your server. Check that it's running.", "No server URL is set for the custom endpoint.").

Detail: `"HTTP {status}: {redacted body}"` plus ` (request id X)` from `x-request-id` / `request-id` / `cf-ray`, capped at 500 chars. Keys are redacted to `[redacted]`: the literal secret when it is 8 chars or longer, its percent-encoded form, and short secrets (3-7 chars) only in credential contexts such as `key=` or `Bearer `. On-device unavailable: `NOT_CONFIGURED` "Speech recognition isn't available on this device."

---

## 11. LLM providers and the text pipeline (Package 3)

### 11.1 Client contract (`DefaultLlmClient`, port of `llm/mod.rs`)
`complete(task, cfg, system, user)`: provider from `cfg.aiCleanup.provider`; base URL from the Rust registry (`Registries.llm`) except Custom (`customBaseUrl`, trimmed, trailing `/` removed, `UrlPolicy`-checked) and Azure; key from `SecretStore.get(provider.secretName)`. A blank base URL, a blank key (not for Custom) or a blank model gives `LlmException(NotConfigured)`. Model: `cfg.aiCleanup.models[provider]` for CLEANUP, `rewriteModels[provider]` for REWRITE / GUIDED_REWRITE, else the registry default.

Timeouts: cleanup `timeoutMs` (0 means 4000); rewrite `rewriteTimeoutMs` (0 means 30000, else clamp 250..60000); the whole call additionally has a hard `withTimeout(timeout + 300 ms)` guard giving `LlmError.Timeout`. No retries. Output-token budget `clamp(inputChars*2, floor, 16384)` with floor 256 (4096 for OpenAI reasoning models); for GUIDED_REWRITE `inputChars` is doubled. Error detail: `error.message`, or `error` as a string, or the raw body; whitespace collapsed, key redacted when 8 chars or longer, cut to 300 chars plus `…`. A 2xx body with a non-null `error` becomes `Http(status = error.code if in 100..599 else 502)`.

Prewarm: when cleanup is enabled or a rewrite trigger is set, the provider is not enterprise, the base URL is `https://` and a key is saved, `http.prewarm(origin)`. It is exposed as the default method `LlmClient.prewarm(cfg)` and called by the controller at recording start.

### 11.2 Providers (exact wire formats)
- **OpenAI**, Responses API: `POST {base}/responses`, `Authorization: Bearer`. Body `{"model":M,"input":[{"role":"system","content":SYS},{"role":"user","content":USER}],"max_output_tokens":N,"store":false,"temperature":0,"reasoning":{"effort":"minimal"|"low"}}`. Omit `temperature` when `openaiRejectsTemperature(model)` (gpt major >= 5 or o-series; `bareModel` = part after the last `/`, lower-cased; o-series = `o` + digit). `reasoning.effort`: "minimal" when the bare model is `gpt-5` or starts `gpt-5-`; "low" for other gpt-N with N >= 5; omitted otherwise. Text = `$.output_text` if non-blank, else the concatenation of `output[].content[].text` for items whose `type` is absent or `"message"`. Empty gives `InvalidOutput("empty completion (...)")`.
- **Anthropic**: `POST {base}/messages`, headers `x-api-key`, `anthropic-version: 2023-06-01`; body `{"model":M,"max_tokens":N,"system":SYS,"messages":[{"role":"user","content":USER}],"temperature":0}`; omit temperature when `rejectsTemperature` (name contains `fable` or `mythos`; opus major >= 5 or opus 4.x with minor >= 7; sonnet major >= 5; haiku major >= 6; ignore date stamps >= 100). Text = concatenation of `content[]` entries with `type=="text"`. `type=="error"` is an embedded error.
- **Gemini**, generateContent: `POST {base}/models/{model}:generateContent` (strip a leading `models/`), `x-goog-api-key`; body `{"contents":[{"role":"user","parts":[{"text":USER}]}],"generationConfig":{"temperature":0|1,"maxOutputTokens":N+1024,"thinkingConfig":..},"systemInstruction":{"parts":[{"text":SYS}]}}`; temperature 1 for `gemini-3-` / `gemini-3.` models, else 0; thinkingConfig: `gemini-2.5-flash*` `{"thinkingBudget":0}`, `gemini-2.5-pro*` `{"thinkingBudget":128}`, Gemini 3 with "pro" `{"thinkingLevel":"low"}`, other Gemini 3 `{"thinkingLevel":"minimal"}`, others none; non-`gemini-` models (Gemma) get no `systemInstruction` and the user text becomes `SYS + "\n\n" + USER`. Response: `promptFeedback.blockReason` gives `InvalidOutput`; text = `candidates[0].content.parts[].text`, skipping `thought:true` parts.
- **Chat Completions** (Groq, OpenRouter, Custom): endpoint `{base}/chat/completions` (kept as is if the base already ends with it); `Authorization: Bearer` when a key exists; OpenRouter adds `HTTP-Referer` and `X-Title: OpenTalk`; body `{"model":M,"messages":[sys,user],"max_tokens":max(N,1024),"temperature":0,...}` with `temperature` omitted when `openaiRejectsTemperature`; `reasoning_effort:"low"` when the model name contains `gpt-oss`, else for OpenRouter `reasoning:{"enabled":false}`. Text = `choices[0].message.content` (string, or `text` parts); an embedded `error` counts only when there is no `choices`.
- **Azure OpenAI**: `POST https://{resource}/openai/deployments/{percentEncode(deployment)}/chat/completions?api-version={ver}` (a bare host gets `https://`, plain http is refused), `api-key` header; classic body `{"messages":[sys,user],"temperature":0,"max_tokens":N}`; reasoning shape (gpt-5+/o-series, decided by `azure_model` else the deployment) `{"messages":..,"max_completion_tokens":max(N,4096),"reasoning_effort":..}` with `reasoning_effort` only for api-version 2025-04-01 or later (or undated); ONE adaptive retry inside the same deadline (a 400 blaming `temperature` / `max_tokens` switches to the reasoning shape; blaming `max_completion_tokens` switches back to classic; blaming `reasoning_effort` resends without it). Deployment = `azure_deployment` (REWRITE may use `rewrite_azure_deployment`), else the model.
- **Bedrock, Vertex**: deferred (section 13). `complete` throws `LlmException(NotConfigured)`; the UI marks them "not available on Android yet".

### 11.3 Prompts and validation
All prompt text comes from Rust (`cleanupSystemPrompt`, `rewriteSystemPrompt`, `userMessage`); Kotlin never duplicates prompt strings. Cleanup hints = `cfg.dictionary` (NOT snippet triggers); rewrite hints = `TextCore.hintWords(dictionary, snippets)`. Output validation: `TextCore.validate(kind, input, output)` (cleanup kind for CLEANUP, rewrite kind for REWRITE, guided kind for GUIDED_REWRITE).

### 11.4 `DefaultTextPipeline.clean` (port of `pipeline.rs:136-225`)
1. `lang = if (cfg.language == "auto") detectedLang else cfg.language`.
2. `det = core.cleanup(raw, cfg, detectedLang, speechMs)`.
3. `detection = core.detectRewrite(det, cfg, lang)`; skipped (treated as `NO_MATCH`) when `det` is empty (port of `pipeline.rs:156`: filler-only or hallucination text never reaches detection or an LLM) or `cfg.rewriteTriggerEffective() == null`.
4. Branches:
   - `NO_MATCH`, text non-empty and `cfg.aiCleanup.enabled`: LLM cleanup (system = `cleanupSystemPrompt(custom, cfg.language, cfg.dictionary)` (the CONFIGURED language, never the detected one: desktop `llm/mod.rs:95,149`; `lang` is only for `detectRewrite`), user = `userMessage(CLEANUP, det)`), validated. A non-empty valid reply replaces the text (`aiCleaned = true`); an error or empty reply keeps `det` and sets `cleanupError`. Never fatal.
   - `ONLY_PHRASE`: `RewriteState.NothingToRewrite`, text `""`.
   - `MATCH`: if `rewriteWordCount(body) < 4 && instructions == null`, paste the body as spoken, state `Skipped`, no call. Otherwise one LLM call (`REWRITE`, or `GUIDED_REWRITE` when `instructions != null`), validated. Valid gives `Done` with `original = body`. An error or invalid output gives `Failed(e)` and the deterministic BODY is used (no fallback to cleanup). The rewrite replaces the cleanup call, so it works with `aiCleanup.enabled = false`.
5. `core.expandSnippets(text, cfg.snippets)` last.
6. Any `CoreException` from the bridge degrades to the raw text (never crash a dictation).

---

## 12. Permissions and foreground-service strategy

### 12.1 Manifest (Package 0; frozen)
Permissions: `INTERNET`, `RECORD_AUDIO`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `VIBRATE`. Not requested: `QUERY_ALL_PACKAGES`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (use `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, which needs no permission), `READ_CLIPBOARD`. `<queries>`: `<intent><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent>` plus `<intent><action android:name="android.speech.RecognitionService"/></intent>`. `allowBackup="false"`, `dataExtractionRules`, cleartext via the network-security-config.

Components (all declared up front): `BubbleService` (`exported=false`, `foregroundServiceType="specialUse|microphone"`, `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Persistent floating dictation bubble drawn over other apps"/>`), `OpenTalkAccessibilityService` (`exported=true`, `BIND_ACCESSIBILITY_SERVICE`, `<meta-data android:name="android.accessibilityservice" android:resource="@xml/accessibility_service_config"/>`), `DictationTileService` (`BIND_QUICK_SETTINGS_TILE`, `exported=true`, label/icon, plus `<meta-data android:name="android.service.quicksettings.ACTIVE_TILE" android:value="true"/>` and `<meta-data android:name="android.service.quicksettings.TOGGLEABLE_TILE" android:value="true"/>`: without `ACTIVE_TILE` the system does not let the process update the tile state outside `onStartListening`, so it could not mirror the dictation phase), `ActionReceiver` (`exported=false`), `BootReceiver` (`BOOT_COMPLETED`, `exported=true`), `MicBootstrapActivity` (`Theme.Translucent.NoTitleBar`, `excludeFromRecents`, `taskAffinity=""`, `noHistory`, `exported=false`, `showWhenLocked=false`; its window is made non-focusable and non-touchable in code, 12.3), `MainActivity` (launcher). `ManifestContractTest` (Robolectric, P0) asserts every component, exported flag, FGS type, the two tile meta-data entries and the permission list above, so P6/P7 cannot silently drift.

### 12.2 Runtime permission flow (onboarding wizard, P8, in this order)
1. Microphone (`RECORD_AUDIO`) first: Android 14+ throws `SecurityException` when a microphone-type FGS starts without the grant.
2. Notifications (`POST_NOTIFICATIONS`, API 33+): without it the FGS still runs but the user cannot see the controls; the wizard explains and allows skipping.
3. Accessibility service (`Settings.ACTION_ACCESSIBILITY_SETTINGS`); check via `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`. For sideloaded builds the toggle is greyed out ("restricted setting", Android 13+): the wizard shows the steps (App info, three-dot menu, "Allow restricted settings"). Includes the disclosure text of what the service reads. It also hosts the bubble window (D2), so with it enabled the overlay permission below is only a fallback.
4. Display over other apps (`Settings.ACTION_MANAGE_OVERLAY_PERMISSION` with a `package:` URI); check `Settings.canDrawOverlays`. Marked "recommended backup" and skippable once step 3 is done; required otherwise.
5. Speech-to-text (the step the first draft was missing): either pick a provider and paste its key (`SecretField`, "Get a key" link, "Test transcription"), or choose the on-device recognizer. Skippable, but until it is done Home shows a banner and the first dictation shows the tappable "Add your {Provider} key" toast that opens `Routes.STT`.
6. Battery optimisation: open `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`; optional. Mention OEM autostart screens as a hint.
Each step re-checks in `onResume`; the wizard can be re-opened from Home. Optional steps may be skipped. The bubble can be enabled when the microphone is granted AND (accessibility is connected OR the overlay permission is granted).

### 12.3 FGS rules and the strategy
Facts used (verify the unconfirmed ones on a device, section 17):
- Android 14 (API 34) requires every FGS to declare a type and hold the matching `FOREGROUND_SERVICE_*` permission. A `microphone` FGS additionally requires `RECORD_AUDIO` to be granted before `startForeground`, and (the while-in-use restriction in force since Android 11) must be started while the app is in a state that grants while-in-use access (visible activity; user interaction with a notification action, tile, widget or bubble; and so on). Otherwise `startForeground` throws `ForegroundServiceStartNotAllowedException` or `SecurityException`.
- Android 15 (API 35): `BOOT_COMPLETED` receivers may not start FGS of types including `microphone`; `specialUse` is allowed. Apps holding `SYSTEM_ALERT_WINDOW` may start an FGS from the background only while they have a visible overlay window. 16 KB page size support is required for target 35+ (handled in section 5). `dataSync` / `mediaProcessing` timeouts do not affect us.
- Android 16 (API 36): predictive back and edge-to-edge are the default for target 36 (Material 3 handles insets; `MainActivity` calls `enableEdgeToEdge()`); adaptive layouts ignore orientation locks on large screens (do not lock orientation); no new FGS restriction relevant here. Accessibility restricted-settings gating applies to sideloaded installs.

What the first draft got wrong, and the corrected model:
- Microphone eligibility is evaluated when `startForeground(..., FOREGROUND_SERVICE_TYPE_MICROPHONE)` is CALLED, not when the service was started as `specialUse`. A service that was started as specialUse from the background and later asks for the microphone type is judged at that later moment. Whether a tap on our overlay window counts as a while-in-use grant is unconfirmed, so it is a device gate (S1), not an assumption.
- The dangerous failure is silent. A process that is not allowed to record gets a working `AudioRecord` that returns zero-filled buffers (no exception). The capture layer therefore carries a silence probe (section 9) and the controller maps it to "Microphone unavailable", never to "We didn't catch that".

Strategy (one service, one notification, several promotion paths):
1. **Bubble state (always on)**: `BubbleService` runs as a `specialUse` FGS whenever the bubble is enabled. It is started only from contexts allowed to start it: an activity in the foreground, the QS tile click, a notification action tap, `BOOT_COMPLETED` (specialUse is allowed), or any time while it already has a visible overlay/accessibility window. Start with `ServiceCompat.startForeground(this, ID, notification, FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`, adding `FOREGROUND_SERVICE_TYPE_MICROPHONE` when started from a foreground-eligible context and `RECORD_AUDIO` is granted.
2. **Promotion paths that do not need an activity** (all funnel into `BubbleService.promoteMic()`, which calls `startForeground(ID, notification, SPECIAL_USE or MICROPHONE)` inside try/catch of `ForegroundServiceStartNotAllowedException`, `SecurityException`, `IllegalStateException`):
   a. **MainActivity visible**: `MainActivity.onStart` (P8) calls `Intents.promoteMic(ctx)` whenever `bubble.enabled` and `RECORD_AUDIO` is granted. Switching the bubble on from Home does the same. After this the process is promoted for its whole lifetime.
   b. **Notification action**: the ongoing notification carries an "Enable microphone" action (shown while not promoted) whose `PendingIntent` targets `ActionReceiver` with `ACTION_PROMOTE_MIC`. A user tap on a notification action is an allowed while-in-use context.
   c. **QS tile**: `DictationTileService.onClick` sends `ACTION_TOGGLE` (start/stop) and `ACTION_PROMOTE_MIC` first.
   d. **The first dictation**: `MicForegroundController.ensure()` (called by the controller on every dictation start) returns `READY` at once if already promoted; otherwise it tries `promoteMic()` directly from the overlay tap.
3. **Fallback ladder** when `ensure()`'s direct attempt is refused (expected after a boot or process restart):
   - R1: `promoteMic()` from the tap (above) — may work if the tap counts.
   - R2: `MicBootstrapActivity`, started from the service. It is allowed because we hold a visible overlay window. To avoid stealing the IME and window focus from the target field (the later `findFocus(FOCUS_INPUT)` would fail and the dictation would fall back to "Copied", which is exactly the first-tap-after-boot case), its window is created `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`, 1x1 px, `alpha = 0`, translucent theme; in `onCreate` it calls `promoteMic()` and `finish()`es within one frame; `ensure()` waits for the promotion (timeout 1500 ms). Whether a non-focusable activity window keeps the target app's focus and IME is spike item S1e. If it does not, R2 is dropped from the ladder (set `BubbleService.USE_BOOTSTRAP_ACTIVITY = false`) and R3 becomes the first fallback.
   - R3: `ensure()` returns `NEEDS_APP_OPEN`; the controller shows the tappable toast "Open OpenTalk to enable the microphone" (opens `Routes.HOME`, which promotes through path 2a) and the notification action 2b is highlighted (heads-up once per boot).
4. After a dictation ends the service stays promoted for the rest of the process lifetime (no flapping; a microphone-type FGS that is not recording shows no mic indicator and has no timeout). `MicForeground.release()` is a no-op in v1 and exists for a future "demote on idle" option. `MicForeground.invalidate()` (called after a silenced recorder) clears the cached "promoted" flag so the next `ensure()` runs the ladder again.
5. The notification is always posted (required) and, while the bubble is enabled, is not dismissible; users can hide the bubble (X target, menu, notification) without stopping the service, or stop the service from the notification ("Quit").
6. The bubble window never takes focus: `FLAG_NOT_FOCUSABLE`, no `requestFocus`; the long-press menu is a second NOT_FOCUSABLE window with `FLAG_WATCH_OUTSIDE_TOUCH`.
7. Android 12+ untrusted-touch rule: an application overlay is the touched window, so it is unaffected; keep `params.alpha = 1f` and draw translucency in the paint. `TYPE_ACCESSIBILITY_OVERLAY` is exempt from the rule by construction.
8. **Gate**: the whole table above is only a hypothesis until spike S1 (section 17) has been run on Android 14, 15 and 16 devices. If S1 shows that no non-activity path promotes after a reboot, the documented degraded mode is: the first dictation after boot always shows "Open OpenTalk to enable the microphone" (notification action or opening the app promotes for the rest of the process), and the lead decides whether that is acceptable for v1 before P6's service work is merged.

Play Store note: the accessibility API declaration, the `specialUse` subtype justification and the microphone FGS use must be justified in the store listing; sideloading is the default distribution for v1.

---

## 13. Feature parity table

Legend: IN = in v1, PART = reduced, DEF = deferred (reason), N.A. = no Android equivalent.

| Desktop feature | Android | Status / reason |
|---|---|---|
| Pill idle/recording/thinking visuals, 11-bar waveform, glow, entrance timeline | Bubble, same geometry/timings/colours | IN |
| Click pill = toggle | Tap bubble | IN |
| Drag pill (not persisted) | Drag, spring-snap to edge, persisted, X dismiss target | IN (better) |
| Right-click menu | Long-press quick menu (Settings, History, Cancel, Hide) | IN |
| Cancel X (hover) / Esc | X button shown for the whole busy period | IN |
| Toasts: Copied, error + Retry, descriptions in log | Same capsules; finger-down holds an error toast | IN |
| App bubble (target icon) | Target package icon, 180 ms cross-fade | IN |
| Hotkey (Ctrl+Win), hold-to-talk, Start-menu suppression | none | N.A. / DEF: no global hotkeys on Android; long-press is the menu. QS tile and notification replace the hotkey |
| Auto-hide when idle, panel position | Hide via X/menu; persisted position | PART |
| Start/stop cues | Same synthesis | IN |
| On-device STT that ends the utterance by itself (no desktop equivalent) | LIVE mode (`Input.EngineFinished`) | DROPPED in final review: it could use a network recognizer while the UI said on-device. On-device is FED-only on API 33+; `EngineFinished` stays in the machine but is unused |
| Pause media | `AUDIOFOCUS_GAIN_TRANSIENT` (setting "Pause media while dictating", default on) | PART: focus is the Android-native equivalent |
| Mute system audio (`mute_system_audio`, desktop default on: mutes the default playback device while recording, restored afterwards) | none | DEF / dropped on purpose: Android has no per-device mute; muting `STREAM_MUSIC` with `adjustStreamVolume` would change the user's volume state and needs restore-on-crash logic for little gain over audio focus. The key is not in `OtConfig` (Rust keeps its default, which is unused on Android) |
| Mic warm hold, mic device | Device picker; warm hold dropped | PART: `AudioRecord` starts in tens of ms, no 250-700 ms driver init |
| 5 min cap, 5 s mic start timeout, VAD gate, 150 ms trim | Same constants | IN |
| Paste via Ctrl+V + clipboard restore | Accessibility SET_TEXT merge / PASTE, clipboard fallback; no clipboard restore | PART: Android 10+ forbids background clipboard reads, so the previous clip cannot be saved. After a PASTE insert with keep-in-clipboard off the dictation is cleared from the clipboard 2 s later (unless another clip replaced it) |
| Smart spacing, keep-in-clipboard | Same semantics | IN |
| Terminal Ctrl+Shift+V, UIPI elevation | none | N.A. |
| STT cloud: OpenAI, Groq, xAI, Mistral, Gemini, Deepgram, Tinfoil, OpenRouter, Custom/Azure | Kotlin ports, batch | IN |
| STT: Corti | 4-call REST flow | IN, lowest priority (may slip within P2) |
| STT: AssemblyAI, Gemini Live, OpenAI/Deepgram realtime streaming | | DEF: WebSocket sessions; batch is the desktop default and Retry needs batch. AssemblyAI and `gemini-3.5-transcribe-live` are streaming-only, so they are HIDDEN from the Android provider/model pickers (not listed and failing); a hand-edited config that selects one gets the Android `STREAMING_ONLY` / "Set up speech-to-text" handling of section 10 |
| STT local sherpa-onnx models | `SpeechRecognizer` on-device | PART: no-key option; sherpa-onnx has Android builds but 100-600 MB downloads and native packaging are a separate phase. Settings has no Test button for it. It needs API 33+ and an installed on-device recognizer (FED via `EXTRA_AUDIO_SOURCE`, segmented session); otherwise it is unavailable and there is no network-recognizer fallback |
| Deterministic cleanup, dictionary, fuzzy fix, line breaks, snippets, rewrite detection, prompts, validation | Reused Rust via JNI | IN |
| AI cleanup + voice rewrite | Kotlin providers: OpenAI, Anthropic, Gemini, Groq, OpenRouter, Custom, Azure | IN |
| AI: Bedrock (SigV4), Vertex (JWT) | | DEF: enterprise, large surface, untestable without credentials |
| Retry last failed dictation (audio in RAM only) | Same one-slot retry | IN |
| History (JSONL, search, copy, delete, retention, stats) | JSONL port; adds "re-insert". Retention is enforced at app start, every 6 hours and when the setting changes (`RetentionPruner`). History rows and Home "Recent" show no per-app icon (the app name is on the entry page) | IN / PART (icons) |
| History entry page "Retry transcription" (FAILED) and "Recover recording" (DISCARDED) | Same buttons on the newest non-OK row while `keepFailedAudio` is on and the RetrySlot holds that row's audio (`DictationController.retryEntry`) | IN |
| Error toast deep link (desktop: tap = retry/dismiss only) | "Add your {Provider} key" / "Set up speech-to-text" / "Check your API key" open the STT settings; mic/accessibility toasts open onboarding | IN (new) |
| Mic start timeout with late-recorder cleanup (`start_with_timeout`) | `StartGate` in the capture layer | IN |
| 16 kHz capture refused -> `resample.rs` | Kotlin `Resampler` port, fallback rates 48000/44100/32000 | IN |
| Dictionary budget banner, parse/dedupe/import/export (`core/dictview.rs`) | Same Rust file through 8 `dict*` JNI functions | IN (reuse, not re-implementation) |
| `OPENTALK_INJECT_WAV` test hook | Debug-only `filesDir/inject.wav` audio source | IN (debug builds only) |
| Privacy tickets/epochs | Port | IN |
| Secrets (DPAPI) | Keystore AES-GCM | IN |
| Settings pages (Preferences, STT, Cleanup & AI, Dictionary, Snippets, History, Privacy, About) | Compose M3 | IN; the Hotkeys page is N.A. |
| Dictionary import/export via clipboard | Same (user-initiated, in the foreground) | IN |
| Launch at login | `start_on_boot` via BootReceiver | IN |
| Tray menu, single-instance IPC, `--render-*` tools, DWM capture exclusion | | N.A. |
| Theme light/dark/auto | Same; the bubble follows | IN |
| Quick Settings tile, notification actions | | IN (new) |
| (no desktop equivalent) | OpenTalk voice keyboard (`ime/VoiceKeyboardService`): an input method with one mic button that commits the text itself. Needs no accessibility and no restricted setting, so it works for APK-file installs; the bubble also types through it while it is on screen (`RoutingTextInserter`) | IN (new) |
| Onboarding / permissions wizard | | IN (new) |
| Latency log, `--bench`, `OPENTALK_*` env overrides | Debug `Log` of the same timing fields (no text) | PART |

---

## 14. Build steps

Prereq env (Git Bash): `export ANDROID_HOME=<android-sdk>` and `export PATH=$HOME/.cargo/bin:$OPENTALK_RUST_EXTRA_PATH:$PATH`; JDK 17 on PATH; NDK `28.2.13676358` installed under `$ANDROID_HOME/ndk/`.

1. Rust, host tests: `cd android/rust && cargo test --lib --tests -- --test-threads=1` (or `android/scripts/test-rust.sh`). Single-threaded because the desktop wall-clock tests in `cleanup/tests.rs` can fail on a loaded machine.
2. Rust, device libs (what Gradle runs): `cd android/rust && cargo ndk -t arm64-v8a -t x86_64 -o <outDir> build --release`; `armeabi-v7a` is added with `-PrustAbis=arm64-v8a,x86_64,armeabi-v7a`. Needs `ANDROID_NDK_HOME` (Gradle passes `androidComponents.sdkComponents.ndkDirectory`).
3. Gradle wrapper (once): `cd android && gradle wrapper --gradle-version 9.7.1 --distribution-type bin`; commit `gradlew`, `gradlew.bat`, `gradle/wrapper/*`.
4. App: `cd android && ./gradlew assembleDebug assembleRelease testDebugUnitTest lint`. `assembleRelease` (R8 on, unsigned) is part of verification because JNI name keeping and serialization keep-rules only fail in a minified build.
   - Rust is built by a registered task class `BuildRustJni` in `app/build.gradle.kts`: `abstract class BuildRustJni @Inject constructor(private val exec: ExecOperations) : DefaultTask()` with `@get:InputFiles` (`android/rust` without `target` and `jniLibs`: `src`, `shared`, `Cargo.toml` and `Cargo.lock`), `@get:Input` (ABI list) and `@get:OutputDirectory val outDir`. Its action calls `cargo ndk ...` DIRECTLY through `exec.exec { }` (Gradle 9 has no `project.exec`); it does NOT go through `scripts/build-rust.sh`, because from PowerShell or an IDE `bash` can resolve to the WSL launcher. It prepends `~/.cargo/bin` to `PATH` and sets `ANDROID_NDK_HOME`. It is skipped with `-PskipRust=true` (CI without Rust: the app then fails at `loadLibrary` on a device, caught by `OpenTalkApp`; all JVM tests still run because no unit test loads the native library).
   - The output is wired with the supported AGP 9 path: `androidComponents.onVariants { variant -> variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRustJniTask, BuildRustJni::outDir) }`. No `sourceSets { jniLibs.srcDir }` and no hand-written `merge*JniLibFolders` dependencies; the generated-source wiring carries the task dependency by itself.
   - `ndkVersion = "28.2.13676358"`, `abiFilters` = `arm64-v8a`, `x86_64` (+ optional `armeabi-v7a`), `packaging.jniLibs.useLegacyPackaging = false` (uncompressed, 16 KB aligned).
   - `buildTypes.release { isMinifyEnabled = true; isShrinkResources = true }` with `proguard-rules.pro` containing `-keep class com.opentalk.android.OpenTalkCore { native <methods>; }`, `-keepclasseswithmembernames class * { native <methods>; }` and the kotlinx.serialization keep rules for `com.opentalk.android.model.**` and the `core` DTOs (Rust finds the functions by the exact JNI symbol `Java_com_opentalk_android_OpenTalkCore_<name>`, so renaming `OpenTalkCore` or any external method would crash on first use; serialization keeps `$serializer` companions).
   - Lint: `lint { abortOnError = true; checkDependencies = false; warningsAsErrors = false }`. Packages must fix lint ERRORS (permissions, FGS type, exported components, `MissingPermission`, `InlinedApi`, `NewApi` for the guarded API 30 calls) properly; a `@SuppressLint` needs a one-line justification comment. No baseline file.
   - Tests: `testOptions.unitTests { isReturnDefaultValues = false; isIncludeAndroidResources = true }`; Robolectric config in `src/test/resources/robolectric.properties` (`sdk=34`, `graphicsMode=NATIVE`).
5. The app needs nothing outside `android/`: a copy of this folder alone builds and passes its tests.
6. Native/R8 checks after `assembleRelease`: `llvm-nm -D` of each ABI's `libopentalk_android.so` lists all 25 `Java_com_opentalk_android_OpenTalkCore_*` symbols; `llvm-readelf -l` shows `Align 0x4000` on every LOAD segment; `apkanalyzer dex packages --defined-only app-release-unsigned.apk` still lists the 25 `OpenTalkCore` methods under their original names (the R8 keep rule works); `unzip -l` shows the `.so` for both ABIs.

---

## 15. Test plan

Two kinds of host tests run under `testDebugUnitTest` (no emulator, no native library):
- Pure JVM tests (the default): no Android framework; `unitTests.isReturnDefaultValues = false` so accidental framework use fails loudly. Logging goes through `OtLog`, API levels through `Sdk.int` (4.10), so pure classes never touch `android.util.Log` or `Build.VERSION`.
- Robolectric tests (`@RunWith(RobolectricTestRunner::class)`, `sdk=34`, `GraphicsMode.NATIVE`, configured by P0): used for classes that are Android-bound by nature (`BubbleRenderer` onto a real `Bitmap`, `BubbleService`, notifications, the tile, `SpannableMerge`, the manifest). P0's `RobolectricSmokeTest` proves native graphics runs on this Windows host and records the outcome in the README; if it cannot, the golden tests are `assumeTrue(NativeGraphics.available)` and the review checklist items replace them, which must be stated in the P6 PR.

| Area | Tests (owner) |
|---|---|
| Provider request builders | per provider: URL, headers, multipart parts/order, JSON body for model/language/hints combinations, caps (P2); OpenAI temperature/reasoning rules, Anthropic temperature rule, Gemini thinking/temperature/Gemma inlining, Chat reasoning flags, Azure shapes and the 400-retry switch (P3). Use `FakeHttpTransport` capturing `HttpRequest`. |
| Response parsing | OpenAI JSON + SSE, Gemini interactions (`output_text` and `steps`), Deepgram path, OpenRouter content array + embedded error + `clean_transcript` cases, Corti 4-call script, LLM responses per provider incl. embedded errors and empty-output errors (P2/P3) |
| Errors | status to code table (incl. signals, self-hosted 404), message strings, redaction, request-id detail (P2); LLM error detail/redaction (P3) |
| WAV encoder | header bytes, sizes, round-trip decode, 0 samples (P2) |
| Meter | silence gives exactly 0.0, -20 dBFS sine in the expected band, dead zone, gate hysteresis, formula `min(1,(rms*8)^0.75)` on known RMS (P4) |
| VAD | silence is `isSilent`; 100 ms burst is silent (< 120); 300 ms burst is speech; hangover bridging; `trim` keeps 150 ms each side and returns the input when there is no speech (P4) |
| Cues | sample count, peak <= 0.2 * 32767, envelope attack/decay shape, `startDurationMs` about 220 (P4) |
| On-device mapping | language tag mapping, error-code mapping, rms dB to level (P4) |
| Machine | the full transition table of 6.1 (including `CaptureSilenced` and `EngineFinished`, and their being ignored outside RECORDING) plus idempotency and the THINKING-ignore rule (P5) |
| Controller | with fakes: happy path; silent gives "We didn't catch that"; STT failure fills the Retry slot, retry success clears it; cancel in each phase; stale `seq` dropped; capture `TIMEOUT` and `NO_PERMISSION` toasts; `onSilenced` gives "Microphone unavailable" plus `invalidate()` and never "We didn't catch that"; `ensure()` results map to the tappable toasts; LIVE `EngineFinished` ends a recording; `retryInfo` / `retryEntry` for FAILED and (with `saveDiscarded`) DISCARDED rows; NOT_CONFIGURED / AUTH_FAILED toasts carry `OpenRoute(Routes.STT)`; `INSERT_UNVERIFIED` shows only "Copied"; privacy epoch revocation; keepFailedAudio off (P5, `kotlinx-coroutines-test`) |
| History store | append/load order, torn-tail recovery (file without trailing newline), unparseable lines preserved on rewrite, delete, clear, prune by retention, search AND semantics, `recentOk`, id uniqueness, temp+rename (P5) |
| Secrets | `AesGcmSecretCipher` round trip with an in-memory key, AAD mismatch fails, trim / empty-removes, `mask` cases (P5) |
| Config | defaults round trip, partial JSON loads, unknown keys ignored, v1/v2 to v3 migration, `normalized()` coercions (P5); `toCoreJson()` drops exactly `ANDROID_ONLY_KEYS`; `CoreConfigContractTest` against `testdata/core_config_full.json` and Rust `tests/config_contract.rs` strict-parsing the same file (P0); lenient Rust parsing drops only the mistyped key (P1) |
| Snapping math | `SnapMath` edges, clamping, fraction round trip, dismiss hit/magnet (P6) |
| Animation math | easing endpoints, spring closed form (settles; overshoot about 8 % for the pop), `WaveformModel` scroll/ease/idle ripple, `EntranceTimeline` (260/300/660/200), `BubbleLayout` bounding boxes per state and side flipping (P6) |
| Insertion | `TextMerge` (empty field, mid-text selection, reversed selection, hint text, surrogate pairs), `SpannableMerge` under Robolectric (mention/link/emoji spans before and after the insertion point survive), `SmartSpacing` (Latin, CJK, Hangul keeps the space, existing whitespace), inserter algorithm with a fake `NodeOps`: password gives no insert; SET_TEXT verified by a changed node; app that transforms the text still counts as verified; SET_TEXT that returns false gives PASTE; SET_TEXT true but unchanged gives `INSERT_UNVERIFIED` and NEVER a PASTE; a fake that applies SET_TEXT 200 ms late yields exactly one copy; remembered method per package; keepInClipboard order; service disabled (P7) |
| UI logic | `DictionaryLogic` is a thin state holder over `TextCore.dict*` (the parsing, dedupe and budget rules are tested in Rust); tests check the wiring with `FakeTextCore`: add/clear/import state transitions and that the banner text is exactly what `dictBudget` returned. `TimeFormat` ("Yesterday 14:05" etc.), history list/stats text through `HistoryQuery`, the entry page showing Retry / Recover exactly per `retryInfo`, picker lists contain no `streamingOnly` model and no AssemblyAI, settings choice mapping (P8) |
| Capture | `StartGate` (late success discarded once, timeout, late failure, exception propagation), `SilenceProbe` (zeros, single-LSB noise, speech), `Resampler` (48k to 16k keeps a 1 kHz tone's amplitude within 2 dB and attenuates tones at 9 kHz and above by >= 30 dB (the cutoff is 0.45 x 16 kHz = 7.2 kHz), output length = floor(n*16/48), tail flush), `WavFileAudioSource` real-time chunking and rate conversion, 16 kHz fallback order with a fake `AudioSource` (P4) |
| Bubble render goldens (Robolectric, native graphics) | `BubbleRenderer` drawn to a `Bitmap`, compared with `src/test/resources/golden/bubble/*.png` the way desktop `tests/golden` works (per-pixel channel tolerance 2, at most 0.1 % of pixels differing, a diff PNG written on failure; `UPDATE_GOLDENS=1` regenerates): idle, preparing, recording at levels 0 / 0.5 / 1, thinking at three comet angles, toast Copied / error / error with retry, each in light and dark, bubble docked left and right, `size_dp` 32 / 40 / 64 (P6) |
| Service wiring (Robolectric) | `BubbleService` created with `Robolectric.buildService`: notification channel and actions present, `startForeground` type reported per path (specialUse alone, specialUse + microphone), window added once and removed in `onDestroy`, `MicForegroundHolder.impl` registered and cleared, `controller.shutdown()` called, accessibility-host switch re-adds the window; `DictationTileService` state mapping per phase (active / inactive / unavailable) and click sends `ACTION_TOGGLE`; `ActionReceiver` routes each action; `BootReceiver` gate (P6). `ManifestContractTest` (P0) |
| Shared | `UrlPolicy` (https ok, http to private ranges ok, http to public hosts rejected, IPv6, `*.local`) (P0); `RustTextCore` envelope unwrap with a fake `NativeApi`, dict* mapping, `available=false` behaviour (P1); `ScaffoldSmokeTest`, `CoreConfigContractTest`, `ManifestContractTest`, `RobolectricSmokeTest` (P0); `OkHttpTransport` against `mockwebserver3` (timeouts, no retry on POST, pool idle policy, 32 MiB cap, prewarm HEAD) (P2) |

Rust host tests: all desktop inline tests of included files plus `bridge` tests and `tests/config_contract.rs` (section 5.5). Run with `cargo test --lib --tests -- --test-threads=1` in `android/rust`.
Cross-compile check: `cargo ndk -t arm64-v8a -t x86_64 build --release` must succeed without warnings; `llvm-nm -D libopentalk_android.so | grep Java_com_opentalk_android_OpenTalkCore_` lists all 25 functions; release APK checks of 14.6.
Not automatable here (no emulator): the section 17 spikes and checklist, executed on a device at integration. On a device, the injected-audio source (section 9) exercises capture, VAD, STT, cleanup and insertion without anyone speaking, so a single adb session can run the whole matrix of 17.3.

---

## 16. WORK PACKAGES

Path shorthand (same as the Conventions at the top): `K/` = `android/app/src/main/kotlin/com/opentalk/android/`, `T/` = `android/app/src/test/kotlin/com/opentalk/android/`, `RES/` = `android/app/src/main/res/`, `RS/` = `android/rust/src/`, `ROOT` = `android/`.

Workflow:
1. **Package 0 (scaffold)** runs alone and lands on `feat/android-bubble` (or a branch the others fork from). Everything compiles, `assembleDebug assembleRelease testDebugUnitTest lint` pass, the Rust crate tests and the desktop crate tests pass.
2. **Packages 1-8** then run in parallel, each in its own git worktree off the scaffold commit (`git worktree add ../opentalk-android-pN -b android/pN`). Each package edits ONLY the paths in its "Owns" list. Package 0's stub classes keep public constructors and interfaces stable, so every package compiles on its own.
3. **Gate (parallel with 2, needs a device)**: as soon as P0 is merged the lead runs spikes S1 (microphone-FGS promotion on Android 14/15/16) and S2 (Chrome exposes its web tree) of section 17 with the debug spike harness P0 ships. P6's service/`MicForegroundController` work and P7's insertion strategy may be developed meanwhile but are NOT merged until S1 and S2 report go (or the lead accepts the documented degraded mode).
4. **Integration** (lead): merge P1..P8 in the order 1,2,3,4,5,7,6,8 (no file conflicts by construction), apply any "contract change requests" listed in package PR descriptions (the only allowed edits to frozen files), run the full verification of section 14, then the rest of the device checklist of section 17.

Rules for every package: no edits outside owned paths; keep stub public signatures; no `org.json`; no dependency additions (P0 declared them all); no `android.util.Log` or `println` anywhere (use `OtLog`; never log dictated text, API keys or node text); pure classes read the API level through `Sdk.int`; every public function that parses external data has a unit test; strings per D13 (Kotlin English constants for packages 0-5, prefixed resource names for 6/7/8); `./gradlew testDebugUnitTest lint` green in the worktree before merging (`-PskipRust=true` is fine for packages other than P1); `cd android/rust && cargo test --lib --tests -- --test-threads=1` green for P1.

### Package 0: Scaffold
- **Title**: Gradle project, wrapper, version catalog with every dependency, manifest, shared contracts, test fakes, Rust crate skeleton, compiling stubs, debug spike harness.
- **Owns** (exhaustive):
  - `ROOT/README.md`, `ROOT/.gitignore`, `ROOT/settings.gradle.kts`, `ROOT/build.gradle.kts`, `ROOT/gradle.properties`, `ROOT/gradle/**`, `ROOT/gradlew`, `ROOT/gradlew.bat`, `ROOT/scripts/**`, `ROOT/testdata/**`, `ROOT/PLAN.md` (fix-ups only).
  - `ROOT/rust/Cargo.toml`, `ROOT/rust/Cargo.lock`, `ROOT/rust/tests/config_contract.rs`, `RS/lib.rs`, `RS/macros.rs`, `RS/core/**`, `RS/llm/**`, `RS/stt/**`, `RS/jni_glue.rs`, and the stub bodies of `RS/bridge/**` until P1 replaces them.
  - `ROOT/app/build.gradle.kts`, `ROOT/app/proguard-rules.pro`, `ROOT/app/lint.xml`, `ROOT/app/src/main/AndroidManifest.xml`, `ROOT/app/src/main/assets/**`, `ROOT/app/src/debug/**` (spike harness), `RES/**` except the files tagged P6/P7/P8 in section 3, `K/OpenTalkApp.kt`, `K/AppGraph.kt`, `K/OpenTalkCore.kt`, `K/model/**`, `K/api/**`, `K/util/**`, the stub bodies of every `P0 -> Pn` file until Pn replaces them, `T/testing/**`, `T/util/**`, `T/ScaffoldSmokeTest.kt`, `T/CoreConfigContractTest.kt`, `T/ManifestContractTest.kt`, `T/RobolectricSmokeTest.kt`, `ROOT/app/src/test/resources/robolectric.properties`.
  - Desktop (the ONLY edits outside `android/`): the two `git mv` of 5.1, the root `.gitignore` lines of 5.1, and the two lines `docs/PLAN.md:78-79`.
- **Provides** (exact):
  - The interfaces and data classes of section 4 verbatim (4.1 to 4.11), including `OtConfig.toCoreJson()/sttModel()/llmModel()/rewriteTriggerEffective()/normalized()` as REAL code with tests, `OtLog`/`Sdk`/`LogcatSink` (4.10), `Routes`, `Intents` (actions `ACTION_TOGGLE`, `ACTION_PROMOTE_MIC`, `ACTION_CANCEL`, `ACTION_RETRY`, `ACTION_HIDE`, `ACTION_SHOW`, `ACTION_QUIT`, `EXTRA_ROUTE`; `promoteMic(ctx)`, `openRoute(ctx, route)`), `SecretNames`, `UrlPolicy` (real).
  - `AppGraph` with the constructors of 4.9, `OpenTalkApp` with the `LinkageError`-tolerant native init of 4.9, `OpenTalkCore` + `NativeApi` + `OpenTalkNative` with 25 externs (5.4).
  - Every stub class listed `P0 -> Pn`, each with the constructor of 4.9 and bodies that `TODO("Pn")` or return neutral defaults (stubs must not crash app start: `AppGraph` members are lazy where a stub would throw). The stub `OpenTalkAccessibilityService` registers itself in `AccessibilityBridge` on connect (10 lines, so the spike harness can use the accessibility host before P7 lands).
  - Test fakes for every interface of 4.8 (`FakeTextCore`, `FakeHttpTransport`, `FakeSecretStore`, `FakeConfigRepository`, `FakeClock`, `FakeNativeApi`, `FakeLog`, plus fakes of `AudioCapture`, `SttService`, `LlmClient`, `TextInserter`, `TargetTracker`, `MicForeground`, `OnDeviceStt`, `HistoryStore`), and `Fixtures.fullyPopulatedConfig()`.
  - Gradle: ALL dependencies of section 1.3 declared (including `mockwebserver3`, `kotlinx-coroutines-test`, `material-icons-extended`, `ui-tooling-preview`, Robolectric, `androidx.test`), `BuildRustJni` + `onVariants { addGeneratedSourceDirectory }` wiring (14.4), release minification with the JNI keep rules, `checkNoRawLog`.
  - Manifest of 12.1 (every component, permission, `<queries>`, tile `ACTIVE_TILE` and `TOGGLEABLE_TILE`, accessibility meta-data) and the P0-owned XML resources; `accessibility_service_config.xml` as specified in 8.1 (P7 may only tune it).
  - Rust crate: real `#[path]` includes (incl. `dictview.rs`), complete `jni_glue.rs` for 25 functions, stub `bridge/*` returning `Err("not implemented")`, `tests/config_contract.rs`, `testdata/core_config_full.json`.
  - **Spike harness (debug source set only)**: `app/src/debug/AndroidManifest.xml` + `SpikeActivity`/`SpikeService` using only framework APIs: buttons to (a) start a `specialUse` FGS, (b) promote it to specialUse|microphone from an overlay-window tap (application overlay and accessibility overlay variants), from a notification action, from a tile click, and from an activity, logging success or exception, (c) record 2 s with `AudioRecord` and report `allZero` / peak, plus `isClientSilenced`, (d) launch a non-focusable 1x1 translucent activity and report whether the previously focused text field in another app keeps focus and IME, (e) after a 5 s delay dump the focused node of the foreground app (class name, `isEditable`, `isPassword`, text LENGTH only, supported actions) and perform `ACTION_SET_TEXT` of a fixed string. `README.md` has the exact S1/S2 procedure and a results table to fill in.
- **Consumes**: nothing.
- **Acceptance**:
  1. `cd android && ./gradlew assembleDebug assembleRelease testDebugUnitTest lint` passes (Rust build enabled); `assembleRelease` output has the `.so` for both ABIs and `apkanalyzer` shows the 25 `OpenTalkCore` methods un-renamed.
  2. `cd android/rust && cargo test --lib --tests -- --test-threads=1` passes (about 199 desktop tests plus `dictview` tests plus `config_contract`; record the counts); `cargo ndk -t arm64-v8a -t x86_64 build --release` succeeds with no warnings and exports the 25 JNI symbols; `llvm-readelf -l` shows `Align 0x4000` on every LOAD segment.
  3. Desktop `cargo build && cargo test` at the repo root gives the same results as before (record the counts in the PR).
  4. `UrlPolicyTest`, `ScaffoldSmokeTest`, `CoreConfigContractTest`, `ManifestContractTest` and `RobolectricSmokeTest` pass; `OtConfig.toCoreJson()` of the fully populated config equals `testdata/core_config_full.json` and the Rust test parses the same file strictly; `git status` shows only the paths of 5.1 outside `android/`.
  5. `checkNoRawLog` passes; every dependency of 1.3 resolves (a single `./gradlew dependencies` shows no unresolved artifact); `checkDebugAarMetadata` passes at compileSdk 36.
  6. `android/README.md` records: which AGP/Kotlin plugin arrangement (built-in Kotlin or the opt-out flags) was needed, the exact resolved Robolectric / androidx.test versions, whether Robolectric native graphics runs on this host, the spike procedure, and the debug audio injection procedure.

### Package 1: Rust JNI bridge and Kotlin core facade
- **Owns**: `RS/bridge/**`, `ROOT/rust/tests/bridge_*.rs`, `K/core/**`, `T/core/**`. (Not `tests/config_contract.rs`, not `jni_glue.rs`.)
- **Provides**: working implementations of all bridge fns of 5.5 (25 functions) including lenient `parse_config`; `class RustTextCore(private val native: NativeApi) : TextCore` with `available`, `companion fun markUnavailable()`, envelope unwrap to `CoreException`, JSON to model mapping with the shared `CoreJson.json`, every config-taking call sending `cfg.toCoreJson()`; host tests.
- **Consumes**: `NativeApi`, `OtConfig` (+ `toCoreJson`), `Snippet`, `Registries`, `RewriteDetection`, `ValidationResult`, `DictAddResult`, `DictBudget`, `DictImport`, `DictMerge`, `LlmTask`.
- **Acceptance**: all 25 functions have bridge tests including malformed input giving `ok:false` (non-config arguments) and lenient config parsing (5.5); the examples of 5.5 pass; `cargo test --lib --tests -- --test-threads=1` green; no new warnings in `cargo ndk build`; `RustTextCoreTest` (fake `NativeApi`) covers every method plus an `ok:false` envelope, a null return, `available = false`, and asserts that no call ever sends the Android-only keys; the desktop crate is untouched; the 25 symbols still resolve.

### Package 2: Cloud STT, HTTP transport, WAV
- **Owns**: `K/net/**`, `K/stt/**`, `T/net/**`, `T/stt/**`.
- **Provides**: `OkHttpTransport() : HttpTransport`; `DefaultSttService(http: HttpTransport, secrets: SecretStore, core: TextCore) : SttService`; one `SttProvider` per provider of section 10; `Wav`; `SttErrors` (with the Android `STREAMING_ONLY` wording of 10.3); `SttPrompt`.
- **Consumes**: `HttpTransport`, `SecretStore`, `TextCore.hintWords / buildSttPrompt / isPromptEcho / registries`, `OtConfig.sttModel` (never streaming-only), `UrlPolicy`, `SttException`, the models of 4.3, `OtLog`.
- **Acceptance**: the section 15 tests for providers, errors and WAV; exact URL/header/body assertions for every row of the table in 10.2 (golden strings); `DefaultSttService` tests: a streaming-only model makes no HTTP call, `preflight` reports NOT_CONFIGURED for a provider with no batch model, empty audio gives NO_SPEECH, the echo filter gives NO_SPEECH (Corti exempt), caps give PAYLOAD_TOO_LARGE with the exact detail, a missing key gives NOT_CONFIGURED with the exact message, `preflight` returns the `SttException` (NOT_CONFIGURED) that the controller turns into "Add your {Provider} key"; `OkHttpTransport` is tested against `mockwebserver3` (declared by P0): `callTimeout`, `connectTimeout(10s)`, POST never retried after a dropped connection, pool 4 / 30 s with an idle connection not reused, HEAD prewarm, 32 MiB body cap, timeout maps to `HttpException(timeout = true)`.

### Package 3: LLM providers and text pipeline
- **Owns**: `K/llm/**`, `K/text/**`, `T/llm/**`, `T/text/**`.
- **Provides**: `DefaultLlmClient(http: HttpTransport, secrets: SecretStore) : LlmClient` (with `prewarm`), the providers of 11.2, `LlmModelRules`, `LlmErrors`; `DefaultTextPipeline(core: TextCore, llm: LlmClient) : TextPipeline`; `RewriteFlow`.
- **Consumes**: `HttpTransport`, `SecretStore`, `TextCore` (all prompt/validate/hint functions), `UrlPolicy`, `Registries` (via `core.registries()`, cached), the models of 4.4, `OtLog`.
- **Acceptance**: request-builder and response-parser golden tests for each provider and each model-rule edge (gpt-5-nano, gpt-4.1-mini, o3, claude-haiku-4-5 keeps temperature, claude-sonnet-5 omits it, gemini-3.5-flash-lite thinking level, Gemma inlining, gpt-oss reasoning_effort, OpenRouter reasoning disabled); timeout derivation (0 / clamp / hard guard using `runTest` virtual time); `DefaultTextPipeline` tests with `FakeTextCore` + a fake `LlmClient` for every branch of 11.4 (no match with AI off, with AI ok / error / empty / invalid, only phrase, short body skipped, rewrite done / failed with body fallback, guided rewrite, snippets last, core exception degrades to raw, EMPTY deterministic text skips detection and calls neither `detectRewrite` nor the LLM); Bedrock/Vertex selection yields `NotConfigured`.

### Package 4: Audio capture, VAD, meter, cues, focus, haptics, on-device recognizer, mic list
- **Owns**: `K/audio/**`, `K/ondevice/**`, `T/audio/**`, `T/ondevice/**`.
- **Provides**: `AudioRecordCapture(ctx) : AudioCapture` (start timeout via `StartGate`, 16 kHz request with 48000/44100/32000 fallback through `Resampler`, silence probe calling `CaptureSink.onSilenced`, `CaptureException` with `CaptureFailure`), `AudioSource` + `AudioRecordSource`, `WavFileAudioSource` (debug injection, 9), `StartGate<T>`, `Resampler`, `SilenceProbe`, `LevelMeter` (pure, used by capture), `DefaultVadAnalyzer : VadAnalyzer`, `CueSynth` + `AndroidCuePlayer(ctx) : CuePlayer`, `AudioFocusMediaFocus(ctx) : MediaFocus`, `AndroidHaptics(ctx, config: ConfigRepository) : Haptics`, `MicDevices(ctx) : MicDeviceLister`, `AndroidOnDeviceStt(ctx) : OnDeviceStt` (with `onEnded`).
- **Consumes**: the `AudioCapture` / `CaptureSink` / `CaptureFailure` / `VadStats` / `PcmAudio` contracts, `ConfigRepository` (haptics flag), `OtLog`, `Sdk`, and the desktop source files named in section 9 (`audio/meter.rs`, `audio/vad.rs`, `audio/resample.rs`, `sound.rs`, `dictation.rs:213-262`).
- **Acceptance**: the section 15 unit tests (meter, VAD, cues, on-device mappings, `StartGate`, `SilenceProbe`, `Resampler`, `WavFileAudioSource`); the capture class keeps every non-hardware decision behind the `AudioSource` seam (a `FakeAudioSource` feeding PCM proves: leading discard, cap at 5 min, cancel releases, stop is idempotent, `ERROR_DEAD_OBJECT` gives `deviceLost`, a start that blocks past the timeout throws `TIMEOUT` and the late recorder is released exactly once, zero-filled input calls `onSilenced` once, refused 16 kHz falls back and still delivers 16 kHz samples); lint clean for `MissingPermission` (permission checked or `@RequiresPermission` propagated); constants (thresholds, hop, durations, resampler kernel) match the desktop files and the reviewer diffs them.

### Package 5: Dictation engine and data layer
- **Owns**: `K/engine/**`, `K/data/**`, `T/engine/**`, `T/data/**`.
- **Provides**: `Machine` (with `CaptureSilenced`, `EngineFinished`), `DefaultDictationController` (4.9 constructor; `retryInfo`, `retryEntry`), `DictationJob`, `PrivacyGate`, `RetrySlot` (keyed by history entry id), `ToastCatalog` (API of 4.11 verbatim), `MicForegroundHolder`; `FileConfigRepository(filesDir: File, core: TextCore)`, `ConfigMigration` (+ `OtConfig.normalized`), `AesGcmSecretCipher`, `KeystoreSecretStore(filesDir: File, keys: KeyProvider)` + `AndroidKeystoreKeyProvider`, `JsonlHistoryStore(filesDir: File)` (incl. `find`), `HistoryQuery` (API of 4.11 verbatim).
- **Consumes**: every interface of 4.8 (fakes in tests): `SttService`, `LlmClient` (prewarm), `TextPipeline`, `AudioCapture`, `VadAnalyzer`, `CuePlayer`, `Haptics`, `MediaFocus`, `OnDeviceStt`, `TargetTracker`, `TextInserter`, `ClipboardWriter`, `MicForeground`, `Clock`, `OtLog`, `Routes`.
- **Acceptance**: machine table tests; controller tests of section 15 including the exact toast titles and actions of 6.5 and 4.11, the "Copied" toast on `CopiedOnly(NO_TEXT_FIELD)` and `INSERT_UNVERIFIED`, history entries (fields, statuses, `durationMs` = speech ms), cue/haptic/focus call ordering (start cue only after the mic is live; stop cue before focus release; none on cancel or error), the cap timer firing `CapTimer` at 300000 ms in virtual time, the capture `TIMEOUT` toast (the timeout itself is P4's), silenced-capture handling, LIVE `EngineFinished`, `retryInfo`/`retryEntry`; data-layer tests of section 15; `FileConfigRepository` writes atomically, `snapshot()` is consistent under concurrent `update`, and a hand-edited file with garbage enum strings loads as a config whose `toCoreJson()` is accepted by the contract.

### Package 6: Bubble overlay, service, notification, tile
- **Owns**: `K/bubble/**`, `K/service/**`, `RES/drawable/ic_notification.xml`, `RES/drawable/ic_tile.xml`, `RES/drawable/ic_logo.xml`, `RES/values/strings_bubble.xml` (names prefixed `bubble_`, `notif_`, `tile_`), `T/bubble/**`, `T/service/**`, `ROOT/app/src/test/resources/golden/bubble/**`.
- **Provides**: `BubbleService` (owns the window, binds `AppGraph.controller.state`, registers `MicForegroundHolder.impl`, `promoteMic()`, handles every `Intents.ACTION_*`), `BubbleView` / `BubbleRenderer` / `BubbleLayout` / `BubbleWindow` (host selection from `OverlayHostProvider`, guarded API-30 calls, resize-then-callback, gesture exclusion) / `DragController` / `QuickMenu` / `ToastPainter` (executes `Toast.action` through `Intents.openRoute`, with the notification fallback), pure `SnapMath`, `Springs`, `Easing`, `WaveformModel`, `EntranceTimeline`, `GlowMath`; `MicForegroundController : MicForeground` (the ladder of 12.3 with the `USE_BOOTSTRAP_ACTIVITY` switch); `MicBootstrapActivity` (non-focusable, non-touchable, 1x1); `DictationTileService` (state mirroring, `ACTIVE_TILE`); `ActionReceiver`; `BootReceiver`; `Notifications` (channels + builders, "Enable microphone" action).
- **Consumes**: `DictationController` (incl. `retryInfo`), `DictationUiState`, `Toast`/`ToastAction`, `LevelSource`, `AppIconProvider`, `OverlayHostProvider`, `ConfigRepository` (`bubble` prefs, theme), `Input`, `MicEnsureResult`, the `Intents`/`Routes` constants (P0), `OtLog`, `Sdk`.
- **Acceptance**: the pure-math tests of section 15; the Robolectric golden suite of section 15 (or the stated fallback if native graphics is unavailable); `BubbleLayout` returns the specified bounding boxes for IDLE / RECORDING / THINKING / toast on each screen side; the Robolectric service/tile/receiver wiring tests of section 15; `BubbleWindow` tests: API-30 calls guarded (`Sdk.int = 29` path runs without them), `resize` invokes its callback only after the layout pass, the window type follows the host; the service passes lint (FGS types, notification channel, `MissingPermission`, exported flags); review checklist: window flags exactly as 7.1, gesture exclusion rect refreshed on every move, no per-frame allocations in `onDraw`, no timers while IDLE, no resize during an animation, position persisted on release only, `onDestroy` removes the view and calls `controller.shutdown()`; the S1/S3 device items prepared as a script in the PR description.

### Package 7: Accessibility insertion, clipboard, target tracking, overlay host, app icons
- **Owns**: `K/access/**`, `RES/xml/accessibility_service_config.xml`, `RES/values/strings_access.xml` (names prefixed `access_`), `T/access/**`.
- **Provides**: `OpenTalkAccessibilityService`, `AccessibilityBridge`, `AccessibilityOverlayHost : OverlayHostProvider`, `AccessibilityTargetTracker() : TargetTracker`, `AccessibilityTextInserter(clipboard: ClipboardWriter) : TextInserter` (algorithm of 8.3), `InsertMethodMemory`, `TextMerge`, `SpannableMerge`, `SmartSpacing`, `NodeSafety`, `NodeOps` + the real node adapter, `AndroidClipboard(ctx) : ClipboardWriter`, `PackageAppIconProvider(ctx) : AppIconProvider`.
- **Consumes**: the `TextInserter` / `TargetTracker` / `ClipboardWriter` / `AppIconProvider` / `OverlayHostProvider` contracts, `InsertOptions` / `InsertResult` / `CopyReason` / `TargetApp`, `OtLog`, `Sdk`.
- **Acceptance**: the section 15 insertion tests (merge, spans under Robolectric, spacing, the algorithm with fake `NodeOps` including the async-apply fake and the "never PASTE after SET_TEXT true" invariant); the algorithm code never logs text; password nodes are never written; the service config matches 8.1 exactly (event types, flags, no `isAccessibilityTool`) and a Robolectric test reads it back through `AccessibilityServiceInfo`; lint clean (`AccessibilityServiceInfo`, exported service permission); `AndroidClipboard` sets `EXTRA_IS_SENSITIVE`; the icon provider returns null (not an exception) for unknown packages; the overlay host exposes `connected` and a non-null context only while the service is connected.

### Package 8: Settings, history, onboarding UI (Compose)
- **Owns**: `K/ui/**`, `RES/values/strings_ui.xml` (names prefixed `ui_`), `T/ui/**`.
- **Provides**: `MainActivity` (edge-to-edge, reads `Intents.EXTRA_ROUTE`, calls `Intents.promoteMic` in `onStart` when the bubble is enabled and the mic permission is granted), `OpenTalkTheme` (M3, dynamic colour off for brand parity, follows `cfg.theme`), `OpenTalkNavHost` using the frozen `Routes` of `util/Intents.kt`, the screens and view models listed in section 3, and `Languages.kt` (62 entries copied from `core/settings_logic.rs:93-155`).
- **Consumes**: `ConfigRepository`, `SecretStore`, `HistoryStore` (incl. `find`), `HistoryQuery`, `SttService.testSample`, `TextCore.registries / checkTriggerPhrase / dict*`, `TextInserter` (history "re-insert"), `ClipboardWriter` (copy), `MicDeviceLister` (device picker, via `AppGraph.micDevices`), `DictationController.state` / `retryInfo` / `retryEntry`, `OverlayHostProvider.connected` (onboarding status), `OtLog`.
- **Screens and behaviour**:
  - Home: status chip Ready / Recording / Transcribing, an enable-bubble switch that starts `BubbleService` only after the required permissions (mic AND (accessibility OR overlay)), a banner while STT is not configured, a Retry row, the 2 most recent entries, links.
  - Onboarding wizard: the 12.2 order (mic, notifications, accessibility, overlay, speech-to-text, battery), per-step status, re-check in `onResume`, restricted-settings help.
  - STT: engine chooser (BYOK vs on-device); provider picker with "Recommended" on OpenAI that lists ONLY providers with at least one batch model (AssemblyAI hidden); model radios exclude `streamingOnly` models; key field states unset / stored (masked) / replace / remove; "Get a key" link; Custom endpoint fields; Corti fields; language; "Test transcription" using `assets/sample_tts.wav`, disabled with the desktop hints until configured.
  - Cleanup & AI: rewrite toggle + trigger phrase with live validation via `checkTriggerPhrase`; cleanup toggle + custom prompt; provider / model / key; filler mode; fuzzy dictionary; spoken line breaks; "Run on a sample".
  - Dictionary (add / split / dedupe, filter from 8 words, budget banner per provider, import/export clipboard JSON, clear) and Snippets (list, editor with duplicate check): all rules come from `TextCore.dict*`; `DictionaryLogic` only holds UI state.
  - History (search, show discarded, 58 dp rows, chips, copy, re-insert, delete with confirm, clear, load older), stats line through `HistoryQuery`, and the entry page with "Retry transcription" (FAILED) / "Recover recording" (DISCARDED) shown exactly when `retryInfo.entryId == entry.id` (calls `retryEntry`).
  - Preferences (theme, cues, pause media, auto paste, keep in clipboard, smart spacing, show app bubble, language picker, mic device picker with refresh, bubble size and opacity sliders, haptics, start on boot).
  - Privacy (history on/off, retention, keep failed audio, save discarded, clear history with confirm).
  - About (version, reset app data with confirm, accessibility disclosure).
- **Acceptance**: the logic tests of section 15; every setting writes through `ConfigRepository.update` and survives a restart (verified by a `FakeConfigRepository` round trip in tests); API keys never appear in `rememberSaveable`, logs or `SavedStateHandle`; edge-to-edge insets applied; screens have `@Preview` functions (compile-checked, using the `ui-tooling-preview` P0 declared); no hard-coded strings in composables; `lint` clean; picker tests prove no `streamingOnly` model and no AssemblyAI are offered.

### Integration (after all packages)
Merge order 1,2,3,4,5,7,6,8; run the section 14 steps (including `assembleRelease` and the 14.6 checks); run the section 17 spikes S1-S3 and checklist (S1 and S2 may already have run against the P0 spike harness); open the PR from `feat/android-bubble`. Contract changes requested by packages (new fields or methods) are applied once, in a single commit, by the lead.

---

## 17. Device spikes (go/no-go gates first) and the device checklist

None of these can be verified without a device or emulator; each is isolated behind a seam so a fix stays local. The order is deliberate: S1 and S2 decide whether the architecture holds, so they run first (right after Package 0, with the debug spike harness, in parallel with Packages 1-8). Everything after S2 is tuning. Record every result in the table in `android/README.md`.

### 17.1 Gates (run first)
**S1. Microphone FGS promotion on Android 14, 15 and 16 (GO / NO-GO).** Three devices or builds, one per release; for each run the harness buttons in a fresh process (force-stop first) and after a reboot without opening the app:
- a. From the overlay-window tap: promote to `specialUse|microphone` (variant 1 `TYPE_APPLICATION_OVERLAY`, variant 2 `TYPE_ACCESSIBILITY_OVERLAY`). Does `startForeground` throw? Does a following 2 s `AudioRecord` contain data or zeros (`allZero`, `isClientSilenced`)? Note: a call that does NOT throw can still be silenced, so the audio check is the real test.
- b. From a notification action `PendingIntent`, from the QS tile click, and from a visible activity.
- c. After the screen was locked and unlocked; after the app was swiped from Recents (process death, the service restarted by the system).
- d. Whether promoting once keeps recording allowed after the app goes to the background and after the overlay tap that follows.
- e. `MicBootstrapActivity` variant (non-focusable, 1x1, alpha 0): does the previously focused text field in another app keep its caret, the IME and `findFocus(FOCUS_INPUT)`? Compare with a normal translucent activity.
- Decision rule: GO if (a) or (b) works after a reboot on all three releases, or if the degraded mode of 12.3 point 8 ("Open OpenTalk to enable the microphone") is accepted by the lead. If (a) differs between the two overlay types, the host preference of D2 follows the result. If (e) fails, `USE_BOOTSTRAP_ACTIVITY = false`. NO-GO (nothing works after a reboot) means the product shape changes (for example foreground-only recording started from the notification), and P6 must not be merged until the lead decides.

**S2. Chrome exposes its web tree to a generic-feedback service (GO / NO-GO for web fields).** With the OpenTalk accessibility service enabled (config of 8.1) and the harness's focused-node dump: in Chrome, focus (1) an `<input>` and (2) a `<textarea>` and (3) a `contenteditable` on a normal page, and (4) a Google Docs-style editor. Expected: `findFocus(FOCUS_INPUT)` returns an editable node and `ACTION_SET_TEXT` changes the field (note the delay for the 250 ms poll). If Chrome shows no editable node, re-run with `feedbackSpoken|feedbackGeneric` (8.1); if still not, web inputs are copy-only (`Copied` toast) and the lead decides whether that is shippable; the contingency is an `InputMethodService`-based insertion in a later phase (not planned in this document). Also test Edge/Firefox/Samsung Internet in the same way (informational).

**S3. Overlay interaction (second tier but cheap).** Back-gesture exclusion honoured for a non-focusable overlay (drag and tap the docked bubble with gesture navigation on, three-button navigation too); the target app keeps IME and focus during tap, drag, long-press and the quick menu (`FLAG_NOT_FOCUSABLE`, `FLAG_WATCH_OUTSIDE_TOUCH` window); `Settings.canDrawOverlays` window versus the accessibility window behave identically for touch.

### 17.2 Using the debug injector for the rest
Everything below can be driven without speaking: push `app/src/main/assets/sample_tts.wav` as `filesDir/inject.wav` (section 9) on a debug build and tap the bubble; capture, VAD, STT, cleanup and insertion run for real.

### 17.3 Checklist (after the gates)
1. **Insertion matrix** (injector on): Chrome / WebView text fields, Gmail, Messages, Slack, a Compose `TextField`, a Flutter field, a React Native field (async SET_TEXT: confirm exactly one copy of the text, never two), an `EditText` with a hint, a field with existing mentions/links/emoji (spans preserved), a password field (must refuse), a banking app (accessibility-data-sensitive views must fall back to "Copied"), a terminal app (Termux) and a game with no field (must copy and show "Copied"). The 250 ms poll may need tuning per app; Flutter and Unity often do not expose editable nodes. Confirm `InsertMethodMemory` picks PASTE for apps where SET_TEXT returns false.
2. **Toast deep links**: tapping "Add your {Provider} key" / "Check your API key" / "Open OpenTalk to enable the microphone" opens the right screen from the overlay (background activity start allowed or the notification fallback appears).
3. **Accessibility on sideloaded builds** (restricted settings, Android 13+) and OEM variations (MIUI, One UI) for overlay and autostart permissions.
4. **On-device SpeechRecognizer**: `EXTRA_AUDIO_SOURCE` feeding on API 33+ depends on the recognition service honouring it; verify on Pixel and Samsung, otherwise the engine reports unavailable on those devices (`AndroidOnDeviceStt.mode` decides at runtime; the LIVE fallback was removed in the final review).
5. **Audio**: `VOICE_RECOGNITION` gain on low-end devices (meter sensitivity), Bluetooth SCO input, audio focus behaviour of specific media apps, start-cue bleed into the recording (`discardLeadingMs`), the 16 kHz fallback on a device that refuses 16 kHz (if one exists), the 5 s start timeout releasing a late recorder (mic indicator goes off).
6. **Frame pacing** of the Canvas animations on a mid-range device (overdraw of the glow layers); fall back to a simpler halo if frame time exceeds 8 ms.
7. **Keystore**: key invalidation after screen-lock changes is not requested (`setUserAuthenticationRequired(false)`); verify `KeyPermanentlyInvalidatedException` handling (unreadable secrets are treated as unset and the user re-enters keys).
8. **Network**: HTTP/2 prewarm effectiveness and idle-connection reuse on mobile networks; cleartext to a LAN server under `UrlPolicy`.
9. **Play policy**: accessibility declaration, `specialUse` subtype text, background mic use; v1 is distributed as a sideloaded APK.

---

## 18. Review decisions

Each point of the external review of revision 1, with the decision and the one-line reason. "Accepted" items are implemented where the section named in the last column says.

| # | Point | Decision | Reason (one line) | Where |
|---|---|---|---|---|
| 1 | Pinned library set needs compileSdk 37 | Accepted: stay on compileSdk 36 with the probe-verified set (BOM 2026.06.01, core-ktx 1.18.0, activity-compose 1.13.0, lifecycle 2.10.0, navigation-compose 2.9.8, OkHttp 5.3.2) | Only `android-36` is installed and that set passed the full probe; the "install android-37" alternative is rejected as an extra moving part with no feature we need | 1.3, P0 |
| 2 | `micDeviceId` Int vs Rust `Option<String>` breaks every config call | Accepted: Android key renamed `mic_device_android`; Kotlin sends `toCoreJson()`; Rust parses leniently and logs; shared golden fixture tested on both sides | serde rejects a mistyped known key, so projection plus a contract test is the only robust fix | 1.2 D6, 4.1, 5.5, P0, P1 |
| 3a | FGS promotion judged at the microphone `startForeground`, silent zero-filled recorder | Accepted: silence probe (300 ms zeros or `isClientSilenced`) mapped to "Microphone unavailable"; `invalidate()` | The failure throws nothing, so only a data check can catch it | 9, 12.3, 6.2, P4, P5 |
| 3b | `MicBootstrapActivity` steals focus/IME; add activity-free promotion paths | Accepted: non-focusable 1x1 window, switchable off; notification action, tile click and "MainActivity visible" promotion paths | Keeps `findFocus` working on the first tap after boot | 12.3, P6, P8 |
| 3c | Host the bubble in `TYPE_ACCESSIBILITY_OVERLAY` | Accepted as the preferred host with `TYPE_APPLICATION_OVERLAY` as fallback (not as the only host) | The accessibility service is optional for dictation-to-clipboard, so the overlay permission must remain as the fallback | 1.2 D2, 7.1, 12.2 |
| 3d | FGS promotion on 14/15/16 is the first spike and a gate | Accepted | The whole tap-to-dictate promise depends on it | 17.1 S1, D12 |
| 4a | PASTE after unverified SET_TEXT double-inserts | Accepted: poll 250 ms, never PASTE after a true SET_TEXT, changed node = success, per-package method memory; unverified becomes `INSERT_UNVERIFIED` (clipboard + "Copied") | Chrome/Flutter/RN apply SET_TEXT asynchronously | 8.3, 4.7 |
| 4b | Merge flattens Spannable content | Accepted: `SpannableStringBuilder` merge | Preserves mentions, links, emoji spans | 8.3, P7 |
| 4c | Trim service event/flag set | Accepted: dropped `typeViewTextSelectionChanged`, `flagIncludeNotImportantViews`, `flagReportViewIds` | Less event load, nothing reads view ids | 8.1 |
| 4d | Decide `isAccessibilityTool` | Decided: NOT declared | We are a dictation helper, not a disability aid (store policy); data-sensitive views then fall back to the clipboard, which is the safer privacy default | 8.1 |
| 4e | Chrome web tree is a go/no-go | Accepted | Web fields are the most common target | 17.1 S2 |
| 5a | Snap margin inside the back-gesture zone | Accepted: `setSystemGestureExclusionRects` on every layout/move; device check S3 | Otherwise edge taps and drags trigger Back | 7.1 |
| 5b | `setFitInsetsTypes` is API 30 | Accepted: guarded; cutout mode uses API 28 `SHORT_EDGES` | minSdk is 29 | 7.1 |
| 5c | `updateViewLayout` lags a frame | Accepted: resize-then-callback protocol, no resize mid-animation | The plan already grew-then-animated; now it waits for the layout pass | 7.1, P6 |
| 6a | Macro is `log_err!` not `log_error!` | Accepted (verified at `logging.rs:39`) | Typo in revision 1 | 5.2 |
| 6b | Reuse `dictview.rs` through `#[path]` | Accepted: 8 `dict*` JNI functions, `DictionaryLogic` becomes thin; `histview.rs` stays out | Its only deps are `config` and `stt::registry`, and it avoids duplicating the budget banner | 5.2, 5.5, P1, P8 |
| 6c | Skip rewrite detection on empty cleaned text | Accepted (the guard is `pipeline.rs:156` in this checkout, not 177) | Matches desktop | 11.4 |
| 6d | Wall-clock tests can flake | Accepted: gate is `--test-threads=1`, skip list only for unrelated packages | Timing asserts at `cleanup/tests.rs` ~418 and ~494-544 | 5.5, 14.1 |
| 6e | Commit `Cargo.lock` | Accepted | Reproducible builds | 3, 5.2 |
| 6f | `cargo ndk` overrides rustflags | Accepted: `.cargo/config.toml` removed, alignment verified in acceptance | NDK r28 already links 16 KB aligned | 1.3, 5.2, P0 |
| 7a | Call `cargo ndk` directly, not `build-rust.sh` | Accepted: `BuildRustJni` task via `ExecOperations` | `bash` may be the WSL launcher; Gradle 9 has no `project.exec` | 14.4 |
| 7b | Use `onVariants { sources.jniLibs.addGeneratedSourceDirectory }` | Accepted | Supported AGP 9 path, carries task dependency | 14.4 |
| 7c | Add `assembleRelease`/R8 to verification | Accepted, with keep rules and an `apkanalyzer` name check | JNI names and `$serializer` only break when minified | 14.4, 14.6 |
| 8a | Strings ownership | Accepted: English Kotlin constants for packages 0-5, one prefixed XML per package 6/7/8 | Removes duplicate-resource risk and the `Context` need | 1.2 D13, 3 |
| 8b | Unfrozen cross-package APIs | Accepted: `MicDeviceLister`, `HistoryQuery`, `ToastCatalog`, `OverlayHostProvider` written in 4.8/4.11 | P8 consumes them | 4.8, 4.11 |
| 8c | P0 must pre-declare all dependencies | Accepted | Later packages never touch the build files | 1.3, 3, P0 |
| 8d | Manifest tile meta-data and accessibility-tool decision | Accepted | Tile state could not mirror the phase | 12.1 |
| 8e | `Logger`/`SdkInt` seams for JVM tests | Accepted: `OtLog`, `Sdk.int`, `checkNoRawLog` | `isReturnDefaultValues=false` | 4.10 |
| 8f | `init` throws `UnsatisfiedLinkError` | Accepted with a correction: the catch is `LinkageError`; a missing ABI normally blocks installation (`INSTALL_FAILED_NO_MATCHING_ABIS`), so the catch covers corrupt installs and other load failures rather than the armv7 case alone | An APK whose libs exclude the device ABI does not install | 4.9, 2 |
| 9a | Streaming-only models listed but failing, wrong message | Accepted: hidden in pickers, `sttModel` never returns one, Android wording | Android has no streaming | 4.1, 10.1, 10.3, P8 |
| 9b | STT-key onboarding and toast deep links | Accepted: onboarding step 5; `ToastAction.OpenRoute` | First run otherwise dead-ends | 12.2, 6.5, 4.6 |
| 9c | `withTimeout` cannot interrupt `AudioRecord.start` | Accepted: `StartGate` port in the capture layer | Mic would stay on | 9, 4.8 |
| 9d | 16 kHz refusal fallback | Accepted: `Resampler` port + fallback rates | Desktop has `resample.rs` for this | 9, P4 |
| 9e | LIVE mode needs an "engine finished" input | Accepted: `Input.EngineFinished`, `OnDeviceStt.onEnded` | Recognizer endpoints by itself | 4.6, 6.1, 9 |
| 9f | History "Retry transcription" / "Recover recording" | Accepted: `retryInfo`/`retryEntry`, discarded audio kept when `saveDiscarded` and `keepFailedAudio` | Desktop parity | 6.2, 13, P5, P8 |
| 9g | `mute_system_audio` dropped silently | Accepted: explicit parity row (dropped on purpose) | Documentation gap | 13 |
| 10a | Robolectric native graphics, goldens, service/tile wiring | Accepted at `sdk=34` (API 36 needs JDK 21, only JDK 17 is installed); smoke test records whether native graphics runs on this host and the golden tests degrade to `assumeTrue` if not | Closest thing to a device available | 1.3, 15, P0, P6 |
| 10b | Debug injected audio source | Accepted: `WavFileAudioSource`, debuggable builds only | Lets one adb session exercise the whole path | 9, 17.2 |
| 10c | Reorder section 17 | Accepted | Gates first | 17 |
