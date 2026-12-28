# OpenTalk in Blood and Rune: architecture

For the agents who build it. `R` = `/tmp/claude-0/s/600662639169/scratchpad/port/research`, `P` = `/tmp/claude-0/s/600662639169/scratchpad/port`. "02 §3" means section 3 of `R/02-*.md`; those reports hold the details and working snippets, this file holds what ties them together. Where a report and this file differ, this file wins; where either differs from the compiler, the compiler wins.

Marks: **[ran]** ran here on Linux, **[wine]** ran under Wine, **[built]** compiled only, **[not run]** a claim nobody has tested.

The contracts are code: `P/contracts/` is a Blood workspace with all 50 packages. `blood check` passes, `blood test` passes 74 of 75 tests (the 75th needs Tear's library), `opentalk --selftest` opens Rune through the bridge headless and exits 0 [ran], and machine code is made for windows-x64, macos-arm64, macos-x64 and linux-arm64 [built].

A review found eleven problems in the first version. All are fixed here, in the contracts and in the plan; section 16 says which suggested ways were not taken, and why.

## 1. Decisions

| Topic | Decision | Why |
|---|---|---|
| Layout | Blood workspace in `app/`, one folder per package; Rust bridge in `bridge/` | The old Rust app stays in `src/` until every defect is closed (wave 8), so both can be compared |
| Language split | Blood for everything; Rust only in `bridge/` (generic, knows nothing of OpenTalk); C only: `mic/native/ring.c` (macOS realtime callback), `winput/cell.c` (hook state), `tools/loopback/*.c` (keeps the speech server on 127.0.0.1), Rune's own | These three cannot be done in Blood: a realtime thread, a hook called from any thread, code loaded into a foreign process |
| State | One loop owns all state. `core.step` is pure: message in, state changed, commands out | No locks, and Tear can drive every order of events |
| Services | App code asks for `plat.*` services and never names a system. Layers are chosen only in `opentalk/main.blood` | Parallel work, fakes in tests |
| Pages and pill | Pure packages that take facts and return items, effects and a tree in bytes | Testable without a window; `tree` has no C in it |
| Crypto and TLS | libcurl with the system's TLS; `CommonCrypto`/`BCrypt`/OpenSSL; libsodium; DPAPI. Never the `tls`, `crypto` and `http` packages that come with Blood | Blood's own are unaudited |
| macOS | Minimum 15.0. Drops 13 and 14, whose users keep the last Rust release (section 11) | Blood's runtime needs 14.4, and no runner can test 14 |
| Linux data | One folder `${XDG_DATA_HOME:-~/.local/share}/opentalk`, 0700 | 06 §4; report 07's split into `~/.config` is not used |
| Linux libraries | rpath `$ORIGIN/lib` through the linker wrapper `tools/linux/cc/clang` (`BLOOD_CC`), `BLOOD_NO_RELR=1` | 10 §4 [ran]; no patchelf needed |
| Version | 2.0.0, in `app/opentalk/package.blood` and `opentalk.VERSION` | The Rust app is 1.0.0; downloads change form (folder on Windows) |
| Config | `config.json` stays version 3, unknown keys are kept | Users can go back to the Rust app |
| Uploads | WAV, as now | Same requests as the vectors |
| Not ported | The liquid neck between pill, cancel button and toast; glass refraction on Windows; Segoe glyphs | Rune cannot merge glass, and the vector icons exist. Slide, scale and fade stay. macOS uses Rune's glass material, Windows and Linux the flat colours of 08 §3.3 |
| Fixed on the way | https check for custom AI URLs; keys hidden in all provider errors; hashes for all 15 local models, and the real size of two of them; `aws_session_token` as a secret name | 07 §11 |
| Linux additions | `--press`, `--release` (and bare `press release toggle cancel`), messages 0x800C and 0x800D | Compositors without a global shortcut portal call us |

## 2. Folders

```
app/                      Blood workspace: workspace.blood, one folder per package (section 3)
app/<pkg>/package.blood   manifest; *.blood; *_tests.blood; native/ C sources; vendor/ (git-ignored)
bridge/                   Rust crate `runebridge`, cdylib, Rune at rev f4321f4f8fc8134970ad66fc1e69e94c995770d0, Cargo.lock
tests/vectors/            35,318 cases from the Rust app (07 §3); read with `golden.cases`
tests/ref/                reference pictures (08 §6)
tests/desktop/{linux,windows,macos}/   tests on a real desktop
tests/PARITY.md           every feature of the Rust app with its Blood file and test (wave 7)
tools/dev/                check.sh, vendor.sh, grants.py, cc/clang (links tests against vendored libraries)
tools/gen/                generators of Blood constants (catalog.py, assets.py); local_models.json, the hashes of the local models
tools/{native,ci,linux,windows,macos,release,loopback,tear,shots}/
.github/workflows/        ci build smoke macos release, desktop-{linux,windows}, tear
android/                  as today; its shared Rust files move to android/rust/shared/
src/ Cargo.toml build.rs tests/*.rs    the Rust app; removed in wave 8
```

All commands run in `app/`: `cd app && blood check`, `blood test clean`, `blood build opentalk.main -o ../build/opentalk`.

`tools/dev/vendor.sh` fills what is not in git: `app/ui/vendor/{linux,mac,win}`, `app/seal/native`, `app/net/vendor/win-x64`, `app/tearkit/vendor/lib/*`. A vendored library must be a real file; a link is refused. A missing library matters only to programs and tests that link it: `blood check` and pure tests work without.

Blood runs pure tests with an emptied environment, so `LD_LIBRARY_PATH` does not reach them and tests of `runner` fail with `librunebridge.so: cannot open shared object file`. Set `BLOOD_CC=<repo>/tools/dev/cc/clang` and `OPENTALK_TEST_LIBS=<repo>/app/ui/vendor/linux`, which puts the folder into the test program [ran]. `check.sh` does this.

## 3. Packages

"pure" = `caps: []`, no C: no files, clock, threads or system. Manifests, with all dependencies, exist in the seed; the table is their content. **Do not add a dependency that is not in the manifest without the change rule (section 13).**

| Package | Kind | May use | What |
|---|---|---|---|
| kit | pure | - | text as Rust treats it, calendar |
| conf | pure | kit | settings, reading, writing, migration, `Diff` |
| catalog | pure | conf kit | providers, models, languages, local models, secret names, install progress |
| nav | pure | kit | routes, message numbers |
| hist | pure | kit | history entry, its line, labels |
| clean | pure | conf kit | cleanup, dictionary, snippets, rewrite phrase |
| hotkey, flow | pure | - | key names and matcher; order of a paste |
| plat | pure | flow hotkey nav | **the system services** (declarations only) |
| core | pure | conf hist hotkey nav plat | the state machine |
| tree | pure | - | bridge protocol: writes trees and commands, reads events |
| assets | pure | - | icons, sample sound, licences (generated) |
| page | pure | assets catalog conf core hist hotkey nav plat | words between a page and its frame |
| setpages, datapages | pure | page, clean, catalog, ... | the pages |
| look | pure | assets hotkey kit page tree | colours and widgets |
| pill | pure | look tree core conf ... | the pill, its bars, the tray icon |
| popup | pure | look tree page setpages datapages ... | Home, frame, dialogs |
| store | files | conf hist kit | config, history, log, reset |
| crypt, net, api | C | crypt; plat | hashes and signatures; HTTP, WebSocket, download; provider calls with cancel |
| mic, room | C | -; mic plat | microphone and cues; order of cue, mute, pause |
| stt, live, llm, local | open | api catalog conf net ... | speech over HTTP, over WebSocket; AI; local engine |
| work | open | all of the text and provider packages | a job from sound to paste |
| winput, winsys | C | plat hotkey flow; plat store kit nav | Windows |
| macin, macsys, objc | C | same, objc seal | macOS |
| x11, wl, portal, linput | C | hotkey flow dbus; plat | Linux input |
| linsys, dbus, seal | C | plat store kit nav | Linux system |
| ui | C | tree | the six C calls of the bridge |
| runner | open | everything above except systems | the loop, pumps, lanes |
| cmd | open | providers, work | command line without a window |
| visual | open | pill popup ui | pictures and scripted clicks |
| opentalk | C | all | `main`: arguments, layers |
| fake, golden, tearkit, models | tests | | fakes; vectors; Tear |

`python3 tools/dev/grants.py app` rewrites `allow_ffi` and `caps` in every `Dep` after a change. Without them the errors are ``cannot provide `X`: package does not declare capability `.Ffi` `` far away from the cause, or `dependency 'x' requires capabilities .Clock, .Fs, not granted`.

A namespace must not clash with `std`: a package named `cli` is refused (`duplicate_definition: cli.parse`), so ours is `cmd`.

## 4. Core

`app/core/types.blood` has the messages (`Msg`), commands (`Cmd`), outcomes and tickets; `step.blood` the function:

```blood
pub fn step(mut s: State, move m: Msg) -> Vec<Cmd>
```

It is complete. Scenario tests, one test per rule and 2,500 random walks of 80 steps against a small model of the world pass; planted bugs were each found [ran].

```
Idle --KeyDown (tap), Toggle, Start, PillClick--> Recording{hold: false}
Idle --KeyDown (hold)--> Arming --150 ms--> Recording{hold: true};  Arming --KeyUp, Interrupted, Escape, Cancel, Sleeping--> Idle
Recording --KeyDown (tap), KeyUp (hold), Toggle, Stop, PillClick, Sleeping, 5 min--> Thinking
Recording --Escape, Cancel, Interrupted--> Idle;  Recording --Refused, MicFailed--> Idle + toast
Thinking --JobDone--> Idle;  Thinking --Escape, Cancel--> Idle (the job's late answer is dropped)
Idle --Retry (a recording was kept)--> Thinking
```

Rules the types do not show:

- `seq` numbers a recording and the job made from it. Every answer carries it; an answer for another number changes nothing, except: its history entry is still written (the text was pasted), and its kept sound is dropped.
- A stop before `MicLive` waits: `CloseMic` and `RunJob` come after `MicLive`, or `MicFailed` ends it. The microphone must therefore answer every `OpenMic` with one of the two, within 5 s.
- Timers are never cancelled. Each has a `turn`; an old one is ignored.
- A job's `Ticket` holds what history and kept audio allowed when it began. The core compares it with the settings now, so switching history off, or clearing it, also covers a running job. Workers never decide this.
- `RoomBegin` and `RoomEnd` come in pairs, except that `RoomEnd` alone plays the stop cue.
- Mute and "pause media" are those of the settings when the recording began. Of later changes only "mute off" reaches it: before the microphone is live nothing gets muted, afterwards `RoomUnmute` follows.
- `RunJob.target` is the window in front at the start. While the app bubble is on it follows the front window, and the worker looks once more (`Keys.front`) before it pastes. `PillApp` comes only when the app changes, not for another window of it.
- `State.at_ns` is the time of the message, written by the runner before each `step` (for keys `hotkey.event_time`); `State.times` then has the moments the latency line counts from.
- A hotkey in `config.json` that cannot be read is replaced in `State.new`, not in the file; the runner takes the hotkey for `Keys.start` from `State.cfg`.
- The newest failure is the only one that can be retried; success drops it.
- One toast per result: paste problem before rewrite problem before "Recording limit reached".
- A hotkey that does not parse is refused with a line in the popup; the old one stays, the rest of the change applies.
- `Quit` drops recording and job, then `Shutdown` is the last command ever sent, in the same step. Nothing said to the core afterwards has an effect, so whatever must still be saved is said before (section 5.4).

## 5. Threads and messages

### 5.1 Who runs where

| Runs | Forks | Does |
|---|---|---|
| `runner.run_ui` | main thread | Rune, macOS main-thread work; says when it is over |
| `App.run` | 1 | the loop: owns `core.State`, pill, popup, timers, sounds |
| `pump_ui` | 1 | waits for the windows and posts a `Note` |
| `attend(dir)` | 1 | holds the forks for the pumps below, all lanes and the bars (14), and comes back when the app has left |
| `pump_keys`, `pump_host`, `pump_mic` | 3 | each waits for one source and posts a `Note` |
| `pump_secrets`, `pump_engine` | 2 | the same for keys and downloads |
| `pump_packets` | 1 | `Mic.packet` to `Speech.feed`; the loop has no part in it |
| `stt.Speech.run` | 1 | the session lane: the live or local session of the recording |
| `lane_jobs` | 3 | `work.ready` before a recording (a keyring can take seconds), `work.run`, tests; when leaving, `Board.finish` and `Engine.shutdown` |
| `lane_files` | 1 | **everything that writes** (config, history, keys, launch at login, reset) and reads of the history, in the order given |
| `lane_system` | 2 | slow questions that change nothing: devices, app icons, permissions, stored keys |
| `lane_clicks` | 1 | what other programs answer, in the order of the clicks: copy, open, the system's own questions, downloads |
| `room.run` | 2 | cues and mute; media, which can be slow |
| `mic.run_recorder`, `mic.run_cues`, `Http.run`, `Engine.run` | 4 | as named |
| bars | 1 | 30 times a second while recording: `Mic.take_peak` to `Screen.live`; asleep otherwise (`Mic.arm_wake`) |
| hook thread, clipboard thread, host window or socket, D-Bus waits, CoreAudio mute, keychain question | `Thread.spawn` inside a system layer | calls that block, or that a system ties to one thread |

**The pool.** These are 24 forks that live as long as the app, and each holds a worker. Blood's pool is as wide as `BLOOD_THREADS`, or the number of CPUs when that is not set, and it is made on first use: `std.os.args()` is enough, and so is a thread that a library started. If it is too narrow the last forks never run, without any message. `opentalk/start.blood` therefore does two things, and `main` calls them in this order:

1. Its very first statement sets `BLOOD_THREADS=32` (`setenv`, `_putenv_s`) [ran, wine].
2. With the pool in place it asks `Tasks.width()`. If that is below 32, it starts the program again once with the variable set (`exec_replace`, not on Windows; `OPENTALK_WIDENED` prevents a loop). Arguments with spaces and UTF-8 survive [ran, also with a library that started a thread first].

Info.plist sets the variable too (`LSEnvironment`), and `--selftest` fails when the pool is narrower than 32.

A spawned thread cannot reach a layer with state: it gets channels as its argument. A layer cannot fork; that is why sessions have a lane of their own, given by `main`.

**Order of writes.** `Order.lane()` decides where an order goes; the sender cannot choose. A key saved twice keeps the second value, and a reset comes after both. When a page saves a key, the loop tells the core `SecretsChanged` at once (the answer of a running test no longer counts) and closes a `Gate`: a microphone start, a job or a test that comes now waits until the lane answers `SecretSaved`. Order and `Gate` are tested with a slow stand-in [ran]. A config that was read before a newer save is read again (`Reload{saves}`). `Secrets.set` must take at most 3 s.

### 5.2 One dictation

```
key -> hook thread -> Keys.next -> pump_keys -> Queues.post(Key) -> App.hear -> core.step(KeyDown)
  -> [PillHere, Pill(Preparing), OpenMic, SaveClipboard, PillApp, SetTimer, EscCapture, Phase]
  -> carry_out: tree to Rune first; Check -> lane_jobs: work.ready -> Checked -> Speech.begin -> Mic.start
Mic.event(Live) -> MicLive -> [Pill(Recording), RoomBegin]
Mic.packet -> pump_packets -> Speech.feed(seq, pcm) -> session lane (Speech.run) -> provider or local engine
key again -> [Pill(Thinking), CloseMic, RoomEnd, RunJob] ; Mic.event(Done{audio}) -> job goes to lane_jobs
work.run: silence check -> Speech.finish -> clean -> AI -> snippets -> Board.paste -> Done
  -> JobDone -> [AddEntry, ForgetClipboard, Pill(Idle), Toast?]
```

Commands are carried out in order, and none may block the loop for more than a few ms. `RunJob` can come before the sound: the runner keeps the job in `waiting` until `Mic.event(Done)`, and after 2 s takes `Mic.salvage()`. A start that the microphone answers neither with a sound nor with a failure is refused after 5 s, with the card of a failed start.

**Live sessions.** Two services in `work` connect the sides: `Sessions` holds the queues, `SpeechLive` is the `stt.Speech` that uses them. The rules:

- Every packet carries the `seq` of its recording. A packet of another recording is dropped, so nothing of a cancelled recording reaches the next one.
- A recording that streams ends with exactly one empty packet, also when the microphone fails or is stopped before it is live.
- `Speech.begin` only queues and answers whether there will be a session. `Speech.finish` waits for its text and sends the whole recording to the provider when the session broke or gave nothing.
- `Speech.drop(seq)` ends a session at once. The runner calls it for `DropMic`, `CancelJob`, `MicFailed` and before it uses `Mic.salvage()`, because the session has not heard all of a salvaged sound.

Order, cancel, late packets and the way back to the whole recording are tested [ran]; the protocols themselves are stubs.

### 5.3 Popup

`page.Data` is a snapshot of all a page may show. Pages never fetch: they return `Fetch{need}`, a lane answers with `Facts`, the runner stores it in `Data` and sends `popup.In.Data`. Settings have one owner, `core.State.cfg`; the popup works on a copy and sends the whole `Config` back with `Saved`.

The runner gives the popup one input at a time: what it asks for can lead to the next input, which waits. A `Quit` from the popup itself is carried out when it has said everything.

One provider test runs at a time. It has the fixed number `work.TEST_SEQ` at `api.Cancels`; a newer test, or leaving, cancels the one before it. Whoever cancels it calls `forget` when the test has answered, or the next one would end at once.

`Reset` removes files in lane Files. Settings or history entries that were written behind it, while it was still at work, are taken back when it has answered: the default settings are saved again and the history is emptied.

### 5.4 Quit

Every way out goes through `App.quit`: tray, pill menu, `--quit`, SIGTERM, log-off, Cmd+Q, and a Rune that ended by itself.

1. The popup gets `Close`, and its effects are carried out. This commits a field that is being edited. It must come first, because the core hears nothing after `Quit`.
2. The core gets `Quit`: recording and job are dropped, then `Shutdown`.
3. `App.go` in `runner/leave.blood` puts things back. Everything starts first and runs side by side. The limits count from the start of leaving, so together they take at most 3 s, because a log-off waits no longer:

| Step | Until |
|---|---|
| `Room` closes: unmute, resume media; then `Cues.quit` | 1 s |
| `Board.finish` in a lane: owed restore, X11 hand-over | 1.3 s |
| lane Files writes what is queued | 2.5 s |
| `Engine.shutdown` in a lane | 2.7 s |
| cancelled jobs, when the clipboard and the engine have answered | 2.8 s |
| `Mic.quit`, `Speech.stop`, cancel of a provider test, `Keys.stop`, pumps end, log is flushed, `Host.release` | none needed |
| tree command `quit`, then `Queues.finish(code)` | none needed |

`main` waits for `Queues.wait_finish(6000)` after `run_ui` has returned, stops `Http`, and calls `std.sys.Process.exit` with the code. The exit is needed: threads that wait for ever do not end by themselves.

**Rune ends first.** `ui.run` can return at once: no display [ran: code 1 after 1 ms], no Vulkan, a library of another version (`ui.WRONG_LIBRARY`, checked before the start). `run_ui` then posts `UiEnded{code}`; `pump_ui` posts it as well when the event queue closes. The first one counts. The loop sends no more trees, leaves in the order above and gives code 1, so no lock, mute or hook stays behind [ran, with stand-ins for the system].

**X server gone.** Xlib then calls `exit(1)` from inside its own code, and `ui.run` never returns [ran]. The bridge installs `XSetIOErrorHandler`, which marks the event queue as closed and holds that thread until the command `quit` arrives, 5 s at most. The other threads go on meanwhile [ran, `P/fix/ioerr.c`; to be built into the bridge].

**macOS.** AppKit asks `applicationShouldTerminate` for the Dock and log-out. The bridge takes that question through `rune-window`, answers "later", and sends event 45 `QuitRequested{session}`. The answer "yes" is the command `quit`, the last step above, or comes by itself after 4 s [not run]. Cmd+Q would be an item of the menu bar, which Rune does not make for an app without a Dock icon: the popup hears it as a key and says `Quit`.

**Windows.** The hidden window of `winsys` says yes to `WM_QUERYENDSESSION`, sends `SessionEnds`, and returns from `WM_ENDSESSION` only after `Host.release` or 4 s. Rune's windows end Rune in the meantime, which is the case above.

### 5.5 Focus and time

Speed goals, measured by the `latency` log line (format in `src/daemon/latency.rs`): key to pill under 50 ms, stop to upload under 30 ms. Send the pill's tree before anything else.

## 6. Contracts

The files are the contract; read them before writing. The important ones:

| File | Services and types |
|---|---|
| `plat/plat.blood` | `Keys Board Output Players Secrets Host Login Apps Consent Shell`, `Target`, `KeyEvent`, `HostEvent` |
| `core/types.blood` | `Msg Cmd Outcome Ticket Card Phase` |
| `api/api.blood` | `Fault Code Cancels`, `call`, `from_response`, `redact`, `check_base` |
| `stt/stt.blood`, `work/sessions.blood` | `Options Transcript Login`, service `Speech`; the queues behind it |
| `mic/recorder.blood` | `Start MicEvent`, service `Mic` with `packet` |
| `local/local.blood`, `room/room.blood` | services `Engine`, `Room` |
| `page/page.blood` | `Item Row Body Event Effect Confirm Need Data` |
| `pill/pill.blood`, `popup/popup.blood`, `look/look.blood` | `In`, `Out`, `on`, `draw`, `Palette`, tokens |
| `runner/inbox.blood`, `gate.blood`, `lanes.blood`, `leave.blood`, `screen.blood` | `Note Facts Order Lane`, service `Queues`; what waits for a key; pumps and lanes; leaving; service `Screen`, the way to Rune: `Screen.Rune` in the app, a stand-in in tests, which cannot provide `ui.Raw` |
| `opentalk/start.blood` | the width of the pool |
| `store/*.blood` | service `Guard` (lock between processes), `Log`, file functions |
| `tree/tree.blood`, `ui/ui.blood` | the protocol; `send`, `next`, `run`, `set_live` |

Layers the system packages must offer, by these names (`main` uses them):

| Service | Windows | macOS | Linux |
|---|---|---|---|
| plat.Keys | `winput.WinKeys()` | `macin.MacKeys()` | `linput.LinuxKeys(desktop)` |
| plat.Board | `winput.WinBoard()` | `macin.MacBoard()` | `linput.LinuxBoard(desktop)` |
| plat.Output, Players | `winsys.WinOutput`, `WinPlayers()` | `macsys.MacOutput`, `MacPlayers()` | `linsys.PulseOutput`, `MprisPlayers()` |
| plat.Secrets | `winsys.WinSecrets(dir)` | `macsys.MacSecrets(dir)` | `linsys.LinuxSecrets(dir)` |
| plat.Host | `winsys.WinHost()` | `macsys.MacHost()` | `linsys.LinuxHost()` |
| plat.Login, Apps, Shell, store.Guard | `winsys.Win*` | `macsys.Mac*` | `linsys.Linux*` |
| plat.Consent | `winsys.WinConsent` (always granted) | `macsys.MacConsent` | `linsys.LinuxConsent` (always granted) |
| mic.Capture, Speaker | `Capture.Wasapi`, `Speaker.PlaySound` | `Capture.CoreAudio`, `Speaker.AudioQueue` | `Capture.Pulse` + `Capture.OrAlsa`, `Speaker.Pulse` |

Others: `work.Sessions.Live()` and, inside it, `work.SpeechLive()`, `local.EngineLive(dir)`, `api.Cancels.Live()`, `room.Room.Live()`, `runner.Queues.Live()`, `net.Http.Live(cfg)`, `crypt.Crypt.Live`, `store.FileLog(dir, mode)`.

A layer in another package has a free name: `pub layer WinLogin: plat.Login { .. }` [built, see `fake`].

Stubs: a function not written yet returns something neutral and its line ends in `// STUB <package id>`. Its owner removes the comment with the stub. `grep -rn "// STUB" app` must be empty at the end of wave 5, and stays so.

## 7. Bridge protocol

Six C functions, one batch format, one event format: 02 §2 and §3, with tables of every number. `app/tree/tree.blood` is the only writer and reader; `bridge/src` the only other place that knows the numbers. Rules:

- A window has one tree. The app sends a whole new tree with a `serial`; the bridge compares. Lists send only the rows that `Visible` asked for.
- Tokens are `u64`: `look.token(id, part)`. The bridge returns them untouched.
- 60 Hz values (bars, clock, progress) are live values: `ui.set_live`, no tree.
- The text of a field lives in the bridge; `rev` replaces it.
- `rb_submit` refuses a bad batch as a whole and gives the offset; that is a bug in `tree`, and `ui.send` traps. A panic gets a number of its own that cannot be an offset (today -100 can). After Rune has ended every batch is accepted and ignored, `quit` included.
- New numbers are added at the end of a table; `rb_abi_version` and `ui.ABI` go up together. `ui.run` does not start a library of another version.

To add in wave 2 (02 §12 and what 08 needs): an event for capabilities (tray, overlays, position, blur) and overlay failure; environment choice of X11 for overlays under GNOME; easing curves with delay; place of an overlay after a drag; event "app opened again" (macOS); event 45 `QuitRequested` and the hold for a lost X server (section 5.4); in `tree`, all operations and events that 02 §3 lists and `tree.blood` lacks (hover border, focus ring, conic, pulse, modal, enter/leave, wrap, truncate, max width, notification, colour scheme, announcement, tray highlight, pictures, live shape, tray rectangle, window position, theme event, key event, focus event); edge placement on the display under the pointer; a plain message when Vulkan is missing.

## 8. Files on disk

06 §4 has every folder, field, default and byte layout. In short: data folder `%APPDATA%\OpenTalk`, `~/Library/Application Support/OpenTalk`, `~/.local/share/opentalk`; `OPENTALK_HOME` replaces it and makes a test instance (no launch at login, key in a file). `config.json` (pretty, version 3, unknown keys kept), `secrets.json` (DPAPI blobs, or XChaCha20-Poly1305 under a master key in keychain or Secret Service), `history.jsonl` (compact lines, appended under a lock), `muted-device.txt`, `logs/`, `local/` (engine and models). Files of the Rust app are read and written unchanged, tested by vectors and by opening the same folder with both.

**Two master keys on Linux.** The key may lie in `master.key` (no keyring at the time) or in the Secret Service. `linsys.vault.pick` holds the rule [ran]: the file is used as long as it opens what is saved, and the keyring is then not asked; if the file opens nothing, the keyring's key is tried; if neither fits, the file serves for new values and the old ones stay unreadable where they are. No key is ever moved, replaced or deleted, so a keyring that appears later changes nothing.

**Local models.** `tools/gen/local_models.json` holds the size and SHA-256 of all 14 archives, taken from a full download of each, and the seven files of the Hugging Face model at a fixed commit, with the hashes published there (its tokenizer files were downloaded and agree, the 4.4 GB of weights were not). A file without a hash is refused. The Rust sizes were wrong for `qwen3-asr-1.7b` (4,191 MiB, not 2,300) and `nemotron-3.5-asr-streaming-0.6b` (453, not 650); the port shows the real ones.

New on Linux: `$XDG_RUNTIME_DIR/opentalk/daemon.{lock,sock}`.

Writes: temporary file beside the target, flush, rename. Failed recordings are kept only in memory, never on disk.

## 9. Systems

| | Windows | macOS | Linux X11 | wlroots, Hyprland, niri | GNOME, KDE (Wayland) |
|---|---|---|---|---|---|
| Hotkey | low-level hook | event tap | XInput2 + grabs | portal, else `--press`/`--release` | GlobalShortcuts portal |
| Paste | SendInput, restore | CGEvent, promise on the pasteboard | XTest, own selection | virtual keyboard, data control | RemoteDesktop and Clipboard portals |
| Front app | foreground event | NSWorkspace | `_NET_ACTIVE_WINDOW` | toplevel protocol | none: no app bubble |
| Tray | Rune | Rune | StatusNotifier | same | GNOME: none, so the window opens at start |
| Pill | overlay | overlay, glass | overlay | layer shell | KDE layer shell; GNOME through XWayland |
| Report | 05 §3, 06 | 05 §4, 06 | 05 §5 | 05 §5 | 05 §5, 02 §11 |

When Linux offers less, the app says so: `KeyRoute` tells the Hotkeys page what to show, `flow.Outcome.CopiedOnly` tells the user to paste.

Choosing a layer: `if std.os.target() is .Windows { provide { winput.WinKeys(), .. } { run() } } else ..` in `main`; code for other systems is left out of the program [built]. A `@c_fn` needs `@target(os: "..")`: without it, the macOS callback `otk_tap` broke the Linux link (`undefined symbol: CGEventGetFlags`) [ran]. A `@c_fn` in a package other than `main`'s must be reachable from `main`, or it is dropped (01 §17).

## 10. Tests

| Level | Tool | Where | When |
|---|---|---|---|
| Unit | `blood test` | beside the code | every change |
| Same as Rust | vectors, `golden.cases(file)` | `<pkg>/vectors_tests.blood` | every change. **A module is ported when all its files pass**, 0 mismatches |
| Orders of events | Tear models (`tear test --host`) | `app/models`, programs in Blood | CI 500 runs, nightly 100,000 |
| Any input | Tear properties (`tearkit.pbt`) | `app/models/*_tests.blood` | CI, nightly longer |
| Providers | mock server `--mock-stt`, scripted `net.Http` | stt, live, llm, work | every change |
| UI without a screen | bridge test commands, accessibility dump | `app/visual` | CI |
| Looks | `--render-*` against `tests/ref`: positions within 2 px, colours within 3 of 255 on flat areas; text is not compared | `tools/shots` | CI, by eye when changed |
| Real desktop | Xvfb and openbox, sway; Windows and macOS runners | `tests/desktop` | pull requests |
| All targets | `--emit ir` for five targets; `P/check-targets.sh` with Wine | CI, locally | every change |

`blood test` runs the tests of one package at the same time, each in a process of its own. What a machine has only once (the clipboard, a named mutex, a window class, a fixed port or path) therefore belongs to a single test, as in `winput`, or behind a lock, as `bench.alone` in `winsys`. Files go into the test's own temporary folder; `/dev/null` does not exist on Windows.

Tests that compare pictures put those that differ, ours and the wanted one, into `build/pictures`; CI keeps them as `pictures-<system>`. The Windows runners have no graphics driver, so Direct3D draws there with WARP, as it does for transparent windows of a user in a virtual machine. A first picture takes WARP half a minute and more when four tests run at a time: tests that draw have 300 seconds there instead of 30, and wait for an answer of the bridge without a limit of their own.

Cleanup is not idempotent, in Rust either; that property holds only with filler mode Off and line breaks off (09 §6). A Tear model or property counts only if a planted bug makes it fail. Tear is pinned: commit 1e5ab1d, `@anomaly/tear@0.4.0`; its 17 to 27 MB library is fetched, not committed.

"Tear until it finds nothing" means: all models and properties run with new seeds, 100,000 runs each and at least 30 minutes together, three rounds in a row without a finding (wave 9). Every finding becomes a fixed test first, then a fix.

## 11. CI and release

Drafts in `P/ship/draft`, described in 10. Names change to this layout: `APP_ENTRY=opentalk.main`, `APP_MANIFEST=app/opentalk/package.blood`, `BRIDGE_VENDOR=app/ui/vendor`, `CURL_VENDOR=app/net/vendor/win-x64`, `SODIUM_VENDOR=app/seal/native`; commands run in `app/`; the `path:` list of `action.yml`, `package.ps1` and `LD_LIBRARY_PATH`/`DYLD_LIBRARY_PATH` follow.

Macs: GitHub gives this repository about one Apple silicon Mac at a time and cancels a job that has waited 15 minutes for one. `macos.yml`, called by `ci.yml` and `release.yml`, therefore has one job for each system, macos-26 and then macos-15, which do everything one after another; a new check for a Mac, also the desktop tests, becomes a step there and not a job or a workflow of its own. On `main` only `release.yml` calls it. The signing secrets and the tests never share a machine.

Packages: `OpenTalk-windows-x64.zip` (folder with exe, `runebridge.dll`, `libcurl.dll`, `vcruntime140.dll`, loopback DLL), `OpenTalk.dmg` (universal), `OpenTalk-linux-x86_64.tar.gz` and AppImage, each with `.sha256`. The loopback libraries are built and signed with the app and lie beside it; the Rust app unpacked them at run time. `OpenTalk.apk` and other hand-made files stay in the `latest` release. Signing uses the workflow secrets as today; nobody reads the signing folder.

**Channels.** The rolling release `latest` holds the Rust exe, the only DMG for macOS 13 and 14, and the apk. The port must not replace them by accident:

1. `tools/release/channel` says `next`. A push to `main` builds and smoke-tests, and publishes nothing. "Run workflow" replaces the pre-release `next`. `latest` is never touched, and a tag `v2*` is refused.
2. The owner publishes the last Rust commit as an ordinary release `v1.1.0` with exe and DMG (steps in `tools/release/LAST_RUST.md`). README and the notes of 2.0.0 link it for macOS 13 and 14.
3. When desktop-windows and desktop-macos are green, the owner changes the channel to `latest`: one line, reviewed. `publish.sh` stops if `v1.1.0` or one of its two files is missing.

**What only the owner can allow**, and no agent does by itself: pushing the branch; running the desktop workflows on it; the tag `v1.1.0`; the change of channel; the tag `v2.0.0`. Until then Windows and macOS stay unproven, and results must say so.

## 12. Rules for code

1. ASCII doc comments that say what the reader cannot see; no history, no names of agents or waves. Names over comments. Functions fit on a screen.
2. `pub` or `priv` on everything; a new `pub` that another package needs is a contract change.
3. Never `std.text.lower/upper`, `.lower()`, `.upper()`, `.trim()`, `split_whitespace` on user text: use `kit`. `tools/dev/check.sh` greps for them (allowed: `kit`, and lines ending in `// ascii`).
4. A trap ends the program. No index, `assert` or `?? unreachable` on data from outside; parse functions `fail`.
5. Never put a key or dictated text in an error, assert, trap or log line. Log through `store.Log`; provider texts through `api.redact`.
6. Certificates are always checked. No option, environment variable or test switch turns that off. Tests use `http://127.0.0.1` or a CA given with libcurl's `CAINFO`.
7. A call that can block has a limit, and its comment says which. Every handle has an owner and a release on all paths.
8. Children are started with argument lists, never through a shell; secrets and dictated text go through stdin, never arguments.
9. Generated files say so in line 1, name their generator, and CI checks that a new run gives the same bytes.
10. Before a commit: `tools/dev/check.sh` (check, lint without new warnings, tests of the package, IR for five targets).

## 13. Working in parallel

- One agent, one package of work, one git worktree, one branch. Touch only the files your package owns.
- The contracts of the seed are fixed. If one is wrong: change it in your branch as a separate commit titled `contract: ...`, keep it additive (new field with default, new function), and say so in your result. The merger applies it to `app/` before the next wave. Never edit another package's code.
- `fake` has a layer for every `plat` service and for `store.Guard`. Beside each stands a service that moves it: `provide { fake.Host() } { fake.HostCtl.say(.SessionEnds) }`. Its keys go through the real matcher.
- Tests needing another package's stub use `fake` or a scripted layer. If a result depends on code of the same wave, mark the test `// after <package>`; the merger runs all of them.
- Defects in another package go into your result, with a script or test that shows them. Wave 7 (`fix-round`) closes them all with the right to change every file of the port, while the Rust app is still there to compare with. Only `app-main`, which is alone in its wave, may fix a line that blocks it.
- After each wave: merge, `blood check`, all tests, IR for five targets, `grep STUB`, then the next wave.
- The container has 4 CPUs: `cargo -j2`, reuse the built bridge (`tools/dev/vendor.sh`).

## 14. Work packages

Full briefs are in the plan returned with this file. "Owns" is everything the package may change.

| Id | Wave | Owns | After |
|---|---|---|---|
| seed | 1 | first copy of `app/`, `tests/vectors`, `tests/ref`, `tools/dev`, `.gitignore` | - |
| base | 2 | `app/{kit,conf,nav,catalog,golden}`, `tools/gen/catalog.py` | seed |
| core | 2 | `app/{core,hotkey,flow,plat,fake}` | seed |
| bridge | 2 | `bridge`, `app/{tree,ui}` | seed |
| ship | 2 | workflows ci build smoke release, `.github/actions`, `tools/{native,ci,linux,windows,macos,release,loopback}`, `assets/{linux,macos}` | seed |
| android | 2 | `android` | - |
| net | 2 | `app/{crypt,net,api}` | seed |
| audio | 2 | `app/{mic,room}` | seed |
| win-input, win-system | 2 | `app/winput`; `app/winsys` | seed |
| mac-input, mac-system | 2 | `app/macin`; `app/{macsys,objc}` | seed |
| lin-input, lin-system | 2 | `app/{x11,wl,portal,linput}`; `app/{linsys,dbus,seal}` | seed |
| assets | 2 | `app/assets`, `tools/gen/assets.py` | seed |
| clean, dict | 3 | `app/clean`, split by file | base |
| store | 3 | `app/{store,hist}` | base |
| stt-batch, stt-live | 3 | `app/stt`; `app/live` | base net |
| llm-core, llm-enterprise | 3 | `app/llm`, split by file | base net |
| local | 3 | `app/local` | base net |
| look, pill | 3 | `app/look`; `app/pill` | base bridge assets |
| popup | 3 | `app/{popup,page}` | base bridge assets |
| setpages, datapages | 3 | `app/setpages`; `app/datapages` | base |
| work, cmd | 4 | `app/work`; `app/cmd` | base core net, wave 3 |
| runner | 4 | `app/runner` | base core bridge net audio assets, wave 3 |
| visual | 4 | `app/visual`, `tools/shots` | look pill popup pages |
| tear-core | 4 | `app/{models,tearkit}`, `tools/tear`, `tear.yml` | waves 2, 3 |
| app-main | 5 | `app/opentalk`, `app/workspace.blood` | runner work cmd visual ship, all system packages, wave 3 |
| docs | 6 | `README.md SECURITY.md THIRD_PARTY_NOTICES.md docs bench` | app-main ship |
| desktop-linux, -windows, -macos | 6 | `tests/desktop/<os>`, `desktop-<os>.yml` (for the Mac steps in `macos.yml`) | app-main |
| fix-round | 7 | everything of the port, `tests/PARITY.md`; not the Rust app | waves 4 to 6, android |
| cutover | 8 | removes the Rust desktop app, and lines that name it | fix-round |
| tear-rounds | 9 | everything of the port | cutover |

## 15. What is not proven

- Nothing has run on a real Windows or macOS machine, nor on real GNOME, KDE or Hyprland. The hello app of the seed goes through CI in wave 2 for that reason, if the owner allows the push.
- Pill transparency and tray on Windows; glass on macOS; Intel Macs; keychain and permissions after the update from the Rust app.
- The way macOS quits (section 5.4): read from Rune's source, not run. If it fails, log-out ends the app before the speakers are unmuted; the next start does it from `muted-device.txt`.
- The second start for a wider pool on macOS, and 32 workers on a machine with one or two CPUs; the runner under load.
- The session lane with a real provider or the local engine.
- What a lost Wayland connection does to Rune.
- Everything behind `// STUB`.

## 16. Points of the review that were rejected

All eleven problems were real. These parts of the suggested fixes were not followed:

| Suggestion | Why not |
|---|---|
| A new command "you may quit now" as the answer to macOS | The command `quit` is already the last step of leaving. A second one could be forgotten or come in the wrong order |
| Rune's `on_quit_request` or `on_quit_cleanup` for Cmd+Q and log-out | A deferred `on_quit_request` answers "no" and cancels the log-out. `on_quit_cleanup` is skipped when the session ends. Both would work for Cmd+Q only |
| The core still accepts settings after `Quit` | `Shutdown` comes in the same step, and "`Shutdown` is the last command" is a rule the random walks check. Closing the popup before `Quit` saves the edit without weakening it |
| A message to the core only after the key is saved | `SecretsChanged` also starts a new count for tests. Sent late, it would throw away the answer of a test the user started meanwhile. It goes out at once, and the `Gate` holds back what needs the key |
| Long waits in C kept off the pool by dedicated threads | A spawned thread cannot reach a layer with state, and `Http`, `Queues` and `Mic` have state. 32 workers, checked at the start, solve the same problem; a sleeping worker costs only its stack |
| `Mic.packet` returns a bare `(seq, packet)` | It returns an `Option` and takes a limit in ms. Without that the pump could not end when nobody records |
