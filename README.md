# OpenTalk

**Voice dictation for Windows, macOS and Linux, in one small native app.** Press a hotkey in any app, speak, press it
again, and clean text is typed where your cursor is.

- **Light:** a native program without a web view. No installer and no account, and nothing runs besides OpenTalk itself.
- **Cloud or local:** bring your own key for a cloud provider (OpenAI, Groq, Deepgram, Gemini and more), or download
  one of 15 local models (Parakeet, Whisper, Qwen3-ASR, Moonshine and more) that run on your computer with no key, so audio
  never leaves the machine. There is no telemetry.
- **Clean output:** filler words ("um", "you know"), stutters and transcription glitches are removed locally in a few
  milliseconds. Optional AI cleanup and a spoken *"rewrite this concisely"* command run on an AI model of your choice.
- **Pleasant to use:** a floating pill shows a live waveform while you talk, and everything else lives in a compact popup
  in the tray (Windows, Linux) or menu bar (Mac). On the Mac both use the system's own glass.

OpenTalk re-creates [OpenWhispr](https://github.com/OpenWhispr/openwhispr)'s dictation experience. It is written in
[Blood](https://github.com/anomalyco/blood) and draws its windows with [Rune](https://github.com/anomalyco/rune). There
is also an [app for Android](android/README.md).

| System | Needs |
|---|---|
| Windows | Windows 10 or 11, x64 |
| Mac | macOS 15 or later, Apple silicon or Intel. For macOS 13 and 14 take [version 1.1](#version-1) |
| Linux | x86-64 with glibc 2.34 or newer (Ubuntu 22.04, Debian 12, Fedora, RHEL 9 or later), X11 or Wayland |

> **Version 2 is new.** It is tested on Linux, mostly without a real screen; on Windows and on Macs nobody has used it for
> everyday work yet. Until it is released, a [preview](https://github.com/ErsatzHitman/opentalk/releases/tag/next) may be on the
> releases page, and [version 1](#version-1) is the one for everyday use.

## Install on Windows

1. Download `OpenTalk-windows-x64.zip` from the [releases page](https://github.com/ErsatzHitman/opentalk/releases).
2. Unpack it, put the folder `OpenTalk` anywhere you like (for example `C:\Tools\OpenTalk\`) and double-click
   `opentalk.exe` in it. The program needs the other files of the folder beside it.

- **SmartScreen warning:** the program is not code-signed, so Windows may warn the first time. Click **More info → Run
  anyway**.
- **Checking the download:** `Get-FileHash .\OpenTalk-windows-x64.zip -Algorithm SHA256` must print the value in
  `OpenTalk-windows-x64.zip.sha256`.
- **Start with Windows:** turn on **Settings → Preferences → Launch at login**.
- **Update:** quit OpenTalk and replace the folder. Coming from version 1, delete the old `opentalk.exe`; settings, history
  and keys stay.
- **Uninstall:** turn *Launch at login* off, quit OpenTalk from its tray menu, delete the folder, and optionally delete
  `%APPDATA%\OpenTalk`, which holds your settings, history and encrypted keys.

## Install on a Mac

1. Download `OpenTalk.dmg` from the [releases page](https://github.com/ErsatzHitman/opentalk/releases). Open it and drag
   OpenTalk to **Applications**. Start it from there, not from the disk image or Downloads.
2. **Get past Gatekeeper.** The app is not notarized by Apple, so macOS blocks the first start and says *"OpenTalk" Not
   Opened*:
   1. Click **Done** (not *Move to Trash*).
   2. Open **System Settings → Privacy & Security** and scroll down to *Security*. Next to *"OpenTalk" was blocked…*
      click **Open Anyway**. The button stays for about an hour after the attempt.
   3. Click **Open Anyway** again and confirm with your password or Touch ID.

   If you prefer the terminal: `xattr -dr com.apple.quarantine /Applications/OpenTalk.app`.
3. **Allow two things** when OpenTalk asks:
   - **Microphone:** click *Allow*.
   - **Control of your Mac**, for the global hotkey and for pasting into other apps. The page in
     **System Settings → Privacy & Security** has a different name on each version:

     | macOS | Page | What to do |
     |---|---|---|
     | 15 and 26 | **Accessibility** | Switch on OpenTalk |
     | 27.0 to 27.2 | **Device Control and Data Access** | Switch on OpenTalk |
     | 27.3 and later | **System & App Protection Override** | Click **+**, add OpenTalk, choose *Override System Protections* (not *Choose Apps*, which limits it to those apps) and confirm |

OpenTalk has no Dock icon: it lives in the menu bar.

- **After an update** macOS can forget both permissions, because the app is not signed with an Apple certificate. The
  switch may still look on. Remove OpenTalk from the list with **−**, add it again, and restart it. macOS may also ask
  for your login password once, so that the new version can read your saved API keys: choose *Always Allow*.
- **Checking the download:** `shasum -a 256 OpenTalk.dmg` must print the value in `OpenTalk.dmg.sha256`.
- **Start at login:** turn on **Settings → Preferences → Launch at login**.
- **Uninstall:** turn *Launch at login* off, quit OpenTalk from its menu bar popup, and move the app to the Trash. Your
  settings, history and encrypted keys are in `~/Library/Application Support/OpenTalk`.

## Install on Linux

1. Download `OpenTalk-linux-x86_64.tar.gz` from the [releases page](https://github.com/ErsatzHitman/opentalk/releases).
2. Unpack it and run `./install.sh` in the folder `opentalk`. It installs for your user, without root, and names the
   packages to install if a library is missing. Start OpenTalk from the application menu.

`OpenTalk-x86_64.AppImage` is the same program in one file that needs no installation.

What works depends on the desktop, because Wayland leaves the hotkey, pasting and floating windows to it:

- **X11:** everything.
- **GNOME and KDE on Wayland:** they ask once whether OpenTalk may use a global shortcut and type into other apps. GNOME
  shows no tray icons without the *AppIndicator* extension; open OpenTalk from the application menu then.
- **Sway, Hyprland, niri and others:** where the desktop offers no global shortcuts, let the compositor call `opentalk --press` and
  `opentalk --release`. **Settings → Hotkeys** shows the lines for its configuration.
- **Graphics:** the pill needs a Vulkan driver. Without one OpenTalk uses an ordinary window in its place.
- **Update:** run the new `install.sh`. **Uninstall:** `./install.sh --uninstall`. Your settings, history and
  encrypted keys stay in `~/.local/share/opentalk`.

## Version 1

Version 1, written in Rust, was one small `opentalk.exe` for Windows and an app for macOS 13 and later. Its last release,
**1.1**, is the one for macOS 13 and 14 and stays on the
[releases page](https://github.com/ErsatzHitman/opentalk/releases). Until 1.1 is out, take the
[latest build](https://github.com/ErsatzHitman/opentalk/releases/tag/latest). Both versions read the same settings,
history and keys.

## Set up (one minute)

On first launch OpenTalk opens **Settings → Speech-to-Text** in the popup (on a Mac, first the Permissions page, which
leads there). Choose one option:

- **Bring your own key** (cloud):
  1. **Pick a provider:** Groq, OpenAI, Deepgram, Gemini, Mistral, xAI, AssemblyAI, Corti, Tinfoil, OpenRouter, or a
     custom / Azure OpenAI endpoint.
  2. **Paste your API key** and press **Save**. Keys are encrypted for your user account (with Windows
     DPAPI, or with a key in the Mac's login keychain or the keyring of your Linux desktop).
  3. **Press ▶ Test** to check the key and model.
- **Use a local model** (on this computer, no key):
  1. **Tap a model** to download it once. Badges show which to pick: **Best overall** (Parakeet TDT 0.6B v3),
     **Most accurate**, **Low-end PCs**, **Fastest** and others. See [docs/LOCAL_MODELS.md](docs/LOCAL_MODELS.md) for
     the evidence behind each.
  2. **Wait for the download.** OpenTalk switches to the model when the download finishes, and the first one also
     fetches the engine (20 to 35 MB).
  3. **Press ▶ Test** on the same page to check it.

Optional, under **Settings → Cleanup & AI**:

- **AI cleanup:** polishes every dictation (grammar, punctuation) with an AI model. If the AI call fails, your
  transcript is pasted anyway and History marks it *STT fallback*.
- **AI rewrite:** end a dictation with *"rewrite this concisely"* (or a phrase you choose) to paste a shorter version.
- **AI provider:** both features share one provider and key (OpenAI, Anthropic, Gemini, Groq, OpenRouter, Azure
  OpenAI, Bedrock, Vertex or any OpenAI-compatible endpoint). Each feature picks its own model, and each switches
  on or off independently.
- **On-device cleanup:** filler-word removal (Off / Standard / Aggressive), fuzzy dictionary fixes and spoken
  "new line" / "new paragraph". This runs locally and is always available.

## Use it

| Do this | To |
|---|---|
| **Ctrl + Win** (Linux: **Ctrl + Super**), on a Mac **Control + Command** (default hotkey) | Start dictating; press again to stop and paste |
| Hold the hotkey (with *Push to talk*) | Record while held; release to paste |
| **Esc**, or the pill's **✕** | Cancel the current dictation |
| Click the pill / right-click it | Start or stop / hide it for now |
| Click the **tray icon** (Mac: menu bar icon) | Open the popup: status, History, Dictionary, Settings, recent dictations |
| End with *"…rewrite this concisely"* | Paste a concise AI rewrite instead of what you said |
| *"…rewrite this concisely and make it formal"* | Rewrite following your extra instructions |

**While you record,** the pill shows the app the text will go to and a live waveform. The waveform follows your voice
and breathes gently when you're silent, so you can always tell the microphone is live. When you stop, the pill glows
while the text is transcribed, then the text is pasted into that app. Your clipboard is restored afterwards. On Windows the
dictated text is marked so that it stays out of the Win + V clipboard history. On the Mac it is marked as temporary, which
clipboard managers that follow [nspasteboard.org](https://nspasteboard.org) respect.

**If nothing can take text** (the desktop, a button, a web page with no field selected), the text is not pasted
into nowhere: it is copied to the clipboard and a small **Copied** bubble pops out of the pill. Press Ctrl + V
(Command + V) where you want it.

**Messages** pop out of the pill as the same small bubble as **Copied**: a red mark and a short title such as
*Connection problem* or *Rewrite timed out*. Hovering holds it; the details are in the log. **If a transcription
fails** (network, quota), the bubble ends in a Retry arrow: click it to retry with the audio kept in memory.

**History** (tray popup) lists every dictation with its app icon, and is searchable. Open an entry to copy the final
text, the raw transcript or the text before a rewrite. **Dictionary** holds words that improve recognition and fix
casing. **Snippets** expand a spoken trigger into longer text.

### The rewrite phrase

Say it after your message, for example: *"Let's move the meeting to Friday afternoon because the
client is out on Thursday, rewrite this concisely."*

- **Extra instructions:** keep talking after the phrase and those words go to the AI model as extra instructions,
  for example *"… rewrite this concisely and translate it to Spanish"* or *"… rewrite this concisely as bullet
  points"*. Only the text before the phrase is rewritten; the phrase and the instructions are never pasted. This
  works with any phrase you set.
- A trailing "please" or "thanks" is fine. Case, punctuation and "re-write" spellings don't matter.
- Only the text before the phrase is sent, as text and never audio. Bodies of three words or fewer are pasted as spoken.
- If the AI call fails, your text is pasted as dictated, without the phrase, and a card tells you why.
- You can change the phrase or switch AI rewrite off in **Settings → Cleanup & AI**.

## Configure

Everything is in the popup under **Settings**, and changes apply immediately:

| Page | Options |
|---|---|
| Preferences | Theme (light / dark / system), sounds, pause media, mute system audio while dictating, auto-paste, keep text on the clipboard, floating pill (auto-hide, position, app bubble), language, microphone, launch at login |
| Hotkeys | Dictation hotkey (modifier-only combos such as Ctrl + Win or Control + Command allowed), Tap or Push to talk, Start-menu suppression (Windows) |
| Speech-to-Text | **Bring your own key**: provider, model, API key, custom endpoint, streaming, test. **Use a local model**: download, use, test or delete any of the 15 local models |
| Cleanup & AI | AI rewrite and AI cleanup, each with its own model (and cleanup's editable prompt), the AI provider they share, on-device cleanup |
| Privacy & Data | History on/off and retention, keep failed audio for Retry, clear history |
| About | Version, data and log folders, reset app data |

Settings are saved to `config.json` in `%APPDATA%\OpenTalk` (Windows), `~/Library/Application Support/OpenTalk` (Mac)
or `~/.local/share/opentalk` (Linux).
Starting OpenTalk a second time opens the popup.

## Privacy

- **Audio:** OpenTalk records **only** between start and stop. With a local model it never leaves your computer.
  With a cloud provider it goes over HTTPS / WSS to the provider you picked, nowhere else. Audio is never written to disk. After a failed transcription it
  stays in memory for Retry until the next dictation or until you quit.
- **Text:** your transcribed text, never audio, goes to your AI model only when AI cleanup is on or when you say the
  rewrite phrase.
- **Keys:** API keys are encrypted in `secrets.json` in OpenTalk's data folder, with Windows DPAPI or with a key kept in
  the Mac's login keychain or your Linux desktop's keyring. On a Linux desktop without a keyring that key lies in a file
  beside them that only you can read. They are never logged.
- **History:** history is a local file (`history.jsonl`) that you can turn off, auto-prune or clear.
- **No telemetry:** there is no telemetry, no analytics and no account. Local model downloads come from the
  sherpa-onnx releases (GitHub), PyPI, npm and Hugging Face.
- **Screen:** OpenTalk never captures it. The pill is visible in screenshots and when you share your screen.

## Troubleshooting

On Windows:

- **Nothing is pasted into an app running as administrator.** Windows blocks this. OpenTalk tells you, and the text is
  left on the clipboard.
- **Terminals:** OpenTalk pastes with Ctrl + Shift + V where that is the convention.
- **The hotkey opens the Start menu.** Keep **Settings → Hotkeys → Start-menu suppression** on for Win combos.

On a Mac:

- **The hotkey does nothing, or the text is copied but not pasted.** The control permission is missing or belongs to an
  older version: see *After an update* under [Install on a Mac](#install-on-a-mac).
- **"OpenTalk is damaged and can't be opened".** The download is incomplete or was changed. Download it again.
- **Esc does not cancel while a password field has the keyboard.** macOS hides keys from other apps there (*secure
  keyboard entry*; Terminal can switch it on for good). Click the pill's ✕ instead.
- **A local server is not reached.** macOS 15 and later ask before an app may talk to other devices on your network.
  Check **System Settings → Privacy & Security → Local Network**.

On every system:

- **Logs:** they are in the folder shown on **Settings → About**. Set `OPENTALK_LOG=debug` for more detail.

## Build from source

You need [Blood](https://github.com/anomalyco/blood) 0.0.25 and Rust, which builds the bridge to Rune. On Linux:

```sh
tools/ci/install_blood.sh                # Blood into ~/.blood
sudo tools/linux/build_packages.sh       # compilers and libraries, on Debian, Ubuntu or a RHEL 9 container
tools/native/build.sh                    # the bridge, libsodium and the loopback library
tools/linux/package.sh dist              # the .tar.gz and the AppImage
tools/dev/check.sh                       # all checks and tests
```

See **[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)** for Windows and the Mac, signing, releases, the tests and the command-line
tools, and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for how the program is made.

## Contributing

Issues and pull requests are welcome. Before opening a PR, please:

- run `tools/dev/check.sh`;
- update the snapshots and reference pictures if the UI changes on purpose (see docs/DEVELOPMENT.md);
- never commit API keys. Live tests read them from the environment (`OPENTALK_SECRET_<PROVIDER>`), and `.env` is
  git-ignored.

To report a security issue privately, see [SECURITY.md](SECURITY.md).

## License

[MIT](LICENSE) © ErsatzHitman and the OpenTalk contributors.

OpenTalk re-implements behaviour and design from [OpenWhispr](https://github.com/OpenWhispr/openwhispr) (MIT,
© 2024 OpenWhispr Team). Its licence, and those of Blood, Rune and the libraries in the packages, are in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); `opentalk --licenses` prints them.
