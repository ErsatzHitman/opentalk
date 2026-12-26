//! The popup's AppKit objects: the non-activating key panel, the material it stands on (Liquid Glass
//! on macOS 26, the system blur before it, a solid card when the user turned transparency off), the
//! layer the software-rendered rows go into, and the view that receives input. No state of its own
//! besides the text an input method is composing: every event goes to `popup_mac`.

use super::keys::{Mods, Wheel};
use crate::daemon::pill::kit::Rgba;
use block2::RcBlock;
use objc2::rc::Retained;
use objc2::runtime::{AnyClass, AnyObject, Bool, Sel};
use objc2::{AnyThread, DefinedClass, MainThreadMarker, MainThreadOnly, define_class, msg_send, sel};
use objc2_app_kit::*;
use objc2_core_foundation::{CFData, CFRetained, CGFloat};
use objc2_core_graphics::{CGBitmapInfo, CGColorRenderingIntent, CGColorSpace, CGDataProvider, CGImage, CGImageAlphaInfo, kCGColorSpaceSRGB};
use objc2_foundation::*;
use objc2_quartz_core::{CALayer, CATransaction, kCACornerCurveContinuous};
use std::cell::RefCell;
use tiny_skia::Pixmap;

/// Corner radius of the card: concentric with its inset primary row.
pub const RADIUS: f64 = 14.0;
/// How much of the card's own colour is laid over the glass, so text keeps its contrast over any
/// window behind it (see the contrast test).
pub const GLASS_TINT: f32 = 0.7;

// ---------------------------------------------------------------------------------------------
// Panel
// ---------------------------------------------------------------------------------------------

define_class!(
    /// Takes the keyboard while the user's app stays the active application.
    // SAFETY: NSPanel has no subclassing requirements; no Drop, no ivars.
    #[unsafe(super(NSPanel))]
    #[thread_kind = MainThreadOnly]
    #[name = "OTPopupPanel"]
    pub struct PopupPanel;

    impl PopupPanel {
        #[unsafe(method(canBecomeKeyWindow))]
        fn can_become_key(&self) -> bool {
            true
        }
        #[unsafe(method(canBecomeMainWindow))]
        fn can_become_main(&self) -> bool {
            false
        }
        // Private NSWindow hook that keeps the glass live while the panel is not key (the setup page
        // next to System Settings). If AppKit drops it, the glass merely looks inactive then.
        #[unsafe(method(_hasActiveAppearance))]
        fn has_active_appearance(&self) -> bool {
            true
        }
    }
);

fn panel(mtm: MainThreadMarker, frame: NSRect) -> Retained<PopupPanel> {
    // SAFETY: NSWindow's designated initialiser on a fresh allocation, with matching argument types.
    let p: Retained<PopupPanel> = unsafe {
        msg_send![PopupPanel::alloc(mtm),
            initWithContentRect: frame,
            styleMask: NSWindowStyleMask::Borderless | NSWindowStyleMask::NonactivatingPanel,
            backing: NSBackingStoreType::Buffered,
            defer: false]
    };
    // SAFETY: the panel is owned by `Retained`; AppKit must not release it a second time on close.
    unsafe { p.setReleasedWhenClosed(false) };
    p.setTitle(ns_string!("OpenTalk"));
    p.setOpaque(false);
    p.setBackgroundColor(Some(&NSColor::clearColor()));
    p.setHasShadow(true);
    p.setHidesOnDeactivate(false);
    p.setMovable(false);
    p.setAnimationBehavior(NSWindowAnimationBehavior::None);
    p.setLevel(NSPopUpMenuWindowLevel);
    p.setCollectionBehavior(
        NSWindowCollectionBehavior::MoveToActiveSpace
            | NSWindowCollectionBehavior::FullScreenAuxiliary
            | NSWindowCollectionBehavior::Transient
            | NSWindowCollectionBehavior::IgnoresCycle,
    );
    p.setAcceptsMouseMovedEvents(true);
    // Set explicitly: otherwise clicks fall through wherever the window's own pixels are clear, and
    // the glass does not count as pixels.
    p.setIgnoresMouseEvents(false);
    p
}

// ---------------------------------------------------------------------------------------------
// Material
// ---------------------------------------------------------------------------------------------

/// What the card is made of.
enum Material {
    /// macOS 26+
    Glass(Retained<NSGlassEffectView>),
    /// macOS 13 to 15
    Blur(Retained<NSVisualEffectView>),
    /// Reduce Transparency
    Solid,
}

impl Material {
    fn new(mtm: MainThreadMarker, solid: bool) -> Material {
        if solid {
            return Material::Solid;
        }
        if AnyClass::get(c"NSGlassEffectView").is_some() {
            let g = NSGlassEffectView::new(mtm);
            g.setStyle(NSGlassEffectViewStyle::Regular);
            g.setCornerRadius(RADIUS);
            g.setWantsLayer(true);
            // macOS 27 can paint a straight outline around the rounded glass; clipping cures it.
            if let Some(l) = g.layer() {
                round(&l);
            }
            // Private: 1 = keep our light or dark look whatever is behind. Any value above 2 aborts.
            if g.respondsToSelector(sel!(set_adaptiveAppearance:)) {
                // SAFETY: the setter exists (checked) and takes an NSInteger.
                let _: () = unsafe { msg_send![&*g, set_adaptiveAppearance: 1 as NSInteger] };
            }
            Material::Glass(g)
        } else {
            let v = NSVisualEffectView::new(mtm);
            v.setMaterial(NSVisualEffectMaterial::Popover);
            v.setBlendingMode(NSVisualEffectBlendingMode::BehindWindow);
            v.setState(NSVisualEffectState::Active);
            v.setMaskImage(Some(&round_mask()));
            Material::Blur(v)
        }
    }

    fn view(&self) -> Option<&NSView> {
        match self {
            Material::Glass(g) => Some(g),
            Material::Blur(v) => Some(v),
            Material::Solid => None,
        }
    }
}

fn round(l: &CALayer) {
    l.setMasksToBounds(true);
    l.setCornerRadius(RADIUS);
    // SAFETY: an immutable framework constant.
    l.setCornerCurve(unsafe { kCACornerCurveContinuous });
}

/// Nine-slice alpha mask, the supported way to round an NSVisualEffectView.
fn round_mask() -> Retained<NSImage> {
    let d = RADIUS * 2.0 + 1.0;
    let draw = RcBlock::new(|r: NSRect| -> Bool {
        NSColor::blackColor().setFill();
        NSBezierPath::bezierPathWithRoundedRect_xRadius_yRadius(r, RADIUS, RADIUS).fill();
        Bool::YES
    });
    let img = NSImage::imageWithSize_flipped_drawingHandler(NSSize::new(d, d), false, &draw);
    img.setCapInsets(NSEdgeInsets { top: RADIUS, left: RADIUS, bottom: RADIUS, right: RADIUS });
    img.setResizingMode(NSImageResizingMode::Stretch);
    img
}

fn ns_color(c: Rgba, alpha: f32) -> Retained<NSColor> {
    NSColor::colorWithSRGBRed_green_blue_alpha(c.r as CGFloat, c.g as CGFloat, c.b as CGFloat, (c.a * alpha) as CGFloat)
}

/// Premultiplied RGBA pixels (tiny-skia's format) as an image.
pub fn cg_image(rgba: &[u8], w: usize, h: usize) -> Option<CFRetained<CGImage>> {
    if w == 0 || h == 0 || rgba.len() != w * h * 4 {
        return None;
    }
    let data = CFData::from_bytes(rgba);
    let provider = CGDataProvider::with_cf_data(Some(&data))?;
    // SAFETY: an immutable framework constant.
    let space = CGColorSpace::with_name(Some(unsafe { kCGColorSpaceSRGB }))?;
    let info = CGBitmapInfo(CGImageAlphaInfo::PremultipliedLast.0);
    // SAFETY: the provider holds exactly `h` rows of `w * 4` bytes (checked above); null decode is allowed.
    unsafe { CGImage::new(w, h, 8, 32, w * 4, Some(&space), info, Some(&provider), std::ptr::null(), false, CGColorRenderingIntent::RenderingIntentDefault) }
}

// ---------------------------------------------------------------------------------------------
// The window
// ---------------------------------------------------------------------------------------------

/// The popup's window and views. Dropping it leaves the window on screen: call [`Shell::destroy`].
pub struct Shell {
    pub panel: Retained<PopupPanel>,
    pub view: Retained<PageView>,
    material: Material,
    /// Hosts `picture`, clipped to the card's corners; a sibling above the material, because only
    /// sibling views keep their order over glass.
    clip_view: Retained<NSView>,
    clip: Retained<CALayer>,
    picture: Retained<CALayer>,
}

impl Shell {
    pub fn new(mtm: MainThreadMarker, frame: NSRect) -> Shell {
        let ws = NSWorkspace::sharedWorkspace();
        let bounds = NSRect::new(NSPoint::ZERO, frame.size);
        let panel = panel(mtm, frame);
        let root = NSView::initWithFrame(NSView::alloc(mtm), bounds);
        root.setWantsLayer(true);
        let material = Material::new(mtm, ws.accessibilityDisplayShouldReduceTransparency());
        if let Some(v) = material.view() {
            root.addSubview(v);
        }
        let (clip, picture) = (CALayer::new(), CALayer::new());
        round(&clip);
        // The glass has its own rim; the others get a hairline, and Increase Contrast adds one.
        if !matches!(material, Material::Glass(_)) || ws.accessibilityDisplayShouldIncreaseContrast() {
            clip.setBorderWidth(1.0);
        }
        clip.addSublayer(&picture);
        let clip_view = NSView::initWithFrame(NSView::alloc(mtm), bounds);
        // The layer goes in before `wantsLayer`: the view then hosts ours instead of making its own.
        clip_view.setLayer(Some(&clip));
        clip_view.setWantsLayer(true);
        root.addSubview(&clip_view);
        let view = PageView::new(mtm, bounds);
        root.addSubview(&view);
        panel.setContentView(Some(&root));
        panel.makeFirstResponder(Some(&view));
        let shell = Shell { panel, view, material, clip_view, clip, picture };
        shell.layout(frame);
        shell
    }

    pub fn set_theme(&self, dark: bool) {
        // SAFETY: immutable framework constants.
        let name = unsafe { if dark { NSAppearanceNameDarkAqua } else { NSAppearanceNameAqua } };
        self.panel.setAppearance(NSAppearance::appearanceNamed(name).as_deref());
        let th = crate::daemon::tray::popup_draw::theme_on_material(dark);
        without_animation(|| {
            match &self.material {
                Material::Glass(g) => g.setTintColor(Some(&ns_color(th.popover, GLASS_TINT))),
                Material::Blur(_) => {}
                Material::Solid => self.clip.setBackgroundColor(Some(&ns_color(th.popover, 1.0).CGColor())),
            }
            self.clip.setBorderColor(Some(&ns_color(th.border, 1.0).CGColor()));
        });
    }

    /// Move and size the window and everything in it. `frame` is in screen points.
    fn layout(&self, frame: NSRect) {
        self.panel.setFrame_display(frame, false);
        let bounds = NSRect::new(NSPoint::ZERO, frame.size);
        if let Some(v) = self.material.view() {
            v.setFrame(bounds);
        }
        self.clip_view.setFrame(bounds);
        self.view.setFrame(bounds);
    }

    /// Show a rendered frame: `pm` is the card plus `margin` points on every side, at `scale`.
    pub fn show(&self, frame: NSRect, pm: &Pixmap, margin: f64, scale: f64) {
        let Some(img) = cg_image(pm.data(), pm.width() as usize, pm.height() as usize) else { return };
        let moved = self.panel.frame() != frame;
        without_animation(|| {
            if moved {
                self.layout(frame);
            }
            let (w, h) = (pm.width() as f64 / scale, pm.height() as f64 / scale);
            // Layers count from the bottom; the rounding slack of the pixmap belongs below the card.
            self.picture.setFrame(NSRect::new(NSPoint::new(-margin, frame.size.height + margin - h), NSSize::new(w, h)));
            self.picture.setContentsScale(scale);
            let img: &AnyObject = (*img).as_ref();
            // SAFETY: a CGImage is a documented type for `contents`; the layer retains it.
            unsafe { self.picture.setContents(Some(img)) };
        });
        if moved {
            self.panel.invalidateShadow();
        }
    }

    /// Take the window off the screen and let go of it once the current event is done: this runs
    /// inside the window's own event handlers.
    pub fn destroy(self) {
        self.panel.orderOut(None);
        self.panel.close();
        let _ = Retained::autorelease_ptr(self.view);
        let _ = Retained::autorelease_ptr(self.panel);
    }
}

/// Apply layer changes at once: Core Animation would fade and slide them.
fn without_animation(f: impl FnOnce()) {
    CATransaction::begin();
    CATransaction::setDisableActions(true);
    f();
    CATransaction::commit();
}

// ---------------------------------------------------------------------------------------------
// Input
// ---------------------------------------------------------------------------------------------

/// A pointer event, for `popup_mac::mouse`.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Mouse {
    Move { pressed: bool },
    Down { double: bool },
    Up,
    Leave,
}

#[derive(Default)]
pub struct Input {
    /// Text an input method is composing (Japanese, dead keys, ...), not yet part of the field.
    marked: RefCell<String>,
    wheel: RefCell<Wheel>,
}

define_class!(
    /// Receives the popup's keyboard, mouse and text input. Draws nothing.
    // SAFETY: NSView may be subclassed; no Drop.
    #[unsafe(super(NSView))]
    #[thread_kind = MainThreadOnly]
    #[name = "OTPopupView"]
    #[ivars = Input]
    pub struct PageView;

    impl PageView {
        // y down, like the page's coordinates.
        #[unsafe(method(isFlipped))]
        fn is_flipped(&self) -> bool {
            true
        }
        #[unsafe(method(acceptsFirstResponder))]
        fn accepts_first_responder(&self) -> bool {
            true
        }
        #[unsafe(method(acceptsFirstMouse:))]
        fn accepts_first_mouse(&self, _e: Option<&NSEvent>) -> bool {
            true
        }

        #[unsafe(method(keyDown:))]
        fn key_down(&self, e: &NSEvent) {
            // While a composition is open, Return, Escape and the arrows belong to the input method.
            if !self.composing() && self.page_key(e) {
                return;
            }
            self.interpretKeyEvents(&NSArray::from_slice(&[e]));
        }
        // The app has no Edit menu to turn Cmd+C into a command, so it arrives here.
        #[unsafe(method(performKeyEquivalent:))]
        fn key_equivalent(&self, e: &NSEvent) -> bool {
            e.modifierFlags().contains(NSEventModifierFlags::Command) && !self.composing() && self.page_key(e)
        }

        #[unsafe(method(mouseMoved:))]
        fn mouse_moved(&self, e: &NSEvent) {
            self.mouse(e, Mouse::Move { pressed: false });
        }
        #[unsafe(method(mouseDragged:))]
        fn mouse_dragged(&self, e: &NSEvent) {
            self.mouse(e, Mouse::Move { pressed: true });
        }
        #[unsafe(method(mouseDown:))]
        fn mouse_down(&self, e: &NSEvent) {
            self.finish_composition();
            self.mouse(e, Mouse::Down { double: e.clickCount() > 0 && e.clickCount() % 2 == 0 });
        }
        #[unsafe(method(mouseUp:))]
        fn mouse_up(&self, e: &NSEvent) {
            self.mouse(e, Mouse::Up);
        }
        #[unsafe(method(mouseExited:))]
        fn mouse_exited(&self, e: &NSEvent) {
            self.mouse(e, Mouse::Leave);
        }
        // Also the inertia of a trackpad flick, which arrives as ordinary scroll events.
        #[unsafe(method(scrollWheel:))]
        fn scroll_wheel(&self, e: &NSEvent) {
            let units = self.ivars().wheel.borrow_mut().units(e.scrollingDeltaY() as f32, e.hasPreciseScrollingDeltas());
            if units != 0 {
                super::wheel(units);
            }
        }
    }

    // SAFETY: NSObjectProtocol has no safety requirements.
    unsafe impl NSObjectProtocol for PageView {}

    // SAFETY: every required method is implemented with the signature AppKit declares.
    unsafe impl NSTextInputClient for PageView {
        #[unsafe(method(insertText:replacementRange:))]
        fn insert_text(&self, s: &AnyObject, replace: NSRange) {
            self.ivars().marked.borrow_mut().clear();
            super::insert_text(&plain(s), utf16_range(replace));
        }
        #[unsafe(method(doCommandBySelector:))]
        fn do_command(&self, s: Sel) {
            if !self.composing() {
                super::command(&s.name().to_string_lossy());
            }
        }
        #[unsafe(method(setMarkedText:selectedRange:replacementRange:))]
        fn set_marked_text(&self, s: &AnyObject, _selected: NSRange, _replace: NSRange) {
            // Without a caret there is nothing to compose into (a dead key on a page of switches).
            let text = if super::caret().is_some() { plain(s) } else { String::new() };
            self.ivars().marked.replace(text);
            super::redraw();
        }
        #[unsafe(method(unmarkText))]
        fn unmark_text(&self) {
            self.commit_marked();
        }
        #[unsafe(method(selectedRange))]
        fn selected_range(&self) -> NSRange {
            super::selection_utf16().map_or(NSRange::new(NSNotFound as usize, 0), |(a, b)| NSRange::new(a, b - a))
        }
        #[unsafe(method(markedRange))]
        fn marked_range(&self) -> NSRange {
            let n = self.ivars().marked.borrow().encode_utf16().count();
            let at = super::selection_utf16().map_or(0, |(a, _)| a);
            if n == 0 { NSRange::new(NSNotFound as usize, 0) } else { NSRange::new(at, n) }
        }
        #[unsafe(method(hasMarkedText))]
        fn has_marked_text(&self) -> bool {
            self.composing()
        }
        #[unsafe(method_id(attributedSubstringForProposedRange:actualRange:))]
        fn substring(&self, r: NSRange, _actual: *mut NSRange) -> Option<Retained<NSAttributedString>> {
            let text = utf16_range(r).and_then(|(a, b)| super::text_utf16(a, b));
            text.map(|t| NSAttributedString::from_nsstring(&NSString::from_str(&t)))
        }
        #[unsafe(method_id(validAttributesForMarkedText))]
        fn valid_attributes(&self) -> Retained<NSArray<NSAttributedStringKey>> {
            NSArray::new()
        }
        #[unsafe(method(firstRectForCharacterRange:actualRange:))]
        fn first_rect(&self, _r: NSRange, _actual: *mut NSRange) -> NSRect {
            let r = super::caret().map_or(NSRect::ZERO, |(x, top, h)| NSRect::new(NSPoint::new(x, top), NSSize::new(1.0, h)));
            let r = self.convertRect_toView(r, None);
            self.window().map_or(r, |w| w.convertRectToScreen(r))
        }
        // Lets the input method put its candidates above the popup.
        #[unsafe(method(windowLevel))]
        fn window_level(&self) -> NSInteger {
            NSPopUpMenuWindowLevel
        }
        #[unsafe(method(characterIndexForPoint:))]
        fn index_for_point(&self, _p: NSPoint) -> usize {
            NSNotFound as usize
        }
    }
);

impl PageView {
    fn new(mtm: MainThreadMarker, frame: NSRect) -> Retained<PageView> {
        let v = PageView::alloc(mtm).set_ivars(Input::default());
        // SAFETY: NSView's designated initialiser.
        let v: Retained<PageView> = unsafe { msg_send![super(v), initWithFrame: frame] };
        // SAFETY: the view owns the area and outlives it; AppKit does not retain the owner.
        let area = unsafe {
            NSTrackingArea::initWithRect_options_owner_userInfo(
                NSTrackingArea::alloc(),
                frame,
                NSTrackingAreaOptions::MouseMoved | NSTrackingAreaOptions::MouseEnteredAndExited | NSTrackingAreaOptions::ActiveAlways | NSTrackingAreaOptions::InVisibleRect,
                Some(&v),
                None,
            )
        };
        v.addTrackingArea(&area);
        v
    }

    /// The text being composed (empty: none).
    pub fn marked(&self) -> String {
        self.ivars().marked.borrow().clone()
    }

    fn composing(&self) -> bool {
        !self.ivars().marked.borrow().is_empty()
    }

    /// Put the composed text into the field as it stands.
    fn commit_marked(&self) {
        let s = self.ivars().marked.take();
        if !s.is_empty() {
            super::insert_text(&s, None);
        }
    }

    /// Commit and tell the input method that its composition is over.
    pub fn finish_composition(&self) {
        if self.composing() {
            self.commit_marked();
            if let Some(c) = self.inputContext() {
                c.discardMarkedText();
            }
        }
    }

    fn page_key(&self, e: &NSEvent) -> bool {
        let f = e.modifierFlags();
        let mods = Mods {
            shift: f.contains(NSEventModifierFlags::Shift),
            ctrl: f.contains(NSEventModifierFlags::Control),
            option: f.contains(NSEventModifierFlags::Option),
            cmd: f.contains(NSEventModifierFlags::Command),
        };
        let letter = e.charactersIgnoringModifiers().and_then(|s| s.to_string().chars().next());
        super::key(e.keyCode(), mods, letter)
    }

    fn mouse(&self, e: &NSEvent, kind: Mouse) {
        let p = self.convertPoint_fromView(e.locationInWindow(), None);
        super::mouse(kind, (p.x as f32, p.y as f32));
    }
}

/// `(start, end)` of a range, `None` for "no range".
fn utf16_range(r: NSRange) -> Option<(usize, usize)> {
    (r.location != NSNotFound as usize && r.length > 0).then(|| (r.location, r.location.saturating_add(r.length)))
}

/// The input system hands over an NSString or an NSAttributedString.
fn plain(s: &AnyObject) -> String {
    if let Some(a) = s.downcast_ref::<NSAttributedString>() {
        return a.string().to_string();
    }
    s.downcast_ref::<NSString>().map(|s| s.to_string()).unwrap_or_default()
}
