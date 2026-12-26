//! Global hotkey via WH_KEYBOARD_LL on a dedicated thread. TASK win-input implements.
//! Port of OpenWhispr resources/windows-key-listener.c matching (modifier superset, any press
//! order, missed key-up self-heal, left/right Win) plus: ignore LLKHF_INJECTED, swallow Esc only
//! while `set_esc_capture(true)`, swallow the main key of a matched combo (down, repeats and
//! up) so it never reaches the focused app, Start-menu / menu-bar suppression (send mask key
//! VK 0xE8 down/up before a Win or Alt key-up passes through), and a capture mode (Settings >
//! Hotkeys): the hook records and swallows the next key combination instead of matching it.
//!
//! Layout: [`parse`]/[`label`] (accelerator text), [`Matcher`] (pure state machine, unit-tested
//! with an injected [`KeyState`]), and the thin Win32 shell (hook thread, `PostMessageW`, mask
//! injection). The hook callback only does O(1), allocation-free work: one `try_lock`, a few
//! `GetAsyncKeyState` reads and a `PostMessageW`.
//!
//! On macOS the shell is an event tap (`hotkey/mac.rs`) and the Win key is Command. Two things exist
//! only there: the Fn / Globe key as a hotkey, and [`HotkeyEvent::Interrupted`].
//!
//! Every event is posted with the time the hook saw it in `lParam` ([`encode_stamp`]), so the
//! latency figures count the time the message then waits in the daemon's queue ([`event_time`]).

use std::sync::Mutex;
use std::sync::atomic::{AtomicIsize, AtomicU32, Ordering};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HotkeyEvent {
    Down = 1,
    Up = 2,
    Escape = 3,
    /// Capture mode: the combination typed so far changed ([`capture_preview`]).
    CaptureUpdate = 4,
    /// Capture mode: all keys of a combination were released ([`capture_result`]).
    CaptureDone = 5,
    /// Capture mode: Esc alone, or the capture timed out; capture is over.
    CaptureCancel = 6,
    /// macOS only: another key went down right after a modifier-only (or Fn) hotkey, so the keys
    /// belong to somebody else's shortcut (Ctrl+Cmd+Q locks the screen).
    Interrupted = 7,
}

impl HotkeyEvent {
    pub fn from_wparam(w: usize) -> Option<Self> {
        match w {
            1 => Some(Self::Down),
            2 => Some(Self::Up),
            3 => Some(Self::Escape),
            4 => Some(Self::CaptureUpdate),
            5 => Some(Self::CaptureDone),
            6 => Some(Self::CaptureCancel),
            7 => Some(Self::Interrupted),
            _ => None,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct HotkeySpec {
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
    pub win: bool,
    /// Main virtual-key code; None = modifier-only combo (e.g. Control+Super).
    pub vk: Option<u32>,
}

impl HotkeySpec {
    const EMPTY: HotkeySpec = HotkeySpec { ctrl: false, alt: false, shift: false, win: false, vk: None };

    /// True when the spec requires nothing (it would match every key press).
    fn is_empty(&self) -> bool {
        !self.ctrl && !self.alt && !self.shift && !self.win && self.vk.is_none()
    }

    fn has_modifiers(&self) -> bool {
        self.ctrl || self.alt || self.shift || self.win
    }
}

// ---------------------------------------------------------------------------------------------
// Virtual-key codes (kept local so the parser and matcher are plain, platform-free code).
// ---------------------------------------------------------------------------------------------

const VK_BACK: u32 = 0x08;
const VK_TAB: u32 = 0x09;
const VK_RETURN: u32 = 0x0D;
const VK_SHIFT: u32 = 0x10;
const VK_CONTROL: u32 = 0x11;
const VK_MENU: u32 = 0x12;
const VK_PAUSE: u32 = 0x13;
const VK_CAPITAL: u32 = 0x14;
const VK_ESCAPE: u32 = 0x1B;
const VK_SPACE: u32 = 0x20;
const VK_PRIOR: u32 = 0x21;
const VK_NEXT: u32 = 0x22;
const VK_END: u32 = 0x23;
const VK_HOME: u32 = 0x24;
const VK_LEFT: u32 = 0x25;
const VK_UP: u32 = 0x26;
const VK_RIGHT: u32 = 0x27;
const VK_DOWN: u32 = 0x28;
const VK_SNAPSHOT: u32 = 0x2C;
const VK_INSERT: u32 = 0x2D;
const VK_DELETE: u32 = 0x2E;
const VK_LWIN: u32 = 0x5B;
const VK_RWIN: u32 = 0x5C;
const VK_APPS: u32 = 0x5D;
const VK_NUMPAD0: u32 = 0x60;
const VK_MULTIPLY: u32 = 0x6A;
const VK_ADD: u32 = 0x6B;
const VK_SUBTRACT: u32 = 0x6D;
const VK_DECIMAL: u32 = 0x6E;
const VK_DIVIDE: u32 = 0x6F;
const VK_F1: u32 = 0x70;
const VK_NUMLOCK: u32 = 0x90;
const VK_SCROLL: u32 = 0x91;
const VK_LSHIFT: u32 = 0xA0;
const VK_RSHIFT: u32 = 0xA1;
const VK_LCONTROL: u32 = 0xA2;
const VK_RCONTROL: u32 = 0xA3;
const VK_LMENU: u32 = 0xA4;
const VK_RMENU: u32 = 0xA5;
const VK_VOLUME_MUTE: u32 = 0xAD;
const VK_VOLUME_DOWN: u32 = 0xAE;
const VK_VOLUME_UP: u32 = 0xAF;
const VK_MEDIA_NEXT_TRACK: u32 = 0xB0;
const VK_MEDIA_PREV_TRACK: u32 = 0xB1;
const VK_MEDIA_STOP: u32 = 0xB2;
const VK_MEDIA_PLAY_PAUSE: u32 = 0xB3;
const VK_OEM_1: u32 = 0xBA;
const VK_OEM_PLUS: u32 = 0xBB;
const VK_OEM_COMMA: u32 = 0xBC;
const VK_OEM_MINUS: u32 = 0xBD;
const VK_OEM_PERIOD: u32 = 0xBE;
const VK_OEM_2: u32 = 0xBF;
const VK_OEM_3: u32 = 0xC0;
const VK_OEM_4: u32 = 0xDB;
const VK_OEM_5: u32 = 0xDC;
const VK_OEM_6: u32 = 0xDD;
const VK_OEM_7: u32 = 0xDE;
/// Unassigned VK used to cancel the Start menu (same one AutoHotkey's #MenuMaskKey defaults to).
#[cfg(windows)]
const VK_MASK: u32 = 0xE8;
/// The Fn / Globe key of a Mac keyboard: our own code, unassigned on Windows and never named there.
const VK_FN: u32 = 0x97;

fn is_fn_key(vk: u32) -> bool {
    cfg!(target_os = "macos") && vk == VK_FN
}

// ---------------------------------------------------------------------------------------------
// Accelerator parsing / labels
// ---------------------------------------------------------------------------------------------

/// Display names for keys that are not a single letter/digit/F-key (also the label vocabulary).
const KEY_LABELS: &[(u32, &str)] = &[
    (VK_BACK, "Backspace"),
    (VK_TAB, "Tab"),
    (VK_RETURN, "Enter"),
    (VK_PAUSE, "Pause"),
    (VK_CAPITAL, "CapsLock"),
    (VK_ESCAPE, "Esc"),
    (VK_SPACE, "Space"),
    (VK_PRIOR, "PageUp"),
    (VK_NEXT, "PageDown"),
    (VK_END, "End"),
    (VK_HOME, "Home"),
    (VK_LEFT, "Left"),
    (VK_UP, "Up"),
    (VK_RIGHT, "Right"),
    (VK_DOWN, "Down"),
    (VK_SNAPSHOT, "PrintScreen"),
    (VK_INSERT, "Insert"),
    (VK_DELETE, "Delete"),
    (VK_LWIN, "Left Win"),
    (VK_RWIN, "Right Win"),
    (VK_APPS, "Menu"),
    (VK_MULTIPLY, "Num *"),
    (VK_ADD, "Num +"),
    (VK_SUBTRACT, "Num -"),
    (VK_DECIMAL, "Num ."),
    (VK_DIVIDE, "Num /"),
    (VK_NUMLOCK, "NumLock"),
    (VK_SCROLL, "ScrollLock"),
    (VK_LSHIFT, "Left Shift"),
    (VK_RSHIFT, "Right Shift"),
    (VK_LCONTROL, "Left Ctrl"),
    (VK_RCONTROL, "Right Ctrl"),
    (VK_LMENU, "Left Alt"),
    (VK_RMENU, "Right Alt"),
    (VK_VOLUME_MUTE, "Volume Mute"),
    (VK_VOLUME_DOWN, "Volume Down"),
    (VK_VOLUME_UP, "Volume Up"),
    (VK_MEDIA_NEXT_TRACK, "Next Track"),
    (VK_MEDIA_PREV_TRACK, "Previous Track"),
    (VK_MEDIA_STOP, "Stop Media"),
    (VK_MEDIA_PLAY_PAUSE, "Play/Pause"),
    (VK_OEM_1, ";"),
    (VK_OEM_PLUS, "="),
    (VK_OEM_COMMA, ","),
    (VK_OEM_MINUS, "-"),
    (VK_OEM_PERIOD, "."),
    (VK_OEM_2, "/"),
    (VK_OEM_3, "`"),
    (VK_OEM_4, "["),
    (VK_OEM_5, "\\"),
    (VK_OEM_6, "]"),
    (VK_OEM_7, "'"),
];

/// What a Mac keyboard calls the keys it labels differently; looked up before [`KEY_LABELS`].
#[cfg(target_os = "macos")]
const MAC_KEY_LABELS: &[(u32, &str)] = &[
    (VK_BACK, "Delete"),
    (VK_DELETE, "Forward Delete"),
    (VK_RETURN, "Return"),
    (VK_INSERT, "Help"),
    (VK_NUMLOCK, "Clear"),
    (VK_LWIN, "Left Cmd"),
    (VK_RWIN, "Right Cmd"),
    (VK_LMENU, "Left Option"),
    (VK_RMENU, "Right Option"),
    (VK_FN, "Fn"),
];

/// Resolve a non-modifier-category key name (case-insensitive) to a virtual-key code.
fn key_by_name(name: &str) -> Option<u32> {
    let n = name.to_ascii_lowercase();
    let mut chars = n.chars();
    if let (Some(c), None) = (chars.next(), chars.next()) {
        return match c {
            'a'..='z' => Some(c.to_ascii_uppercase() as u32),
            '0'..='9' => Some(c as u32),
            '`' => Some(VK_OEM_3),
            '-' => Some(VK_OEM_MINUS),
            '=' | '+' => Some(VK_OEM_PLUS),
            '[' => Some(VK_OEM_4),
            ']' => Some(VK_OEM_6),
            '\\' => Some(VK_OEM_5),
            ';' => Some(VK_OEM_1),
            '\'' => Some(VK_OEM_7),
            ',' => Some(VK_OEM_COMMA),
            '.' => Some(VK_OEM_PERIOD),
            '/' => Some(VK_OEM_2),
            _ => None,
        };
    }
    // F1..F24
    if let Some(num) = n.strip_prefix('f')
        && let Ok(i) = num.parse::<u32>()
        && (1..=24).contains(&i)
        && !num.starts_with('0')
        && !num.starts_with('+')
    {
        return Some(VK_F1 + i - 1);
    }
    // Numpad digits: num0..num9 / numpad0..numpad9
    for prefix in ["numpad", "num"] {
        if let Some(d) = n.strip_prefix(prefix)
            && d.len() == 1
            && let Some(i) = d.chars().next().and_then(|c| c.to_digit(10))
        {
            return Some(VK_NUMPAD0 + i);
        }
    }
    // Direct VK code (OpenWhispr accepted hex); 0x01..0xFE.
    if let Some(hex) = n.strip_prefix("0x") {
        return match u32::from_str_radix(hex, 16) {
            Ok(v) if (1..=0xFE).contains(&v) => Some(v),
            _ => None,
        };
    }
    Some(match n.as_str() {
        "space" | "spacebar" => VK_SPACE,
        "tab" => VK_TAB,
        "esc" | "escape" => VK_ESCAPE,
        "enter" | "return" => VK_RETURN,
        "backspace" => VK_BACK,
        "delete" | "del" => VK_DELETE,
        "insert" | "ins" => VK_INSERT,
        "home" => VK_HOME,
        "end" => VK_END,
        "pageup" | "pgup" | "prior" => VK_PRIOR,
        "pagedown" | "pgdn" | "pgdown" | "next" => VK_NEXT,
        "up" | "uparrow" => VK_UP,
        "down" | "downarrow" => VK_DOWN,
        "left" | "leftarrow" => VK_LEFT,
        "right" | "rightarrow" => VK_RIGHT,
        "capslock" => VK_CAPITAL,
        "numlock" => VK_NUMLOCK,
        "scrolllock" => VK_SCROLL,
        "pause" => VK_PAUSE,
        "printscreen" | "prtsc" | "snapshot" => VK_SNAPSHOT,
        "menu" | "apps" => VK_APPS,
        "numdec" | "numdecimal" => VK_DECIMAL,
        "numadd" | "numplus" => VK_ADD,
        "numsub" | "numminus" | "numsubtract" => VK_SUBTRACT,
        "nummult" | "nummultiply" => VK_MULTIPLY,
        "numdiv" | "numdivide" => VK_DIVIDE,
        "mediaplaypause" | "mediaplay" => VK_MEDIA_PLAY_PAUSE,
        "medianexttrack" | "medianext" => VK_MEDIA_NEXT_TRACK,
        "mediaprevioustrack" | "mediaprev" => VK_MEDIA_PREV_TRACK,
        "mediastop" => VK_MEDIA_STOP,
        "volumeup" => VK_VOLUME_UP,
        "volumedown" => VK_VOLUME_DOWN,
        "volumemute" => VK_VOLUME_MUTE,
        "backquote" | "backtick" | "grave" | "tilde" => VK_OEM_3,
        "minus" => VK_OEM_MINUS,
        "equal" | "equals" | "plus" => VK_OEM_PLUS,
        "leftbracket" | "lbracket" | "openbracket" => VK_OEM_4,
        "rightbracket" | "rbracket" | "closebracket" => VK_OEM_6,
        "backslash" => VK_OEM_5,
        "semicolon" => VK_OEM_1,
        "quote" | "apostrophe" => VK_OEM_7,
        "comma" => VK_OEM_COMMA,
        "period" | "dot" => VK_OEM_PERIOD,
        "slash" => VK_OEM_2,
        "fn" | "globe" if cfg!(target_os = "macos") => VK_FN,
        // Side-specific modifiers used as the main key.
        "rightalt" | "rightoption" | "ralt" => VK_RMENU,
        "leftalt" | "leftoption" | "lalt" => VK_LMENU,
        "rightcontrol" | "rightctrl" | "rctrl" => VK_RCONTROL,
        "leftcontrol" | "leftctrl" | "lctrl" => VK_LCONTROL,
        "rightshift" | "rshift" => VK_RSHIFT,
        "leftshift" | "lshift" => VK_LSHIFT,
        "rightsuper" | "rightwin" | "rightmeta" | "rightcommand" | "rightcmd" | "rwin" => VK_RWIN,
        "leftsuper" | "leftwin" | "leftmeta" | "leftcommand" | "leftcmd" | "lwin" => VK_LWIN,
        _ => return None,
    })
}

enum Modifier {
    Ctrl,
    Alt,
    Shift,
    Win,
}

fn modifier_by_name(name: &str) -> Option<Modifier> {
    Some(match name.to_ascii_lowercase().as_str() {
        "commandorcontrol" | "cmdorctrl" | "control" | "ctrl" => Modifier::Ctrl,
        "alt" | "option" => Modifier::Alt,
        "shift" => Modifier::Shift,
        "super" | "meta" | "win" | "windows" | "command" | "cmd" => Modifier::Win,
        _ => return None,
    })
}

/// Parse an Electron-style accelerator ("Control+Super", "CommandOrControl+Shift+Space", "F8",
/// "RightAlt", ...). Unknown keys are an error (unlike OpenWhispr's silent atoi fallback).
pub fn parse(spec: &str) -> Result<HotkeySpec, String> {
    let s = spec.trim();
    if s.is_empty() {
        return Err("empty hotkey".into());
    }
    // A trailing "+" key ("Ctrl++") would otherwise read as an empty token.
    let (head, plus_main) = if s == "+" {
        ("", true)
    } else if let Some(h) = s.strip_suffix("++") {
        (h, true)
    } else {
        (s, false)
    };

    let mut out = HotkeySpec::default();
    let mut main = if plus_main { Some(VK_OEM_PLUS) } else { None };
    if !head.is_empty() {
        for tok in head.split('+') {
            let t = tok.trim();
            if t.is_empty() {
                return Err(format!("empty key in hotkey '{s}'"));
            }
            match modifier_by_name(t) {
                Some(Modifier::Ctrl) => out.ctrl = true,
                Some(Modifier::Alt) => out.alt = true,
                Some(Modifier::Shift) => out.shift = true,
                Some(Modifier::Win) => out.win = true,
                None => {
                    let vk = key_by_name(t).ok_or_else(|| format!("unknown key '{t}' in hotkey '{s}'"))?;
                    if main.replace(vk).is_some() {
                        return Err(format!("hotkey '{s}' has more than one non-modifier key"));
                    }
                }
            }
        }
    }
    out.vk = main;
    Ok(out)
}

/// Display name of one virtual key.
fn vk_name(vk: u32) -> String {
    #[cfg(target_os = "macos")]
    if let Some((_, n)) = MAC_KEY_LABELS.iter().find(|(k, _)| *k == vk) {
        return (*n).to_string();
    }
    if let Some((_, n)) = KEY_LABELS.iter().find(|(k, _)| *k == vk) {
        return (*n).to_string();
    }
    match vk {
        0x30..=0x39 | 0x41..=0x5A => char::from_u32(vk).map(String::from).unwrap_or_default(),
        0x60..=0x69 => format!("Num {}", vk - VK_NUMPAD0),
        0x70..=0x87 => format!("F{}", vk - VK_F1 + 1),
        _ => format!("0x{vk:02X}"),
    }
}

/// Names of the Alt and Win modifiers on this system.
const ALT_LABEL: &str = if cfg!(target_os = "macos") { "Option" } else { "Alt" };
const WIN_LABEL: &str = if cfg!(target_os = "macos") { "Cmd" } else { "Win" };

/// Human label, e.g. "Ctrl + Win" ("Ctrl + Cmd" on a Mac), "Ctrl + Shift + Space".
pub fn label(spec: &str) -> String {
    let Ok(p) = parse(spec) else {
        return spec.trim().to_string();
    };
    let mut parts: Vec<String> = Vec::with_capacity(5);
    if p.ctrl {
        parts.push("Ctrl".into());
    }
    if p.alt {
        parts.push(ALT_LABEL.into());
    }
    if p.shift {
        parts.push("Shift".into());
    }
    if p.win {
        parts.push(WIN_LABEL.into());
    }
    if let Some(vk) = p.vk {
        parts.push(vk_name(vk));
    }
    parts.join(" + ")
}

// ---------------------------------------------------------------------------------------------
// Pure matcher
// ---------------------------------------------------------------------------------------------

/// Physical key state oracle (`GetAsyncKeyState` in production, a fake in tests).
pub trait KeyState {
    fn is_down(&self, vk: u32) -> bool;
}

/// The OS's own [`KeyState`] (`GetAsyncKeyState` on Windows, the HID event state on macOS).
pub struct SysKeys;

impl KeyState for SysKeys {
    fn is_down(&self, vk: u32) -> bool {
        sys::key_is_down(vk)
    }
}

const M_LCTRL: u8 = 1;
const M_RCTRL: u8 = 2;
const M_LALT: u8 = 4;
const M_RALT: u8 = 8;
const M_LSHIFT: u8 = 16;
const M_RSHIFT: u8 = 32;
const M_LWIN: u8 = 64;
const M_RWIN: u8 = 128;
const CTRL_MASK: u8 = M_LCTRL | M_RCTRL;
const ALT_MASK: u8 = M_LALT | M_RALT;
const SHIFT_MASK: u8 = M_LSHIFT | M_RSHIFT;
const WIN_MASK: u8 = M_LWIN | M_RWIN;

/// (bit, side-specific VK) pairs used to resync the modifier bitmask from the OS.
const MOD_KEYS: [(u8, u32); 8] = [
    (M_LCTRL, VK_LCONTROL),
    (M_RCTRL, VK_RCONTROL),
    (M_LALT, VK_LMENU),
    (M_RALT, VK_RMENU),
    (M_LSHIFT, VK_LSHIFT),
    (M_RSHIFT, VK_RSHIFT),
    (M_LWIN, VK_LWIN),
    (M_RWIN, VK_RWIN),
];

/// Modifier bit of a hook VK (generic VK_CONTROL/MENU/SHIFT count as the left key), else 0.
fn mod_bit(vk: u32) -> u8 {
    match vk {
        VK_CONTROL | VK_LCONTROL => M_LCTRL,
        VK_RCONTROL => M_RCTRL,
        VK_MENU | VK_LMENU => M_LALT,
        VK_RMENU => M_RALT,
        VK_SHIFT | VK_LSHIFT => M_LSHIFT,
        VK_RSHIFT => M_RSHIFT,
        VK_LWIN => M_LWIN,
        VK_RWIN => M_RWIN,
        _ => 0,
    }
}

/// What the hook must do for one key event. Fixed-size so the hook never allocates.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Outcome {
    events: [Option<HotkeyEvent>; 2],
    n: u8,
    /// Eat the key event (Esc while capture is on; the main key of a matched combo).
    pub swallow: bool,
    /// Inject the mask key before this Win or Alt key-up is passed on (cancels the Start menu /
    /// the menu-bar activation a lone release would trigger).
    pub mask: bool,
}

impl Outcome {
    fn push(&mut self, ev: HotkeyEvent) {
        if let Some(slot) = self.events.get_mut(self.n as usize) {
            *slot = Some(ev);
            self.n += 1;
        }
    }

    pub fn events(&self) -> impl Iterator<Item = HotkeyEvent> + '_ {
        self.events.iter().flatten().copied()
    }
}

// ---------------------------------------------------------------------------------------------
// Capture mode (Settings > Hotkeys)
// ---------------------------------------------------------------------------------------------

/// How long a capture may stay on without being ended (the popup ends it on close).
pub const CAPTURE_LIMIT_MS: f64 = 2.0 * 60.0 * 1000.0;

/// Set of virtual keys 0..=255 (fixed size, so the hook never allocates).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct KeySet([u64; 4]);

impl KeySet {
    const fn new() -> KeySet {
        KeySet([0; 4])
    }

    fn insert(&mut self, vk: u32) {
        if vk < 256 {
            self.0[(vk >> 6) as usize] |= 1 << (vk & 63);
        }
    }

    /// Remove `vk`; true when it was in the set.
    fn remove(&mut self, vk: u32) -> bool {
        if vk >= 256 {
            return false;
        }
        let (w, b) = ((vk >> 6) as usize, 1u64 << (vk & 63));
        let was = self.0[w] & b != 0;
        self.0[w] &= !b;
        was
    }

    fn contains(&self, vk: u32) -> bool {
        vk < 256 && self.0[(vk >> 6) as usize] & (1 << (vk & 63)) != 0
    }

    fn is_empty(&self) -> bool {
        self.0 == [0; 4]
    }

    fn clear(&mut self) {
        self.0 = [0; 4];
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
enum Mod {
    Ctrl,
    Alt,
    Shift,
    Super,
}

fn modifier_of(vk: u32) -> Option<Mod> {
    match vk {
        VK_CONTROL | VK_LCONTROL | VK_RCONTROL => Some(Mod::Ctrl),
        VK_MENU | VK_LMENU | VK_RMENU => Some(Mod::Alt),
        VK_SHIFT | VK_LSHIFT | VK_RSHIFT => Some(Mod::Shift),
        VK_LWIN | VK_RWIN => Some(Mod::Super),
        _ => None,
    }
}

/// Left/right variants of one modifier collapse to the same code.
fn norm_vk(vk: u32) -> u32 {
    match modifier_of(vk) {
        Some(Mod::Ctrl) => VK_CONTROL,
        Some(Mod::Alt) => VK_MENU,
        Some(Mod::Shift) => VK_SHIFT,
        Some(Mod::Super) => VK_LWIN,
        None => vk,
    }
}

/// Electron accelerator name of a non-modifier key (what the capture writes and [`parse`] reads);
/// `None` for keys that cannot be named.
pub fn key_name(vk: u32) -> Option<String> {
    Some(match vk {
        0x30..=0x39 | 0x41..=0x5A => char::from_u32(vk)?.to_string(),
        0x70..=0x87 => format!("F{}", vk - 0x6F),
        0x60..=0x69 => format!("num{}", vk - 0x60),
        VK_MULTIPLY => "nummult".into(),
        VK_ADD => "numadd".into(),
        VK_SUBTRACT => "numsub".into(),
        VK_DECIMAL => "numdec".into(),
        VK_DIVIDE => "numdiv".into(),
        VK_SPACE => "Space".into(),
        VK_RETURN => "Enter".into(),
        VK_TAB => "Tab".into(),
        VK_BACK => "Backspace".into(),
        VK_ESCAPE => "Escape".into(),
        VK_CAPITAL => "Capslock".into(),
        VK_PAUSE => "Pause".into(),
        VK_PRIOR => "PageUp".into(),
        VK_NEXT => "PageDown".into(),
        VK_END => "End".into(),
        VK_HOME => "Home".into(),
        VK_LEFT => "Left".into(),
        VK_UP => "Up".into(),
        VK_RIGHT => "Right".into(),
        VK_DOWN => "Down".into(),
        VK_SNAPSHOT => "PrintScreen".into(),
        VK_INSERT => "Insert".into(),
        VK_DELETE => "Delete".into(),
        VK_NUMLOCK => "Numlock".into(),
        VK_SCROLL => "Scrolllock".into(),
        VK_OEM_1 => ";".into(),
        VK_OEM_PLUS => "=".into(),
        VK_OEM_COMMA => ",".into(),
        VK_OEM_MINUS => "-".into(),
        VK_OEM_PERIOD => ".".into(),
        VK_OEM_2 => "/".into(),
        VK_OEM_3 => "`".into(),
        VK_OEM_4 => "[".into(),
        VK_OEM_5 => "\\".into(),
        VK_OEM_6 => "]".into(),
        VK_OEM_7 => "'".into(),
        _ if is_fn_key(vk) => "Fn".into(),
        _ => return None,
    })
}

/// `key_name(vk).is_some()` without building the name: the hook decides with this, so it never
/// allocates.
fn is_nameable(vk: u32) -> bool {
    matches!(
        vk,
        0x30..=0x39
            | 0x41..=0x5A
            | 0x70..=0x87
            | 0x60..=0x69
            | VK_MULTIPLY
            | VK_ADD
            | VK_SUBTRACT
            | VK_DECIMAL
            | VK_DIVIDE
            | VK_SPACE
            | VK_RETURN
            | VK_TAB
            | VK_BACK
            | VK_ESCAPE
            | VK_CAPITAL
            | VK_PAUSE
            | VK_PRIOR
            | VK_NEXT
            | VK_END
            | VK_HOME
            | VK_LEFT
            | VK_UP
            | VK_RIGHT
            | VK_DOWN
            | VK_SNAPSHOT
            | VK_INSERT
            | VK_DELETE
            | VK_NUMLOCK
            | VK_SCROLL
            | VK_OEM_1
            | VK_OEM_PLUS
            | VK_OEM_COMMA
            | VK_OEM_MINUS
            | VK_OEM_PERIOD
            | VK_OEM_2
            | VK_OEM_3
            | VK_OEM_4
            | VK_OEM_5
            | VK_OEM_6
            | VK_OEM_7
    ) || is_fn_key(vk)
}

/// Why an accelerator cannot be used as the dictation hotkey (`None` = fine).
pub fn validate(accel: &str) -> Option<&'static str> {
    let parts: Vec<&str> = accel.split('+').collect();
    #[cfg(target_os = "macos")]
    if parts.contains(&"Capslock") {
        return Some("Caps Lock only switches on and off on a Mac, so it cannot be held. Choose another key.");
    }
    if parts.len() >= 2 {
        return None;
    }
    let k = parts.first().copied().unwrap_or("");
    let is_f = k.len() >= 2 && k.starts_with('F') && k[1..].chars().all(|c| c.is_ascii_digit());
    if is_f || (cfg!(target_os = "macos") && k == "Fn") {
        None
    } else if matches!(k, "Control" | "Alt" | "Shift" | "Super") {
        Some("A single modifier would trigger constantly. Combine it with another key.")
    } else if cfg!(target_os = "macos") {
        Some("Add a modifier (Ctrl, Option, Shift or Cmd) so normal typing is not captured.")
    } else {
        Some("Add a modifier (Ctrl, Alt, Shift or Win) so normal typing is not captured.")
    }
}

/// Outcome of a finished capture.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Captured {
    /// A finished combination (accelerator string, unvalidated).
    Combo(String),
    /// Esc alone (or a timeout): abandon the capture.
    Cancelled,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CapDone {
    Open,
    Cancelled,
    Combo,
}

/// Recorder of one hotkey capture; the port of the old Settings process's capture state machine
/// onto fixed-size state, so the hook callback stays allocation-free.
#[derive(Clone, Copy, Debug)]
struct Capture {
    active: bool,
    /// Keys whose press was swallowed and whose release has not come yet (normalised).
    held: KeySet,
    /// Every key seen since the capture began (or was re-armed).
    seen: KeySet,
    /// The most recent non-modifier key (0 = none).
    last_main: u8,
    done: CapDone,
    /// `now_ms()` after which the capture ends by itself (0 = none).
    deadline_ms: f64,
}

impl Capture {
    const fn new() -> Capture {
        Capture { active: false, held: KeySet::new(), seen: KeySet::new(), last_main: 0, done: CapDone::Open, deadline_ms: 0.0 }
    }

    fn start(&mut self, deadline_ms: f64) {
        *self = Capture::new();
        self.active = true;
        self.deadline_ms = deadline_ms;
    }

    fn rearm(&mut self) {
        // Keys of the rejected gesture may still be down: their releases stay swallowed (`held`).
        self.seen.clear();
        self.last_main = 0;
        self.done = CapDone::Open;
    }

    /// A key-up after capture ended: swallow it if its press was swallowed.
    fn release_residue(&mut self, vk: u32) -> bool {
        !self.held.is_empty() && self.held.remove(norm_vk(vk))
    }

    /// Feed one key event. Returns (swallow, event to post).
    fn feed(&mut self, vk: u32, down: bool) -> (bool, Option<HotkeyEvent>) {
        let vk = norm_vk(vk);
        if self.done != CapDone::Open {
            // Result already decided: keep swallowing the keys of this gesture until released.
            if down {
                self.held.insert(vk);
                return (true, None);
            }
            return (self.held.remove(vk), None);
        }
        if down {
            if vk == VK_ESCAPE && self.held.is_empty() && self.seen.is_empty() {
                self.done = CapDone::Cancelled;
                self.held.insert(vk);
                return (true, Some(HotkeyEvent::CaptureCancel));
            }
            self.held.insert(vk);
            let new_key = !self.seen.contains(vk);
            self.seen.insert(vk);
            let mut changed = new_key;
            if modifier_of(vk).is_none() && self.last_main != vk as u8 {
                self.last_main = vk as u8;
                changed = true;
            }
            // Auto-repeat of a held key changes nothing: no event.
            (true, changed.then_some(HotkeyEvent::CaptureUpdate))
        } else {
            // Only swallow releases of keys whose press was swallowed (else the OS sees a stuck key).
            let known = self.held.remove(vk);
            let mut ev = None;
            if known && self.held.is_empty() && self.done == CapDone::Open {
                if self.usable() {
                    self.done = CapDone::Combo;
                    ev = Some(HotkeyEvent::CaptureDone);
                } else {
                    self.seen.clear();
                    self.last_main = 0;
                }
            }
            (known, ev)
        }
    }

    /// Does the recording hold a combination worth reporting? (`accelerator().is_some()` without
    /// allocating: this runs inside the hook.)
    fn usable(&self) -> bool {
        let any_mod = [VK_CONTROL, VK_MENU, VK_SHIFT, VK_LWIN].iter().any(|&m| self.seen.contains(m));
        if self.last_main != 0 { is_nameable(self.last_main as u32) } else { any_mod }
    }

    /// The accelerator of the keys seen so far.
    fn accelerator(&self) -> Option<String> {
        let mut parts: Vec<&str> = Vec::with_capacity(5);
        let mut mods: Vec<Mod> = Vec::with_capacity(4);
        for vk in [VK_CONTROL, VK_MENU, VK_SHIFT, VK_LWIN] {
            if self.seen.contains(vk)
                && let Some(m) = modifier_of(vk)
            {
                mods.push(m);
            }
        }
        mods.sort();
        for m in mods {
            parts.push(match m {
                Mod::Ctrl => "Control",
                Mod::Alt => "Alt",
                Mod::Shift => "Shift",
                Mod::Super => "Super",
            });
        }
        let mut out = parts.join("+");
        if self.last_main != 0 {
            let name = key_name(self.last_main as u32)?;
            if !out.is_empty() {
                out.push('+');
            }
            out.push_str(&name);
        }
        if out.is_empty() { None } else { Some(out) }
    }

    fn result(&self) -> Option<Captured> {
        match self.done {
            CapDone::Open => None,
            CapDone::Cancelled => Some(Captured::Cancelled),
            CapDone::Combo => self.accelerator().map(Captured::Combo),
        }
    }
}

/// A key joining a modifier-only hotkey later than this after its press is a slip while talking, not
/// a shortcut.
const INTERRUPT_MS: f64 = 1000.0;

pub struct Matcher<K: KeyState = SysKeys> {
    keys: K,
    spec: HotkeySpec,
    /// Left/right modifier bitmask (`M_*`).
    mods: u8,
    /// A press is in flight (Down emitted, Up not yet).
    active: bool,
    suspended: bool,
    esc_capture: bool,
    /// Send the Start-menu mask for Win-containing combos.
    mask_enabled: bool,
    allow_injected: bool,
    /// The combo fired while a Win key was held; the Win key-up needs the mask.
    win_used: bool,
    /// The main key was swallowed while an Alt key was held; the Alt key-up needs the mask or
    /// Windows activates the menu bar (Alt then nothing else seen).
    alt_used: bool,
    /// The main key-down of the current press was swallowed, so its repeats and key-up must be
    /// too (even when a modifier already ended the press).
    main_swallowed: bool,
    /// The Esc key-down was swallowed, so its key-up (and repeats) must be too.
    esc_swallowed: bool,
    /// VK of the most recent non-modifier key-down (0 = none); modifiers count only when they
    /// are the main key. Windows auto-repeats only the last key pressed, so a main-key down after
    /// a different key-down cannot be a repeat. Modifiers are left out because AltGr repeats as
    /// alternating LCtrl/RAlt downs.
    last_down: u32,
    /// Hotkey capture mode (Settings > Hotkeys): the keys are recorded and swallowed instead of
    /// matched against `spec`.
    cap: Capture,
    /// Report [`HotkeyEvent::Interrupted`] (macOS, where Ctrl+Cmd starts many system shortcuts).
    interrupts: bool,
    /// `now_ms()` up to which another key interrupts the current press (0 = no longer).
    interrupt_until: f64,
}

impl<K: KeyState> Matcher<K> {
    pub const fn with_keys(keys: K, spec: HotkeySpec) -> Self {
        Self {
            keys,
            spec,
            mods: 0,
            active: false,
            suspended: false,
            esc_capture: false,
            mask_enabled: true,
            allow_injected: false,
            win_used: false,
            alt_used: false,
            main_swallowed: false,
            esc_swallowed: false,
            last_down: 0,
            cap: Capture::new(),
            interrupts: false,
            interrupt_until: 0.0,
        }
    }

    #[cfg(test)]
    pub fn is_active(&self) -> bool {
        self.active
    }

    /// Replace the combo. Returns `Up` when a press was in flight (the caller posts it).
    pub fn set_spec(&mut self, spec: HotkeySpec) -> Option<HotkeyEvent> {
        self.spec = spec;
        self.reset()
    }

    /// While suspended every key passes through untouched. Returns `Up` if a press was cut short.
    /// (Hotkey capture used to suspend the matcher from outside; now it is a mode of its own.)
    #[cfg(test)]
    pub fn set_suspended(&mut self, on: bool) -> Option<HotkeyEvent> {
        self.suspended = on;
        self.reset()
    }

    pub fn set_esc_capture(&mut self, on: bool) {
        self.esc_capture = on;
    }

    pub fn set_start_menu_mask(&mut self, on: bool) {
        self.mask_enabled = on;
    }

    pub fn set_allow_injected(&mut self, on: bool) {
        self.allow_injected = on;
    }

    #[cfg(any(test, target_os = "macos"))]
    pub fn set_interrupts(&mut self, on: bool) {
        self.interrupts = on;
    }

    /// Does the Fn key belong to us right now, whatever else is held? Its Globe action (a separate
    /// key event) must then not reach macOS.
    #[cfg(target_os = "macos")]
    pub fn claims_fn(&self, injected: bool) -> bool {
        let fn_alone = self.spec.vk == Some(VK_FN) && !self.spec.has_modifiers();
        (self.cap.active || fn_alone) && (self.allow_injected || !injected)
    }

    /// A press begins: tell the daemon.
    fn press(&mut self, out: &mut Outcome) {
        self.active = true;
        if self.interrupts && self.spec.vk.is_none_or(is_fn_key) {
            self.interrupt_until = crate::core::timing::now_ms() + INTERRUPT_MS;
        }
        out.push(HotkeyEvent::Down);
    }

    /// Start capture mode: from now on keys are recorded (and swallowed) instead of matched.
    /// `limit_ms` is the longest it may stay on (a safety net: a capture nobody ends must not
    /// eat the keyboard for good). Returns `Up` when a press was in flight.
    pub fn begin_capture(&mut self, limit_ms: f64) -> Option<HotkeyEvent> {
        let cut = self.reset();
        self.cap.start(crate::core::timing::now_ms() + limit_ms);
        cut
    }

    /// Leave capture mode. Keys still held keep being swallowed until released.
    pub fn end_capture(&mut self) -> Option<HotkeyEvent> {
        self.cap.active = false;
        self.cap.deadline_ms = 0.0;
        self.reset()
    }

    #[cfg(test)]
    pub fn capture_active(&self) -> bool {
        self.cap.active
    }

    /// The accelerator typed so far ("" when nothing usable yet).
    pub fn capture_preview(&self) -> String {
        self.cap.accelerator().unwrap_or_default()
    }

    /// The finished capture, once all keys were released (or Esc alone was pressed).
    pub fn capture_result(&self) -> Option<Captured> {
        self.cap.result()
    }

    /// Record again after a rejected combination (capture stays on).
    pub fn capture_rearm(&mut self) {
        self.cap.rearm();
    }

    fn step_capture(&mut self, vk: u32, down: bool, injected: bool) -> Outcome {
        let mut out = Outcome::default();
        if injected && !self.allow_injected {
            return out;
        }
        if self.cap.deadline_ms > 0.0 && crate::core::timing::now_ms() > self.cap.deadline_ms {
            // Nobody ended the capture in time: stop eating keys and tell the popup.
            self.cap.active = false;
            self.cap.deadline_ms = 0.0;
            self.cap.held = KeySet::new();
            out.push(HotkeyEvent::CaptureCancel);
            return out;
        }
        let (swallow, ev) = self.cap.feed(vk, down);
        out.swallow = swallow;
        if let Some(ev) = ev {
            out.push(ev);
        }
        out
    }

    /// Drop transient state and re-read the modifiers from the OS. Returns `Up` when a press was
    /// in flight (the caller posts it).
    pub fn reset(&mut self) -> Option<HotkeyEvent> {
        let was_active = std::mem::take(&mut self.active);
        self.interrupt_until = 0.0;
        self.win_used = false;
        self.alt_used = false;
        self.main_swallowed = false;
        self.esc_swallowed = false;
        self.last_down = 0;
        self.mods = 0;
        self.sync_mods(0);
        was_active.then_some(HotkeyEvent::Up)
    }

    /// Convenience wrapper over [`Self::step`]: `(events, swallow)`.
    #[cfg(test)]
    pub fn on_key(&mut self, vk: u32, down: bool, injected: bool) -> (Vec<HotkeyEvent>, bool) {
        let o = self.step(vk, down, injected);
        (o.events().collect(), o.swallow)
    }

    /// Re-read modifier state from the OS for every modifier except the one in the current hook
    /// event (`GetAsyncKeyState` is unreliable for that one). Heals missed key-ups (Win+L etc).
    fn sync_mods(&mut self, current_vk: u32) {
        let skip = mod_bit(current_vk);
        for (bit, vk) in MOD_KEYS {
            if bit == skip {
                continue;
            }
            if self.keys.is_down(vk) {
                self.mods |= bit;
            } else {
                self.mods &= !bit;
            }
        }
    }

    fn required_ok(&self) -> bool {
        let s = &self.spec;
        (!s.ctrl || self.mods & CTRL_MASK != 0)
            && (!s.alt || self.mods & ALT_MASK != 0)
            && (!s.shift || self.mods & SHIFT_MASK != 0)
            && (!s.win || self.mods & WIN_MASK != 0)
    }

    /// Does the combo involve a Win key (so releasing it would open the Start menu)?
    fn combo_has_win(&self) -> bool {
        self.spec.win || matches!(self.spec.vk, Some(VK_LWIN | VK_RWIN))
    }

    /// `vk` went down and is not auto-repeating, which macOS can tell. If an earlier press of it is
    /// still remembered, its key-up was missed (the tap was off): end that press, so that this one
    /// counts. Call before [`step`](Self::step).
    #[cfg(any(test, target_os = "macos"))]
    pub fn new_press(&mut self, vk: u32) -> Outcome {
        let mut out = Outcome::default();
        if self.spec.vk == Some(vk) && !self.cap.active {
            self.main_swallowed = false;
            if std::mem::take(&mut self.active) {
                out.push(HotkeyEvent::Up);
            }
        }
        out
    }

    /// Process one key event. O(1), allocation-free.
    pub fn step(&mut self, vk: u32, down: bool, injected: bool) -> Outcome {
        let mut out = Outcome::default();
        if self.cap.active {
            return self.step_capture(vk, down, injected);
        }
        // The key-up of a key whose press capture mode swallowed is eaten too, or the OS would see
        // a release it never saw the press of (a lone Win key-up can open the Start menu).
        if !down && self.cap.release_residue(vk) {
            out.swallow = true;
            return out;
        }
        if self.suspended || (injected && !self.allow_injected) {
            return out;
        }
        let prev_down = self.last_down;
        // Fn, like a modifier, is held together with other keys (the F-keys of a Mac need it).
        let real_key_down = down && mod_bit(vk) == 0 && !is_fn_key(vk);
        if real_key_down || (down && self.spec.vk == Some(vk)) {
            self.last_down = vk;
        }

        // Esc: the key-up of a swallowed Esc is always eaten, even if capture turned off since.
        if vk == VK_ESCAPE && self.spec.vk != Some(VK_ESCAPE) {
            if down && self.esc_capture {
                if !self.esc_swallowed {
                    self.esc_swallowed = true;
                    out.push(HotkeyEvent::Escape);
                }
                out.swallow = true;
                return out;
            }
            if !down && self.esc_swallowed {
                self.esc_swallowed = false;
                out.swallow = true;
                return out;
            }
        }

        let bit = mod_bit(vk);
        if bit != 0 {
            if down {
                self.mods |= bit;
            } else {
                self.mods &= !bit;
            }
        }
        if bit != 0 || self.active || self.spec.has_modifiers() {
            self.sync_mods(vk);
        }

        if !self.spec.is_empty() {
            // A required modifier was released (or its key-up was missed): the press is over.
            if self.active && !self.required_ok() {
                self.active = false;
                out.push(HotkeyEvent::Up);
            }
            // Self-heal a missed main-key key-up (not valid for the key in this very event). A
            // swallowed key never reaches the OS key state, so `is_down` would always say "up";
            // then only another real key going down proves the main key-up was missed.
            if self.active
                && let Some(t) = self.spec.vk
                && vk != t
                // (Fn is the exception: every Mac key event says whether it is held.)
                && if self.main_swallowed && !is_fn_key(t) { real_key_down } else { !self.keys.is_down(t) }
            {
                self.active = false;
                out.push(HotkeyEvent::Up);
            }
            if self.active && self.interrupt_until > 0.0 && real_key_down && self.spec.vk != Some(vk) {
                if crate::core::timing::now_ms() < self.interrupt_until {
                    out.push(HotkeyEvent::Interrupted);
                }
                self.interrupt_until = 0.0;
            }

            match self.spec.vk {
                None => {
                    // Modifier-only: any key-down while all required modifiers are held. (On macOS
                    // only a modifier's own: another key would mean a shortcut, see `interrupts`.)
                    if down && !self.active && (bit != 0 || !self.interrupts) && self.required_ok() {
                        self.press(&mut out);
                    }
                }
                Some(t) if vk == t => {
                    // A modifier as main key (RightAlt, RightWin...) must reach the OS or the
                    // modifier state of every other app desyncs, so only real keys are eaten.
                    let eatable = mod_bit(t) == 0;
                    if down {
                        // A swallowed key that another key went down after lost its key-up
                        // (Win+L secure desktop): this down is a new press, not a repeat.
                        if self.main_swallowed && prev_down != t {
                            self.main_swallowed = false;
                        }
                        let repeat_of_swallowed = self.main_swallowed;
                        // Active and the last key down: auto-repeat, ignored. Active after some
                        // other key went down: the key-up was missed (e.g. released on the Win+L
                        // secure desktop), so this is a new press.
                        if self.active && prev_down != t {
                            self.active = false;
                            out.push(HotkeyEvent::Up);
                        }
                        if !self.active && self.required_ok() {
                            self.press(&mut out);
                        }
                        // Matched (down or repeat), or repeating a down already eaten.
                        if eatable && (self.active || repeat_of_swallowed) {
                            out.swallow = true;
                            self.main_swallowed = true;
                        }
                    } else {
                        if self.active {
                            self.active = false;
                            out.push(HotkeyEvent::Up);
                        }
                        if self.main_swallowed {
                            self.main_swallowed = false;
                            out.swallow = true;
                        }
                    }
                }
                Some(_) => {}
            }

            if self.active && self.combo_has_win() && self.mods & WIN_MASK != 0 {
                self.win_used = true;
            }
            // Swallowing the main key hides it from the OS, so a held Win/Alt (even one pressed
            // while the swallowed key is held) would look like a lone tap on release.
            if out.swallow || self.main_swallowed {
                if self.mods & WIN_MASK != 0 {
                    self.win_used = true;
                }
                if self.mods & ALT_MASK != 0 {
                    self.alt_used = true;
                }
            }
        }

        // A Win (or Alt) key goes up after a combo fired: cancel the Start menu (menu bar).
        // The Alt mask is not optional: it undoes a side effect of swallowing the main key, so
        // `suppress_start_menu = false` (which only governs the Win key) does not turn it off.
        if !down
            && ((self.mask_enabled && bit & WIN_MASK != 0 && self.win_used) || (bit & ALT_MASK != 0 && self.alt_used))
        {
            out.mask = true;
        }
        if self.mods & WIN_MASK == 0 {
            self.win_used = false;
        }
        if self.mods & ALT_MASK == 0 {
            self.alt_used = false;
        }
        out
    }
}

// ---------------------------------------------------------------------------------------------
// OS shell: the hook thread and its entry points
// ---------------------------------------------------------------------------------------------

#[cfg(windows)]
#[path = "hotkey/win.rs"]
mod sys;
#[cfg(target_os = "macos")]
#[path = "hotkey/mac.rs"]
mod sys;
#[cfg(target_os = "macos")]
pub(crate) use sys::post_message;

/// The keyboard layout and secure input are asked of the shell directly.
#[cfg(target_os = "macos")]
pub use sys::{refresh_layout, secure_input_owner};

/// The error of [`start`] when macOS does not (or no longer) let us watch the keyboard: no other
/// hotkey would work either, so the answer is the setup page. The hotkey is kept; call [`start`]
/// again once the permission is there.
#[cfg(target_os = "macos")]
pub const NO_PERMISSION: &str = "macOS has not allowed OpenTalk to control this Mac";

static MATCHER: Mutex<Matcher<SysKeys>> = Mutex::new(Matcher::with_keys(SysKeys, HotkeySpec::EMPTY));
static TARGET_HWND: AtomicIsize = AtomicIsize::new(0);
static TARGET_MSG: AtomicU32 = AtomicU32::new(0);
/// Join handle of the running hook thread; also serialises `start`/`stop`.
static HOOK_JOIN: Mutex<Option<std::thread::JoinHandle<()>>> = Mutex::new(None);

fn lock_matcher() -> std::sync::MutexGuard<'static, Matcher<SysKeys>> {
    MATCHER.lock().unwrap_or_else(|p| p.into_inner())
}

// The stamp is the bits of an `f64` in an `LPARAM`.
const _: () = assert!(size_of::<isize>() == size_of::<f64>());

/// A stamp older than this (hook event to window procedure) is not believed.
const STAMP_MAX_AGE_MS: f64 = 10_000.0;

/// Pack a `core::timing::now_ms()` reading into an `LPARAM` (0 = none: not a positive finite time).
pub fn encode_stamp(ms: f64) -> isize {
    if ms.is_finite() && ms > 0.0 { ms.to_bits() as isize } else { 0 }
}

/// Inverse of [`encode_stamp`]; `None` for 0 or anything that is not a positive finite time.
pub fn decode_stamp(lparam: isize) -> Option<f64> {
    if lparam == 0 {
        return None;
    }
    let ms = f64::from_bits(lparam as u64);
    (ms.is_finite() && ms > 0.0).then_some(ms)
}

/// When a posted hotkey event happened: its stamp when present and plausible (not after `now`,
/// not older than ~10 s), else `now`.
pub fn event_time(lparam: isize, now: f64) -> f64 {
    match decode_stamp(lparam) {
        Some(t) if t <= now && now - t <= STAMP_MAX_AGE_MS => t,
        _ => now,
    }
}

/// Post one event to the daemon window, stamped with the current time. Allocation-free; safe to
/// call from the hook.
fn post(ev: HotkeyEvent) {
    let hwnd = TARGET_HWND.load(Ordering::Relaxed);
    let msg = TARGET_MSG.load(Ordering::Relaxed);
    if msg == 0 {
        return;
    }
    let stamp = encode_stamp(crate::core::timing::now_ms());
    sys::post_message(hwnd, msg, ev as usize, stamp);
}

/// Install the hook thread. Events are posted as
/// `PostMessageW(hwnd, msg, HotkeyEvent as usize, stamp)`, `stamp` being [`encode_stamp`] of the
/// time the hook saw the event (decode with [`event_time`]).
pub fn start(hwnd: isize, msg: u32, spec: &str) -> Result<(), String> {
    let parsed = parse(spec)?;
    // Held for the whole call so a concurrent `stop`/`start` cannot see a half-started thread.
    let mut slot = HOOK_JOIN.lock().unwrap_or_else(|p| p.into_inner());
    let cut;
    {
        let mut m = lock_matcher();
        if std::env::var("OPENTALK_ALLOW_INJECTED").is_ok_and(|v| v == "1") {
            m.set_allow_injected(true);
        }
        #[cfg(target_os = "macos")]
        m.set_interrupts(true);
        TARGET_HWND.store(hwnd, Ordering::SeqCst);
        TARGET_MSG.store(msg, Ordering::SeqCst);
        cut = m.set_spec(parsed);
    }
    #[cfg(target_os = "macos")]
    refresh_layout();
    // A press cut short by the new spec (a reinstall mid-hold) still needs its Up.
    if let Some(ev) = cut {
        post(ev);
    }
    if slot.as_ref().is_some_and(|h| !h.is_finished()) {
        return Ok(());
    }
    // A previous thread that died on its own: reap it before starting a new one.
    if let Some(dead) = slot.take() {
        let _ = dead.join();
    }
    let (tx, rx) = std::sync::mpsc::channel();
    let handle = std::thread::Builder::new()
        .name("hotkey-hook".into())
        .spawn(move || sys::hook_thread_main(tx))
        .map_err(|e| format!("cannot spawn hook thread: {e}"))?;
    match rx.recv().unwrap_or_else(|_| Err("hook thread exited early".into())) {
        Ok(()) => {
            *slot = Some(handle);
            Ok(())
        }
        Err(e) => {
            let _ = handle.join();
            Err(e)
        }
    }
}

/// Remove the hook and end its thread (the daemon normally just exits instead). Returns once the
/// hook is gone, so an immediate `start` cannot race the old thread's shutdown.
pub fn stop() {
    let mut slot = HOOK_JOIN.lock().unwrap_or_else(|p| p.into_inner());
    let Some(handle) = slot.take() else { return };
    sys::quit_hook_thread();
    let _ = handle.join();
}

pub fn set_hotkey(spec: &str) -> Result<(), String> {
    let parsed = parse(spec)?;
    let cut = lock_matcher().set_spec(parsed);
    if let Some(ev) = cut {
        post(ev);
    }
    Ok(())
}

/// Forget a press in flight and re-read the modifiers (the session was locked). A swallowed
/// single-key hotkey released on the secure desktop never delivers its key-up, which would keep a
/// push-to-talk recording running; this posts the `Up` such a press is owed.
pub fn reset() {
    let cut = lock_matcher().reset();
    if let Some(ev) = cut {
        post(ev);
    }
}

pub fn set_esc_capture(on: bool) {
    #[cfg(target_os = "macos")]
    {
        let was_on = lock_matcher().esc_capture;
        if on
            && !was_on
            && let Some(app) = secure_input_owner()
        {
            crate::log_warn!("secure keyboard entry is on in {app}: macOS hides Esc from us, so it cannot cancel this dictation");
        }
    }
    lock_matcher().set_esc_capture(on);
}

pub fn set_start_menu_mask(on: bool) {
    lock_matcher().set_start_menu_mask(on);
}

// ---- capture API (called by the popup / host) ----

/// Pass every key through untouched (tests; capture mode replaced the Settings-process suspend).
#[cfg(all(test, windows))]
pub fn set_suspended(on: bool) {
    let cut = lock_matcher().set_suspended(on);
    if let Some(ev) = cut {
        post(ev);
    }
}

/// Start capturing the next key combination: the keys are recorded and swallowed (the Win key
/// does not open the Start menu), and the dictation hotkey is inactive meanwhile. The hook posts
/// `CaptureUpdate` / `CaptureDone` / `CaptureCancel`. Always pair it with [`end_capture`].
pub fn begin_capture() {
    let cut = lock_matcher().begin_capture(CAPTURE_LIMIT_MS);
    if let Some(ev) = cut {
        post(ev);
    }
}

/// Leave capture mode (idempotent). Normal matching resumes with no press in flight.
pub fn end_capture() {
    let cut = lock_matcher().end_capture();
    if let Some(ev) = cut {
        post(ev);
    }
}

/// The accelerator typed so far ("" when nothing usable yet).
pub fn capture_preview() -> String {
    lock_matcher().capture_preview()
}

/// The finished capture, once all keys were released.
pub fn capture_result() -> Option<Captured> {
    lock_matcher().capture_result()
}

/// What the host forwards to the popup for a capture event of the hook.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CaptureMsg {
    /// The accelerator typed so far.
    Update(String),
    /// The finished accelerator (unvalidated).
    Done(String),
    /// Esc alone, or the capture timed out: the popup leaves capture mode.
    Cancelled,
}

/// Turn a posted capture event into the message for the popup (reads the matcher once).
pub fn capture_msg(ev: HotkeyEvent) -> Option<CaptureMsg> {
    match ev {
        HotkeyEvent::CaptureUpdate => Some(CaptureMsg::Update(capture_preview())),
        HotkeyEvent::CaptureDone => match capture_result() {
            Some(Captured::Combo(a)) => Some(CaptureMsg::Done(a)),
            Some(Captured::Cancelled) => Some(CaptureMsg::Cancelled),
            None => None,
        },
        HotkeyEvent::CaptureCancel => Some(CaptureMsg::Cancelled),
        _ => None,
    }
}

/// Record again after a rejected combination: capture stays on, keys of the rejected gesture that
/// are still down stay swallowed until released.
pub fn capture_rearm() {
    lock_matcher().capture_rearm();
}

/// Let automation-injected (`SendInput`) keys through; production ignores them (`start` honours
/// `OPENTALK_ALLOW_INJECTED=1` for benchmark instances).
#[cfg(test)]
pub fn set_allow_injected(on: bool) {
    lock_matcher().set_allow_injected(on);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;
    use std::collections::HashSet;
    use std::rc::Rc;

    type Down = Rc<RefCell<HashSet<u32>>>;

    struct Fake(Down);
    impl KeyState for Fake {
        fn is_down(&self, vk: u32) -> bool {
            self.0.borrow().contains(&vk)
        }
    }

    struct H {
        m: Matcher<Fake>,
        down: Down,
    }

    fn harness(spec: &str) -> H {
        let down: Down = Rc::default();
        let m = Matcher::with_keys(Fake(down.clone()), parse(spec).unwrap());
        H { m, down }
    }

    use HotkeyEvent::{Down as D, Escape as E, Up as U};

    impl H {
        /// Physical press: the OS key state updates after the hook has seen the event, and never
        /// for a key the hook swallowed (the OS does not see it at all).
        fn press(&mut self, vk: u32) -> (Vec<HotkeyEvent>, bool) {
            let r = self.m.on_key(vk, true, false);
            if !r.1 {
                self.down.borrow_mut().insert(vk);
            }
            r
        }
        fn release(&mut self, vk: u32) -> (Vec<HotkeyEvent>, bool) {
            let r = self.m.on_key(vk, false, false);
            self.down.borrow_mut().remove(&vk);
            r
        }
        fn press_ev(&mut self, vk: u32) -> Vec<HotkeyEvent> {
            self.press(vk).0
        }
        fn release_ev(&mut self, vk: u32) -> Vec<HotkeyEvent> {
            self.release(vk).0
        }
        fn step_full(&mut self, vk: u32, down: bool) -> Outcome {
            let o = self.m.step(vk, down, false);
            if down && !o.swallow {
                self.down.borrow_mut().insert(vk);
            } else {
                self.down.borrow_mut().remove(&vk);
            }
            o
        }
    }

    // ---- parse / label ----

    fn p(s: &str) -> HotkeySpec {
        parse(s).unwrap_or_else(|e| panic!("{s}: {e}"))
    }

    #[test]
    fn parse_modifier_aliases() {
        for s in ["CommandOrControl", "CmdOrCtrl", "Ctrl", "Control", "control", "CTRL"] {
            assert_eq!(p(s), HotkeySpec { ctrl: true, ..Default::default() }, "{s}");
        }
        for s in ["Alt", "Option"] {
            assert!(p(s).alt && p(s).vk.is_none(), "{s}");
        }
        assert!(p("Shift").shift);
        for s in ["Super", "Meta", "Win", "Command", "Cmd", "Windows"] {
            assert!(p(s).win, "{s}");
        }
    }

    #[test]
    fn parse_combos() {
        assert_eq!(p("Control+Super"), HotkeySpec { ctrl: true, win: true, ..Default::default() });
        assert_eq!(p("Super+Control"), p("Control+Super"));
        assert_eq!(
            p("CommandOrControl+Shift+Space"),
            HotkeySpec { ctrl: true, shift: true, vk: Some(VK_SPACE), ..Default::default() }
        );
        assert_eq!(p("Ctrl + Alt + F11").vk, Some(0x7A));
        assert_eq!(p("F8"), HotkeySpec { vk: Some(0x77), ..Default::default() });
    }

    #[test]
    fn parse_function_keys() {
        for i in 1..=24u32 {
            assert_eq!(p(&format!("F{i}")).vk, Some(0x6F + i), "F{i}");
        }
        assert!(parse("F0").is_err());
        assert!(parse("F25").is_err());
        assert!(parse("F01").is_err());
    }

    #[test]
    fn parse_letters_digits_punct() {
        assert_eq!(p("a").vk, Some(b'A' as u32));
        assert_eq!(p("Z").vk, Some(b'Z' as u32));
        assert_eq!(p("7").vk, Some(b'7' as u32));
        assert_eq!(p("`").vk, Some(VK_OEM_3));
        assert_eq!(p("Backquote").vk, Some(VK_OEM_3));
        assert_eq!(p("-").vk, Some(VK_OEM_MINUS));
        assert_eq!(p("=").vk, Some(VK_OEM_PLUS));
        assert_eq!(p("[").vk, Some(VK_OEM_4));
        assert_eq!(p("]").vk, Some(VK_OEM_6));
        assert_eq!(p("\\").vk, Some(VK_OEM_5));
        assert_eq!(p(";").vk, Some(VK_OEM_1));
        assert_eq!(p("'").vk, Some(VK_OEM_7));
        assert_eq!(p(",").vk, Some(VK_OEM_COMMA));
        assert_eq!(p(".").vk, Some(VK_OEM_PERIOD));
        assert_eq!(p("/").vk, Some(VK_OEM_2));
        assert_eq!(p("Ctrl+`").vk, Some(VK_OEM_3));
        // A "+" main key.
        assert_eq!(p("Ctrl++"), HotkeySpec { ctrl: true, vk: Some(VK_OEM_PLUS), ..Default::default() });
        assert_eq!(p("+").vk, Some(VK_OEM_PLUS));
    }

    #[test]
    fn parse_special_keys() {
        let cases = [
            ("Space", VK_SPACE),
            ("Tab", VK_TAB),
            ("Esc", VK_ESCAPE),
            ("Escape", VK_ESCAPE),
            ("Pause", VK_PAUSE),
            ("ScrollLock", VK_SCROLL),
            ("Insert", VK_INSERT),
            ("Home", VK_HOME),
            ("End", VK_END),
            ("PageUp", VK_PRIOR),
            ("PageDown", VK_NEXT),
            ("CapsLock", VK_CAPITAL),
            ("NumLock", VK_NUMLOCK),
            ("Up", VK_UP),
            ("Down", VK_DOWN),
            ("Left", VK_LEFT),
            ("Right", VK_RIGHT),
            ("Enter", VK_RETURN),
            ("Backspace", VK_BACK),
            ("Delete", VK_DELETE),
            ("PrintScreen", VK_SNAPSHOT),
            ("Num0", 0x60),
            ("Num9", 0x69),
            ("numadd", VK_ADD),
            ("numsub", VK_SUBTRACT),
            ("nummult", VK_MULTIPLY),
            ("numdiv", VK_DIVIDE),
            ("numdec", VK_DECIMAL),
            ("MediaPlayPause", VK_MEDIA_PLAY_PAUSE),
            ("MediaNextTrack", VK_MEDIA_NEXT_TRACK),
            ("MediaPreviousTrack", VK_MEDIA_PREV_TRACK),
            ("MediaStop", VK_MEDIA_STOP),
            ("VolumeUp", VK_VOLUME_UP),
            ("VolumeDown", VK_VOLUME_DOWN),
            ("VolumeMute", VK_VOLUME_MUTE),
            ("0x75", 0x75),
        ];
        for (s, vk) in cases {
            assert_eq!(p(s).vk, Some(vk), "{s}");
        }
    }

    #[test]
    fn parse_right_side_keys() {
        assert_eq!(p("RightAlt").vk, Some(VK_RMENU));
        assert_eq!(p("RightOption").vk, Some(VK_RMENU));
        assert_eq!(p("RightControl").vk, Some(VK_RCONTROL));
        assert_eq!(p("RightCtrl").vk, Some(VK_RCONTROL));
        assert_eq!(p("RightShift").vk, Some(VK_RSHIFT));
        for s in ["RightSuper", "RightWin", "RightMeta", "RightCommand", "RightCmd"] {
            assert_eq!(p(s).vk, Some(VK_RWIN), "{s}");
        }
        // "Right" alone is the arrow key, not a modifier prefix.
        assert_eq!(p("Right").vk, Some(VK_RIGHT));
        assert_eq!(p("Ctrl+RightAlt"), HotkeySpec { ctrl: true, vk: Some(VK_RMENU), ..Default::default() });
    }

    #[test]
    fn parse_rejects_bad_input() {
        for s in ["", "  ", "Ctrl+", "+Ctrl", "Ctrl+Foo", "Foo", "A+B", "Ctrl+F1+F2", "0x00", "0x1FF", "0xZZ", "Ctrl+Shift+"] {
            assert!(parse(s).is_err(), "{s:?} should be rejected");
        }
    }

    #[test]
    fn labels() {
        assert_eq!(label("Control+Super"), format!("Ctrl + {WIN_LABEL}"));
        assert_eq!(label("Super+Control"), format!("Ctrl + {WIN_LABEL}"));
        assert_eq!(label("CommandOrControl+Shift+Space"), "Ctrl + Shift + Space");
        assert_eq!(label("F8"), "F8");
        assert_eq!(label("ctrl+alt+shift+win+a"), format!("Ctrl + {ALT_LABEL} + Shift + {WIN_LABEL} + A"));
        assert_eq!(label("RightAlt"), format!("Right {ALT_LABEL}"));
        assert_eq!(label("Ctrl+`"), "Ctrl + `");
        assert_eq!(label("Ctrl+Num5"), "Ctrl + Num 5");
        assert_eq!(label("not a key"), "not a key");
        assert_eq!((ALT_LABEL, WIN_LABEL), if cfg!(target_os = "macos") { ("Option", "Cmd") } else { ("Alt", "Win") });
    }

    #[test]
    #[cfg(target_os = "macos")]
    fn mac_labels_and_names() {
        for (accel, want) in [
            ("Control+Super", "Ctrl + Cmd"),
            ("Alt+Backspace", "Option + Delete"),
            ("Super+Delete", "Cmd + Forward Delete"),
            ("Control+Enter", "Ctrl + Return"),
            ("RightCommand", "Right Cmd"),
            ("Fn", "Fn"),
            ("Globe", "Fn"),
            ("Control+Fn", "Ctrl + Fn"),
        ] {
            assert_eq!(label(accel), want, "{accel}");
        }
        assert_eq!(key_name(VK_FN).as_deref(), Some("Fn"));
        assert_eq!(validate("Fn"), None);
        assert!(validate("Capslock").is_some() && validate("Control+Capslock").is_some());
        assert!(validate("A").is_some_and(|m| m.contains("Option") && m.contains("Cmd")));
    }

    // ---- modifier-only combos ----

    #[test]
    fn modifier_only_any_order() {
        let mut h = harness("Control+Super");
        assert!(h.press_ev(VK_LCONTROL).is_empty());
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        assert_eq!(h.release_ev(VK_LCONTROL), vec![U]);
        assert!(h.release_ev(VK_LWIN).is_empty());

        // Win first, then Ctrl.
        assert!(h.press_ev(VK_LWIN).is_empty());
        assert_eq!(h.press_ev(VK_LCONTROL), vec![D]);
        assert_eq!(h.release_ev(VK_LWIN), vec![U]);
        assert!(h.release_ev(VK_LCONTROL).is_empty());
    }

    #[test]
    fn modifier_only_right_side_keys() {
        let mut h = harness("Ctrl+Win");
        h.press_ev(VK_RCONTROL);
        assert_eq!(h.press_ev(VK_RWIN), vec![D]);
        assert_eq!(h.release_ev(VK_RWIN), vec![U]);
        h.release_ev(VK_RCONTROL);
        // Mixed sides.
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_RWIN), vec![D]);
    }

    #[test]
    fn modifier_only_superset_modifiers() {
        let mut h = harness("Control+Super");
        h.press_ev(VK_LSHIFT);
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        // Shift (not required) released: still active.
        assert!(h.release_ev(VK_LSHIFT).is_empty());
        assert!(h.m.is_active());
        assert_eq!(h.release_ev(VK_LCONTROL), vec![U]);
    }

    #[test]
    fn modifier_only_not_enough_modifiers() {
        let mut h = harness("Control+Super");
        assert!(h.press_ev(VK_LCONTROL).is_empty());
        assert!(h.press_ev(b'C' as u32).is_empty());
        assert!(h.release_ev(b'C' as u32).is_empty());
        assert!(h.press_ev(VK_LSHIFT).is_empty());
        assert!(!h.m.is_active());
    }

    #[test]
    fn modifier_only_single_down_per_press() {
        let mut h = harness("Control+Super");
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        // Further keys while held do not re-fire.
        assert!(h.press_ev(VK_LSHIFT).is_empty());
        assert!(h.press_ev(b'A' as u32).is_empty());
        // Auto-repeat of the Win key (down again).
        assert!(h.press_ev(VK_LWIN).is_empty());
    }

    #[test]
    fn modifier_only_refires_after_release() {
        let mut h = harness("Alt+Shift");
        h.press_ev(VK_LMENU);
        assert_eq!(h.press_ev(VK_LSHIFT), vec![D]);
        assert_eq!(h.release_ev(VK_LSHIFT), vec![U]);
        assert_eq!(h.press_ev(VK_LSHIFT), vec![D]);
    }

    #[test]
    fn single_modifier_combo() {
        let mut h = harness("Alt");
        assert_eq!(h.press_ev(VK_LMENU), vec![D]);
        assert_eq!(h.release_ev(VK_LMENU), vec![U]);
        // Right Alt also counts.
        assert_eq!(h.press_ev(VK_RMENU), vec![D]);
    }

    // ---- interruption (macOS) ----

    #[test]
    fn another_key_interrupts_a_modifier_only_press_once() {
        let mut h = harness("Control+Super");
        h.m.set_interrupts(true);
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        assert!(h.press_ev(VK_LSHIFT).is_empty(), "a modifier may still be part of the shortcut");
        assert_eq!(h.press(b'Q' as u32), (vec![HotkeyEvent::Interrupted], false), "Ctrl+Cmd+Q still reaches macOS");
        assert!(h.press_ev(b'Q' as u32).is_empty(), "repeat");
        assert_eq!(h.release_ev(VK_LWIN), vec![U]);
        // The next press can be interrupted again.
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        assert_eq!(h.press_ev(b'F' as u32), vec![HotkeyEvent::Interrupted]);
        // With the modifiers still held (a reset in between), a letter does not start a press.
        assert_eq!(h.m.reset(), Some(U));
        assert!(h.press_ev(b'N' as u32).is_empty());
    }

    #[test]
    fn a_late_key_is_a_slip_not_an_interruption() {
        let mut h = harness("Control+Super");
        h.m.set_interrupts(true);
        h.press_ev(VK_LCONTROL);
        h.press_ev(VK_LWIN);
        h.m.interrupt_until = 0.001;
        assert!(h.press_ev(b'Q' as u32).is_empty());
        assert!(h.m.is_active());
        assert_eq!(h.release_ev(VK_LWIN), vec![U]);
    }

    #[test]
    fn only_modifier_only_hotkeys_are_interrupted_and_only_where_enabled() {
        let mut h = harness("Control+Shift+Space");
        h.m.set_interrupts(true);
        h.press_ev(VK_LCONTROL);
        h.press_ev(VK_LSHIFT);
        assert_eq!(h.press_ev(VK_SPACE), vec![D]);
        assert_eq!(h.press_ev(b'Q' as u32), vec![U], "the missed key-up rule, as on Windows");
        let mut h = harness("Control+Super");
        h.press_ev(VK_LCONTROL);
        h.press_ev(VK_LWIN);
        assert!(h.press_ev(b'Q' as u32).is_empty(), "Windows never reports it");
    }

    #[test]
    #[cfg(target_os = "macos")]
    fn fn_is_a_swallowed_hotkey_of_its_own() {
        let mut h = harness("Fn");
        h.m.set_interrupts(true);
        // The Fn state comes with every event, even though the press itself is swallowed.
        let hold = |h: &H, on: bool| {
            let mut d = h.down.borrow_mut();
            if on { d.insert(VK_FN) } else { d.remove(&VK_FN) }
        };
        assert_eq!(h.press(VK_FN), (vec![D], true));
        hold(&h, true);
        assert_eq!(h.release(VK_FN), (vec![U], true));
        assert_eq!(h.press(VK_FN), (vec![D], true));
        hold(&h, true);
        assert_eq!(h.press(b'E' as u32), (vec![HotkeyEvent::Interrupted], false), "Fn+E is a macOS shortcut");
        h.release(b'E' as u32);
        assert!(h.press_ev(b'X' as u32).is_empty() && h.m.is_active(), "a slip does not end a held Fn");
        assert_eq!(h.release(VK_FN), (vec![U], true));
        // A missed Fn key-up shows in the next key.
        h.press(VK_FN);
        hold(&h, false);
        assert_eq!(h.press_ev(b'A' as u32), vec![U]);
        assert!(h.m.claims_fn(false) && !h.m.claims_fn(true));
        assert!(!harness("Control+Fn").m.claims_fn(false), "Globe alone still belongs to macOS");
    }

    #[test]
    #[cfg(target_os = "macos")]
    fn fn_brushed_during_a_hold_changes_nothing() {
        for (spec, keys) in [("Control+Super", [VK_LCONTROL, VK_LWIN]), ("Control+F9", [VK_LCONTROL, 0x78])] {
            let mut h = harness(spec);
            h.m.set_interrupts(true);
            h.press_ev(keys[0]);
            assert_eq!(h.press_ev(keys[1]), vec![D], "{spec}");
            assert_eq!(h.press(VK_FN), (vec![], false), "{spec}");
            assert_eq!(h.release(VK_FN), (vec![], false), "{spec}");
            assert!(h.press_ev(keys[1]).is_empty(), "{spec}: auto-repeat, not a new press");
            assert_eq!(h.release_ev(keys[1]), vec![U], "{spec}");
        }
    }

    // ---- compound keys ----

    #[test]
    fn compound_key_down_up() {
        let mut h = harness("Control+Shift+Space");
        assert!(h.press_ev(VK_LCONTROL).is_empty());
        assert!(h.press_ev(VK_LSHIFT).is_empty());
        assert_eq!(h.press_ev(VK_SPACE), vec![D]);
        assert_eq!(h.release_ev(VK_SPACE), vec![U]);
        assert!(h.release_ev(VK_LSHIFT).is_empty());
        assert!(h.release_ev(VK_LCONTROL).is_empty());
    }

    #[test]
    fn compound_key_requires_all_modifiers() {
        let mut h = harness("Control+Shift+Space");
        h.press_ev(VK_LCONTROL);
        assert!(h.press_ev(VK_SPACE).is_empty());
        assert!(h.release_ev(VK_SPACE).is_empty());
        // Space alone.
        h.release_ev(VK_LCONTROL);
        assert!(h.press_ev(VK_SPACE).is_empty());
    }

    #[test]
    fn compound_key_superset_modifiers() {
        let mut h = harness("Control+Space");
        h.press_ev(VK_LCONTROL);
        h.press_ev(VK_LMENU);
        assert_eq!(h.press_ev(VK_SPACE), vec![D]);
    }

    #[test]
    fn compound_key_modifier_first_release_ends_press_once() {
        let mut h = harness("Control+Space");
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_SPACE), vec![D]);
        assert_eq!(h.release_ev(VK_LCONTROL), vec![U]);
        // Space up afterwards must not emit a second Up.
        assert!(h.release_ev(VK_SPACE).is_empty());
    }

    #[test]
    fn compound_key_other_key_does_not_match() {
        let mut h = harness("Control+Space");
        h.press_ev(VK_LCONTROL);
        assert!(h.press_ev(b'A' as u32).is_empty());
        assert!(h.release_ev(b'A' as u32).is_empty());
    }

    #[test]
    fn plain_function_key_any_modifiers() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert_eq!(h.release_ev(0x77), vec![U]);
        // Superset: with modifiers held it still fires.
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert_eq!(h.release_ev(0x77), vec![U]);
        // Other keys don't.
        assert!(h.press_ev(0x78).is_empty());
    }

    #[test]
    fn a_new_press_ends_one_whose_key_up_was_missed() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), [D]);
        // The key-up never came. A repeat would be ignored; a real press counts.
        assert!(h.m.new_press(0x77).events().eq([U]));
        assert_eq!(h.press_ev(0x77), [D]);
        assert_eq!(h.release_ev(0x77), [U]);
        assert!(h.m.new_press(0x77).events().eq([]), "nothing was missed");
        assert!(h.m.new_press(0x78).events().eq([]), "another key");
    }

    #[test]
    fn auto_repeat_ignored() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), vec![D]);
        for _ in 0..10 {
            assert!(h.press_ev(0x77).is_empty());
        }
        assert_eq!(h.release_ev(0x77), vec![U]);
        assert!(h.release_ev(0x77).is_empty());
    }

    #[test]
    fn held_swallowed_main_key_survives_other_key_events() {
        // The OS key state never sees a swallowed key, so it must not read as "released".
        let mut h = harness("F8");
        assert_eq!(h.press(0x77), (vec![D], true));
        assert!(!h.down.borrow().contains(&0x77));
        assert_eq!(h.press(VK_LSHIFT), (vec![], false));
        assert_eq!(h.release(VK_LSHIFT), (vec![], false));
        assert_eq!(h.press(0x77), (vec![], true));
        assert_eq!(h.release(0x77), (vec![U], true));
        let mut h = harness("Control+Shift+Space");
        h.press(VK_LCONTROL);
        h.press(VK_LSHIFT);
        assert_eq!(h.press(VK_SPACE), (vec![D], true));
        assert_eq!(h.press(VK_LMENU), (vec![], false));
        // Alt tapped while the (invisible) Space is held still needs the menu-bar mask.
        let o = h.step_full(VK_LMENU, false);
        assert!(o.mask && !o.swallow && o.events().next().is_none());
        assert_eq!(h.release(VK_SPACE), (vec![U], true));
    }

    #[test]
    fn missed_swallowed_key_up_heals_on_next_real_key() {
        let mut h = harness("F8");
        assert_eq!(h.press(0x77), (vec![D], true));
        // F8 key-up lost (secure desktop); the next typed key ends the press and passes.
        assert_eq!(h.press(b'A' as u32), (vec![U], false));
        assert_eq!(h.release(b'A' as u32), (vec![], false));
        assert_eq!(h.press(0x77), (vec![D], true));
        assert_eq!(h.release(0x77), (vec![U], true));
    }

    #[test]
    fn single_key_main_key_swallowed() {
        let mut h = harness("F8");
        assert_eq!(h.press(0x77), (vec![D], true));
        // Auto-repeats are eaten too.
        assert_eq!(h.press(0x77), (vec![], true));
        assert_eq!(h.press(0x77), (vec![], true));
        assert_eq!(h.release(0x77), (vec![U], true));
        // Unrelated keys and a second press cycle.
        assert_eq!(h.press(0x78), (vec![], false));
        assert_eq!(h.release(0x78), (vec![], false));
        assert_eq!(h.press(0x77), (vec![D], true));
        assert_eq!(h.release(0x77), (vec![U], true));
    }

    #[test]
    fn compound_main_key_swallowed_modifiers_pass() {
        let mut h = harness("Control+Shift+Space");
        assert_eq!(h.press(VK_LCONTROL), (vec![], false));
        assert_eq!(h.press(VK_LSHIFT), (vec![], false));
        assert_eq!(h.press(VK_SPACE), (vec![D], true));
        assert_eq!(h.press(VK_SPACE), (vec![], true));
        assert_eq!(h.press(VK_SPACE), (vec![], true));
        assert_eq!(h.release(VK_SPACE), (vec![U], true));
        assert_eq!(h.release(VK_LSHIFT), (vec![], false));
        assert_eq!(h.release(VK_LCONTROL), (vec![], false));
        // Space alone is typed normally again.
        assert_eq!(h.press(VK_SPACE), (vec![], false));
        assert_eq!(h.release(VK_SPACE), (vec![], false));
    }

    #[test]
    fn main_key_without_all_modifiers_not_swallowed() {
        let mut h = harness("Control+Shift+Space");
        h.press(VK_LCONTROL);
        assert_eq!(h.press(VK_SPACE), (vec![], false));
        assert_eq!(h.release(VK_SPACE), (vec![], false));
        h.release(VK_LCONTROL);
        assert_eq!(h.press(VK_SPACE), (vec![], false));
        assert_eq!(h.release(VK_SPACE), (vec![], false));
    }

    #[test]
    fn modifier_released_first_still_swallows_repeat_and_up() {
        let mut h = harness("Control+Space");
        h.press(VK_LCONTROL);
        assert_eq!(h.press(VK_SPACE), (vec![D], true));
        assert_eq!(h.release(VK_LCONTROL), (vec![U], false));
        // Space is still held: its repeats and key-up must not type a space.
        assert_eq!(h.press(VK_SPACE), (vec![], true));
        assert_eq!(h.release(VK_SPACE), (vec![], true));
        assert_eq!(h.press(VK_SPACE), (vec![], false));
    }

    #[test]
    fn missed_swallowed_key_up_does_not_swallow_next_plain_press() {
        let mut h = harness("Control+Space");
        h.press(VK_LCONTROL);
        assert_eq!(h.press(VK_SPACE), (vec![D], true));
        // Key-ups missed (secure desktop); the user later types normally.
        h.down.borrow_mut().clear();
        h.press(b'A' as u32);
        h.release(b'A' as u32);
        assert_eq!(h.press(VK_SPACE), (vec![], false));
        assert_eq!(h.release(VK_SPACE), (vec![], false));
    }

    #[test]
    fn modifier_only_and_modifier_main_keys_never_swallowed() {
        let mut h = harness("Control+Super");
        assert_eq!(h.press(VK_LCONTROL), (vec![], false));
        assert_eq!(h.press(VK_LWIN), (vec![D], false));
        assert_eq!(h.press(b'A' as u32), (vec![], false));
        let mut h = harness("RightAlt");
        assert_eq!(h.press(VK_RMENU), (vec![D], false));
        assert_eq!(h.press(VK_RMENU), (vec![], false));
        assert_eq!(h.release(VK_RMENU), (vec![U], false));
    }

    #[test]
    fn suspended_never_swallows_main_key() {
        let mut h = harness("F8");
        h.m.set_suspended(true);
        assert_eq!(h.press(0x77), (vec![], false));
        assert_eq!(h.release(0x77), (vec![], false));
        h.m.set_suspended(false);
        assert_eq!(h.press(0x77), (vec![D], true));
    }

    #[test]
    fn suspending_mid_press_lets_main_key_up_through() {
        let mut h = harness("F8");
        h.press(0x77);
        assert_eq!(h.m.set_suspended(true), Some(U));
        assert_eq!(h.release(0x77), (vec![], false));
    }

    #[test]
    fn alt_combo_swallows_main_key_and_masks_alt_up() {
        let mut h = harness("Alt+F9");
        let o = h.step_full(VK_LMENU, true);
        assert!(!o.swallow && !o.mask);
        let o = h.step_full(0x78, true);
        assert_eq!(o.events().collect::<Vec<_>>(), vec![D]);
        assert!(o.swallow && !o.mask);
        let o = h.step_full(0x78, false);
        assert_eq!(o.events().collect::<Vec<_>>(), vec![U]);
        assert!(o.swallow && !o.mask);
        // The Alt key-up passes, preceded by the mask, so the menu bar stays closed.
        let o = h.step_full(VK_LMENU, false);
        assert!(o.mask && !o.swallow);
        // A later plain Alt tap is left alone.
        h.step_full(VK_LMENU, true);
        assert!(!h.step_full(VK_LMENU, false).mask);
    }

    #[test]
    fn alt_up_before_main_key_up_still_masked() {
        let mut h = harness("Alt+F9");
        h.step_full(VK_LMENU, true);
        assert!(h.step_full(0x78, true).swallow);
        let o = h.step_full(VK_LMENU, false);
        assert!(o.mask);
        assert!(h.step_full(0x78, false).swallow);
    }

    #[test]
    fn win_held_with_plain_hotkey_masks_win_up() {
        let mut h = harness("F8");
        h.step_full(VK_LWIN, true);
        assert!(h.step_full(0x77, true).swallow);
        h.step_full(0x77, false);
        assert!(h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn no_mask_without_alt_in_chord() {
        let mut h = harness("Control+Shift+Space");
        h.step_full(VK_LCONTROL, true);
        h.step_full(VK_LSHIFT, true);
        h.step_full(VK_SPACE, true);
        h.step_full(VK_SPACE, false);
        assert!(!h.step_full(VK_LSHIFT, false).mask);
        assert!(!h.step_full(VK_LCONTROL, false).mask);
    }

    #[test]
    fn alt_tap_not_masked_when_nothing_swallowed() {
        let mut h = harness("Alt+F9");
        h.step_full(VK_LMENU, true);
        h.step_full(b'A' as u32, true);
        h.step_full(b'A' as u32, false);
        assert!(!h.step_full(VK_LMENU, false).mask);
    }

    #[test]
    fn start_menu_toggle_off_still_masks_alt() {
        let mut h = harness("Alt+F9");
        h.m.set_start_menu_mask(false);
        h.step_full(VK_LMENU, true);
        h.step_full(0x78, true);
        h.step_full(0x78, false);
        assert!(h.step_full(VK_LMENU, false).mask);
    }

    #[test]
    fn start_menu_toggle_off_still_skips_win_mask() {
        let mut h = harness("F8");
        h.m.set_start_menu_mask(false);
        h.step_full(VK_LWIN, true);
        h.step_full(0x77, true);
        h.step_full(0x77, false);
        assert!(!h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn right_side_main_key() {
        let mut h = harness("RightAlt");
        // Left Alt is a different key.
        assert!(h.press_ev(VK_LMENU).is_empty());
        assert!(h.release_ev(VK_LMENU).is_empty());
        assert_eq!(h.press_ev(VK_RMENU), vec![D]);
        assert!(h.press_ev(VK_RMENU).is_empty());
        assert_eq!(h.release_ev(VK_RMENU), vec![U]);

        let mut h = harness("RightControl");
        assert!(h.press_ev(VK_LCONTROL).is_empty());
        assert_eq!(h.press_ev(VK_RCONTROL), vec![D]);
        assert_eq!(h.release_ev(VK_RCONTROL), vec![U]);

        let mut h = harness("RightShift");
        assert_eq!(h.press_ev(VK_RSHIFT), vec![D]);
        assert_eq!(h.release_ev(VK_RSHIFT), vec![U]);

        let mut h = harness("RightWin");
        assert!(h.press_ev(VK_LWIN).is_empty());
        assert_eq!(h.press_ev(VK_RWIN), vec![D]);
        assert_eq!(h.release_ev(VK_RWIN), vec![U]);
    }

    #[test]
    fn right_side_main_key_with_modifier() {
        let mut h = harness("Ctrl+RightAlt");
        assert!(h.press_ev(VK_RMENU).is_empty());
        h.release_ev(VK_RMENU);
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_RMENU), vec![D]);
        assert_eq!(h.release_ev(VK_LCONTROL), vec![U]);
    }

    #[test]
    fn generic_modifier_vks_count() {
        // Some synthetic sources report VK_CONTROL/VK_MENU/VK_SHIFT instead of the L/R codes.
        let mut h = harness("Control+Shift+Space");
        h.m.on_key(VK_CONTROL, true, false);
        h.down.borrow_mut().insert(VK_LCONTROL);
        h.m.on_key(VK_SHIFT, true, false);
        h.down.borrow_mut().insert(VK_LSHIFT);
        assert_eq!(h.press_ev(VK_SPACE), vec![D]);
    }

    // ---- self-heal ----

    #[test]
    fn heals_missed_main_key_up() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), vec![D]);
        // The F8 key-up was never delivered; the OS says F8 is up.
        h.down.borrow_mut().remove(&0x77);
        assert_eq!(h.press_ev(b'A' as u32), vec![U]);
        // A new F8 press works.
        assert_eq!(h.press_ev(0x77), vec![D]);
    }

    #[test]
    fn missed_main_key_up_then_same_key_is_a_new_press() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), vec![D]);
        // Win+L while F8 is held; F8, Win and L are released on the secure desktop (unseen).
        h.press_ev(VK_LWIN);
        // F8 was swallowed, so the OS state cannot say whether it is held: the next real key
        // (L) ends the press.
        assert_eq!(h.press_ev(b'L' as u32), vec![U]);
        h.down.borrow_mut().clear();
        // The next F8 press after unlock starts a fresh press.
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert!(h.press_ev(0x77).is_empty(), "auto-repeat");
        assert_eq!(h.release_ev(0x77), vec![U]);
    }

    #[test]
    fn altgr_repeat_is_not_a_new_press() {
        // Holding AltGr repeats as LCtrl, RAlt, LCtrl, RAlt, ...
        let mut h = harness("RightAlt");
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_RMENU), vec![D]);
        for _ in 0..3 {
            assert!(h.press_ev(VK_LCONTROL).is_empty());
            assert!(h.press_ev(VK_RMENU).is_empty());
        }
        h.release_ev(VK_LCONTROL);
        assert_eq!(h.release_ev(VK_RMENU), vec![U]);
    }

    #[test]
    fn repeat_survives_another_keys_release() {
        let mut h = harness("F8");
        h.press_ev(VK_LSHIFT);
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert!(h.release_ev(VK_LSHIFT).is_empty());
        assert!(h.press_ev(0x77).is_empty(), "still auto-repeat: no other key went down");
        assert_eq!(h.release_ev(0x77), vec![U]);
    }

    #[test]
    fn heals_missed_modifier_up_for_modifier_only() {
        let mut h = harness("Control+Super");
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        // Win+L style: Win key-up missed, OS now reports it up.
        h.down.borrow_mut().remove(&VK_LWIN);
        assert_eq!(h.press_ev(b'X' as u32), vec![U]);
        assert!(!h.m.is_active());
    }

    #[test]
    fn stale_modifier_does_not_fire_after_missed_up() {
        let mut h = harness("Control+Super");
        // Win goes down and its key-up is lost (e.g. Win+L lock).
        h.press_ev(VK_LWIN);
        h.down.borrow_mut().remove(&VK_LWIN);
        // Later the user presses Ctrl alone: stale Win must not complete the combo.
        assert!(h.press_ev(VK_LCONTROL).is_empty());
        assert!(h.press_ev(b'C' as u32).is_empty());
        assert!(!h.m.is_active());
    }

    #[test]
    fn heals_missed_modifier_up_for_compound() {
        let mut h = harness("Control+Space");
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_SPACE), vec![D]);
        h.down.borrow_mut().remove(&VK_LCONTROL);
        // Space auto-repeat arrives, Ctrl is physically up.
        assert_eq!(h.press_ev(VK_SPACE), vec![U]);
        assert!(!h.m.is_active());
    }

    // ---- Esc ----

    #[test]
    fn esc_passes_through_when_capture_off() {
        let mut h = harness("Control+Super");
        let (ev, swallow) = h.press(VK_ESCAPE);
        assert!(ev.is_empty());
        assert!(!swallow);
        assert!(!h.release(VK_ESCAPE).1);
    }

    #[test]
    fn esc_swallowed_when_capture_on() {
        let mut h = harness("Control+Super");
        h.m.set_esc_capture(true);
        let (ev, swallow) = h.press(VK_ESCAPE);
        assert_eq!(ev, vec![E]);
        assert!(swallow);
        // Auto-repeat: swallowed, no second event.
        let (ev, swallow) = h.press(VK_ESCAPE);
        assert!(ev.is_empty());
        assert!(swallow);
        // Key-up is swallowed too.
        let (ev, swallow) = h.release(VK_ESCAPE);
        assert!(ev.is_empty());
        assert!(swallow);
        // Next Esc press reports again.
        assert_eq!(h.press(VK_ESCAPE).0, vec![E]);
    }

    #[test]
    fn esc_up_swallowed_even_if_capture_turned_off_between() {
        let mut h = harness("F8");
        h.m.set_esc_capture(true);
        assert!(h.press(VK_ESCAPE).1);
        h.m.set_esc_capture(false);
        assert!(h.release(VK_ESCAPE).1);
        // Unrelated later Esc passes.
        assert!(!h.press(VK_ESCAPE).1);
        assert!(!h.release(VK_ESCAPE).1);
    }

    #[test]
    fn esc_capture_does_not_disturb_active_press() {
        let mut h = harness("Control+Super");
        h.m.set_esc_capture(true);
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        assert_eq!(h.press(VK_ESCAPE), (vec![E], true));
        assert!(h.m.is_active());
    }

    // ---- injected events ----

    #[test]
    fn injected_events_ignored_by_default() {
        let mut m = Matcher::with_keys(Fake(Rc::default()), p("F8"));
        assert_eq!(m.on_key(0x77, true, true), (vec![], false));
        assert_eq!(m.on_key(0x77, false, true), (vec![], false));
        m.set_esc_capture(true);
        assert_eq!(m.on_key(VK_ESCAPE, true, true), (vec![], false));
    }

    #[test]
    fn injected_events_allowed_when_enabled() {
        let mut m = Matcher::with_keys(Fake(Rc::default()), p("F8"));
        m.set_allow_injected(true);
        assert_eq!(m.on_key(0x77, true, true).0, vec![D]);
        assert_eq!(m.on_key(0x77, false, true).0, vec![U]);
    }

    #[test]
    fn injected_modifiers_do_not_arm_a_combo() {
        let down: Down = Rc::default();
        let mut m = Matcher::with_keys(Fake(down.clone()), p("Control+Space"));
        // Injected Ctrl is ignored by the tracker; the OS state is empty so nothing is held.
        m.on_key(VK_LCONTROL, true, true);
        assert!(m.on_key(VK_SPACE, true, false).0.is_empty());
    }

    // ---- Start-menu mask ----

    #[test]
    fn mask_sent_before_win_up_ctrl_first() {
        let mut h = harness("Control+Super");
        assert!(!h.step_full(VK_LCONTROL, true).mask);
        let o = h.step_full(VK_LWIN, true);
        assert_eq!(o.events().collect::<Vec<_>>(), vec![D]);
        assert!(!o.mask);
        // Win released first: the mask goes out with that key-up, which still passes.
        let o = h.step_full(VK_LWIN, false);
        assert!(o.mask);
        assert!(!o.swallow);
        assert_eq!(o.events().collect::<Vec<_>>(), vec![U]);
        let o = h.step_full(VK_LCONTROL, false);
        assert!(!o.mask);
    }

    #[test]
    fn mask_sent_when_ctrl_released_before_win() {
        let mut h = harness("Control+Super");
        h.step_full(VK_LWIN, true);
        h.step_full(VK_LCONTROL, true);
        let o = h.step_full(VK_LCONTROL, false);
        assert!(!o.mask);
        assert_eq!(o.events().collect::<Vec<_>>(), vec![U]);
        // Combo already ended, but Win is still the same press: mask on its release.
        assert!(h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_applies_to_right_win_and_win_main_key() {
        let mut h = harness("Control+Super");
        h.step_full(VK_LCONTROL, true);
        h.step_full(VK_RWIN, true);
        assert!(h.step_full(VK_RWIN, false).mask);

        let mut h = harness("RightWin");
        h.step_full(VK_RWIN, true);
        assert!(h.step_full(VK_RWIN, false).mask);

        let mut h = harness("Win+Space");
        h.step_full(VK_LWIN, true);
        assert_eq!(h.step_full(VK_SPACE, true).events().collect::<Vec<_>>(), vec![D]);
        h.step_full(VK_SPACE, false);
        assert!(h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_not_sent_for_plain_win_tap() {
        let mut h = harness("Control+Super");
        assert!(!h.step_full(VK_LWIN, true).mask);
        // Plain Win tap must still open the Start menu.
        assert!(!h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_not_sent_for_combo_without_win() {
        let mut h = harness("Control+Shift+Space");
        h.step_full(VK_LWIN, true);
        h.step_full(VK_LCONTROL, true);
        // Shift missing: Space does not match, nothing is swallowed, no mask needed.
        h.step_full(VK_SPACE, true);
        h.step_full(VK_SPACE, false);
        assert!(!h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_sent_when_swallowed_main_key_had_win_held() {
        let mut h = harness("Control+Shift+Space");
        h.step_full(VK_LWIN, true);
        h.step_full(VK_LCONTROL, true);
        h.step_full(VK_LSHIFT, true);
        // The OS never sees this Space, so releasing Win alone would open Start.
        assert!(h.step_full(VK_SPACE, true).swallow);
        h.step_full(VK_SPACE, false);
        assert!(h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_state_resets_between_win_presses() {
        let mut h = harness("Control+Super");
        h.step_full(VK_LCONTROL, true);
        h.step_full(VK_LWIN, true);
        assert!(h.step_full(VK_LWIN, false).mask);
        h.step_full(VK_LCONTROL, false);
        // Next Win tap on its own is not masked.
        h.step_full(VK_LWIN, true);
        assert!(!h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_can_be_disabled() {
        let mut h = harness("Control+Super");
        h.m.set_start_menu_mask(false);
        h.step_full(VK_LCONTROL, true);
        h.step_full(VK_LWIN, true);
        assert!(!h.step_full(VK_LWIN, false).mask);
    }

    #[test]
    fn mask_stale_state_cleared_after_missed_win_up() {
        let mut h = harness("Control+Super");
        h.step_full(VK_LCONTROL, true);
        h.step_full(VK_LWIN, true);
        // Win key-up missed entirely.
        h.down.borrow_mut().remove(&VK_LWIN);
        h.step_full(VK_LCONTROL, false);
        h.step_full(b'A' as u32, true);
        h.step_full(b'A' as u32, false);
        // A later plain Win tap is not masked.
        h.step_full(VK_LWIN, true);
        assert!(!h.step_full(VK_LWIN, false).mask);
    }

    // ---- suspension / reconfiguration ----

    #[test]
    fn suspended_ignores_everything() {
        let mut h = harness("F8");
        h.m.set_esc_capture(true);
        assert_eq!(h.m.set_suspended(true), None);
        assert_eq!(h.press(0x77), (vec![], false));
        assert_eq!(h.press(VK_ESCAPE), (vec![], false));
        assert_eq!(h.release(0x77), (vec![], false));
        h.release(VK_ESCAPE);
        assert_eq!(h.m.set_suspended(false), None);
        assert_eq!(h.press_ev(0x77), vec![D]);
    }

    #[test]
    fn suspending_mid_press_emits_up() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert_eq!(h.m.set_suspended(true), Some(U));
        assert!(!h.m.is_active());
        h.release(0x77);
        h.m.set_suspended(false);
        assert_eq!(h.press_ev(0x77), vec![D]);
    }

    #[test]
    fn resume_resyncs_modifiers() {
        let mut h = harness("Control+Super");
        h.m.set_suspended(true);
        // Modifiers pressed while suspended are picked up on resume.
        h.press(VK_LCONTROL);
        h.press(VK_LWIN);
        h.m.set_suspended(false);
        assert_eq!(h.press_ev(b'A' as u32), vec![D]);
    }

    #[test]
    fn set_spec_mid_press_emits_up_and_applies() {
        let mut h = harness("F8");
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert_eq!(h.m.set_spec(p("F9")), Some(U));
        h.release(0x77);
        assert!(h.press_ev(0x77).is_empty());
        assert_eq!(h.press_ev(0x78), vec![D]);
    }

    #[test]
    fn empty_spec_never_fires() {
        let mut m = Matcher::with_keys(Fake(Rc::default()), HotkeySpec::default());
        assert_eq!(m.on_key(0x41, true, false), (vec![], false));
        assert_eq!(m.on_key(VK_LCONTROL, true, false), (vec![], false));
    }

    #[test]
    fn outcome_is_small_and_copy() {
        // The hook relies on this being a plain value (no heap).
        fn assert_copy<T: Copy>() {}
        assert_copy::<Outcome>();
        assert!(std::mem::size_of::<Outcome>() <= 16);
    }

    #[test]
    fn hotkey_event_roundtrip() {
        for e in [D, U, E, HotkeyEvent::CaptureUpdate, HotkeyEvent::CaptureDone, HotkeyEvent::CaptureCancel, HotkeyEvent::Interrupted] {
            assert_eq!(HotkeyEvent::from_wparam(e as usize), Some(e));
        }
        assert_eq!(HotkeyEvent::from_wparam(0), None);
        assert_eq!(HotkeyEvent::from_wparam(8), None);
    }

    // ---- event stamps ----

    #[test]
    fn stamp_roundtrip() {
        for ms in [0.001, 1.0, 1234.5678, 3.6e6, 1e12] {
            let l = encode_stamp(ms);
            assert!(l > 0, "positive so it survives as an LPARAM");
            assert_eq!(decode_stamp(l), Some(ms));
        }
    }

    #[test]
    fn stamp_zero_and_garbage_mean_none() {
        assert_eq!(encode_stamp(0.0), 0);
        assert_eq!(encode_stamp(-5.0), 0);
        assert_eq!(encode_stamp(f64::NAN), 0);
        assert_eq!(encode_stamp(f64::INFINITY), 0);
        assert_eq!(decode_stamp(0), None);
        assert_eq!(decode_stamp(-1), None);
        assert_eq!(decode_stamp(f64::NAN.to_bits() as isize), None);
        assert_eq!(decode_stamp(f64::INFINITY.to_bits() as isize), None);
    }

    #[test]
    fn event_time_uses_a_plausible_stamp() {
        let now = 50_000.0;
        assert_eq!(event_time(encode_stamp(49_990.5), now), 49_990.5);
        assert_eq!(event_time(encode_stamp(now), now), now);
        assert_eq!(event_time(encode_stamp(now - 10_000.0), now), now - 10_000.0);
    }

    #[test]
    fn event_time_falls_back_to_now() {
        let now = 50_000.0;
        assert_eq!(event_time(0, now), now, "no stamp");
        assert_eq!(event_time(encode_stamp(now + 0.5), now), now, "in the future");
        assert_eq!(event_time(encode_stamp(now - 10_000.5), now), now, "too old");
        assert_eq!(event_time(-7, now), now, "garbage");
    }

    // ---- reset (session lock) ----

    #[test]
    fn reset_cuts_an_active_hold_exactly_once() {
        let mut h = harness("F8");
        assert_eq!(h.press(0x77), (vec![D], true), "swallowed single key");
        assert_eq!(h.m.reset(), Some(U));
        assert!(!h.m.is_active());
        assert_eq!(h.m.reset(), None, "nothing left to cut");
        // The key-up lost on the secure desktop may still arrive later: it must stay silent...
        assert_eq!(h.release_ev(0x77), vec![]);
        // ...and the next press starts cleanly.
        assert_eq!(h.press_ev(0x77), vec![D]);
        assert_eq!(h.release_ev(0x77), vec![U]);
    }

    #[test]
    fn reset_cuts_an_active_combo() {
        let mut h = harness("Control+Super");
        h.press_ev(VK_LCONTROL);
        assert_eq!(h.press_ev(VK_LWIN), vec![D]);
        assert_eq!(h.m.reset(), Some(U));
        assert_eq!(h.m.reset(), None);
    }

    #[test]
    fn reset_when_idle_posts_nothing() {
        let mut h = harness("F8");
        assert_eq!(h.m.reset(), None);
        h.press_ev(0x77);
        h.release_ev(0x77);
        assert_eq!(h.m.reset(), None, "a finished press leaves nothing to cut");
    }

    // ---- desktop smoke (real hook + SendInput) ----

    #[cfg(windows)]
    mod desktop {
        use super::super::*;
        use std::sync::Mutex;
        use std::time::{Duration, Instant};
        use windows::Win32::Foundation::{HWND, LPARAM, LRESULT, WPARAM};
        use windows::Win32::System::LibraryLoader::GetModuleHandleW;
        use windows::Win32::UI::Input::KeyboardAndMouse::{
            INPUT, INPUT_0, INPUT_KEYBOARD, KEYBD_EVENT_FLAGS, KEYBDINPUT, KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP,
            SendInput, VIRTUAL_KEY,
        };
        use windows::Win32::UI::WindowsAndMessaging::{
            CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetClassNameW, GetForegroundWindow,
            HWND_MESSAGE, PM_REMOVE, PeekMessageW, RegisterClassW, WINDOW_EX_STYLE, WINDOW_STYLE, WM_APP, WNDCLASSW,
        };
        use windows::core::w;

        static SEEN: Mutex<Vec<HotkeyEvent>> = Mutex::new(Vec::new());
        // Serialises the two desktop tests: they share the process-global hook state.
        static LOCK: Mutex<()> = Mutex::new(());

        unsafe extern "system" fn wndproc(h: HWND, m: u32, w: WPARAM, l: LPARAM) -> LRESULT {
            if m == WM_APP + 7 {
                if let Some(ev) = HotkeyEvent::from_wparam(w.0) {
                    SEEN.lock().unwrap().push(ev);
                }
                return LRESULT(0);
            }
            // SAFETY: default processing for everything else.
            unsafe { DefWindowProcW(h, m, w, l) }
        }

        fn key_extra(vk: u32, up: bool, extra: usize) -> INPUT {
            let mut flags = if up { KEYEVENTF_KEYUP } else { KEYBD_EVENT_FLAGS(0) };
            if vk == VK_LWIN || vk == VK_RWIN {
                flags |= KEYEVENTF_EXTENDEDKEY;
            }
            INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT { wVk: VIRTUAL_KEY(vk as u16), wScan: 0, dwFlags: flags, time: 0, dwExtraInfo: extra },
                },
            }
        }

        fn send(seq: &[(u32, bool)]) {
            send_extra(seq, 0);
        }

        /// As [`send`], stamping every key with `dwExtraInfo = extra`.
        fn send_extra(seq: &[(u32, bool)], extra: usize) {
            let inputs: Vec<INPUT> = seq.iter().map(|&(vk, up)| key_extra(vk, up, extra)).collect();
            // SAFETY: valid INPUT slice.
            unsafe { SendInput(&inputs, std::mem::size_of::<INPUT>() as i32) };
        }

        fn make_window() -> HWND {
            // SAFETY: registering a private class and creating a message-only window.
            unsafe {
                let hi = GetModuleHandleW(None).unwrap();
                let wc = WNDCLASSW {
                    lpfnWndProc: Some(wndproc),
                    hInstance: hi.into(),
                    lpszClassName: w!("OpenTalkHotkeySmoke"),
                    ..Default::default()
                };
                RegisterClassW(&wc);
                CreateWindowExW(
                    WINDOW_EX_STYLE(0),
                    w!("OpenTalkHotkeySmoke"),
                    w!(""),
                    WINDOW_STYLE(0),
                    0,
                    0,
                    0,
                    0,
                    Some(HWND_MESSAGE),
                    None,
                    Some(hi.into()),
                    None,
                )
                .unwrap()
            }
        }

        /// Pump the window's messages until `want` events arrived or the timeout passes.
        fn pump_until(hwnd: HWND, want: usize, ms: u64) -> Vec<HotkeyEvent> {
            let end = Instant::now() + Duration::from_millis(ms);
            let mut msg = windows::Win32::UI::WindowsAndMessaging::MSG::default();
            while Instant::now() < end {
                // SAFETY: standard PeekMessage pump for our own window.
                unsafe {
                    while PeekMessageW(&mut msg, Some(hwnd), 0, 0, PM_REMOVE).as_bool() {
                        DispatchMessageW(&msg);
                    }
                }
                if SEEN.lock().unwrap().len() >= want {
                    break;
                }
                std::thread::sleep(Duration::from_millis(5));
            }
            std::mem::take(&mut *SEEN.lock().unwrap())
        }

        #[test]
        #[ignore = "desktop: installs a real WH_KEYBOARD_LL hook and injects keys"]
        fn desktop_hook_smoke() {
            if !crate::daemon::paste::require_input_desktop("desktop_hook_smoke") {
                return;
            }
            let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
            let hwnd = make_window();
            set_allow_injected(true);
            start(hwnd.0 as isize, WM_APP + 7, "Control+Shift+F23").expect("hook installs");
            SEEN.lock().unwrap().clear();

            send(&[(VK_LCONTROL, false), (VK_LSHIFT, false), (0x86, false)]);
            let down = pump_until(hwnd, 1, 1500);
            assert_eq!(down, vec![HotkeyEvent::Down], "combo down");
            send(&[(0x86, true), (VK_LSHIFT, true), (VK_LCONTROL, true)]);
            let up = pump_until(hwnd, 1, 1500);
            assert_eq!(up, vec![HotkeyEvent::Up], "combo up");

            // Esc is swallowed and reported only while capture is on.
            set_esc_capture(true);
            send(&[(VK_ESCAPE, false), (VK_ESCAPE, true)]);
            let esc = pump_until(hwnd, 1, 1500);
            assert_eq!(esc, vec![HotkeyEvent::Escape]);
            set_esc_capture(false);
            send(&[(VK_ESCAPE, false), (VK_ESCAPE, true)]);
            assert!(pump_until(hwnd, 1, 300).is_empty(), "esc ignored when capture is off");

            // Suspended: nothing arrives.
            set_suspended(true);
            send(&[(VK_LCONTROL, false), (VK_LSHIFT, false), (0x86, false), (0x86, true), (VK_LSHIFT, true), (VK_LCONTROL, true)]);
            assert!(pump_until(hwnd, 1, 300).is_empty(), "suspended");
            set_suspended(false);

            // Live reconfiguration.
            set_hotkey("F22").unwrap();
            send(&[(0x85, false), (0x85, true)]);
            assert_eq!(pump_until(hwnd, 2, 1500), vec![HotkeyEvent::Down, HotkeyEvent::Up]);

            set_allow_injected(false);
            send(&[(0x85, false), (0x85, true)]);
            assert!(pump_until(hwnd, 1, 300).is_empty(), "injected ignored again");

            stop();
            // SAFETY: destroying the window created above on this thread.
            unsafe {
                let _ = DestroyWindow(hwnd);
            }
        }

        /// With injected input allowed (as a benchmark instance does), our own paste keystrokes
        /// (`dwExtraInfo` = `PASTE_EXTRA_INFO`) must still never reach the matcher, or a paste of
        /// Ctrl+V would re-trigger a Ctrl+V hotkey. The same combo from anyone else does.
        /// Needs an input desktop; unverified while the workstation is locked.
        #[test]
        #[ignore = "desktop: installs a real WH_KEYBOARD_LL hook and injects the paste chord"]
        fn desktop_injected_paste_keys_are_filtered() {
            if !crate::daemon::paste::require_input_desktop("desktop_injected_paste_keys_are_filtered") {
                return;
            }
            let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
            let hwnd = make_window();
            set_allow_injected(true);
            let started = start(hwnd.0 as isize, WM_APP + 7, "Control+V");
            let chord = [(VK_LCONTROL, false), (b'V' as u32, false), (b'V' as u32, true), (VK_LCONTROL, true)];
            let mut outcome = None;
            if started.is_ok() {
                SEEN.lock().unwrap().clear();
                // Our own paste chord: the hook must not post anything.
                send_extra(&chord, crate::daemon::paste::PASTE_EXTRA_INFO);
                let own = pump_until(hwnd, 1, 400);
                // The identical chord without the stamp is a real hotkey press.
                send_extra(&chord, 0);
                let plain = pump_until(hwnd, 2, 1500);
                outcome = Some((own, plain));
            }
            // Always restore the global hook state before asserting.
            stop();
            set_allow_injected(false);
            // SAFETY: destroying the window created above on this thread.
            unsafe {
                let _ = DestroyWindow(hwnd);
            }
            started.expect("hook installs");
            let (own, plain) = outcome.expect("ran");
            assert!(own.is_empty(), "paste-stamped keys reached the matcher: {own:?}");
            assert_eq!(plain, vec![HotkeyEvent::Down, HotkeyEvent::Up], "an unstamped chord must trigger");
        }

        /// `stop()` must wait for the old hook thread, or an immediate `start()` sees it alive,
        /// skips installing a new hook, and the dying thread takes the only hook with it.
        #[test]
        #[ignore = "desktop: installs and removes a real WH_KEYBOARD_LL hook repeatedly"]
        fn desktop_hook_stop_then_start_is_reliable() {
            if !crate::daemon::paste::require_input_desktop("desktop_hook_stop_then_start_is_reliable") {
                return;
            }
            let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
            let hwnd = make_window();
            set_allow_injected(true);
            for round in 0..20 {
                start(hwnd.0 as isize, WM_APP + 7, "F22").expect("hook installs");
                SEEN.lock().unwrap().clear();
                send(&[(0x85, false), (0x85, true)]);
                let got = pump_until(hwnd, 2, 1500);
                assert_eq!(got, vec![HotkeyEvent::Down, HotkeyEvent::Up], "round {round}");
                stop();
            }
            // Idempotent.
            stop();
            set_allow_injected(false);
            // SAFETY: destroying the window created above on this thread.
            unsafe {
                let _ = DestroyWindow(hwnd);
            }
        }

        /// Pump every message of the calling thread for `ms` (an EDIT control needs its own).
        fn pump_thread(ms: u64) {
            let end = Instant::now() + Duration::from_millis(ms);
            let mut msg = windows::Win32::UI::WindowsAndMessaging::MSG::default();
            while Instant::now() < end {
                // SAFETY: standard PeekMessage pump for windows owned by this thread.
                unsafe {
                    while PeekMessageW(&mut msg, None, 0, 0, PM_REMOVE).as_bool() {
                        let _ = windows::Win32::UI::WindowsAndMessaging::TranslateMessage(&msg);
                        DispatchMessageW(&msg);
                    }
                }
                std::thread::sleep(Duration::from_millis(5));
            }
        }

        /// Top-level EDIT control that owns the keyboard focus; `None` if Windows refuses to
        /// hand it the foreground (locked session, focus-stealing prevention).
        fn make_focused_edit() -> Option<HWND> {
            use windows::Win32::UI::Input::KeyboardAndMouse::SetFocus;
            use windows::Win32::UI::WindowsAndMessaging::{SetForegroundWindow, WS_BORDER, WS_POPUP, WS_VISIBLE};
            // SAFETY: creating, focusing and later destroying a window on this thread.
            unsafe {
                let hi = GetModuleHandleW(None).ok()?;
                let edit = CreateWindowExW(
                    WINDOW_EX_STYLE(0),
                    w!("EDIT"),
                    w!(""),
                    WS_POPUP | WS_VISIBLE | WS_BORDER,
                    200,
                    200,
                    300,
                    80,
                    None,
                    None,
                    Some(hi.into()),
                    None,
                )
                .ok()?;
                use windows::Win32::System::Threading::{AttachThreadInput, GetCurrentThreadId};
                use windows::Win32::UI::WindowsAndMessaging::{GetWindowThreadProcessId, SwitchToThisWindow};
                for _ in 0..5 {
                    // A bare Alt tap lifts the foreground lock; attaching to the current
                    // foreground thread's input queue lets SetForegroundWindow succeed.
                    send(&[(VK_MENU, false), (VK_MENU, true)]);
                    let fg_thread = GetWindowThreadProcessId(GetForegroundWindow(), None);
                    let me = GetCurrentThreadId();
                    let attached = fg_thread != 0 && fg_thread != me && AttachThreadInput(me, fg_thread, true).as_bool();
                    SwitchToThisWindow(edit, true);
                    let _ = SetForegroundWindow(edit);
                    let _ = SetFocus(Some(edit));
                    if attached {
                        let _ = AttachThreadInput(me, fg_thread, false);
                    }
                    pump_thread(250);
                    if GetForegroundWindow() == edit {
                        return Some(edit);
                    }
                }
                let _ = DestroyWindow(edit);
                None
            }
        }

        fn edit_text(edit: HWND) -> String {
            let mut buf = [0u16; 64];
            // SAFETY: buffer is valid for the call; `edit` is our own window.
            let n = unsafe { windows::Win32::UI::WindowsAndMessaging::GetWindowTextW(edit, &mut buf) };
            String::from_utf16_lossy(&buf[..n.max(0) as usize])
        }

        /// Types `combo` then a letter into a focused EDIT and returns what the control got.
        fn typed_after_combo(edit: HWND, release_main_first: bool) -> String {
            send(&[(VK_LCONTROL, false), (VK_LSHIFT, false), (VK_SPACE, false)]);
            pump_thread(60);
            send(&[(VK_SPACE, false), (VK_SPACE, false)]); // two auto-repeats
            pump_thread(60);
            if release_main_first {
                send(&[(VK_SPACE, true), (VK_LSHIFT, true), (VK_LCONTROL, true)]);
            } else {
                send(&[(VK_LSHIFT, true), (VK_LCONTROL, true), (VK_SPACE, true)]);
            }
            pump_thread(60);
            send(&[(b'X' as u32, false), (b'X' as u32, true)]);
            pump_thread(150);
            edit_text(edit)
        }

        /// Ctrl+Shift+Space must fire the hotkey without the focused app ever seeing the space.
        /// Uses a focused Win32 EDIT in this process (modern Notepad exposes no readable text).
        #[test]
        #[ignore = "desktop: installs a real WH_KEYBOARD_LL hook, takes the foreground and injects keys"]
        fn desktop_main_key_not_typed_into_focused_app() {
            if !crate::daemon::paste::require_input_desktop("desktop_main_key_not_typed_into_focused_app") {
                return;
            }
            let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
            let hwnd = make_window();
            let Some(edit) = make_focused_edit() else {
                eprintln!("skipped: could not take the foreground");
                // SAFETY: destroying the window created above on this thread.
                unsafe {
                    let _ = DestroyWindow(hwnd);
                }
                return;
            };
            set_allow_injected(true);
            start(hwnd.0 as isize, WM_APP + 7, "Control+Shift+Space").expect("hook installs");
            SEEN.lock().unwrap().clear();

            for release_main_first in [true, false] {
                // SAFETY: clearing our own EDIT's text.
                unsafe {
                    let _ = windows::Win32::UI::WindowsAndMessaging::SetWindowTextW(edit, w!(""));
                }
                let text = typed_after_combo(edit, release_main_first);
                let seen = pump_until(hwnd, 2, 500);
                assert_eq!(text, "x", "edit got more than the control letter (release_main_first={release_main_first})");
                assert_eq!(seen, vec![HotkeyEvent::Down, HotkeyEvent::Up], "hotkey events");
            }

            stop();
            set_allow_injected(false);
            // SAFETY: destroying the windows created above on this thread.
            unsafe {
                let _ = DestroyWindow(edit);
                let _ = DestroyWindow(hwnd);
            }
        }

        fn foreground_class() -> String {
            let mut buf = [0u16; 128];
            // SAFETY: buffer is valid for the call.
            let n = unsafe {
                let h = GetForegroundWindow();
                GetClassNameW(h, &mut buf)
            };
            String::from_utf16_lossy(&buf[..n.max(0) as usize])
        }

        /// A bare Win key-up opens Start; modifier chords never do, so the mask is exercised
        /// with a Win-only hotkey. `mask` off is the negative control (Start must open).
        fn start_menu_opens(mask: bool) -> bool {
            let hwnd = make_window();
            set_allow_injected(true);
            start(hwnd.0 as isize, WM_APP + 7, "RightWin").expect("hook installs");
            set_start_menu_mask(mask);
            SEEN.lock().unwrap().clear();

            send(&[(VK_RWIN, false)]);
            assert_eq!(pump_until(hwnd, 1, 1500), vec![HotkeyEvent::Down]);
            send(&[(VK_RWIN, true)]);
            assert_eq!(pump_until(hwnd, 1, 1500), vec![HotkeyEvent::Up]);
            std::thread::sleep(Duration::from_millis(600));
            let class = foreground_class();
            let opened = matches!(class.as_str(), "Windows.UI.Core.CoreWindow" | "XamlExplorerHostIslandWindow");
            if opened {
                send(&[(VK_ESCAPE, false), (VK_ESCAPE, true)]);
                std::thread::sleep(Duration::from_millis(400));
            }
            set_start_menu_mask(true);
            set_allow_injected(false);
            stop();
            // SAFETY: destroying the window created above on this thread.
            unsafe {
                let _ = DestroyWindow(hwnd);
            }
            opened
        }

        #[test]
        #[ignore = "desktop: injects a RightWin tap and checks the Start menu stayed closed"]
        fn desktop_start_menu_mask() {
            if !crate::daemon::paste::require_input_desktop("desktop_start_menu_mask") {
                return;
            }
            let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
            assert!(!start_menu_opens(true), "Start menu opened despite the mask");
        }

        #[test]
        #[ignore = "desktop: negative control, opens the Start menu briefly"]
        fn desktop_start_menu_opens_without_mask() {
            if !crate::daemon::paste::require_input_desktop("desktop_start_menu_opens_without_mask") {
                return;
            }
            let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
            assert!(start_menu_opens(false), "control: a bare Win tap should open Start");
        }
    }
}

#[cfg(test)]
mod capture_tests {
    use super::*;
    use std::cell::RefCell;
    use std::collections::HashSet;
    use std::rc::Rc;

    type Down = Rc<RefCell<HashSet<u32>>>;

    struct Fake(Down);
    impl KeyState for Fake {
        fn is_down(&self, vk: u32) -> bool {
            self.0.borrow().contains(&vk)
        }
    }

    /// A matcher with a dictation hotkey, in capture mode.
    fn capturing(spec: &str) -> Matcher<Fake> {
        let down: Down = Rc::default();
        let mut m = Matcher::with_keys(Fake(down), parse(spec).unwrap());
        m.begin_capture(CAPTURE_LIMIT_MS);
        m
    }

    fn press(m: &mut Matcher<Fake>, keys: &[u32]) -> Vec<HotkeyEvent> {
        let mut evs = Vec::new();
        for &k in keys {
            evs.extend(m.step(k, true, false).events());
        }
        for &k in keys.iter().rev() {
            evs.extend(m.step(k, false, false).events());
        }
        evs
    }

    fn result(m: &Matcher<Fake>) -> Option<Captured> {
        m.capture_result()
    }

    #[test]
    fn modifier_only_combo_with_win() {
        let mut m = capturing("F8");
        press(&mut m, &[VK_LCONTROL, VK_LWIN]);
        assert_eq!(result(&m), Some(Captured::Combo("Control+Super".into())));
    }

    #[test]
    fn right_variants_collapse_and_order_is_canonical() {
        let mut m = capturing("F8");
        press(&mut m, &[VK_RWIN, VK_RSHIFT, VK_RCONTROL, 0x20]);
        assert_eq!(result(&m), Some(Captured::Combo("Control+Shift+Super+Space".into())));
    }

    #[test]
    fn function_key_alone_and_letter_combo() {
        let mut m = capturing("F8");
        press(&mut m, &[0x77]);
        assert_eq!(result(&m), Some(Captured::Combo("F8".into())));
        let mut m = capturing("F8");
        press(&mut m, &[VK_MENU, 0x52]);
        assert_eq!(result(&m), Some(Captured::Combo("Alt+R".into())));
    }

    #[test]
    #[cfg(target_os = "macos")]
    fn fn_alone_is_recorded_but_not_with_another_key() {
        let mut m = capturing("F8");
        press(&mut m, &[VK_FN]);
        assert_eq!(result(&m), Some(Captured::Combo("Fn".into())));
        // The F-keys of a Mac need Fn held.
        let mut m = capturing("F8");
        press(&mut m, &[VK_FN, 0x78]);
        assert_eq!(result(&m), Some(Captured::Combo("F9".into())));
    }

    #[test]
    fn escape_alone_cancels_but_with_modifier_is_a_key() {
        let mut m = capturing("F8");
        let evs: Vec<_> = m.step(VK_ESCAPE, true, false).events().collect();
        assert_eq!(evs, vec![HotkeyEvent::CaptureCancel]);
        assert_eq!(result(&m), Some(Captured::Cancelled));
        let mut m = capturing("F8");
        press(&mut m, &[VK_CONTROL, VK_ESCAPE]);
        assert_eq!(result(&m), Some(Captured::Combo("Control+Escape".into())));
    }

    #[test]
    fn unknown_release_is_not_swallowed() {
        let mut m = capturing("F8");
        assert!(!m.step(VK_LCONTROL, false, false).swallow, "a key-up without a seen key-down must pass through");
        assert!(m.step(VK_LCONTROL, true, false).swallow);
    }

    #[test]
    fn result_only_after_all_keys_released() {
        let mut m = capturing("F8");
        m.step(VK_LCONTROL, true, false);
        m.step(VK_LWIN, true, false);
        m.step(VK_LWIN, false, false);
        assert!(result(&m).is_none(), "Ctrl is still down");
        let evs: Vec<_> = m.step(VK_LCONTROL, false, false).events().collect();
        assert_eq!(evs, vec![HotkeyEvent::CaptureDone]);
        assert!(result(&m).is_some());
    }

    #[test]
    fn every_key_is_swallowed_and_the_dictation_hotkey_is_inactive_while_capturing() {
        let mut m = capturing("Control+Super");
        for (vk, down) in [(VK_LCONTROL, true), (VK_LWIN, true), (0x41, true), (0x41, false), (VK_LWIN, false), (VK_LCONTROL, false)] {
            let o = m.step(vk, down, false);
            assert!(o.swallow, "vk {vk:#x} down={down}");
            assert!(o.events().all(|e| matches!(e, HotkeyEvent::CaptureUpdate | HotkeyEvent::CaptureDone)), "never a dictation event");
        }
    }

    #[test]
    fn preview_follows_the_keys_and_auto_repeat_posts_nothing() {
        let mut m = capturing("F8");
        let first: Vec<_> = m.step(VK_LCONTROL, true, false).events().collect();
        assert_eq!(first, vec![HotkeyEvent::CaptureUpdate]);
        assert_eq!(m.capture_preview(), "Control");
        assert_eq!(m.step(VK_LCONTROL, true, false).events().count(), 0, "repeat");
        m.step(0x42, true, false);
        assert_eq!(m.capture_preview(), "Control+B");
        m.step(0x43, true, false);
        assert_eq!(m.capture_preview(), "Control+C", "the newest main key wins");
    }

    #[test]
    fn rearm_records_a_second_gesture() {
        let mut m = capturing("F8");
        press(&mut m, &[0x41]);
        assert_eq!(result(&m), Some(Captured::Combo("A".into())));
        m.capture_rearm();
        assert!(result(&m).is_none());
        press(&mut m, &[VK_LCONTROL, 0x42]);
        assert_eq!(result(&m), Some(Captured::Combo("Control+B".into())));
    }

    #[test]
    fn injected_keys_are_ignored_by_capture() {
        let mut m = capturing("F8");
        let o = m.step(0x41, true, true);
        assert!(!o.swallow);
        assert_eq!(o.events().count(), 0);
        assert!(m.capture_preview().is_empty());
    }

    #[test]
    fn normal_matching_resumes_with_no_press_in_flight_after_end_capture() {
        let mut m = capturing("F8");
        m.step(0x77, true, false); // F8 recorded, not matched
        assert!(!m.is_active(), "capture never starts a dictation press");
        m.end_capture();
        assert!(!m.capture_active());
        assert!(!m.is_active());
        // Its release (swallowed press) is still eaten, then F8 works as a hotkey again.
        assert!(m.step(0x77, false, false).swallow);
        let down = m.step(0x77, true, false);
        assert_eq!(down.events().collect::<Vec<_>>(), vec![HotkeyEvent::Down]);
        assert!(down.swallow);
        let up = m.step(0x77, false, false);
        assert_eq!(up.events().collect::<Vec<_>>(), vec![HotkeyEvent::Up]);
    }

    #[test]
    fn begin_capture_cuts_a_press_in_flight() {
        let down: Down = Rc::default();
        let mut m = Matcher::with_keys(Fake(down), parse("F8").unwrap());
        assert_eq!(m.step(0x77, true, false).events().collect::<Vec<_>>(), vec![HotkeyEvent::Down]);
        assert_eq!(m.begin_capture(CAPTURE_LIMIT_MS), Some(HotkeyEvent::Up), "the owed Up is returned");
        assert!(!m.is_active());
    }

    #[test]
    fn an_expired_capture_ends_itself_and_lets_the_key_through() {
        let down: Down = Rc::default();
        let mut m = Matcher::with_keys(Fake(down), parse("F8").unwrap());
        // The clock starts at its first reading, and a deadline of 0 or less means "none".
        crate::core::timing::now_ms();
        std::thread::sleep(std::time::Duration::from_millis(2));
        m.begin_capture(-1.0); // already past
        let o = m.step(0x41, true, false);
        assert!(!o.swallow);
        assert_eq!(o.events().collect::<Vec<_>>(), vec![HotkeyEvent::CaptureCancel]);
        assert!(!m.capture_active());
    }

    #[test]
    fn the_hook_side_checks_agree_with_the_naming_code() {
        for vk in 0u32..=0xFF {
            assert_eq!(is_nameable(vk), key_name(vk).is_some(), "vk {vk:#x}");
        }
        // `usable` is `accelerator().is_some()` for every kind of recording.
        for (mods, main) in [(&[][..], 0u32), (&[VK_CONTROL][..], 0), (&[VK_LWIN, VK_SHIFT][..], 0), (&[][..], 0x41), (&[VK_MENU][..], 0x77), (&[][..], 0xFF), (&[VK_CONTROL][..], 0xFF)] {
            let mut c = Capture::new();
            for m in mods {
                c.seen.insert(*m);
            }
            if main != 0 {
                c.seen.insert(main);
                c.last_main = main as u8;
            }
            assert_eq!(c.usable(), c.accelerator().is_some(), "{mods:?} + {main:#x}");
        }
    }

    #[test]
    fn capture_state_is_fixed_size() {
        // The hook copies no heap data: the whole recorder is plain bytes.
        assert!(size_of::<Capture>() <= 96, "{}", size_of::<Capture>());
    }

    #[test]
    fn every_nameable_key_is_accepted_by_the_daemon_parser() {
        for vk in 0u32..=0xFF {
            if modifier_of(vk).is_some() {
                continue;
            }
            if let Some(name) = key_name(vk) {
                let accel = format!("Control+{name}");
                let spec = parse(&accel).unwrap_or_else(|e| panic!("vk {vk:#x} -> {accel}: {e}"));
                assert!(spec.ctrl && spec.vk.is_some(), "{accel}");
            }
        }
    }

    #[test]
    fn captured_combos_survive_a_parse_round_trip() {
        let mut m = capturing("F8");
        press(&mut m, &[VK_LCONTROL, VK_LSHIFT, VK_LMENU, VK_LWIN, 0x41]);
        let Some(Captured::Combo(a)) = result(&m) else { panic!("no combo") };
        let spec = parse(&a).expect("daemon parses it");
        assert!(spec.ctrl && spec.shift && spec.alt && spec.win);
        assert_eq!(spec.vk, Some(0x41));
        assert_eq!(validate(&a), None);
    }

    #[test]
    fn labels_and_validation() {
        assert_eq!(label("Control+Super"), format!("Ctrl + {WIN_LABEL}"));
        assert!(validate("Control+Super").is_none());
        assert!(validate("F8").is_none());
        assert!(validate("A").is_some());
        assert!(validate("Control").is_some());
    }

    #[test]
    fn key_names() {
        assert_eq!(key_name(0x41).as_deref(), Some("A"));
        assert_eq!(key_name(0x78).as_deref(), Some("F9"));
        assert_eq!(key_name(0xC0).as_deref(), Some("`"));
        assert_eq!(key_name(0xFF), None);
    }

    #[test]
    fn capture_events_round_trip_through_wparam() {
        for ev in [HotkeyEvent::Down, HotkeyEvent::Up, HotkeyEvent::Escape, HotkeyEvent::CaptureUpdate, HotkeyEvent::CaptureDone, HotkeyEvent::CaptureCancel, HotkeyEvent::Interrupted] {
            assert_eq!(HotkeyEvent::from_wparam(ev as usize), Some(ev));
        }
        assert_eq!(HotkeyEvent::from_wparam(0), None);
        assert_eq!(HotkeyEvent::from_wparam(8), None);
    }

    /// Real hook + synthetic keys (Windows desktop only).
    #[test]
    #[cfg(windows)]
    #[ignore = "installs the global keyboard hook and injects keys"]
    fn desktop_matcher_capture_ctrl_win_and_f8() {
        use windows::Win32::UI::Input::KeyboardAndMouse::{KEYBD_EVENT_FLAGS, KEYEVENTF_KEYUP, keybd_event};
        if !crate::daemon::paste::require_input_desktop("desktop_matcher_capture_ctrl_win_and_f8") {
            return;
        }
        fn key(vk: u8, down: bool) {
            // SAFETY: plain synthetic key event; no pointers involved.
            unsafe { keybd_event(vk, 0, if down { KEYBD_EVENT_FLAGS(0) } else { KEYEVENTF_KEYUP }, 0) };
            std::thread::sleep(std::time::Duration::from_millis(40));
        }
        fn wait() -> Option<Captured> {
            for _ in 0..100 {
                if let Some(r) = capture_result() {
                    return Some(r);
                }
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
            None
        }
        set_allow_injected(true);
        begin_capture();
        key(0xA2, true);
        key(0x5B, true);
        key(0x5B, false);
        key(0xA2, false);
        let first = wait();
        capture_rearm();
        key(0x77, true);
        key(0x77, false);
        let second = wait();
        end_capture();
        set_allow_injected(false);
        assert_eq!(first, Some(Captured::Combo("Control+Super".into())));
        assert_eq!(second, Some(Captured::Combo("F8".into())));
    }
}
