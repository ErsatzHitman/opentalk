//! What the paste modules of every platform share: the target, the outcome and smart spacing.

#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct Target {
    pub hwnd: isize,
    pub pid: u32,
    /// Full exe path and file name (lowercase file name used for matching).
    pub exe_path: String,
    pub exe_name: String,
    pub class_name: String,
    pub is_terminal: bool,
    /// Target runs at higher integrity than us (paste will be blocked by UIPI).
    pub elevated: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct PasteOptions {
    pub restore_clipboard: bool,
    pub smart_spacing: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PasteOutcome {
    Pasted,
    /// Text left on the clipboard; reason is user-facing.
    CopiedOnly { reason: String },
    /// The dictation was cancelled (Esc) before the paste keystroke was sent: nothing was pasted
    /// and the user's clipboard is being put back.
    Cancelled,
    /// Nothing focused takes text (the desktop, a button, a page with no field selected): the
    /// text was left on the clipboard instead of being pasted nowhere.
    NoTextField,
    /// Automatic paste was refused because replacing the clipboard would lose user data.
    ClipboardPreserved,
}

/// Unspaced scripts (Han, kana) and CJK punctuation / fullwidth forms. Hangul is excluded on
/// purpose (Korean separates words with spaces). Mirrors OpenWhispr's `ENDS_WITH_CJK`, and also
/// counts the Common-script katakana marks U+30FB and U+30FC, which end many Japanese words.
pub(crate) fn is_unspaced_script(c: char) -> bool {
    matches!(c as u32,
        0x2E80..=0x2FDF            // CJK radicals, Kangxi radicals
        | 0x3000..=0x303F          // CJK symbols and punctuation
        | 0x3041..=0x3096 | 0x309D..=0x30FF // hiragana, katakana (incl. 30FB, 30FC)
        | 0x3400..=0x4DBF | 0x4E00..=0x9FFF // Han
        | 0x31F0..=0x31FF | 0x32D0..=0x32FE | 0x3300..=0x3357 // katakana ext, enclosed, compat
        | 0xF900..=0xFAFF          // CJK compatibility ideographs
        | 0xFE10..=0xFE1F | 0xFE30..=0xFE4F // vertical / compatibility forms
        | 0xFF00..=0xFF65          // fullwidth forms
        | 0xFF66..=0xFF9F          // halfwidth katakana
        | 0x1B000..=0x1B16F        // kana supplement / extended
        | 0x1F200
        | 0x20000..=0x323AF        // Han extensions B..H
    )
}

/// OpenWhispr smartSpacing: append one space unless text ends with whitespace or CJK.
pub fn apply_smart_spacing(text: &str) -> String {
    match text.chars().next_back() {
        None => String::new(),
        Some(c) if c.is_whitespace() || is_unspaced_script(c) => text.to_owned(),
        Some(_) => {
            let mut s = String::with_capacity(text.len() + 1);
            s.push_str(text);
            s.push(' ');
            s
        }
    }
}
