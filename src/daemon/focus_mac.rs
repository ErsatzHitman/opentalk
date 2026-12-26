//! Is there somewhere to paste? The Accessibility side of it: before the paste keystroke the focused
//! element of the frontmost app is asked what it is.
//!
//! Its answer is only a veto. A button or a menu surely takes no text, so the dictation is left on the
//! clipboard at once. Everything else is `None` and the paste goes ahead: many apps say nothing useful
//! (Chrome shows no web page to Accessibility unless a screen reader runs, the Finder reports no
//! focus), and the clipboard's read receipt then tells whether the text arrived.
//!
//! Never call this from the main thread: an app that hangs is waited for.
use super::paste;
use objc2_application_services::{AXError, AXUIElement};
use objc2_core_foundation::{CFBoolean, CFRetained, CFString, CFType};
use std::ptr::NonNull;

/// How long an app may take to answer one question (macOS would wait 6 s).
const TIMEOUT_SECS: f32 = 0.2;

const TEXT_ROLES: &[&str] = &["AXTextField", "AXTextArea", "AXComboBox", "AXSearchField", "AXSecureTextField"];

/// Controls that never take text. Containers (a group, a web page, a table, a window) are absent on
/// purpose: what is focused inside them is often not reported.
const OTHER_ROLES: &[&str] = &[
    "AXButton",
    "AXCheckBox",
    "AXRadioButton",
    "AXPopUpButton",
    "AXMenuButton",
    "AXMenuItem",
    "AXMenu",
    "AXMenuBar",
    "AXMenuBarItem",
    "AXStaticText",
    "AXImage",
    "AXLink",
    "AXDisclosureTriangle",
    "AXScrollBar",
    "AXSlider",
    "AXIncrementor",
    "AXTabGroup",
    "AXToolbar",
    "AXSplitter",
    "AXDockItem",
];

/// Does an element with this role take typed or pasted text? `editable` is what web content says
/// about itself. `None`: cannot tell.
fn takes_text(role: &str, editable: bool) -> Option<bool> {
    if editable || TEXT_ROLES.contains(&role) {
        Some(true)
    } else if OTHER_ROLES.contains(&role) {
        Some(false)
    } else {
        None
    }
}

/// Whether the focused element of the frontmost app takes text: `Some(false)` only when that is
/// clear, `None` when it cannot be told. Blocks for a few ms, up to about a second for an app that
/// does not answer.
pub fn text_input_focused() -> Option<bool> {
    let front = paste::capture_foreground()?;
    if front.is_terminal {
        return Some(true);
    }
    let el = focused(front.pid as libc::pid_t).ok()?;
    let role = attribute(&el, "AXRole").ok()?.downcast::<CFString>().ok()?.to_string();
    let editable = attribute(&el, "AXEditable").ok().and_then(|v| v.downcast::<CFBoolean>().ok()).is_some_and(|b| b.as_bool());
    takes_text(&role, editable)
}

/// Whether the app answers Accessibility at all, i.e. is not hanging or busy.
pub fn answers(pid: libc::pid_t) -> bool {
    !matches!(attribute(&app(pid), "AXRole"), Err(AXError::CannotComplete))
}

/// Bring an app to the front. Unlike `activate`, this is not subject to macOS 14's rule that only the
/// active app may hand activation over.
pub fn set_frontmost(pid: libc::pid_t) -> bool {
    // SAFETY: a live element and a CFBoolean, the type of this attribute.
    unsafe { app(pid).set_attribute_value(&CFString::from_static_str("AXFrontmost"), CFBoolean::new(true).as_ref()) == AXError::Success }
}

fn app(pid: libc::pid_t) -> CFRetained<AXUIElement> {
    // SAFETY: an element for any pid is valid; a dead one just answers with errors.
    let el = unsafe { AXUIElement::new_application(pid) };
    limit(&el);
    el
}

fn limit(el: &AXUIElement) {
    // SAFETY: a live element.
    unsafe { el.set_messaging_timeout(TIMEOUT_SECS) };
}

/// Asked of the app, not of the system-wide element: that one fails under macOS 27.3's "Choose Apps".
fn focused(pid: libc::pid_t) -> Result<CFRetained<AXUIElement>, AXError> {
    let el = attribute(&app(pid), "AXFocusedUIElement")?.downcast::<AXUIElement>().map_err(|_| AXError::NoValue)?;
    limit(&el);
    Ok(el)
}

fn attribute(el: &AXUIElement, name: &'static str) -> Result<CFRetained<CFType>, AXError> {
    let mut out: *const CFType = std::ptr::null();
    // SAFETY: `out` is a valid out pointer.
    let e = unsafe { el.copy_attribute_value(&CFString::from_static_str(name), NonNull::from(&mut out)) };
    if e != AXError::Success {
        return Err(e);
    }
    // SAFETY: a success hands over a +1 reference.
    NonNull::new(out.cast_mut()).map(|p| unsafe { CFRetained::from_raw(p) }).ok_or(AXError::NoValue)
}

/// The text of the element that has the focus in app `pid`, for the desktop tests.
#[cfg(test)]
pub fn focused_text(pid: libc::pid_t) -> Option<String> {
    attribute(&*focused(pid).ok()?, "AXValue").ok()?.downcast::<CFString>().ok().map(|s| s.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_roles_and_anything_editable_take_text() {
        for role in TEXT_ROLES {
            assert_eq!(takes_text(role, false), Some(true), "{role}");
        }
        assert_eq!(takes_text("AXGroup", true), Some(true), "a contenteditable element");
    }

    #[test]
    fn only_plain_controls_are_a_veto() {
        for role in OTHER_ROLES {
            assert_eq!(takes_text(role, false), Some(false), "{role}");
            assert!(!TEXT_ROLES.contains(role));
        }
        // pages, containers and unknown things: paste and let the read receipt decide
        for role in ["AXWebArea", "AXGroup", "AXWindow", "AXTable", "AXCell", "AXScrollArea", ""] {
            assert_eq!(takes_text(role, false), None, "{role}");
        }
    }
}
