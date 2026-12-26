//! What a Mac key press means to the popup: the pages keep one set of keys (`page::session`, named
//! after Windows' Ctrl combinations) and this maps the Mac's own shortcuts onto it: Cmd for copy and
//! paste, Option for words, Cmd+arrows for line and text ends. Pure.

use crate::daemon::tray::page::session::{K, KeyEv};
use crate::daemon::tray::popup::Key;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Mods {
    pub shift: bool,
    pub ctrl: bool,
    pub option: bool,
    pub cmd: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Act {
    Key(KeyEv),
    /// Cmd+Delete / Ctrl+K: delete from the caret to the start (`K::Home`) or end (`K::End`) of the line.
    DeleteTo(K),
    /// Cmd+, as in every Mac app.
    Settings,
    /// Ctrl+Cmd+Space: the emoji and symbol picker.
    Emoji,
    Close,
    /// Known, but there is nothing to do.
    Ignore,
}

fn key(k: K, shift: bool, ctrl: bool) -> Option<Act> {
    Some(Act::Key(KeyEv { k, shift, ctrl, alt: false }))
}

/// The page's "back" key (Alt+Left on Windows).
const BACK: Option<Act> = Some(Act::Key(KeyEv { k: K::Left, shift: false, ctrl: false, alt: true }));

/// The action for a key press, or `None` when it is text (it then goes to the input method, which
/// also composes dead keys and accents). `letter` is what the key types without modifiers, so
/// Cmd+C follows the keyboard layout. `editing`: a text field has the caret.
pub fn act(code: u16, m: Mods, letter: Option<char>, editing: bool) -> Option<Act> {
    let k = match code {
        126 => K::Up,
        125 => K::Down,
        123 => K::Left,
        124 => K::Right,
        115 => K::Home,
        119 => K::End,
        116 => K::PgUp,
        121 => K::PgDn,
        48 => K::Tab,
        36 | 76 => K::Enter,
        49 => K::Space,
        53 => K::Esc,
        51 => K::Backspace,
        117 => K::Delete,
        _ if m.cmd => {
            return match letter?.to_ascii_lowercase() {
                c @ ('a' | 'c' | 'x' | 'v') => key(K::Letter(c), false, true),
                // The fields have no undo; do not let it reach the app behind.
                'z' => Some(Act::Ignore),
                'w' | '.' => Some(Act::Close),
                ',' => Some(Act::Settings),
                '[' => BACK,
                _ => None,
            };
        }
        _ => return None,
    };
    if m.cmd {
        return match k {
            K::Space if m.ctrl => Some(Act::Emoji),
            K::Left if editing => key(K::Home, m.shift, false),
            K::Right if editing => key(K::End, m.shift, false),
            K::Left => BACK,
            K::Up => key(K::Home, m.shift, true),
            K::Down => key(K::End, m.shift, true),
            K::Backspace if editing => Some(Act::DeleteTo(K::Home)),
            _ => None,
        };
    }
    match k {
        K::Space if editing || m.option => None,
        K::Left | K::Right | K::Backspace | K::Delete if m.option => {
            if editing { key(k, m.shift, true) } else { Some(Act::Ignore) }
        }
        _ if m.ctrl && k != K::Tab => None,
        _ => key(k, m.shift, false),
    }
}

/// The action for an editing command of the system's own key bindings (Ctrl+A, Ctrl+E, Ctrl+K and
/// friends work in every Mac text field).
pub fn command(selector: &str) -> Option<Act> {
    match selector {
        "moveForward:" | "moveRight:" => key(K::Right, false, false),
        "moveBackward:" | "moveLeft:" => key(K::Left, false, false),
        "moveUp:" => key(K::Up, false, false),
        "moveDown:" => key(K::Down, false, false),
        "moveToBeginningOfParagraph:" | "moveToBeginningOfLine:" | "moveToLeftEndOfLine:" => key(K::Home, false, false),
        "moveToEndOfParagraph:" | "moveToEndOfLine:" | "moveToRightEndOfLine:" => key(K::End, false, false),
        "pageUp:" | "scrollPageUp:" => key(K::PgUp, false, false),
        "pageDown:" | "scrollPageDown:" => key(K::PgDn, false, false),
        "deleteBackward:" => key(K::Backspace, false, false),
        "deleteForward:" => key(K::Delete, false, false),
        "deleteToEndOfParagraph:" | "deleteToEndOfLine:" => Some(Act::DeleteTo(K::End)),
        _ => None,
    }
}

/// The Home menu's key.
pub fn menu_key(ev: KeyEv) -> Option<Key> {
    Some(match ev.k {
        K::Up => Key::Up,
        K::Down => Key::Down,
        K::Home => Key::Home,
        K::End => Key::End,
        K::Tab if ev.shift => Key::ShiftTab,
        K::Tab => Key::Tab,
        K::Enter => Key::Enter,
        K::Space => Key::Space,
        K::Esc => Key::Escape,
        _ => return None,
    })
}

/// Turns scroll events into the page's wheel units (120 = one Windows notch = 48 px). Trackpads
/// report tiny steps, so the fraction is carried over.
#[derive(Default)]
pub struct Wheel(f32);

impl Wheel {
    /// Points per line of a mouse wheel without precise deltas.
    const LINE: f32 = 20.0;

    /// `dy` is AppKit's `scrollingDeltaY` (its sign already follows the "natural scrolling" setting).
    pub fn units(&mut self, dy: f32, precise: bool) -> i32 {
        use crate::daemon::tray::page::scroll::{WHEEL_DELTA, WHEEL_PX};
        self.0 += if precise { dy } else { dy * Self::LINE } * (WHEEL_DELTA / WHEEL_PX);
        let whole = self.0.trunc();
        self.0 -= whole;
        whole as i32
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NONE: Mods = Mods { shift: false, ctrl: false, option: false, cmd: false };
    const SHIFT: Mods = Mods { shift: true, ..NONE };
    const OPTION: Mods = Mods { option: true, ..NONE };
    const CMD: Mods = Mods { cmd: true, ..NONE };
    const CTRL: Mods = Mods { ctrl: true, ..NONE };
    const LEFT: u16 = 123;
    const RIGHT: u16 = 124;
    const UP: u16 = 126;
    const DELETE: u16 = 51;

    fn ev(k: K, shift: bool, ctrl: bool) -> Option<Act> {
        Some(Act::Key(KeyEv { k, shift, ctrl, alt: false }))
    }

    #[test]
    fn clipboard_shortcuts_follow_the_typed_letter_not_the_key() {
        // Dvorak types "c" with the key that is "i" on a US keyboard.
        for (code, c) in [(8, 'c'), (34, 'c'), (0, 'a'), (7, 'x'), (9, 'v')] {
            assert_eq!(act(code, CMD, Some(c), true), ev(K::Letter(c), false, true));
        }
        assert_eq!(act(9, CMD, Some('V'), true), ev(K::Letter('v'), false, true), "Caps Lock");
        assert_eq!(act(6, CMD, Some('z'), true), Some(Act::Ignore), "no undo, as on Windows");
        assert_eq!(act(13, CMD, Some('w'), false), Some(Act::Close));
        assert_eq!(act(43, CMD, Some(','), false), Some(Act::Settings));
        assert_eq!(act(12, CMD, Some('q'), false), None);
    }

    #[test]
    fn typing_is_left_to_the_input_method() {
        for m in [NONE, SHIFT, OPTION] {
            assert_eq!(act(14, m, Some('e'), true), None, "{m:?}: also starts dead keys");
        }
        assert_eq!(act(49, NONE, Some(' '), true), None, "a space in a field is text");
        assert_eq!(act(49, NONE, Some(' '), false), ev(K::Space, false, false), "elsewhere it presses");
        assert_eq!(act(0, CTRL, Some('a'), true), None, "Ctrl+A is a system key binding");
    }

    #[test]
    fn option_moves_by_word_and_cmd_to_the_ends() {
        assert_eq!(act(LEFT, OPTION, None, true), ev(K::Left, false, true));
        assert_eq!(act(RIGHT, Mods { shift: true, ..OPTION }, None, true), ev(K::Right, true, true));
        assert_eq!(act(DELETE, OPTION, None, true), ev(K::Backspace, false, true));
        assert_eq!(act(LEFT, CMD, None, true), ev(K::Home, false, false));
        assert_eq!(act(RIGHT, Mods { shift: true, ..CMD }, None, true), ev(K::End, true, false));
        assert_eq!(act(UP, CMD, None, true), ev(K::Home, false, true));
        assert_eq!(act(DELETE, CMD, None, true), Some(Act::DeleteTo(K::Home)));
        assert_eq!(act(LEFT, NONE, None, true), ev(K::Left, false, false));
    }

    #[test]
    fn outside_a_field_cmd_left_and_cmd_bracket_go_back() {
        let back = Some(Act::Key(KeyEv { k: K::Left, shift: false, ctrl: false, alt: true }));
        assert_eq!(act(LEFT, CMD, None, false), back);
        assert_eq!(act(33, CMD, Some('['), false), back);
        assert_eq!(act(LEFT, OPTION, None, false), Some(Act::Ignore));
    }

    #[test]
    fn navigation_keys_and_the_emoji_picker() {
        assert_eq!(act(48, SHIFT, None, false), ev(K::Tab, true, false));
        assert_eq!(act(76, NONE, None, true), ev(K::Enter, false, false), "the keypad's Enter");
        assert_eq!(act(53, NONE, None, false), ev(K::Esc, false, false));
        assert_eq!(act(49, Mods { ctrl: true, ..CMD }, Some(' '), true), Some(Act::Emoji));
        assert_eq!(act(122, NONE, None, false), None, "F1");
    }

    #[test]
    fn system_key_bindings_reach_the_field() {
        assert_eq!(command("moveToBeginningOfParagraph:"), ev(K::Home, false, false));
        assert_eq!(command("deleteToEndOfParagraph:"), Some(Act::DeleteTo(K::End)));
        assert_eq!(command("noop:"), None);
    }

    #[test]
    fn menu_keys() {
        let k = |k, shift| menu_key(KeyEv { k, shift, ctrl: false, alt: false });
        assert_eq!((k(K::Tab, true), k(K::Tab, false)), (Some(Key::ShiftTab), Some(Key::Tab)));
        assert_eq!((k(K::Esc, false), k(K::Enter, false)), (Some(Key::Escape), Some(Key::Enter)));
        assert_eq!(k(K::Letter('a'), false), None);
    }

    #[test]
    fn wheel_units_keep_the_fraction_and_the_direction() {
        let mut w = Wheel::default();
        assert_eq!(w.units(48.0, true), 120, "48 points = one notch");
        assert_eq!((0..10).map(|_| w.units(0.1, true)).sum::<i32>(), 2, "2.5 units of slow scrolling");
        assert_eq!(w.units(-0.2, true), 0, "and the rest is not lost");
        assert_eq!(Wheel::default().units(-1.0, false), -50, "a wheel notch is 20 points");
    }
}
