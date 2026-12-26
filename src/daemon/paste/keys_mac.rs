//! Keystrokes: Cmd+V on any keyboard layout, text typed as keyboard events, and the physical state of
//! the modifier keys.
use std::ffi::c_void;
use std::ptr::NonNull;
use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::time::Duration;

use objc2::MainThreadMarker;
use objc2_core_foundation::{CFData, CFRetained, CFString, CFType};
use objc2_core_graphics::{CGEvent, CGEventField, CGEventFlags, CGEventSource, CGEventSourceStateID, CGEventTapLocation};
use objc2_foundation::NSString;

/// Stamped on every event we post ("OTPS", `kCGEventSourceUserData`), so our own event tap can tell
/// them from the user's keys.
pub const PASTE_EXTRA_INFO: i64 = 0x4F54_5053;

/// `kVK_ANSI_V` and `kVK_Command`.
const ANSI_V: u16 = 9;
const COMMAND: u16 = 0x37;
/// `NX_DEVICELCMDKEYMASK`: some apps (Flutter) look at the left / right bit, not at the general flag.
const LEFT_COMMAND_BIT: u64 = 0x8;

#[link(name = "Carbon", kind = "framework")]
unsafe extern "C" {
    static kTISPropertyUnicodeKeyLayoutData: &'static CFString;
    static kTISPropertyInputSourceType: &'static CFString;
    static kTISTypeKeyboardLayout: &'static CFString;
    fn TISCopyCurrentKeyboardInputSource() -> *mut CFType;
    fn TISCopyCurrentKeyboardLayoutInputSource() -> *mut CFType;
    fn TISCopyCurrentASCIICapableKeyboardLayoutInputSource() -> *mut CFType;
    fn TISGetInputSourceProperty(source: &CFType, key: &CFString) -> *const c_void;
    fn LMGetKbdType() -> u8;
    fn UCKeyTranslate(
        layout: *const c_void,
        key: u16,
        action: u16,
        modifiers: u32,
        keyboard: u32,
        options: u32,
        dead: *mut u32,
        max: usize,
        len: *mut usize,
        out: *mut u16,
    ) -> i32;
}

static V_KEY: AtomicU16 = AtomicU16::new(ANSI_V);
static INPUT_METHOD: AtomicBool = AtomicBool::new(false);

/// Learn which key gives "v" with Command held, and whether an input method (Chinese, Japanese, ...)
/// is composing what is typed. Every paste asks again, so a layout switch needs no notification. Does
/// nothing off the main thread, where macOS kills a process that uses these calls.
pub fn refresh_v_key() {
    if MainThreadMarker::new().is_none() {
        return;
    }
    // SAFETY: on the main thread; the TISCopy* functions return a +1 reference or null.
    let copy = |f: unsafe extern "C" fn() -> *mut CFType| NonNull::new(unsafe { f() }).map(|p| unsafe { CFRetained::from_raw(p) });
    let key = copy(TISCopyCurrentKeyboardLayoutInputSource)
        .and_then(|s| v_in(&s))
        .or_else(|| copy(TISCopyCurrentASCIICapableKeyboardLayoutInputSource).and_then(|s| v_in(&s)));
    V_KEY.store(key.unwrap_or(ANSI_V), Ordering::Relaxed);
    let composing = copy(TISCopyCurrentKeyboardInputSource).is_some_and(|s| {
        // SAFETY: as above; the type property is a CFString owned by the source, which is alive.
        let kind = unsafe { TISGetInputSourceProperty(&s, kTISPropertyInputSourceType).cast::<CFString>().as_ref() };
        // SAFETY: an immutable constant of the framework.
        kind.is_some_and(|k| k != unsafe { kTISTypeKeyboardLayout })
    });
    INPUT_METHOD.store(composing, Ordering::Relaxed);
}

/// The key that gives "v" with Command held in this layout: 9 on most, 47 on Dvorak, 9 again on
/// "Dvorak - QWERTY Command". `None` for input methods without a layout of their own.
fn v_in(source: &CFType) -> Option<u16> {
    // SAFETY: main thread; the CFData belongs to `source`, which outlives its use.
    let data = unsafe { TISGetInputSourceProperty(source, kTISPropertyUnicodeKeyLayoutData).cast::<CFData>().as_ref() }?;
    let layout = data.byte_ptr().cast::<c_void>();
    // SAFETY: no preconditions.
    let keyboard = u32::from(unsafe { LMGetKbdType() });
    (0u16..128).find(|&key| {
        let (mut dead, mut len, mut out) = (0u32, 0usize, [0u16; 4]);
        // kUCKeyActionDisplay, cmdKey >> 8, kUCKeyTranslateNoDeadKeysMask
        // SAFETY: `layout` is the layout data above; `out` holds the 4 units it is said to.
        let rc = unsafe { UCKeyTranslate(layout, key, 3, 1, keyboard, 1, &mut dead, out.len(), &mut len, out.as_mut_ptr()) };
        rc == 0 && len == 1 && out[0] == u16::from(b'v')
    })
}

/// Whether an input method would compose typed text (as of the last [`refresh_v_key`]).
pub fn input_method_active() -> bool {
    INPUT_METHOD.load(Ordering::Relaxed)
}

/// Command, Shift, Control, Option or Fn is physically down (Caps Lock does not count). The hardware
/// state, which our own events and a swallowed hotkey do not change.
pub fn modifiers_held() -> bool {
    let any = CGEventFlags::MaskCommand
        | CGEventFlags::MaskShift
        | CGEventFlags::MaskControl
        | CGEventFlags::MaskAlternate
        | CGEventFlags::MaskSecondaryFn;
    CGEventSource::flags_state(CGEventSourceStateID::HIDSystemState).intersects(any)
}

/// An event source that shares no state with the real keyboard and does not hold it back.
fn source() -> Option<CFRetained<CGEventSource>> {
    let src = CGEventSource::new(CGEventSourceStateID::Private)?;
    CGEventSource::set_local_events_suppression_interval(Some(&src), 0.0);
    Some(src)
}

fn key_event(src: &CGEventSource, key: u16, down: bool, flags: CGEventFlags) -> Option<CFRetained<CGEvent>> {
    let e = CGEvent::new_keyboard_event(Some(src), key, down)?;
    CGEvent::set_flags(Some(&e), flags);
    CGEvent::set_integer_value_field(Some(&e), CGEventField::EventSourceUserData, PASTE_EXTRA_INFO);
    Some(e)
}

/// The events of one Cmd+V. `whole` also presses and releases Command itself, for remote desktops and
/// virtual machines, which follow every key instead of the flags of the "v".
fn chord(whole: bool) -> Option<Vec<CFRetained<CGEvent>>> {
    let src = source()?;
    let v = V_KEY.load(Ordering::Relaxed);
    let cmd = CGEventFlags::MaskCommand | CGEventFlags(LEFT_COMMAND_BIT);
    let mut keys = vec![(v, true, cmd), (v, false, cmd)];
    if whole {
        keys.insert(0, (COMMAND, true, cmd));
        keys.push((COMMAND, false, CGEventFlags(0)));
    }
    keys.into_iter().map(|(key, down, flags)| key_event(&src, key, down, flags)).collect()
}

/// Press Cmd+V in the frontmost app. `false`: nothing was sent.
pub fn send_paste(whole: bool) -> bool {
    let Some(events) = chord(whole) else { return false };
    for (i, e) in events.iter().enumerate() {
        if i > 0 {
            std::thread::sleep(Duration::from_millis(8));
        }
        CGEvent::post(CGEventTapLocation::SessionEventTap, Some(e));
    }
    true
}

/// UTF-16 units one keyboard event can carry.
const EVENT_UNITS: usize = 20;
/// Longer text is pasted even where typing is preferred: it would take too long.
const MAX_TYPED: usize = 2000;

/// Whether `text` survives being typed: line breaks and tabs would press buttons and submit forms.
pub fn typeable(text: &str) -> bool {
    text.encode_utf16().count() <= MAX_TYPED && !text.contains(char::is_control)
}

/// `text` in pieces of at most [`EVENT_UNITS`], cut between characters as the user sees them.
fn pieces(text: &str) -> Vec<Vec<u16>> {
    let units: Vec<u16> = text.encode_utf16().collect();
    let ns = NSString::from_str(text);
    let (mut out, mut at) = (Vec::new(), 0);
    while at < units.len() {
        let mut end = (at + EVENT_UNITS).min(units.len());
        if end < units.len() {
            let start = ns.rangeOfComposedCharacterSequenceAtIndex(end).location;
            if start > at {
                end = start.min(end);
            } else if (0xDC00..0xE000).contains(&units[end]) {
                end -= 1; // one character longer than an event: at least keep its surrogate pairs whole
            }
        }
        out.push(units[at..end].to_vec());
        at = end;
    }
    out
}

/// Type `text` into the app `pid`. `false`: nothing was sent.
pub fn type_text(pid: libc::pid_t, text: &str) -> bool {
    let Some(src) = source() else { return false };
    let events: Option<Vec<_>> = pieces(text)
        .iter()
        .flat_map(|p| [true, false].map(|down| (p, down)))
        .map(|(p, down)| {
            let e = key_event(&src, 0, down, CGEventFlags(0))?;
            // SAFETY: pointer and length describe `p`; the event copies it.
            unsafe { CGEvent::keyboard_set_unicode_string(Some(&e), p.len() as _, p.as_ptr()) };
            Some(e)
        })
        .collect();
    let Some(events) = events else { return false };
    for pair in events.chunks(2) {
        for e in pair {
            CGEvent::post_to_pid(pid, Some(e));
        }
        std::thread::sleep(Duration::from_millis(2));
    }
    true
}

/// The "v" key of an installed keyboard layout, selected or not (main thread).
#[cfg(test)]
pub fn v_key_of(layout_id: &str) -> Option<u16> {
    use objc2_core_foundation::{CFArray, CFDictionary};
    #[link(name = "Carbon", kind = "framework")]
    unsafe extern "C" {
        static kTISPropertyInputSourceID: &'static CFString;
        fn TISCreateInputSourceList(properties: &CFDictionary, all_installed: u8) -> *mut CFArray;
    }
    MainThreadMarker::new()?;
    // SAFETY: main thread; the filter is a CFString -> CFString dictionary and the list is +1.
    let list = unsafe {
        let id = CFString::from_str(layout_id);
        let filter = CFDictionary::<CFString, CFType>::from_slices(&[kTISPropertyInputSourceID], &[id.as_ref()]);
        CFRetained::from_raw(NonNull::new(TISCreateInputSourceList(filter.as_opaque(), 1))?)
    };
    // SAFETY: the list holds TISInputSourceRefs, which are CF objects.
    let list = unsafe { list.cast_unchecked::<CFType>() };
    v_in(&*list.get(0)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typed_text_is_cut_between_characters() {
        assert!(pieces("").is_empty());
        assert_eq!(pieces("hello"), vec!["hello".encode_utf16().collect::<Vec<_>>()]);
        // an accent and an emoji family that would straddle the 20 unit limit
        for tail in ["e\u{301}", "\u{1f468}\u{200d}\u{1f469}\u{200d}\u{1f467}"] {
            let text = format!("{}{tail} end", "a".repeat(19));
            let p = pieces(&text);
            assert_eq!(p[0].len(), 19, "{text}");
            assert!(p[1].starts_with(&tail.encode_utf16().collect::<Vec<_>>()));
            assert_eq!(String::from_utf16(&p.concat()).unwrap(), text);
        }
        // one endless character still goes through, in whole code points
        let zalgo = format!("a{}", "\u{1d165}".repeat(30));
        let p = pieces(&zalgo);
        assert!(p.iter().all(|p| p.len() <= EVENT_UNITS && String::from_utf16(p).is_ok()), "{p:?}");
        assert_eq!(String::from_utf16(&p.concat()).unwrap(), zalgo);
    }

    #[test]
    fn only_short_single_line_text_is_typed() {
        assert!(typeable("Hello, w\u{f6}rld. "));
        assert!(!typeable("two\nlines") && !typeable("a\tb"));
        assert!(typeable(&"x".repeat(MAX_TYPED)) && !typeable(&"x".repeat(MAX_TYPED + 1)));
    }

    #[test]
    fn the_chord_is_tagged_and_holds_command() {
        let events = |whole| -> Vec<(i64, bool, i64)> {
            let all = chord(whole).expect("events");
            all.iter()
                .map(|e| {
                    let e = Some(&**e);
                    let field = |f| CGEvent::integer_value_field(e, f);
                    (field(CGEventField::KeyboardEventKeycode), CGEvent::flags(e).contains(CGEventFlags::MaskCommand), field(CGEventField::EventSourceUserData))
                })
                .collect()
        };
        let v = i64::from(V_KEY.load(Ordering::Relaxed));
        assert_eq!(events(false), vec![(v, true, PASTE_EXTRA_INFO), (v, true, PASTE_EXTRA_INFO)]);
        let all = events(true);
        assert_eq!((all.len(), all[0].0, all[3]), (4, i64::from(COMMAND), (i64::from(COMMAND), false, PASTE_EXTRA_INFO)));
    }
}
