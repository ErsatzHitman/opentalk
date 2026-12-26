//! Pure half of the macOS shell: CGKeyCode -> the matcher's virtual-key codes, and what a
//! `flagsChanged` event says about each modifier.
//!
//! A Mac keycode names a position on the keyboard, a virtual-key code the character the layout puts
//! there, so printable keys go through a table built from the current layout ([`layout_table`]).
use crate::daemon::hotkey::*;

/// A key the matcher has no name for. It still counts as "another key went down", and capture mode
/// refuses it the way it refuses an unnameable key on Windows.
pub const VK_UNMAPPED: u32 = 0xFF;

pub const KC_CAPS_LOCK: u16 = 0x39;
pub const KC_FN: u16 = 0x3F;
/// The key press macOS 26+ adds after a bare Globe tap; it opens the emoji picker.
pub const KC_GLOBE_ACTION: u16 = 0xB3;

/// Keycodes that can carry a printable character.
const PRINTABLE_END: u16 = 0x33;

// Modifier bits of `CGEventFlags`: the generic masks, and the left/right bits of IOLLEvent.h.
const F_SHIFT: u64 = 0x0002_0000;
const F_CTRL: u64 = 0x0004_0000;
const F_ALT: u64 = 0x0008_0000;
const F_CMD: u64 = 0x0010_0000;
pub const F_FN: u64 = 0x0080_0000;

struct ModKey {
    keycode: u16,
    vk: u32,
    /// Its own left/right bit, and that of the same modifier on the other side.
    own: u64,
    other: u64,
    generic: u64,
}

const fn mod_key(keycode: u16, vk: u32, own: u64, other: u64, generic: u64) -> ModKey {
    ModKey { keycode, vk, own, other, generic }
}

const MODIFIERS: [ModKey; 8] = [
    mod_key(0x3B, VK_LCONTROL, 0x0001, 0x2000, F_CTRL),
    mod_key(0x3E, VK_RCONTROL, 0x2000, 0x0001, F_CTRL),
    mod_key(0x3A, VK_LMENU, 0x0020, 0x0040, F_ALT),
    mod_key(0x3D, VK_RMENU, 0x0040, 0x0020, F_ALT),
    mod_key(0x38, VK_LSHIFT, 0x0002, 0x0004, F_SHIFT),
    mod_key(0x3C, VK_RSHIFT, 0x0004, 0x0002, F_SHIFT),
    mod_key(0x37, VK_LWIN, 0x0008, 0x0010, F_CMD),
    mod_key(0x36, VK_RWIN, 0x0010, 0x0008, F_CMD),
];

/// Is the modifier (or Fn) `vk` down according to an event's flags? `None`: not a modifier.
/// Synthetic events may lack the left/right bits; the generic one then counts as the left key.
pub fn modifier_down(vk: u32, flags: u64) -> Option<bool> {
    if vk == VK_FN {
        return Some(flags & F_FN != 0);
    }
    let m = MODIFIERS.iter().find(|m| m.vk == vk)?;
    Some(if flags & (m.own | m.other) == 0 {
        flags & m.generic != 0 && matches!(vk, VK_LCONTROL | VK_LMENU | VK_LSHIFT | VK_LWIN)
    } else {
        flags & m.own != 0
    })
}

/// Decode a `flagsChanged` event into (virtual key, down). The event has no up/down bit: the keycode
/// says which key moved and `flags` is the state after it. Never derived from remembered state, or one
/// missed event would invert the key for good.
pub fn flags_edge(keycode: u16, flags: u64) -> Option<(u32, bool)> {
    if keycode == KC_FN {
        return Some((VK_FN, flags & F_FN != 0));
    }
    let m = MODIFIERS.iter().find(|m| m.keycode == keycode)?;
    // Only the generic bit (a synthetic event): it is about this key, whichever side it is on.
    let down = flags & m.own != 0 || (flags & m.generic != 0 && flags & m.other == 0);
    Some((m.vk, down))
}

/// The virtual key at `keycode` on a US keyboard (`kVK_*` of HIToolbox/Events.h).
pub fn ansi_vk(keycode: u16) -> u32 {
    let ch = |c: u8| c as u32;
    match keycode {
        0x00 => ch(b'A'),
        0x01 => ch(b'S'),
        0x02 => ch(b'D'),
        0x03 => ch(b'F'),
        0x04 => ch(b'H'),
        0x05 => ch(b'G'),
        0x06 => ch(b'Z'),
        0x07 => ch(b'X'),
        0x08 => ch(b'C'),
        0x09 => ch(b'V'),
        0x0B => ch(b'B'),
        0x0C => ch(b'Q'),
        0x0D => ch(b'W'),
        0x0E => ch(b'E'),
        0x0F => ch(b'R'),
        0x10 => ch(b'Y'),
        0x11 => ch(b'T'),
        0x12 => ch(b'1'),
        0x13 => ch(b'2'),
        0x14 => ch(b'3'),
        0x15 => ch(b'4'),
        0x16 => ch(b'6'),
        0x17 => ch(b'5'),
        0x18 => VK_OEM_PLUS,
        0x19 => ch(b'9'),
        0x1A => ch(b'7'),
        0x1B => VK_OEM_MINUS,
        0x1C => ch(b'8'),
        0x1D => ch(b'0'),
        0x1E => VK_OEM_6,
        0x1F => ch(b'O'),
        0x20 => ch(b'U'),
        0x21 => VK_OEM_4,
        0x22 => ch(b'I'),
        0x23 => ch(b'P'),
        0x24 | 0x4C => VK_RETURN, // Return, keypad Enter
        0x25 => ch(b'L'),
        0x26 => ch(b'J'),
        0x27 => VK_OEM_7,
        0x28 => ch(b'K'),
        0x29 => VK_OEM_1,
        0x2A => VK_OEM_5,
        0x2B => VK_OEM_COMMA,
        0x2C => VK_OEM_2,
        0x2D => ch(b'N'),
        0x2E => ch(b'M'),
        0x2F => VK_OEM_PERIOD,
        0x30 => VK_TAB,
        0x31 => VK_SPACE,
        0x32 => VK_OEM_3,
        0x33 => VK_BACK, // the key labelled "delete"
        0x35 => VK_ESCAPE,
        0x40 => VK_F1 + 16,
        0x41 => VK_DECIMAL,
        0x43 => VK_MULTIPLY,
        0x45 => VK_ADD,
        0x47 => VK_NUMLOCK, // keypad Clear
        0x48 => VK_VOLUME_UP,
        0x49 => VK_VOLUME_DOWN,
        0x4A => VK_VOLUME_MUTE,
        0x4B => VK_DIVIDE,
        0x4E => VK_SUBTRACT,
        0x4F => VK_F1 + 17,
        0x50 => VK_F1 + 18,
        0x52..=0x59 => VK_NUMPAD0 + (keycode as u32 - 0x52),
        0x5A => VK_F1 + 19,
        0x5B => VK_NUMPAD0 + 8,
        0x5C => VK_NUMPAD0 + 9,
        0x60 => VK_F1 + 4,
        0x61 => VK_F1 + 5,
        0x62 => VK_F1 + 6,
        0x63 => VK_F1 + 2,
        0x64 => VK_F1 + 7,
        0x65 => VK_F1 + 8,
        0x67 => VK_F1 + 10,
        0x69 => VK_F1 + 12,
        0x6A => VK_F1 + 15,
        0x6B => VK_F1 + 13,
        0x6D => VK_F1 + 9,
        0x6E => VK_APPS,
        0x6F => VK_F1 + 11,
        0x71 => VK_F1 + 14,
        0x72 => VK_INSERT, // Help
        0x73 => VK_HOME,
        0x74 => VK_PRIOR,
        0x75 => VK_DELETE, // forward delete
        0x76 => VK_F1 + 3,
        0x77 => VK_END,
        0x78 => VK_F1 + 1,
        0x79 => VK_NEXT,
        0x7A => VK_F1,
        0x7B => VK_LEFT,
        0x7C => VK_RIGHT,
        0x7D => VK_DOWN,
        0x7E => VK_UP,
        _ => VK_UNMAPPED,
    }
}

fn vk_of_char(c: char) -> Option<u32> {
    Some(match c.to_ascii_uppercase() {
        c @ ('A'..='Z' | '0'..='9') => c as u32,
        ';' => VK_OEM_1,
        '=' => VK_OEM_PLUS,
        ',' => VK_OEM_COMMA,
        '-' => VK_OEM_MINUS,
        '.' => VK_OEM_PERIOD,
        '/' => VK_OEM_2,
        '`' => VK_OEM_3,
        '[' => VK_OEM_4,
        '\\' => VK_OEM_5,
        ']' => VK_OEM_6,
        '\'' => VK_OEM_7,
        _ => return None,
    })
}

/// Keycode -> virtual key for a layout, `ch(keycode)` being the character it gives without Shift.
/// A key whose character has no virtual key (the digit row of AZERTY, a dead key) keeps the one of
/// its US position unless another key already has it.
pub fn layout_table(ch: impl Fn(u16) -> Option<char>) -> [u8; 128] {
    let printable = |kc: u16| kc < PRINTABLE_END && !matches!(ansi_vk(kc), VK_RETURN | VK_TAB | VK_SPACE);
    let mut table = [0u8; 128];
    let mut taken = [false; 256];
    for kc in 0..128u16 {
        let vk = if printable(kc) { ch(kc).and_then(vk_of_char).filter(|&v| !taken[v as usize]) } else { Some(ansi_vk(kc)) };
        if let Some(vk) = vk {
            table[kc as usize] = vk as u8;
            taken[vk as usize] = true;
        }
    }
    for kc in 0..128u16 {
        if table[kc as usize] == 0 {
            let vk = ansi_vk(kc);
            let free = !std::mem::replace(&mut taken[vk as usize], true);
            table[kc as usize] = if free { vk } else { VK_UNMAPPED } as u8;
        }
    }
    table
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flags_changed_gives_the_key_and_its_direction() {
        // Real flag words: left Ctrl down, left Cmd down, Ctrl up while Cmd stays.
        assert_eq!(flags_edge(0x3B, 0x40101), Some((VK_LCONTROL, true)));
        assert_eq!(flags_edge(0x37, 0x140109), Some((VK_LWIN, true)));
        assert_eq!(flags_edge(0x3B, 0x100108), Some((VK_LCONTROL, false)));
        // Both Cmd keys: letting go of the right one while the left stays down.
        assert_eq!(flags_edge(0x36, 0x100118), Some((VK_RWIN, true)));
        assert_eq!(flags_edge(0x36, 0x100108), Some((VK_RWIN, false)));
        // Synthetic events carry only the generic bit.
        assert_eq!(flags_edge(0x36, 0x100000), Some((VK_RWIN, true)));
        assert_eq!(flags_edge(0x36, 0), Some((VK_RWIN, false)));
        assert_eq!(flags_edge(KC_FN, 0x800100), Some((VK_FN, true)));
        assert_eq!(flags_edge(KC_FN, 0x100), Some((VK_FN, false)));
        assert_eq!(flags_edge(KC_CAPS_LOCK, 0x10100), None);
    }

    #[test]
    fn modifier_state_from_flags() {
        assert_eq!(modifier_down(VK_LWIN, 0x100008), Some(true));
        assert_eq!(modifier_down(VK_RWIN, 0x100008), Some(false));
        assert_eq!(modifier_down(VK_RWIN, 0x100010), Some(true));
        assert_eq!(modifier_down(VK_LWIN, 0x100010), Some(false));
        assert_eq!((modifier_down(VK_LWIN, 0x100000), modifier_down(VK_RWIN, 0x100000)), (Some(true), Some(false)));
        assert_eq!(modifier_down(VK_FN, F_FN), Some(true));
        assert_eq!(modifier_down(VK_SPACE, u64::MAX), None);
        for m in &MODIFIERS {
            assert_eq!(modifier_down(m.vk, 0), Some(false));
        }
    }

    #[test]
    fn ansi_positions() {
        let cases = [
            (0x00, b'A' as u32),
            (0x31, VK_SPACE),
            (0x32, VK_OEM_3),
            (0x33, VK_BACK),
            (0x75, VK_DELETE),
            (0x35, VK_ESCAPE),
            (0x1D, b'0' as u32),
            (0x7A, VK_F1),
            (0x64, 0x77),
            (0x69, 0x7C),
            (0x5A, 0x83),
            (0x7E, VK_UP),
            (0x59, 0x67),
            (0x5C, 0x69),
            (0x0A, VK_UNMAPPED),
            (KC_GLOBE_ACTION, VK_UNMAPPED),
        ];
        for (kc, vk) in cases {
            assert_eq!(ansi_vk(kc), vk, "{kc:#x}");
        }
        // F1..F20 all exist, once each; only Enter is on two keys.
        for vk in 1..=0xFEu32 {
            let n = (0..128).filter(|&kc| ansi_vk(kc) == vk).count();
            match vk {
                VK_RETURN => assert_eq!(n, 2),
                0x70..=0x83 => assert_eq!(n, 1, "F{}", vk - 0x6F),
                _ => assert!(n <= 1, "{vk:#x}"),
            }
        }
    }

    fn us(kc: u16) -> Option<char> {
        (kc < PRINTABLE_END).then(|| ansi_vk(kc)).and_then(|vk| match vk {
            0x30..=0x39 | 0x41..=0x5A => char::from_u32(vk).map(|c| c.to_ascii_lowercase()),
            _ => ";=,-./`[\\]'".chars().find(|&c| vk_of_char(c) == Some(vk)),
        })
    }

    #[test]
    fn a_us_layout_is_the_ansi_table() {
        let t = layout_table(us);
        for kc in 0..128u16 {
            assert_eq!(t[kc as usize] as u32, ansi_vk(kc), "{kc:#x}");
        }
        // No layout data at all (an input method without any) falls back to the same.
        assert_eq!(layout_table(|_| None), t);
    }

    #[test]
    fn letters_follow_the_layout_and_the_azerty_digit_row_keeps_its_place() {
        let azerty = |kc| match kc {
            0x00 => Some('q'),
            0x0C => Some('a'),
            0x06 => Some('w'),
            0x0D => Some('z'),
            0x29 => Some('m'),
            0x2E => Some(','),
            0x12 => Some('&'),
            0x1B => Some(')'),
            0x18 => Some('-'),
            _ => us(kc),
        };
        let t = layout_table(azerty).map(u32::from);
        assert_eq!([t[0x00], t[0x0C], t[0x29]], [b'Q' as u32, b'A' as u32, b'M' as u32]);
        assert_eq!(t[0x12], b'1' as u32, "'&' has no virtual key: the position decides");
        assert_eq!(t[0x18], VK_OEM_MINUS);
        assert_eq!(t[0x1B], VK_UNMAPPED, "its US key (-) sits elsewhere on this layout");
        assert_eq!(t[0x7A], VK_F1);
        assert!(!t.contains(&0), "every key has an entry");
    }
}
