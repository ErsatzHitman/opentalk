//! The menu bar item (`NSStatusItem`): a template image of the logo, which the system colours for
//! light, dark and tinted menu bars. A left click, a right click (or Control-click) and the keyboard
//! (Ctrl+F8, then Space) all post `callback_msg` to the daemon, which toggles the popup.
//!
//! macOS 27 wants an item that opens its own window to take part in "expanded interface sessions":
//! the system then highlights the item, and ends the session when the user clicks elsewhere. That
//! protocol is newer than the bindings, so it is spoken by selector and only where it exists.
use super::popup_win::{self, cg_image};
use super::{Activation, TOOLTIP, render_logo};
use crate::daemon::hotkey::post_message;
use objc2::rc::Retained;
use objc2::runtime::AnyObject;
use objc2::{AnyThread, DefinedClass, MainThreadMarker, MainThreadOnly, define_class, msg_send, sel};
use objc2_app_kit::*;
use objc2_foundation::*;
use std::cell::RefCell;

/// Side of the glyph in points, the usual size of a menu bar symbol.
const GLYPH: f64 = 18.0;

struct Host {
    owner: isize,
    callback_msg: u32,
}

define_class!(
    /// Receives the item's clicks.
    // SAFETY: NSObject has no subclassing requirements; no Drop.
    #[unsafe(super(NSObject))]
    #[thread_kind = MainThreadOnly]
    #[name = "OTStatusItemTarget"]
    #[ivars = Host]
    struct ItemTarget;

    impl ItemTarget {
        /// Up to macOS 26: any click, or the keyboard.
        #[unsafe(method(clicked:))]
        fn clicked(&self, _sender: Option<&AnyObject>) {
            self.activated();
        }
        /// macOS 27+: the right button, which starts no session.
        #[unsafe(method(rightPress:))]
        fn right_press(&self, g: &NSGestureRecognizer) {
            if g.state() == NSGestureRecognizerState::Began {
                self.activated();
            }
        }
        /// macOS 27+: a left click or the keyboard.
        #[unsafe(method(statusItem:didBeginExpandedInterfaceSession:))]
        fn session_began(&self, _item: &NSStatusItem, _session: &AnyObject) {
            self.activated();
        }
        /// macOS 27+: the user is done with the item, or we cancelled the session.
        #[unsafe(method(statusItemDidEndExpandedInterfaceSession:animated:))]
        fn session_ended(&self, _item: &NSStatusItem, _animated: bool) {
            popup_win::session_ended();
        }
    }
);

impl ItemTarget {
    fn activated(&self) {
        let event = NSApplication::sharedApplication(self.mtm()).currentEvent();
        let keyboard = event.is_some_and(|e| e.r#type() == NSEventType::KeyDown);
        post_message(self.ivars().owner, self.ivars().callback_msg, 0, keyboard as isize);
    }
}

struct Shown {
    item: Retained<NSStatusItem>,
    /// The button and the session delegate hold it weakly.
    _target: Retained<ItemTarget>,
}

thread_local! {
    /// The item on the menu bar. Here and not in [`Tray`], because the popup asks for its place.
    static SHOWN: RefCell<Option<Shown>> = const { RefCell::new(None) };
}

fn shown() -> Option<Retained<NSStatusItem>> {
    SHOWN.with(|s| s.try_borrow().ok()?.as_ref().map(|s| s.item.clone()))
}

/// The item on the menu bar; dropping it removes the item.
pub struct Tray(());

impl Tray {
    /// Add the item. Activations post `callback_msg` to `hwnd`; pass its `lparam` to [`Tray::activation`].
    pub fn create(hwnd: isize, callback_msg: u32) -> Result<Tray, String> {
        let mtm = MainThreadMarker::new().ok_or("the menu bar item needs the main thread")?;
        let image = glyph().ok_or("could not draw the menu bar icon")?;
        let item = NSStatusBar::systemStatusBar().statusItemWithLength(NSSquareStatusItemLength);
        let Some(button) = item.button(mtm) else {
            NSStatusBar::systemStatusBar().removeStatusItem(&item);
            return Err("the menu bar item has no button".into());
        };
        // Keeps the place the user dragged it to.
        item.setAutosaveName(Some(ns_string!("OpenTalk")));
        button.setImage(Some(&image));
        button.setToolTip(Some(&NSString::from_str(TOOLTIP)));
        button.setAccessibilityLabel(Some(&NSString::from_str(TOOLTIP)));
        let target = ItemTarget::alloc(mtm).set_ivars(Host { owner: hwnd, callback_msg });
        // SAFETY: NSObject's initialiser.
        let target: Retained<ItemTarget> = unsafe { msg_send![super(target), init] };
        if item.respondsToSelector(sel!(setExpandedInterfaceDelegate:)) {
            // SAFETY: the setter exists (checked), takes an object and keeps it weakly; `Shown` owns it.
            let _: () = unsafe { msg_send![&*item, setExpandedInterfaceDelegate: &*target] };
            // SAFETY: the target implements the action with this signature and outlives the recogniser.
            let press = unsafe {
                NSPressGestureRecognizer::initWithTarget_action(NSPressGestureRecognizer::alloc(mtm), Some(&target), Some(sel!(rightPress:)))
            };
            press.setButtonMask(0x2);
            press.setMinimumPressDuration(0.0);
            button.addGestureRecognizer(&press);
        } else {
            // SAFETY: the target implements the action with this signature; `Shown` keeps it alive.
            unsafe {
                button.setTarget(Some(&target));
                button.setAction(Some(sel!(clicked:)));
            }
            button.sendActionOn(NSEventMask::LeftMouseUp | NSEventMask::RightMouseUp);
        }
        SHOWN.with(|s| *s.borrow_mut() = Some(Shown { item, _target: target }));
        Ok(Tray(()))
    }

    /// What a `callback_msg` means; `lparam` is 1 when the item was activated from the keyboard.
    pub fn activation(&self, lparam: isize) -> Option<Activation> {
        Some(Activation { keyboard: lparam == 1 })
    }

    /// Show the item again in case something hid it (Windows needs this when Explorer restarts).
    #[allow(dead_code)]
    pub fn readd(&mut self) {
        if let Some(item) = shown() {
            item.setVisible(true);
        }
    }

    /// Take the item off the menu bar and close the popup.
    pub fn remove(&mut self) {
        popup_win::close();
        let shown = SHOWN.with(|s| s.try_borrow_mut().ok().and_then(|mut s| s.take()));
        if let Some(s) = shown {
            NSStatusBar::systemStatusBar().removeStatusItem(&s.item);
        }
    }
}

impl Drop for Tray {
    fn drop(&mut self) {
        self.remove();
    }
}

/// The logo as a template image: black and alpha only, two pixels per point.
fn glyph() -> Option<Retained<NSImage>> {
    let px = GLYPH as u32 * 2;
    // Black is black, premultiplied or not.
    let image = cg_image(&render_logo(px, false), px as usize, px as usize)?;
    let image = NSImage::initWithCGImage_size(NSImage::alloc(), &image, NSSize::new(GLYPH, GLYPH));
    image.setTemplate(true);
    Some(image)
}

/// Where the item is on the screen (AppKit coordinates). `None` while there is none, or while macOS
/// does not show it: the menu bar is full or hidden, or the item sits behind the notch.
pub fn button_rect(mtm: MainThreadMarker) -> Option<NSRect> {
    let button = shown()?.button(mtm)?;
    let window = button.window()?;
    if !window.occlusionState().contains(NSWindowOcclusionState::Visible) {
        return None;
    }
    Some(window.convertRectToScreen(button.convertRect_toView(button.bounds(), None)))
}

/// Keep the item highlighted while the popup is open, and end its macOS 27 session with the popup.
pub fn popup_shown(open: bool) {
    let (Some(mtm), Some(item)) = (MainThreadMarker::new(), shown()) else { return };
    if item.respondsToSelector(sel!(expandedInterfaceSession)) {
        if !open {
            // SAFETY: the getter exists (checked) and returns an object or nil.
            let session: Option<Retained<AnyObject>> = unsafe { msg_send![&*item, expandedInterfaceSession] };
            if let Some(s) = session {
                // SAFETY: `cancel` takes nothing and returns nothing.
                let _: () = unsafe { msg_send![&*s, cancel] };
            }
        }
    } else if let Some(button) = item.button(mtm) {
        button.highlight(open);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_glyph_is_a_template_of_menu_bar_size() {
        let g = glyph().unwrap();
        assert!(g.isTemplate(), "the system picks the colour");
        assert_eq!(g.size(), NSSize::new(GLYPH, GLYPH));
    }

    #[test]
    fn without_an_item_everything_is_inert() {
        // Tests run off the main thread, where AppKit refuses to work.
        assert!(Tray::create(0, 1).is_err());
        assert!(shown().is_none());
        popup_shown(true);
        popup_shown(false);
    }

    #[test]
    fn the_keyboard_flag_travels_in_lparam() {
        let t = Tray(());
        assert_eq!(t.activation(1), Some(Activation { keyboard: true }));
        assert_eq!(t.activation(0), Some(Activation { keyboard: false }));
    }
}
