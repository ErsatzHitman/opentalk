//! The AppKit layer of the pill: a borderless, non-activating panel above everything on every Space.
//! Its shapes are the system's Liquid Glass (a blur before macOS 26); everything else is drawn by
//! [`super::layers`] into plain layers below and above them. Hit-testing, hover, click against drag,
//! the right-click menu, displays and scales, and the on-demand animation clock are here.
//!
//! Positions are global points with the origin at the top left of the primary display and y down (as
//! Core Graphics events and the Windows code have them); [`Flip`] converts to AppKit's y-up space.
//!
//! AppKit calls the view while the pill may be borrowed (moving the panel reports a new scale at
//! once), so everything that arrives is a [`Msg`]: handled right away, or after the current borrow.

use super::anim::{QuietRun, SLOW_TICK_MS, TICK_MS};
use super::diag::Series;
use super::layers::{Changed, Finish, GLASS_SPACING, Layers, SURFACES};
use super::model::{Hit, RenderState, ToastKind};
use super::pacer::{present_time, vsync_divisor};
use super::place::place_window;
use super::raster::{DevRect, Rect};
use super::render::pixel_size;
use super::theme::{Palette, resolve_dark};
use super::{PillEvent, PillMode, PillOptions};
use crate::core::config::Theme;
use crate::core::mac::post_main;
use crate::core::timing::now_ms;
use crate::daemon::audio::{arm_level_wake, disarm_level_wake, take_peak};
use crate::{log_info, log_warn};
use block2::RcBlock;
use objc2::rc::{Retained, autoreleasepool};
use objc2::runtime::{AnyClass, AnyObject, NSObjectProtocol, ProtocolObject};
use objc2::{AnyThread, DefinedClass, MainThreadMarker, MainThreadOnly, Message, define_class, msg_send, sel};
use objc2_app_kit::*;
use objc2_core_foundation::{CFData, CFRetained, CGPoint, CGRect, CGSize};
use objc2_core_graphics::{CGBitmapInfo, CGColorRenderingIntent, CGColorSpace, CGDataProvider, CGEvent, CGImage, CGImageAlphaInfo, kCGColorSpaceSRGB};
use objc2_foundation::{
    NSInteger, NSNotification, NSNotificationCenter, NSNotificationName, NSNumber, NSPoint, NSRect, NSRunLoop, NSRunLoopCommonModes, NSSize,
    NSString, NSTimer,
};
use objc2_quartz_core::{CACurrentMediaTime, CADisplayLink, CAFrameRateRange, CALayer, CATransaction};
use std::cell::{OnceCell, RefCell};
use std::collections::VecDeque;
use std::ptr::NonNull;
use std::rc::{Rc, Weak};
use std::sync::Arc;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use tiny_skia::Pixmap;

#[path = "demo_mac.rs"]
pub mod demo;

/// Pointer travel that turns a press into a drag (points).
const DRAG_THRESHOLD: f64 = 5.0;

// --- displays -----------------------------------------------------------------------------------

/// Converts between AppKit's global space (y up from the bottom of the primary display) and ours
/// (y down from its top).
#[derive(Clone, Copy)]
struct Flip(f64);

impl Flip {
    fn new(mtm: MainThreadMarker) -> Flip {
        Flip(NSScreen::screens(mtm).firstObject().map_or(0.0, |s| s.frame().size.height))
    }

    fn point(self, p: NSPoint) -> (f64, f64) {
        (p.x, self.0 - p.y)
    }

    fn rect(self, (x, y): (f64, f64), (w, h): (f64, f64)) -> NSRect {
        NSRect::new(NSPoint::new(x, self.0 - y - h), NSSize::new(w, h))
    }

    /// `(l, t, r, b)` in whole points.
    fn bounds(self, r: NSRect) -> (i32, i32, i32, i32) {
        let (l, b) = self.point(r.origin);
        (l.round() as i32, (b - r.size.height).round() as i32, (l + r.size.width).round() as i32, b.round() as i32)
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct Display {
    id: u32,
    frame: (i32, i32, i32, i32),
    /// Without the menu bar and the Dock.
    work: (i32, i32, i32, i32),
    scale: f32,
    hz: f64,
}

/// Stand-in when macOS reports no display at all (all asleep or unplugged).
const NO_DISPLAY: Display = Display { id: 0, frame: (0, 0, 1440, 900), work: (0, 25, 1440, 900), scale: 2.0, hz: 60.0 };

fn displays(mtm: MainThreadMarker) -> Vec<Display> {
    let flip = Flip::new(mtm);
    let key = NSString::from_str("NSScreenNumber");
    NSScreen::screens(mtm)
        .iter()
        .map(|s| Display {
            id: s.deviceDescription().objectForKey(&key).and_then(|n| n.downcast::<NSNumber>().ok()).map_or(0, |n| n.unsignedIntValue()),
            frame: flip.bounds(s.frame()),
            work: flip.bounds(s.visibleFrame()),
            scale: s.backingScaleFactor() as f32,
            hz: s.maximumFramesPerSecond() as f64,
        })
        .collect()
}

/// The display at `p`, else the nearest one.
fn display_at(all: &[Display], p: (f64, f64)) -> Display {
    let away = |d: &Display| {
        let (l, t, r, b) = d.frame;
        let out = |v: f64, lo: i32, hi: i32| (lo as f64 - v).max(v - hi as f64).max(0.0);
        out(p.0, l, r).hypot(out(p.1, t, b))
    };
    all.iter().copied().min_by(|a, b| away(a).total_cmp(&away(b))).unwrap_or(NO_DISPLAY)
}

/// Whether two display lists differ in more than their work areas (the Dock moved or resized).
fn rearranged(a: &[Display], b: &[Display]) -> bool {
    a.len() != b.len() || a.iter().zip(b).any(|(a, b)| (a.id, a.frame) != (b.id, b.frame) || a.scale != b.scale)
}

// --- the view -------------------------------------------------------------------------------------

/// Something that happened outside, in our global points where it has a place.
#[derive(Clone, Copy, Debug)]
enum Msg {
    Move((f64, f64)),
    Leave,
    Down((f64, f64)),
    Drag((f64, f64)),
    Up((f64, f64)),
    Right((f64, f64)),
    /// An animation frame, shown at this media time (seconds).
    Frame(Option<f64>),
    /// The microphone went above silence during a slow spell.
    Level,
    Scale,
    Appearance,
    Accessibility,
    Displays,
    /// The Mac or its displays woke up.
    Awake,
    Menu(NSInteger),
}

define_class!(
    // SAFETY: NSPanel has no subclassing requirements beyond being used on the main thread.
    /// Never key or main, so a click on the pill leaves the user's app active.
    #[unsafe(super(NSPanel))]
    #[thread_kind = MainThreadOnly]
    #[name = "OpenTalkPillPanel"]
    struct Panel;

    impl Panel {
        #[unsafe(method(canBecomeKeyWindow))]
        fn can_become_key(&self) -> bool {
            false
        }

        #[unsafe(method(canBecomeMainWindow))]
        fn can_become_main(&self) -> bool {
            false
        }

        // AppKit's own (private) question whether the window's materials look active. A panel of a
        // background app never does, and its glass would be drawn in the flat inactive look. If a
        // macOS stops asking, that look is all that is lost.
        #[unsafe(method(_hasActiveAppearance))]
        fn has_active_appearance(&self) -> bool {
            true
        }
    }
);

define_class!(
    // SAFETY: NSView has no subclassing requirements beyond being used on the main thread.
    /// The panel's content view: turns events, clock ticks and menu choices into messages.
    #[unsafe(super(NSView))]
    #[thread_kind = MainThreadOnly]
    #[name = "OpenTalkPillView"]
    #[ivars = OnceCell<Weak<Shared>>]
    struct Root;

    impl Root {
        #[unsafe(method(acceptsFirstMouse:))]
        fn accepts_first_mouse(&self, _e: Option<&NSEvent>) -> bool {
            true
        }

        // the glass views are decoration: every event is for this view
        #[unsafe(method_id(hitTest:))]
        fn hit_test(&self, _p: NSPoint) -> Option<Retained<NSView>> {
            Some(Retained::into_super(self.retain()))
        }

        #[unsafe(method(mouseEntered:))]
        fn mouse_entered(&self, _e: &NSEvent) {
            // made up by AppKit, so there may be no position in it
            self.send(Msg::Move(cursor(self.mtm())));
        }

        #[unsafe(method(mouseMoved:))]
        fn mouse_moved(&self, e: &NSEvent) {
            self.send(Msg::Move(at(e, self.mtm())));
        }

        #[unsafe(method(mouseExited:))]
        fn mouse_exited(&self, _e: &NSEvent) {
            self.send(Msg::Leave);
        }

        #[unsafe(method(mouseDown:))]
        fn mouse_down(&self, e: &NSEvent) {
            let p = at(e, self.mtm());
            // Control-click is the secondary click of a one-button mouse
            self.send(if e.modifierFlags().contains(NSEventModifierFlags::Control) { Msg::Right(p) } else { Msg::Down(p) });
        }

        #[unsafe(method(mouseDragged:))]
        fn mouse_dragged(&self, e: &NSEvent) {
            self.send(Msg::Drag(at(e, self.mtm())));
        }

        #[unsafe(method(mouseUp:))]
        fn mouse_up(&self, e: &NSEvent) {
            self.send(Msg::Up(at(e, self.mtm())));
        }

        #[unsafe(method(rightMouseDown:))]
        fn right_mouse_down(&self, e: &NSEvent) {
            self.send(Msg::Right(at(e, self.mtm())));
        }

        #[unsafe(method(viewDidChangeBackingProperties))]
        fn backing_changed(&self) {
            // SAFETY: forwards the override with its own signature.
            let _: () = unsafe { msg_send![super(self), viewDidChangeBackingProperties] };
            self.send(Msg::Scale);
        }

        #[unsafe(method(viewDidChangeEffectiveAppearance))]
        fn appearance_changed(&self) {
            // SAFETY: forwards the override with its own signature.
            let _: () = unsafe { msg_send![super(self), viewDidChangeEffectiveAppearance] };
            self.send(Msg::Appearance);
        }

        #[unsafe(method(frameDue:))]
        fn frame_due(&self, link: &CADisplayLink) {
            self.send(Msg::Frame(Some(link.targetTimestamp())));
        }

        #[unsafe(method(timerFired:))]
        fn timer_fired(&self, _t: &NSTimer) {
            self.send(Msg::Frame(None));
        }

        #[unsafe(method(menuPicked:))]
        fn menu_picked(&self, item: &NSMenuItem) {
            self.send(Msg::Menu(item.tag()));
        }
    }
);

impl Root {
    fn new(mtm: MainThreadMarker, frame: NSRect) -> Retained<Root> {
        let v = Root::alloc(mtm).set_ivars(OnceCell::new());
        // SAFETY: NSView's designated initialiser.
        let v: Retained<Root> = unsafe { msg_send![super(v), initWithFrame: frame] };
        // SAFETY: the owner is the view itself, which outlives its own tracking area.
        let area = unsafe {
            NSTrackingArea::initWithRect_options_owner_userInfo(
                NSTrackingArea::alloc(),
                frame,
                NSTrackingAreaOptions::MouseEnteredAndExited
                    | NSTrackingAreaOptions::MouseMoved
                    | NSTrackingAreaOptions::ActiveAlways
                    | NSTrackingAreaOptions::InVisibleRect,
                Some(&v),
                None,
            )
        };
        v.addTrackingArea(&area);
        v
    }

    fn send(&self, msg: Msg) {
        if let Some(s) = self.ivars().get().and_then(Weak::upgrade) {
            s.deliver(msg);
        }
    }
}

/// Where a mouse event happened. The event's own position: the window may have moved since, and the
/// cursor may have too.
fn at(e: &NSEvent, mtm: MainThreadMarker) -> (f64, f64) {
    match e.CGEvent() {
        Some(e) => {
            let p = CGEvent::location(Some(&e));
            (p.x, p.y)
        }
        None => cursor(mtm),
    }
}

fn cursor(mtm: MainThreadMarker) -> (f64, f64) {
    Flip::new(mtm).point(NSEvent::mouseLocation())
}

/// The material of the shapes.
enum Body {
    /// Liquid Glass (macOS 26): one view per surface, melting together in their container.
    Glass(Vec<Retained<NSGlassEffectView>>),
    /// The older blur: one view over the whole window, cut to the outline of the shapes.
    Blur(Retained<NSVisualEffectView>),
}

fn has_glass() -> bool {
    AnyClass::get(c"NSGlassEffectView").is_some()
}

struct View {
    panel: Retained<Panel>,
    root: Retained<Root>,
    body: Body,
    below: Retained<CALayer>,
    above: Retained<CALayer>,
    bars: Retained<CALayer>,
    /// The theme the body has.
    dark: Option<bool>,
}

impl View {
    fn new(mtm: MainThreadMarker) -> View {
        let frame = NSRect::new(NSPoint::ZERO, NSSize::new(1.0, 1.0));
        // SAFETY: NSPanel's designated initialiser.
        let panel: Retained<Panel> = unsafe {
            msg_send![super(Panel::alloc(mtm).set_ivars(())),
                initWithContentRect: frame,
                styleMask: NSWindowStyleMask::Borderless | NSWindowStyleMask::NonactivatingPanel,
                backing: NSBackingStoreType::Buffered,
                defer: false]
        };
        // SAFETY: the panel is owned by `Retained`; AppKit must not release it once more on close.
        unsafe { panel.setReleasedWhenClosed(false) };
        panel.setTitle(&NSString::from_str("OpenTalk Pill"));
        panel.setOpaque(false);
        panel.setBackgroundColor(Some(&NSColor::clearColor()));
        panel.setHasShadow(false);
        panel.setHidesOnDeactivate(false);
        panel.setCanHide(false);
        panel.setMovable(false);
        panel.setAnimationBehavior(NSWindowAnimationBehavior::None);
        // above the Dock and other apps' full-screen windows, on every Space, never in Exposé
        panel.setLevel(NSStatusWindowLevel);
        panel.setCollectionBehavior(
            NSWindowCollectionBehavior::CanJoinAllSpaces
                | NSWindowCollectionBehavior::CanJoinAllApplications
                | NSWindowCollectionBehavior::FullScreenAuxiliary
                | NSWindowCollectionBehavior::Stationary
                | NSWindowCollectionBehavior::IgnoresCycle,
        );
        panel.setAcceptsMouseMovedEvents(true);
        // Said explicitly, so AppKit stops guessing from the pixels: the whole window takes clicks,
        // and `Inner::sync_pass` lets them through where nothing is drawn.
        panel.setIgnoresMouseEvents(false);

        let root = Root::new(mtm, frame);
        root.setWantsLayer(true);
        // A view keeps its place among its siblings; a bare layer beside the glass views would not.
        let host = || {
            let v = NSView::initWithFrame(NSView::alloc(mtm), frame);
            v.setAutoresizingMask(NSAutoresizingMaskOptions::ViewWidthSizable | NSAutoresizingMaskOptions::ViewHeightSizable);
            v.setWantsLayer(true);
            v
        };
        let layer_in = |v: &NSView| {
            let l = CALayer::new();
            if let Some(root) = v.layer() {
                root.addSublayer(&l);
            }
            l
        };
        let under = host();
        let below = layer_in(&under);
        root.addSubview(&under);
        let body = if has_glass() {
            let container = NSGlassEffectContainerView::initWithFrame(NSGlassEffectContainerView::alloc(mtm), frame);
            container.setAutoresizingMask(NSAutoresizingMaskOptions::ViewWidthSizable | NSAutoresizingMaskOptions::ViewHeightSizable);
            container.setSpacing(GLASS_SPACING as f64);
            let content = host();
            let shapes: Vec<_> = (0..SURFACES)
                .map(|_| {
                    let g = NSGlassEffectView::new(mtm);
                    g.setStyle(NSGlassEffectViewStyle::Regular);
                    g.setHidden(true);
                    content.addSubview(&g);
                    g
                })
                .collect();
            container.setContentView(Some(&content));
            root.addSubview(&container);
            Body::Glass(shapes)
        } else {
            let v = NSVisualEffectView::initWithFrame(NSVisualEffectView::alloc(mtm), frame);
            v.setAutoresizingMask(NSAutoresizingMaskOptions::ViewWidthSizable | NSAutoresizingMaskOptions::ViewHeightSizable);
            v.setMaterial(NSVisualEffectMaterial::HUDWindow);
            v.setBlendingMode(NSVisualEffectBlendingMode::BehindWindow);
            v.setState(NSVisualEffectState::Active);
            root.addSubview(&v);
            Body::Blur(v)
        };
        let over = host();
        let above = layer_in(&over);
        let bars = layer_in(&over);
        root.addSubview(&over);
        panel.setContentView(Some(&root));
        View { panel, root, body, below, above, bars, dark: None }
    }

    /// Pin the body to the theme. Left alone, glass follows what is behind it instead, and flips
    /// between light and dark under text of one colour.
    fn set_theme(&mut self, dark: bool) {
        if self.dark == Some(dark) {
            return;
        }
        self.dark = Some(dark);
        // SAFETY: constants exported by AppKit.
        let look = NSAppearance::appearanceNamed(unsafe { if dark { NSAppearanceNameDarkAqua } else { NSAppearanceNameAqua } });
        match &self.body {
            Body::Glass(shapes) => {
                for g in shapes {
                    g.setAppearance(look.as_deref());
                    // private: 1 turns the following off (0 is automatic, 2 on)
                    if g.respondsToSelector(sel!(set_adaptiveAppearance:)) {
                        // SAFETY: the setter takes an NSInteger.
                        let _: () = unsafe { msg_send![&**g, set_adaptiveAppearance: 1 as NSInteger] };
                    }
                }
            }
            Body::Blur(v) => v.setAppearance(look.as_deref()),
        }
    }

    /// Show a frame: everything it changed, in one commit and without implicit animations.
    fn show(&self, l: &Layers, c: &Changed, scale: f32) {
        let (w, h) = l.size();
        let s = scale as f64;
        let full = DevRect::full(w as i32, h as i32);
        CATransaction::begin();
        CATransaction::setDisableActions(true);
        if c.below {
            put(&self.below, &l.below, full, s);
        }
        if c.above {
            put(&self.above, &l.above, full, s);
        }
        if let Some(r) = c.bars {
            put(&self.bars, &l.bars, r, s);
        }
        if c.shape {
            let up = h as f64 / s;
            match &self.body {
                Body::Glass(shapes) => {
                    for (g, r) in shapes.iter().zip(&l.surfaces) {
                        g.setHidden(r.is_none());
                        if let Some(r) = r {
                            g.setFrame(y_up(*r, up));
                            g.setCornerRadius(r.w().min(r.h()) as f64 * 0.5);
                        }
                    }
                }
                Body::Blur(v) => {
                    if let Some(m) = l.mask.as_ref().and_then(|m| image(m, full)) {
                        let size = NSSize::new(w as f64 / s, up);
                        v.setMaskImage(Some(&NSImage::initWithCGImage_size(NSImage::alloc(), &m, size)));
                    }
                }
            }
        }
        CATransaction::commit();
    }
}

/// A rectangle of the drawing in a view `h` points tall.
fn y_up(r: Rect, h: f64) -> NSRect {
    NSRect::new(NSPoint::new(r.l as f64, h - r.b as f64), NSSize::new(r.w() as f64, r.h() as f64))
}

/// Show the part `r` of `pm` in `layer`, at its place in the window.
fn put(layer: &CALayer, pm: &Pixmap, r: DevRect, scale: f64) {
    let img = image(pm, r);
    // SAFETY: a CGImage is what `contents` takes, and every Core Foundation object is an Objective-C one.
    unsafe { layer.setContents(img.as_deref().map(|i| &*std::ptr::from_ref::<CGImage>(i).cast::<AnyObject>())) };
    if img.is_some() {
        let px = |v: i32| v as f64 / scale;
        layer.setContentsScale(scale);
        layer.setFrame(CGRect::new(
            CGPoint::new(px(r.x0), px(pm.height() as i32 - r.y1)),
            CGSize::new(px(r.width()), px(r.y1 - r.y0)),
        ));
    }
}

/// A copy of the part `r` of `pm`; `None` when it is empty.
fn image(pm: &Pixmap, r: DevRect) -> Option<CFRetained<CGImage>> {
    if r.is_empty() {
        return None;
    }
    let (w, h, stride) = (r.width() as usize, (r.y1 - r.y0) as usize, pm.width() as usize * 4);
    let mut px = Vec::with_capacity(w * h * 4);
    for y in r.y0 as usize..r.y1 as usize {
        px.extend_from_slice(&pm.data()[y * stride + r.x0 as usize * 4..][..w * 4]);
    }
    let provider = CGDataProvider::with_cf_data(Some(&CFData::from_bytes(&px)))?;
    // SAFETY: a constant exported by Core Graphics.
    let space = CGColorSpace::with_name(Some(unsafe { kCGColorSpaceSRGB }))?;
    // SAFETY: the provider holds `w * h` tightly packed 8-bit RGBA pixels; no decode array.
    unsafe {
        CGImage::new(
            w,
            h,
            8,
            32,
            w * 4,
            Some(&space),
            CGBitmapInfo(CGImageAlphaInfo::PremultipliedLast.0),
            Some(&provider),
            std::ptr::null(),
            false,
            CGColorRenderingIntent::RenderingIntentDefault,
        )
    }
}

// --- the clock ------------------------------------------------------------------------------------

/// The running animation clock. At rest there is none: an idle pill costs nothing.
enum Clock {
    Off,
    /// A still recording: ~15 Hz, until the microphone hears something.
    Slow(Retained<NSTimer>),
    /// Paced by the display (macOS 14).
    Link(Retained<CADisplayLink>),
    Timer(Retained<NSTimer>),
}

impl Clock {
    fn timer(root: &Root, ms: u32) -> Retained<NSTimer> {
        // SAFETY: `timerFired:` is a method of the target with this signature; the run loop is the
        // main one, where the view lives.
        unsafe {
            let t = NSTimer::timerWithTimeInterval_target_selector_userInfo_repeats(ms as f64 / 1000.0, root, sel!(timerFired:), None, true);
            NSRunLoop::mainRunLoop().addTimer_forMode(&t, NSRunLoopCommonModes);
            t
        }
    }

    /// Full rate for a display refreshing at `hz`: every refresh, or every second one on a fast panel.
    fn full(root: &Root, hz: f64) -> Clock {
        if !root.respondsToSelector(sel!(displayLinkWithTarget:selector:)) {
            return Clock::Timer(Self::timer(root, TICK_MS));
        }
        let hz = if hz > 0.0 { hz } else { 60.0 };
        let fps = (hz / vsync_divisor(hz) as f64) as f32;
        // SAFETY: `frameDue:` is a method of the target with this signature.
        unsafe {
            let l = root.displayLinkWithTarget_selector(root, sel!(frameDue:));
            l.setPreferredFrameRateRange(CAFrameRateRange { minimum: fps * 0.5, maximum: fps, preferred: fps });
            l.addToRunLoop_forMode(&NSRunLoop::mainRunLoop(), NSRunLoopCommonModes);
            Clock::Link(l)
        }
    }

    fn is_full_rate(&self) -> bool {
        matches!(self, Clock::Link(_) | Clock::Timer(_))
    }
}

/// The link and the timers retain the view and the run loop retains them: both let go here.
impl Drop for Clock {
    fn drop(&mut self) {
        match self {
            Clock::Off => {}
            Clock::Link(l) => l.invalidate(),
            Clock::Slow(t) | Clock::Timer(t) => t.invalidate(),
        }
    }
}

// --- window state ---------------------------------------------------------------------------------

struct Down {
    hit: Hit,
    screen: (f64, f64),
    win_pos: (f64, f64),
    dragging: bool,
}

pub(super) struct Inner {
    pub st: RenderState,
    pub opts: PillOptions,
    level: Arc<AtomicU32>,
    on_event: Option<Box<dyn FnMut(PillEvent)>>,
    /// The window these belong to, for whatever calls back.
    me: Weak<Shared>,
    /// Names the window to the capture thread (see [`wake_window`]).
    id: u64,
    mtm: MainThreadMarker,
    view: View,
    layers: Layers,
    finish: Finish,
    /// Reduce Motion: every change is immediate; only the live waveform and the glow still move.
    still: bool,
    clock: Clock,
    /// Token of the capture-side level wake armed for the current slow spell.
    level_wake: Option<u64>,
    displays: Vec<Display>,
    /// The display the pill docks on.
    monitor: Display,
    pos: (f64, f64),
    custom_pos: Option<(f64, f64)>,
    visible: bool,
    /// Clicks go to the window below: the cursor is over a transparent part.
    passing: bool,
    /// Watches the cursor while it is within the window's frame; see [`Inner::sync_pass`].
    watch: Option<Vec<Retained<AnyObject>>>,
    down: Option<Down>,
    /// Frames handled: every present call that had something to show, whether it was drawn or
    /// skipped because nothing visible changed (tests and diagnostics).
    frames: u64,
    /// Frames skipped because no pixel changed.
    skipped: u64,
    /// Frames that updated only the bars or the glow.
    partial: u64,
    /// Consecutive recording frames that changed nothing; a long run slows the clock.
    quiet: QuietRun,
    /// Time of the newest frame shown (ms). Frames are sampled at the time they will be shown, which
    /// can be ahead of the clock; every later frame and every state change is stamped no earlier
    /// than this, so the animation never steps back.
    last_t: f64,
    /// Presentation time of the tick being handled (set only around that tick's frame).
    frame_t: Option<f64>,
    /// Timing measurements of the current recording (logged when it ends).
    diag: RecDiag,
}

/// Measurements of one recording, collected only while the pill is in the Recording mode and written
/// to the log as one line when it ends (see `diag.rs`).
#[derive(Default)]
struct RecDiag {
    on: bool,
    /// Wall time between frames that were drawn.
    frame_gap: Series,
    /// Wall time between handled animation ticks.
    tick_gap: Series,
    /// Time to hand a drawn frame to Core Animation.
    commit: Series,
    last_frame: Option<f64>,
    last_tick: Option<f64>,
    /// `frames`, `skipped` and `partial` when the recording began.
    base: [u64; 3],
}

/// What a message asks for once the borrow is released.
#[derive(Default)]
struct Outcome {
    events: Vec<PillEvent>,
    menu: bool,
}

impl Inner {
    fn now(&self) -> f64 {
        now_ms().max(self.last_t)
    }

    /// Window size in points.
    fn size(&self) -> (f64, f64) {
        let (w, h) = super::model::window_size(&self.st);
        (w as f64, h as f64)
    }

    fn default_pos(&self) -> (f64, f64) {
        let (w, h) = self.size();
        // in points, so the scale is 1
        let (x, y) = place_window(self.monitor.work, (w as i32, h as i32), self.opts.position, 1.0);
        (x as f64, y as f64)
    }

    /// Place the window, follow the scale of the display it lands on and draw a full frame.
    fn relayout(&mut self) {
        self.pos = self.custom_pos.unwrap_or_else(|| self.default_pos());
        let (w, h) = self.size();
        let scale = display_at(&self.displays, (self.pos.0 + w * 0.5, self.pos.1 + h * 0.5)).scale;
        let before = self.st.scale;
        self.st.set_scale(scale);
        if (self.st.scale - before).abs() > f32::EPSILON {
            // another scale: build the glow sprites for it off the main thread now, so the first stop
            // on this display does not pay for the blur in the middle of the shrink
            let scale = self.st.scale;
            let _ = std::thread::Builder::new().name("pill-sprites".into()).spawn(move || {
                let _ = super::glow::Sprites::get(scale);
            });
        }
        let (pw, ph) = pixel_size(&self.st);
        if self.layers.size() != (pw, ph)
            && let Some(l) = Layers::new(pw, ph, self.finish) {
                self.layers = l;
            }
        self.layers.reset();
        self.view.panel.setFrame_display(Flip::new(self.mtm).rect(self.pos, (w, h)), false);
        self.present();
    }

    /// Draw (or hide) the window.
    fn present(&mut self) {
        let t = self.frame_t.take().unwrap_or_else(|| self.now()).max(self.last_t);
        self.last_t = t;
        if self.still {
            self.st.settle();
        }
        let visible = self.st.wants_visible(t, self.opts.auto_hide) || self.st.is_animating(t);
        if !visible {
            // nothing to draw while hidden; the next visible frame is rendered from scratch
            if self.visible {
                self.view.panel.orderOut(None);
                self.visible = false;
                self.set_mouse(false, false);
            }
            self.layers.reset();
            self.quiet.reset();
            return;
        }
        if !self.visible {
            self.layers.reset();
        }
        self.view.set_theme(self.st.pal.dark);
        let changed = self.layers.render(&self.st, t, self.finish);
        self.frames += 1;
        if changed.nothing() {
            self.skipped += 1;
            self.quiet.frame(true);
            return;
        }
        // something moved: no slow cadence until the picture is static again
        self.quiet.frame(false);
        self.wake();
        if !changed.shape {
            self.partial += 1;
        }
        let started = self.diag.on.then(std::time::Instant::now);
        self.view.show(&self.layers, &changed, self.st.scale);
        if !self.visible {
            self.view.panel.orderFrontRegardless();
            self.visible = true;
        }
        if changed.shape {
            self.sync_pass();
        }
        if let Some(t0) = started {
            self.diag.commit.push(t0.elapsed().as_secs_f32() * 1000.0);
            let wall = now_ms();
            if let Some(prev) = self.diag.last_frame.replace(wall) {
                self.diag.frame_gap.push((wall - prev) as f32);
            }
        }
    }

    // --- diagnostics ---------------------------------------------------------------------

    /// A recording starts: start measuring.
    fn diag_begin(&mut self) {
        self.diag = RecDiag { on: true, base: [self.frames, self.skipped, self.partial], ..RecDiag::default() };
    }

    /// The recording ended: one log line with everything measured, so a report of lag comes with numbers.
    fn diag_end(&mut self) {
        if !self.diag.on {
            return;
        }
        let d = std::mem::take(&mut self.diag);
        let (frames, skipped, partial) = (self.frames - d.base[0], self.skipped - d.base[1], self.partial - d.base[2]);
        log_info!(
            "pill recording: {frames} ticks, {} drawn ({partial} partial, {} full), {skipped} skipped; frame gap {}; tick gap {}; commit {}; {} at {} Hz",
            frames - skipped,
            (frames - skipped).saturating_sub(partial),
            d.frame_gap.summary(),
            d.tick_gap.summary(),
            d.commit.summary(),
            if self.finish.glass { "glass" } else { "blur" },
            self.monitor.hz,
        );
    }

    // --- the clock -----------------------------------------------------------------------

    fn sync_timer(&mut self) {
        if self.st.is_animating(self.now()) {
            // an outside change (mode, pointer, options) always gets full rate
            self.quiet.reset();
            self.disarm();
            if !self.clock.is_full_rate() {
                self.clock = Clock::full(&self.view.root, self.monitor.hz);
            }
        }
    }

    fn disarm(&mut self) {
        if let Some(token) = self.level_wake.take() {
            disarm_level_wake(token);
        }
    }

    /// End a slow spell: back to the full rate.
    fn wake(&mut self) {
        if matches!(self.clock, Clock::Slow(_)) {
            self.disarm();
            self.quiet.reset();
            self.clock = Clock::full(&self.view.root, self.monitor.hz);
        }
    }

    /// The recording is visually static: tick slowly and ask the capture thread to wake the clock as
    /// soon as the mic gate opens. Nothing polls. The meter publishes exactly 0.0 while the room is
    /// silent, so "anything above 0" is the whole condition; a sound that is on (a steady tone is
    /// still a picture that cannot change for 130 ms) keeps the full rate.
    fn go_slow(&mut self) {
        let silent = |i: &Inner| f32::from_bits(i.level.load(Ordering::Relaxed)) <= 0.0;
        if !self.clock.is_full_rate() || !silent(self) {
            return;
        }
        // Order matters: slow first, then arm, then re-check, so a rise at any point in between is
        // either announced by the capture thread or caught here.
        self.clock = Clock::Slow(Clock::timer(&self.view.root, SLOW_TICK_MS));
        let id = self.id;
        self.level_wake = Some(arm_level_wake(0.0, 0.0, Box::new(move || post_main(move || wake_window(id)))));
        if !silent(self) {
            self.wake();
        }
    }

    /// State changed from outside: draw once and (re)start the clock.
    fn refresh(&mut self) {
        if self.layers.size() != pixel_size(&self.st) {
            self.relayout();
        }
        self.present();
        self.sync_timer();
    }

    // --- pointer ---------------------------------------------------------------------------

    fn hit_at(&self, (x, y): (f64, f64)) -> Hit {
        self.st.hit_test((x - self.pos.0) as f32, (y - self.pos.1) as f32, self.now())
    }

    fn in_window(&self, (x, y): (f64, f64)) -> bool {
        let (w, h) = self.size();
        (self.pos.0..self.pos.0 + w).contains(&x) && (self.pos.1..self.pos.1 + h).contains(&y)
    }

    fn update_pointer(&mut self, hit: Hit) {
        let now = self.now();
        let ptr = self.st.pointer_for(hit);
        // hovering an error toast holds it out (and lights its Retry arrow)
        let on_toast = hit == Hit::Toast;
        if on_toast != self.st.toast_hover {
            self.st.set_toast_hover(on_toast, now);
            self.present();
            self.sync_timer();
        }
        if ptr != self.st.pointer() {
            self.st.set_pointer(ptr, now);
            self.present();
            self.sync_timer();
        }
    }

    fn can_click_pill(&self) -> bool {
        !matches!(self.st.mode(), PillMode::Thinking)
    }

    /// Let clicks through while the cursor is over a transparent part of the window. macOS decides per
    /// window, not per pixel. A window that lets clicks through hears nothing about the mouse, and one
    /// that stops doing so under the cursor still does not until the cursor comes in anew. So for as
    /// long as the cursor is within the window's frame it is watched globally. A press is never cut
    /// short.
    fn sync_pass(&mut self) {
        if self.down.is_none() {
            let p = cursor(self.mtm);
            let inside = self.visible && self.in_window(p);
            self.set_mouse(inside, inside && self.hit_at(p) == Hit::None);
        }
    }

    /// `inside`: the cursor is within the window's frame. `passing`: clicks go to the window below.
    fn set_mouse(&mut self, inside: bool, passing: bool) {
        if passing != self.passing {
            self.passing = passing;
            self.view.panel.setIgnoresMouseEvents(passing);
        }
        if inside == self.watch.is_some() {
            return;
        }
        for m in self.watch.take().into_iter().flatten() {
            // SAFETY: a monitor AppKit returned, removed once.
            unsafe { NSEvent::removeMonitor(&m) };
        }
        if inside {
            let (mtm, a, b) = (self.mtm, self.me.clone(), self.me.clone());
            let moved = move |me: &Weak<Shared>| {
                if let Some(s) = me.upgrade() {
                    s.deliver(Msg::Move(cursor(mtm)));
                }
            };
            let elsewhere = RcBlock::new(move |_: NonNull<NSEvent>| moved(&a));
            let in_app = RcBlock::new(move |e: NonNull<NSEvent>| {
                moved(&b);
                e.as_ptr()
            });
            let mask = NSEventMask::MouseMoved;
            let mut watch = Vec::new();
            watch.extend(NSEvent::addGlobalMonitorForEventsMatchingMask_handler(mask, &elsewhere));
            // SAFETY: the handler returns the event it was given.
            watch.extend(unsafe { NSEvent::addLocalMonitorForEventsMatchingMask_handler(mask, &in_app) });
            self.watch = Some(watch);
        }
    }

    /// The button was released where the press cannot count (another window took the mouse).
    fn end_press(&mut self) {
        if self.down.take().is_some() {
            self.st.set_dragging(false);
            self.update_pointer(Hit::None);
        }
    }

    // --- messages -------------------------------------------------------------------------

    fn handle(&mut self, msg: Msg) -> Outcome {
        let mut out = Outcome::default();
        match msg {
            Msg::Move(p) => {
                if self.down.is_some() {
                    if NSEvent::pressedMouseButtons() & 1 != 0 {
                        return out;
                    }
                    // it moves without a button: a press that never ended must not become a drag
                    self.end_press();
                }
                let inside = self.visible && self.in_window(p);
                let hit = if inside { self.hit_at(p) } else { Hit::None };
                self.set_mouse(inside, inside && hit == Hit::None);
                self.update_pointer(hit);
            }
            Msg::Leave => {
                if self.down.is_none() {
                    // may be old news: ending a pass-through also reports the cursor as gone
                    let p = cursor(self.mtm);
                    let hit = if !self.passing && self.in_window(p) { self.hit_at(p) } else { Hit::None };
                    self.update_pointer(hit);
                }
            }
            Msg::Down(p) => {
                self.down = Some(Down { hit: self.hit_at(p), screen: p, win_pos: self.pos, dragging: false });
            }
            Msg::Drag(p) => {
                if let Some(d) = self.down.as_mut() {
                    let (dx, dy) = (p.0 - d.screen.0, p.1 - d.screen.1);
                    if !d.dragging && dx.hypot(dy) > DRAG_THRESHOLD && matches!(d.hit, Hit::Pill | Hit::Bubble | Hit::Gap) {
                        d.dragging = true;
                        self.st.set_dragging(true);
                    }
                    if d.dragging {
                        // whole device pixels: the drawing stays sharp
                        let k = self.st.scale as f64;
                        self.pos = (((d.win_pos.0 + dx) * k).round() / k, ((d.win_pos.1 + dy) * k).round() / k);
                        self.custom_pos = Some(self.pos);
                        self.view.panel.setFrameOrigin(Flip::new(self.mtm).rect(self.pos, self.size()).origin);
                    }
                }
            }
            Msg::Up(p) => {
                let up = self.hit_at(p);
                if let Some(d) = self.down.take() {
                    self.st.set_dragging(false);
                    if !d.dragging && d.hit == up {
                        match up {
                            Hit::Pill if self.can_click_pill() => out.events.push(PillEvent::Clicked),
                            Hit::Cancel if self.st.cancel_interactive(self.now()) => out.events.push(PillEvent::CancelClicked),
                            // an error toast: Retry when it offers it, else it is dismissed
                            Hit::Toast => {
                                let retry = self.st.toast().is_some_and(|t| t.retry);
                                let now = self.now();
                                self.st.tuck_toast(now);
                                out.events.push(if retry { PillEvent::ErrorRetry } else { PillEvent::ErrorDismissed });
                                self.present();
                                self.sync_timer();
                            }
                            _ => {}
                        }
                    }
                    // the pointer may have left during the press
                    self.update_pointer(up);
                    self.sync_pass();
                }
            }
            Msg::Right(p) => out.menu = self.hit_at(p) == Hit::Pill,
            Msg::Frame(target) => self.tick(target, &mut out),
            Msg::Level => self.wake(),
            // reported whenever the window meets another display, also while `relayout` moves it there
            Msg::Scale => {
                let (w, h) = self.size();
                let scale = display_at(&displays(self.mtm), (self.pos.0 + w * 0.5, self.pos.1 + h * 0.5)).scale;
                if (scale - self.st.scale).abs() > f32::EPSILON {
                    self.displays = displays(self.mtm);
                    self.relayout();
                }
            }
            Msg::Appearance => {
                if self.opts.theme == Theme::Auto {
                    let dark = self.view.root.effectiveAppearance().name().to_string().contains("Dark");
                    if dark != self.st.pal.dark {
                        let now = self.now();
                        self.st.set_palette(Palette::get(dark), now);
                        self.present();
                    }
                }
            }
            Msg::Accessibility => {
                (self.finish, self.still) = accessibility();
                self.relayout();
            }
            Msg::Displays => {
                let new = displays(self.mtm);
                let moved = rearranged(&self.displays, &new);
                self.displays = new;
                if moved {
                    self.custom_pos = None;
                    self.monitor = display_at(&self.displays, cursor(self.mtm));
                } else if let Some(d) = self.displays.iter().find(|d| d.id == self.monitor.id) {
                    self.monitor = *d;
                }
                self.relayout();
            }
            Msg::Awake => {
                // glass that was on screen while the display slept can come back without its backdrop
                if self.visible {
                    self.view.panel.orderOut(None);
                    self.visible = false;
                    self.relayout();
                }
            }
            Msg::Menu(tag) => out.events.extend(match tag {
                1 => Some(PillEvent::MenuToggleListening),
                2 => Some(PillEvent::MenuHideForNow),
                3 => Some(PillEvent::MenuOpenSettings),
                _ => None,
            }),
        }
        out
    }

    fn tick(&mut self, target: Option<f64>, out: &mut Outcome) {
        // The frame is sampled when it will be shown (the display link's target), not when this
        // message happens to be handled: a late tick cannot slow the animation down.
        let wall = self.now();
        let hint = target.map_or(f64::NAN, |t| t * 1000.0 + now_ms() - CACurrentMediaTime() * 1000.0);
        let now = present_time(hint, 1000.0 / self.monitor.hz.max(1.0), wall);
        if self.diag.on
            && let Some(prev) = self.diag.last_tick.replace(wall) {
                self.diag.tick_gap.push((wall - prev) as f32);
            }
        // the live level, and the highest one since the previous frame (nothing between two frames is
        // lost); the meter publishes exactly 0.0 in silence
        let level = f32::from_bits(self.level.load(Ordering::Relaxed));
        if self.st.tick(now, level, take_peak()).error_expired {
            out.events.push(PillEvent::ErrorDismissed);
        }
        self.frame_t = Some(now);
        self.present();
        self.frame_t = None;
        // the frame above was the final one at rest (it also hid an idle auto-hide pill)
        if !self.st.is_animating(now) {
            self.disarm();
            self.clock = Clock::Off;
        } else if self.quiet.is_quiet() && self.st.mode() == PillMode::Recording {
            self.go_slow();
        }
    }
}

/// The accessibility settings that change how the pill looks and moves.
fn accessibility() -> (Finish, bool) {
    let w = NSWorkspace::sharedWorkspace();
    let finish = Finish {
        glass: has_glass(),
        opaque: w.accessibilityDisplayShouldReduceTransparency(),
        contrast: w.accessibilityDisplayShouldIncreaseContrast(),
    };
    (finish, w.accessibilityDisplayShouldReduceMotion())
}

// --- public handle ------------------------------------------------------------------------------

struct Shared {
    inner: RefCell<Inner>,
    /// What arrived while the pill was borrowed.
    missed: RefCell<VecDeque<Msg>>,
}

thread_local! {
    /// The windows of the main thread, so another thread can name one without owning a piece of it.
    static WINDOWS: RefCell<Vec<(u64, Weak<Shared>)>> = const { RefCell::new(Vec::new()) };
}

fn wake_window(id: u64) {
    let found = WINDOWS.with_borrow(|w| w.iter().find(|(i, _)| *i == id).and_then(|(_, s)| s.upgrade()));
    if let Some(s) = found {
        s.deliver(Msg::Level);
    }
}

impl Shared {
    /// Handle `msg` now, or as soon as the borrow it interrupted ends. AppKit is on the stack here, so
    /// a panic stops at this point; and nothing else empties the autorelease pool of a timer.
    fn deliver(self: &Rc<Self>, msg: Msg) {
        self.missed.borrow_mut().push_back(msg);
        let run = std::panic::AssertUnwindSafe(|| autoreleasepool(|_| self.drain()));
        if std::panic::catch_unwind(run).is_err() {
            log_warn!("pill: a panic while handling {msg:?}");
        }
    }

    fn drain(self: &Rc<Self>) {
        loop {
            let Ok(mut inner) = self.inner.try_borrow_mut() else { return };
            let Some(msg) = self.missed.borrow_mut().pop_front() else { return };
            let out = inner.handle(msg);
            drop(inner);
            if out.menu {
                self.run_menu();
            }
            for ev in out.events {
                self.emit(ev);
            }
        }
    }

    /// Tell the host, with the pill free for whatever it does in answer.
    fn emit(&self, ev: PillEvent) {
        let cb = self.inner.try_borrow_mut().ok().and_then(|mut i| i.on_event.take());
        if let Some(mut cb) = cb {
            cb(ev);
            if let Ok(mut i) = self.inner.try_borrow_mut()
                && i.on_event.is_none() {
                    i.on_event = Some(cb);
                }
        }
    }

    /// Native popup menu: Start/Stop listening, Hide for now, Open OpenTalk. Returns when it closes; the
    /// choice arrives as [`Msg::Menu`].
    fn run_menu(&self) {
        let Ok(i) = self.inner.try_borrow() else { return };
        let (root, mtm, mode) = (i.view.root.clone(), i.mtm, i.st.mode());
        drop(i);
        let menu = NSMenu::new(mtm);
        menu.setAutoenablesItems(false);
        let toggle = if matches!(mode, PillMode::Recording | PillMode::Unavailable) { "Stop listening" } else { "Start listening" };
        for (tag, title) in [(1, toggle), (2, "Hide for now"), (3, "Open OpenTalk")] {
            // SAFETY: `menuPicked:` is a method of the target, which outlives the menu.
            let item = unsafe {
                let item = NSMenuItem::initWithTitle_action_keyEquivalent(
                    NSMenuItem::alloc(mtm),
                    &NSString::from_str(title),
                    Some(sel!(menuPicked:)),
                    &NSString::new(),
                );
                item.setTarget(Some(&root));
                item
            };
            item.setTag(tag);
            item.setEnabled(tag != 1 || mode != PillMode::Thinking);
            menu.addItem(&item);
        }
        menu.popUpMenuPositioningItem_atLocation_inView(None, NSEvent::mouseLocation(), None);
        // the cursor may now be anywhere
        if let Ok(mut i) = self.inner.try_borrow_mut() {
            i.update_pointer(Hit::None);
            i.sync_pass();
        }
    }
}

type Observer = (Retained<NSNotificationCenter>, Retained<ProtocolObject<dyn NSObjectProtocol>>);

/// Send `msg` to the window whenever `name` is posted to `center`.
fn observe(center: Retained<NSNotificationCenter>, name: &NSNotificationName, to: &Rc<Shared>, msg: Msg) -> Observer {
    let to = Rc::downgrade(to);
    let block = RcBlock::new(move |_: NonNull<NSNotification>| {
        if let Some(s) = to.upgrade() {
            s.deliver(msg);
        }
    });
    // SAFETY: AppKit posts these on the main thread, and without a queue the block runs there too, so
    // the reference count of the window is touched on no other thread.
    let token = unsafe { center.addObserverForName_object_queue_usingBlock(Some(name), None, None, &block) };
    (center, token)
}

pub struct Window {
    shared: Rc<Shared>,
    observers: Vec<Observer>,
}

impl Window {
    pub fn create(level: Arc<AtomicU32>, opts: PillOptions, on_event: Box<dyn FnMut(PillEvent)>) -> Result<Window, String> {
        let mtm = MainThreadMarker::new().ok_or("the pill window needs the main thread")?;
        let displays = displays(mtm);
        let monitor = display_at(&displays, cursor(mtm));
        let mut st = RenderState::new(Palette::get(resolve_dark(opts.theme)), monitor.scale, opts.position);
        st.hotkey_label = opts.hotkey_label.clone();
        st.show_app_bubble = opts.show_app_bubble;
        let (finish, still) = accessibility();
        let (w, h) = pixel_size(&st);
        let layers = Layers::new(w, h, finish).ok_or("pixmap")?;
        // warm the glow sprites now so the first thinking state costs nothing
        let _ = super::glow::Sprites::get(st.scale);
        let view = View::new(mtm);
        let root = view.root.clone();
        static IDS: AtomicU64 = AtomicU64::new(1);
        let id = IDS.fetch_add(1, Ordering::Relaxed);
        let shared = Rc::new_cyclic(|me| Shared {
            inner: RefCell::new(Inner {
                st,
                opts,
                level,
                on_event: Some(on_event),
                me: me.clone(),
                id,
                mtm,
                view,
                layers,
                finish,
                still,
                clock: Clock::Off,
                level_wake: None,
                displays,
                monitor,
                pos: (0.0, 0.0),
                custom_pos: None,
                visible: false,
                passing: false,
                watch: None,
                down: None,
                frames: 0,
                skipped: 0,
                partial: 0,
                quiet: QuietRun::default(),
                last_t: f64::NEG_INFINITY,
                frame_t: None,
                diag: RecDiag::default(),
            }),
            missed: RefCell::default(),
        });
        let _ = root.ivars().set(Rc::downgrade(&shared));
        WINDOWS.with_borrow_mut(|w| {
            w.retain(|(_, s)| s.strong_count() > 0);
            w.push((id, Rc::downgrade(&shared)));
        });
        let workspace = || NSWorkspace::sharedWorkspace().notificationCenter();
        // SAFETY: constants exported by AppKit.
        let observers = unsafe {
            vec![
                observe(NSNotificationCenter::defaultCenter(), NSApplicationDidChangeScreenParametersNotification, &shared, Msg::Displays),
                observe(workspace(), NSWorkspaceAccessibilityDisplayOptionsDidChangeNotification, &shared, Msg::Accessibility),
                observe(workspace(), NSWorkspaceDidWakeNotification, &shared, Msg::Awake),
                observe(workspace(), NSWorkspaceScreensDidWakeNotification, &shared, Msg::Awake),
            ]
        };
        let win = Window { shared, observers };
        win.with(|i| i.relayout());
        Ok(win)
    }

    pub fn with<R>(&self, f: impl FnOnce(&mut Inner) -> R) -> R {
        let r = f(&mut self.shared.inner.borrow_mut());
        self.shared.drain();
        r
    }
}

impl Inner {
    pub fn set_mode(&mut self, mode: PillMode) {
        let now = self.now();
        self.st.set_mode(mode, now);
        match self.st.mode() {
            PillMode::Recording if !self.diag.on => self.diag_begin(),
            PillMode::Recording | PillMode::Unavailable => {}
            _ => self.diag_end(),
        }
        self.refresh();
    }

    pub fn set_app(&mut self, app: Option<super::model::AppBubble>) {
        let now = self.now();
        self.st.set_app(app, now);
        self.refresh();
    }

    pub fn show_copied(&mut self) {
        self.show_toast(ToastKind::Copied, "Copied", false);
    }

    /// An error is the title alone in a toast (the description goes to the log).
    pub fn show_error(&mut self, title: &str, desc: &str, retry: bool) {
        log_info!("pill: {title} ({desc})");
        self.show_toast(ToastKind::Error, title, retry);
    }

    fn show_toast(&mut self, kind: ToastKind, label: &str, retry: bool) {
        let now = self.now();
        let toast = super::render::make_toast(kind, label, retry, self.st.scale, self.st.position);
        self.st.show_toast(toast, now);
        self.refresh();
    }

    pub fn set_options(&mut self, opts: PillOptions) {
        let now = self.now();
        let dark = resolve_dark(opts.theme);
        if opts.position != self.opts.position {
            self.custom_pos = None;
        }
        self.st.set_position(opts.position);
        self.st.hotkey_label = opts.hotkey_label.clone();
        self.st.show_app_bubble = opts.show_app_bubble;
        if dark != self.st.pal.dark {
            self.st.set_palette(Palette::get(dark), now);
        }
        self.opts = opts;
        // re-evaluate bubble wanted/hidden state
        let app = self.st.app().cloned();
        self.st.set_app(app, now);
        self.relayout();
        self.sync_timer();
    }

    pub fn follow_cursor_display(&mut self) {
        // also picks up a new scale or work area of the same display
        self.displays = displays(self.mtm);
        let d = display_at(&self.displays, cursor(self.mtm));
        if d.id != self.monitor.id {
            self.custom_pos = None;
        }
        self.monitor = d;
        self.relayout();
    }
}

impl Drop for Window {
    fn drop(&mut self) {
        for (center, token) in self.observers.drain(..) {
            // SAFETY: a token `center` returned, removed once.
            unsafe { center.removeObserver((*token).as_ref()) };
        }
        if let Ok(mut i) = self.shared.inner.try_borrow_mut() {
            i.disarm();
            i.clock = Clock::Off;
            i.set_mouse(false, false);
            i.view.panel.close();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn display(id: u32, frame: (i32, i32, i32, i32)) -> Display {
        Display { id, frame, work: frame, scale: 2.0, hz: 60.0 }
    }

    #[test]
    fn global_points_count_down_from_the_top_of_the_primary_display() {
        let f = Flip(900.0);
        assert_eq!(f.point(NSPoint::new(10.0, 900.0)), (10.0, 0.0));
        // a window 120 tall, 4 above the bottom of the display
        assert_eq!(f.rect((100.0, 776.0), (208.0, 120.0)).origin.y, 4.0);
        // the work area below a 25 point menu bar and above an 80 point Dock
        assert_eq!(f.bounds(NSRect::new(NSPoint::new(0.0, 80.0), NSSize::new(1440.0, 795.0))), (0, 25, 1440, 820));
        // a display above the primary one has negative coordinates
        assert_eq!(f.bounds(NSRect::new(NSPoint::new(0.0, 900.0), NSSize::new(1920.0, 1080.0))), (0, -1080, 1920, 0));
    }

    #[test]
    fn the_display_under_a_point_or_the_nearest_one() {
        let all = [display(1, (0, 0, 1440, 900)), display(2, (1440, -180, 3360, 900))];
        for (p, id) in [((10.0, 10.0), 1), ((1500.0, -100.0), 2), ((700.0, 5000.0), 1), ((9000.0, 10.0), 2), ((-50.0, -400.0), 1)] {
            assert_eq!(display_at(&all, p).id, id, "{p:?}");
        }
        assert_eq!(display_at(&[], (0.0, 0.0)), NO_DISPLAY);
    }

    #[test]
    fn a_moved_dock_is_no_new_arrangement() {
        let a = [display(1, (0, 0, 1440, 900))];
        let mut b = a;
        b[0].work.3 = 820;
        assert!(!rearranged(&a, &b));
        b[0].scale = 1.0;
        assert!(rearranged(&a, &b));
        assert!(rearranged(&a, &[]) && rearranged(&a, &[display(3, (0, 0, 1440, 900))]) && rearranged(&a, &[display(1, (0, 0, 1280, 800))]));
    }

    #[test]
    fn the_drawing_is_cropped_without_changing_a_pixel() {
        let mut pm = Pixmap::new(6, 4).unwrap();
        for (i, b) in pm.data_mut().iter_mut().enumerate() {
            *b = i as u8;
        }
        let r = DevRect { x0: 1, y0: 2, x1: 4, y1: 4 };
        let img = image(&pm, r).unwrap();
        assert_eq!((CGImage::width(Some(&img)), CGImage::height(Some(&img))), (3, 2));
        let px = CGDataProvider::data(CGImage::data_provider(Some(&img)).as_deref()).unwrap().to_vec();
        assert_eq!(px, [&pm.data()[52..64], &pm.data()[76..88]].concat());
        assert!(image(&pm, DevRect::full(0, 0)).is_none());
    }

    #[test]
    fn shapes_are_placed_from_the_bottom_of_the_view() {
        let r = y_up(Rect::new(98.0, 72.0, 196.0, 108.0), 120.0);
        assert_eq!((r.origin.x, r.origin.y, r.size.width, r.size.height), (98.0, 12.0, 98.0, 36.0));
    }
}
