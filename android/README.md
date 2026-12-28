# OpenTalk for Android

Kotlin / Jetpack Compose app with the shared text logic in a Rust JNI library. The design, contracts and package
plan are in [`PLAN.md`](PLAN.md). This file records how to build and test, the tool arrangement that actually works,
and the device-only checks (spikes S1 and S2, audio injection) that cannot run in CI.

## Install on a phone

OpenTalk is not on an app store, so how it is installed decides how many Android warnings you see.

| Way | What Android asks |
| --- | --- |
| **From a computer with adb** (recommended): `adb install -r app-release.apk` | Nothing extra. Apps installed by adb are not "restricted", so the bubble's *Display over other apps* and *Automatic typing* switches work straight away. |
| **Opening the APK file on the phone** | "Install unknown apps" for the browser or Files app, once. On Android 13+ (accessibility) and 15+ (display over other apps) those switches are greyed out until you allow them in App info → ⋮ → *Allow restricted settings*. The setup screen detects this and walks you through it. |

The **Android bubble** needs no restricted setting either way. It is Android's own floating conversation bubble (Android
11+), so it needs only notifications and OpenTalk's *Bubbles* setting set to "All conversations can bubble", and the
setup screen opens that page for you. Tap it in any app to open a small dictation panel. The text is copied, or typed
by the OpenTalk keyboard when you return to the field.

The **OpenTalk voice keyboard** needs no restricted setting in either case: turn it on in the setup's "Type into any app"
page (or Settings → System → Keyboards) and switch to it from any keyboard's keyboard button. With only the microphone
and the keyboard you can dictate everywhere; the bubble is optional.

Release builds are signed when `keystore.properties` (git-ignored) exists in this directory:

```
storeFile=C:/path/to/opentalk-release.jks
storePassword=...
keyAlias=opentalk
keyPassword=...
```

Keep the keystore safe: an update must be signed with the same key, or Android refuses to install it over the old one.
Without the file `assembleRelease` produces an unsigned APK, as before.

## Layout

| Path | Contents |
| --- | --- |
| `app/` | The Android application module (`com.opentalk.android`). |
| `rust/` | Crate `opentalk_android` (cdylib + rlib). Includes the text core in `rust/shared/` with `#[path]` and exposes 25 JNI functions (`jni_glue.rs`). |
| `rust/shared/` | The text core: config, cleanup, dictionary, rewrite, prompts and the provider registries, with their unit tests. These files come from the desktop app when it was written in Rust and are now this app's own: change them here. The desktop app in Blood has its own version, so a change of behaviour that both should have is made twice. |
| `testdata/core_config_full.json` | Golden core config. Checked byte-for-byte on the Kotlin side (`CoreConfigContractTest`) and strictly parsed on the Rust side (`rust/tests/config_contract.rs`). Change both sides together. |
| `testdata/languages.tsv` | The dictation languages (code, tab, label) in the order of the desktop app. `LanguagesTest` compares `ui/prefs/Languages.kt` with it. |
| `testdata/tts_fillers.wav` | A spoken test sentence with fillers and pauses, for the on-device recognizer probe below. |
| `scripts/` | `test-rust.sh`, `build-rust.sh`, `build-rust.ps1` (developer conveniences; Gradle never calls them). |

## Toolchain arrangement (what actually works here)

* **Gradle 9.7.1**, **AGP 9.5.3 with built-in Kotlin**: the `org.jetbrains.kotlin.android` plugin is NOT applied.
  The app applies `com.android.application`, `org.jetbrains.kotlin.plugin.compose`,
  `org.jetbrains.kotlin.plugin.serialization`; Kotlin **2.5.0** comes with AGP. JDK 17. If a future AGP breaks the
  built-in path, the escape hatches are `android.builtInKotlin=false` and `android.newDsl=false` in
  `gradle.properties` plus applying `org.jetbrains.kotlin.android` again.
* `compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`. Because `compileSdk` stays at 36 the library set is pinned to
  releases that build against 36 (Compose BOM 2026.06.01, core-ktx 1.18.0, activity-compose 1.13.0, lifecycle
  2.10.0, navigation-compose 2.9.8, OkHttp 5.3.2). `checkDebugAarMetadata` passes at 36.
* **Resolved test versions**: Robolectric **4.16.1**, androidx.test:core **1.7.0**, androidx.test.ext:junit **1.3.0**.
  Robolectric runs the whole suite at **sdk=34** (`src/test/resources/robolectric.properties`): API 36 needs JDK 21
  and only JDK 17 is installed.
* **Native graphics outcome**: `GraphicsMode.NATIVE` works on this host. `RobolectricSmokeTest` draws an
  anti-aliased circle into a `Bitmap` and reads the pixels back, so the golden-image fallback of PLAN section 15 is
  not needed. `NativeGraphics.available` stays in the test sources so golden tests can still `assumeTrue` it on
  another machine.
* **Rust**: `cargo ndk` (NDK r28, therefore 16 KB page alignment, `Align 0x4000`) is called directly by the
  `BuildRustJni` task (`ExecOperations`); it is wired in with `onVariants` + `addGeneratedSourceDirectory`.
  `-PskipRust=true` skips it; `-PrustAbis=arm64-v8a,x86_64,armeabi-v7a` selects ABIs (default `arm64-v8a,x86_64`: the release is 64-bit only on purpose, so a 32-bit-only device cannot install it; add `armeabi-v7a` to ship to those).
  A build with `-PskipRust=true` produces an APK that fails at `System.loadLibrary` on a device;
  `OpenTalkApp` tolerates the resulting `LinkageError` and marks the core unavailable.

## Build and test

Run from this directory. Memory is capped in `gradle.properties` (`-Xmx2g`, Kotlin daemon `-Xmx1g`).

```
./gradlew --no-daemon --max-workers=4 -Pkotlin.compiler.execution.strategy=in-process assembleDebug assembleRelease testDebugUnitTest lint checkNoRawLog
```

* Add `-PskipRust=true` for a Kotlin-only loop (unit tests never load the `.so`; they use `FakeNativeApi`).
* `checkNoRawLog` fails the build if any file other than `util/LogcatSink.kt` uses `android.util.Log`; use `OtLog`.
* Rust: `scripts/test-rust.sh` (= `cargo test --lib --tests -- --test-threads=1` in `rust/`), and
  `scripts/build-rust.sh [outDir] [abi ...]` for a manual `cargo ndk` build.
* Release R8 keeps the 25 `OpenTalkCore` native methods un-renamed (`proguard-rules.pro`);
  `apkanalyzer dex packages` / `dex code` on the release APK shows them.
* Never log dictated text or API keys. Log lengths and flags only.

## Debug spike harness (S1 and S2)

The debug source set (`app/src/debug`) adds a launcher entry "OpenTalk Spike" (`SpikeActivity`), a foreground service
(`SpikeService`), a Quick Settings tile ("Spike") and a bootstrap activity, using only framework APIs. Nothing of it
is in the release APK. Results go to an in-app log and to logcat tag `Spike` (`adb logcat -s Spike`); only lengths
and flags are logged, never text.

Setup on each device: install the debug APK, open "OpenTalk Spike", grant **Microphone**, **Notifications**,
**Display over other apps**, and enable the OpenTalk accessibility service in Settings > Accessibility. Add the
"Spike" tile to Quick Settings. For every run below, force-stop the app first, and repeat the key runs after a reboot
without opening the app (open nothing but the target of the test).

### On-device recognizer probe

`OnDeviceSttProbe` (debug only) runs the real on-device engine on a WAV, with no microphone, and logs word counts:

```sh
adb push testdata/tts_fillers.wav /data/local/tmp/
adb shell run-as com.opentalk.android mkdir -p files
adb shell run-as com.opentalk.android cp /data/local/tmp/tts_fillers.wav files/
adb shell am broadcast -n com.opentalk.android/.spike.OnDeviceSttProbe --es wav tts_fillers.wav --ei runs 8 --es expect waiting
adb logcat -s Spike
```

Android 15 emulator, Google's on-device recognizer, `tts_fillers.wav` (pauses of 400 to 460 ms): 0 of 8 runs got
the whole sentence when the audio was fed as recorded (the recognizer stopped after "So I think"), and 8 of 8 with
`OnDeviceMapping.compactPauses`.

### S1: microphone foreground-service promotion (GO / NO-GO)

Devices or builds: Android 14, 15 and 16. For each row note: did `startForeground(specialUse|microphone)` throw
(exception class), and the probe line `samples / peak / nonZero / allZero / isClientSilenced` from the 2 s
`AudioRecord` that follows (a promotion that does not throw can still be silenced, so the probe is the real test).

| Step | Harness action |
| --- | --- |
| a1 | "Start specialUse FGS", "Show APPLICATION overlay", tap **PROMOTE (app-overlay)** on the overlay, over another app |
| a2 | "Show ACCESSIBILITY overlay", tap **PROMOTE (a11y-overlay)** |
| b1 | Notification action "Promote mic" |
| b2 | Quick Settings tile click |
| b3 | "Promote from this activity" |
| c1 | Repeat a1/b1 after lock + unlock the screen |
| c2 | Repeat after swiping the app from Recents (service restarted by the system) |
| d | After promoting once, send the app to the background, then tap the overlay and run **PROBE 2 s** |
| e | Open a text field in another app (Chrome), tap **BOOT non-focusable** then **BOOT normal** (5 s delay): compare `inputFocus=` and `imeWindow=` before, +150 ms and +1500 ms |

Decision rule (PLAN 17.1): GO if a or b works after a reboot on all three releases, or if the lead accepts the
degraded mode "Open OpenTalk to enable the microphone". If a1 and a2 differ, the overlay host preference follows the
result. If e fails, `USE_BOOTSTRAP_ACTIVITY = false`.

Results (to be filled in on devices; nothing has been run yet, no device was available):

| Step | Android 14 | Android 15 | Android 16 | Notes |
| --- | --- | --- | --- | --- |
| a1 app-overlay |  |  |  |  |
| a2 a11y-overlay |  |  |  |  |
| b1 notification |  |  |  |  |
| b2 tile |  |  |  |  |
| b3 activity |  |  |  |  |
| c1 after lock/unlock |  |  |  |  |
| c2 after swipe from Recents |  |  |  |  |
| d background |  |  |  |  |
| e non-focusable bootstrap keeps focus + IME (the harness copies `MicBootstrapActivity`: promote in `onCreate`/`onResume`, finish in `onResume`) |  |  |  |  |
| f accessibility service connected, NO overlay permission: does `startActivity` of the bootstrap activity from the service succeed (background-start exemption)? |  |  |  |  |
| g Android 30-33 only: after `startForeground(microphone)` from the overlay tap does the probe come back all-zero although nothing threw? Does the bootstrap activity fix it? |  |  |  |  |
| after reboot (a or b) |  |  |  |  |
| **Decision** |  |  |  |  |

### S2: Chrome exposes its web tree (GO / NO-GO for web fields)

With the accessibility service enabled, in Chrome focus in turn (1) an `<input>`, (2) a `<textarea>`, (3) a
`contenteditable`, (4) a Google-Docs-style editor, then tap "Dump focused node + SET_TEXT after 5 s" in the harness
and switch to the page within 5 s. The log line `dump[...]` shows package, class, `editable`, `password`, text
length, supported actions, whether `ACTION_SET_TEXT` returned true, and after how many ms the node text changed
(poll every 25 ms up to 1500 ms). Expected: an editable node and a changed text. If Chrome shows no editable node,
flip `accessibility_service_config.xml` to `feedbackSpoken|feedbackGeneric` and re-run; if still not, web inputs are
copy-only. Repeat informationally in Edge, Firefox and Samsung Internet.

| Target | Editable node found | SET_TEXT result | Changed after (ms) | Notes |
| --- | --- | --- | --- | --- |
| Chrome input |  |  |  |  |
| Chrome textarea |  |  |  |  |
| Chrome contenteditable |  |  |  |  |
| Chrome Docs-style editor |  |  |  |  |
| Edge / Firefox / Samsung Internet |  |  |  |  |
| **Decision** |  |  |  |  |

S3 (overlay touch and back-gesture behaviour) is in PLAN section 17.1 and uses the real bubble from Package 6.

## Injecting audio instead of speaking (debug builds)

A debug build can read a WAV file instead of the microphone, so capture, VAD, STT, cleanup and insertion can be
exercised without speaking. The audio source is used only when the app is debuggable AND `files/inject.wav` exists
(PCM16 mono, any rate; it is resampled to 16 kHz and played in real time). The standard file is
the bundled sample, `app/src/main/assets/sample_tts.wav`; run this from the `android` directory:

```
adb push app/src/main/assets/sample_tts.wav /data/local/tmp/inject.wav
adb shell run-as com.opentalk.android cp /data/local/tmp/inject.wav files/inject.wav
```

Remove it with `adb shell run-as com.opentalk.android rm files/inject.wav`. The microphone and foreground-service
checks still apply; only the OS silencing is bypassed.

## Verification status (integration)

Verified on the Windows build host (no device or emulator), after the final review fixes:

* Rust: `cargo test --lib --tests -- --test-threads=1` in `rust/`: 291 + 16 + 6 passed, 0 failed.
* Android: `assembleDebug`, `assembleRelease` (R8), all JVM and Robolectric unit tests (`testDebugUnitTest`: 1167 tests, 0 failures), `lint` (0 errors)
  and `checkNoRawLog`, in one `./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx3g assembleDebug assembleRelease
  testDebugUnitTest lint checkNoRawLog` run; `cargo ndk` builds for arm64-v8a and x86_64, 25 JNI symbols and 0x4000
  LOAD alignment in both `.so` files, and the 25 `OpenTalkCore` methods kept by R8 under their original names.

NOT verified, needs a device (see PLAN section 17): spikes S1 (microphone FGS promotion on Android 14/15/16, and the
API 30-33 behaviour below) and S2 (Chrome web tree), S3 (overlay touch and gesture exclusion), the whole 17.3
checklist, plus these items found during implementation and review:

* On-device `SpeechRecognizer` with `EXTRA_AUDIO_SOURCE` (FED, the only on-device mode now): does `onReadyForSpeech`
  fire (the pipe read end is closed on that callback), does the recognizer honour `EXTRA_SEGMENTED_SESSION` (it
  delivers `onSegmentResults` + `onEndOfSegmentedSession`; a recognizer that ignores it and endpoints at the first pause
  makes the call fail with "stopped before the end of the recording" instead of returning a truncated text), and does
  the pump thread ("ot-stt-pipe") end promptly when the service stops reading (S1/17.3.4).
* A microphone promotion that does not throw can still be silenced on API 30-33 (the system only logs "can not have
  microphone access"). The controller then skips direct promotion (R1) until the bootstrap activity or the app
  promoted the service; add rows for API 30-33 to S1 and check that the bootstrap activity path recovers.
* Whether a connected accessibility service is a background-activity-start exemption (the code now allows the
  bootstrap activity and toast routes from the background when the overlay permission OR a connected accessibility
  service is present, inside try/catch with the notification fallback). Add an "accessibility only, no overlay
  permission" row to S1.
* Spike S1e now mirrors `MicBootstrapActivity` (promote in `onCreate` and `onResume`, finish in `onResume`): re-run it,
  the old harness finished the activity in `onCreate` and could not observe focus or IME loss.
* `ServiceCompat.startForeground` behaviour with `specialUse|microphone` on API 29-33.
* Whether gesture exclusion rects are honoured for overlay windows (S3).
* `BridgeNodeSource` finding a real focused node (Robolectric cannot model `findFocus`).
* `MainActivity.onStart` calling `Intents.promoteMic`: only the decision helper is unit-tested, not the activity.
* The Android-side effects of the new status-bar styling (`SystemBarStyle` follows the app theme) and of the IME
  insets on the scrolling forms are not covered by Robolectric.

Known limitations that remain by design:

* The "on-device" engine needs API 33+ and an installed on-device recognizer; on other phones it is unavailable and
  the cloud engine is the choice (there is no network-recognizer fallback any more).
* The unread-speech check for FED looks only at audio that was never written to the pipe; speech that is still in the
  pipe buffer (about 2 s) when a recognizer stops reading is not detected.
* "Reset app data" cannot clear a secrets file that cannot be read or written (it reports a partial reset); the
  Keystore key itself is not deleted.
* The "open the app" microphone hint is posted once per process, not once per boot.

Building: the Rust build prepends `~/.cargo/bin` to `PATH`. A toolchain that is not on `PATH` (a MinGW `bin` for cargo's
linker on Windows) is given with `-PrustExtraPath=<dir>[;<dir>]` or the `OPENTALK_RUST_EXTRA_PATH` environment variable.
