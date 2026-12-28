# Developing OpenTalk

How to build and test OpenTalk, and what still has to be checked on real computers. For using the app, see the
[README](../README.md); for how the program is made, [ARCHITECTURE.md](ARCHITECTURE.md).

- [What there is](#what-there-is), [Build](#build), [Tests](#tests)
- [Signing](#signing-the-mac-app), [CI and releases](#ci-and-releases), [Checks on real computers](#checks-on-real-computers)
- [Command line](#command-line)

## What there is

```
app/                 the program: a Blood workspace, one folder for each package; app/opentalk holds main
bridge/              the only Rust in it: a library that passes windows, tray and menus of Rune to Blood
assets/              icons, Info.plist and entitlements, the desktop entry
tests/vectors/       35,318 cases recorded from version 1, which was written in Rust; the Blood tests read them
tests/ref/           reference pictures from version 1
tests/fixtures/      recordings and backdrops
tools/dev/           check.sh (everything that must pass), vendor.sh (libraries that are not in git)
tools/native/        builds those libraries; config.sh holds all versions and hashes
tools/{linux,windows,macos}/    packages
tools/release/       what gets published, and the last version in Rust
tools/gen/           generators of app/**/*_gen.blood
tools/shots/         compares pictures of the whole app with tests/ref
android/             the Android app, with a Rust library of its own (android/README.md)
```

## Build

Blood 0.0.25 and Rust are pinned in `tools/native/config.sh`. The first `tools/native/build.sh` takes 10 to 20 minutes,
because Rune is large; afterwards only Blood is needed.

**Linux** (x86-64 or arm64):

```sh
tools/ci/install_blood.sh; tools/ci/install_rust.sh
sudo tools/linux/build_packages.sh --tests      # compilers and libraries (apt or dnf)
tools/native/build.sh                           # the bridge, libsodium, the loopback library
cd app && BLOOD_CC=$PWD/../tools/linux/cc/clang blood build opentalk.main -o ../build/opentalk
LD_LIBRARY_PATH=$PWD/ui/vendor/linux ../build/opentalk
```

`tools/linux/package.sh dist` makes the `.tar.gz` and the AppImage. A release is built in the AlmaLinux 9 container of
`build.yml`, so that it runs with glibc 2.34; on a newer system the check of the package refuses the result unless
`OPENTALK_GLIBC_MAX` raises the limit.

**Windows** (x64): Visual Studio 2022 Build Tools with the C++ workload, LLVM, CMake, MinGW-w64 and Git. In PowerShell:

```powershell
tools\ci\install_blood.ps1
. tools\windows\dev_shell.ps1
bash tools/ci/install_rust.sh x86_64-pc-windows-msvc
bash tools/native/build.sh             # the bridge, libcurl, the loopback library
tools\windows\package.ps1              # build\windows\OpenTalk and dist\OpenTalk-windows-x64.zip
```

**Mac:** Apple silicon with macOS 15 or later; Blood builds for Intel from there. Xcode 26 on macOS 26 adds the layered
icon, elsewhere the app gets the plain one.

```sh
tools/ci/install_blood.sh; tools/ci/install_rust.sh aarch64-apple-darwin x86_64-apple-darwin
tools/native/build.sh
tools/macos/bundle.sh                         # build/macos/OpenTalk.app and OpenTalk.dmg, both architectures
tools/macos/bundle.sh --host-only --no-dmg    # quicker: Apple silicon, app only
tools/macos/check.sh                          # signature, plist, minimum system, SDK, size, disk image
```

Run it from the bundle. macOS ties the permissions to the app, and ends a program that uses the microphone without the
text in `Info.plist`.

## Tests

```sh
tools/dev/vendor.sh                 # puts the built libraries where the packages link them
tools/dev/check.sh                  # types, our rules, all Blood tests, machine code for all five targets
tools/dev/check.sh clean conf       # tests of these packages only
tools/ci/scripts.sh                 # shell scripts, workflows, the installer, the publishing rules
tools/ci/generated.sh               # generated files are up to date; needs a clean working tree
tools/loopback/test.sh build/native/loopback
python3 tools/shots/shots.py        # pictures of the whole app against tests/ref
app/opentalk/test/desktop.sh build/opentalk  # the program under Xvfb: hotkey, dictation from a WAV, paste
app/local/testdata/real.sh DIR      # the real speech engine with two small models (250 MB)
cd bridge && cargo test             # needs Xvfb, xdotool and a Vulkan driver (build_packages.sh --bridge)
android/scripts/test-rust.sh        # the Rust library of the Android app
```

`tests/vectors` and `tests/ref` record what version 1 did and cannot be made again without it, so they are only added to.
Where version 2 differs on purpose, the difference and its reason stand in the test, in `tools/shots/expected.py` for
pictures and in `app/setpages/snapshots_tests.blood` for the texts of pages.

On a Mac, `python3 tools/ci/real_mac.py` drives two programs against the system itself: permissions, keychain, muting,
paste. `tools/ci/local_models_mac.sh` does the same for the speech engine, and `tools/ci/screenshots_mac.sh` takes pictures
of the pill and the popup over a desktop picture, the only way to see the glass.

## Signing the Mac app

`tools/macos/bundle.sh` always signs with the hardened runtime and the microphone entitlement. Which identity it uses
decides what users go through:

| Identity | Gatekeeper | Microphone and control permission after an update | Saved API keys after an update |
|---|---|---|---|
| Ad hoc (no secrets, today) | blocks the first start | lost: remove the entry, add it again | asks for the login password once |
| Self-signed certificate (free) | blocks the first start | kept | asks for the login password once |
| Developer ID, notarized (Apple Developer Program) | opens normally | kept | kept |

macOS stores a permission together with a description of who signed the app. An ad-hoc signature has no signer, so the
description is the exact build, and every new build is a stranger. A certificate gives it something that stays the same.
(An ad-hoc signature can also claim "anything named com.opentalk.OpenTalk". We do not do that: any program on the Mac
could then take over the microphone and keyboard permissions by using the name.)

**To add a self-signed certificate** (do this before many people use the Mac version):

```sh
tools/macos/make_self_signed.sh opentalk-signing.p12 'a long password'
base64 -i opentalk-signing.p12 | gh secret set MACOS_SELF_SIGNED_P12
gh secret set MACOS_SELF_SIGNED_PASSWORD
```

Keep the `.p12` and its password somewhere safe, outside the repository. A new certificate would again lose every user's
permissions.

**To use a Developer ID** set these secrets; they win over the self-signed ones:

- `MACOS_DEVELOPER_ID_P12`: the *Developer ID Application* certificate with its key, exported from Keychain Access as
  `.p12`, in base64, and `MACOS_DEVELOPER_ID_PASSWORD`.
- For notarization, an App Store Connect API key: `NOTARY_KEY_P8` (the text of the `.p8` file), `NOTARY_KEY_ID` and
  `NOTARY_ISSUER_ID`.

The first release with another identity loses the permissions one last time. Locally, `OPENTALK_SIGN_IDENTITY=<name or
hash>` signs with an identity from your own keychain.

Untested so far: the Developer ID and notarization steps, because no such certificate exists yet. CI tests the self-signed
way with a throwaway certificate.

## CI and releases

- [`ci.yml`](../.github/workflows/ci.yml), on pull requests and `main`: scripts, types, rules and tests on Linux and
  Windows, the bridge, the Rust library of the Android app, and the packages.
- [`build.yml`](../.github/workflows/build.yml), called by `ci.yml` and `release.yml`: the packages for Windows and Linux,
  and their start on clean systems.
- [`macos.yml`](../.github/workflows/macos.yml), called by the other two: everything on a Mac. One job for each system
  with Apple silicon, because GitHub gives few of these machines: macOS 26 builds and checks the package, starts it,
  updates it with a self-signed certificate, runs the Blood tests, `tools/ci/real_mac.py` and the local model engine;
  macOS 15 follows with the start and the tests. On Intel: the start, the update and the local model engine.
- [`release.yml`](../.github/workflows/release.yml), on `main` and on `v*` tags: builds and starts the packages for all
  systems and publishes them, as `tools/release/channel` allows. It also runs the Mac tests for `main`.

What gets published:

| `tools/release/channel` | push to `main` | "Run workflow" | tag `v*` |
|---|---|---|---|
| `next` (now) | nothing | the pre-release `next` | refused |
| `latest` | the rolling release `latest` | the same | an ordinary release |

With `next` the release `latest` keeps version 1. `latest` is refused until version 1.1 has an ordinary release of its own,
the only one for macOS 13 and 14: see [LAST_RUST.md](../tools/release/LAST_RUST.md). A rolling release is changed in place:
files that were added by hand, such as `OpenTalk.apk`, are never touched. The notes of a tag are `docs/releases/<tag>.md`.

The runners have Reduce Transparency and Reduce Motion on, so `tools/ci/prepare_mac.sh` turns them off first; without that
the glass is drawn opaque.

## Checks on real computers

Nobody has done these for version 2. CI has no real screen, microphone or user.

- **Windows 10 and 11:** the pill's transparency, the tray icon and its popup at 100 to 200 % scaling and on two monitors;
  the hotkey, also over the Start menu; paste into Notepad, Word, a terminal and an app running as administrator; the
  clipboard and Win + V afterwards; muting and pausing; launch at login; a start without a graphics driver; an update from
  version 1.
- **Mac:** the permission dialogs and the pages of macOS 27, taking a permission away while OpenTalk runs, Gatekeeper on a
  downloaded disk image, an update from version 1 (permissions and saved keys), login start, log-out while muted, sleep
  and lock, Bluetooth microphones, a notch, several displays, full-screen apps, the Fn/Globe key and keyboards other than
  US.
- **Linux:** GNOME, KDE, Hyprland and niri with their own portals and keyrings; a real microphone; the arm64 packages.
- **Everywhere:** a dictation with each provider, and with a large local model.

## Command line

`opentalk --help` lists everything. On Windows run it from a terminal and pipe the output. On a Mac the program is
`OpenTalk.app/Contents/MacOS/OpenTalk`.

| Command | What it does |
|---|---|
| `--hidden` | Start without a window (what launch at login uses) |
| `--settings [page]` | Open the popup at a page: `home`, `history`, `dictionary`, `snippets`, `settings`, or a section such as `settings:hotkeys` |
| `--toggle`, `--start`, `--stop`, `--cancel`, `--retry`, `--quit` | Orders to the OpenTalk that runs; the first two start it |
| `--press`, `--release` | Linux: the hotkey went down or up, for compositors without global shortcuts |
| `--transcribe-file x.wav [--provider id] [--model m] [--local <model id>] [--llm\|--no-llm]` | The whole way from sound to text, as one line of JSON |
| `--render-pill <state> <ms> out.png`, `--render-tray-popup out.png [--page <page>]` | Pictures without a screen; `--dark`, `--scale 2` |
| `--pill-demo <state> <seconds>`, `--popup-demo <page> <seconds>` | The real windows for a while |
| `--bench` | Measuring, a mock server for speech and AI (`--bench mock-stt`), and orders for scripts; alone it lists them |
| `--selftest` | Checks that this copy works on this computer |
| `--licenses` | The licences of everything in the packages |

Variables for tests: `OPENTALK_HOME` (data folder; makes an instance of its own), `OPENTALK_INJECT_WAV` (a recording instead
of the microphone), `OPENTALK_STT_BASE_URL`, `OPENTALK_STT_WS_BASE_URL` and `OPENTALK_LLM_BASE_URL` (a local server in place
of the providers), `OPENTALK_SECRET_<NAME>` (an API key without the store), `OPENTALK_ALLOW_INJECTED=1` (accept a hotkey that
another program posts), `OPENTALK_LOG=debug`.
