//! The AppKit layer of the pill.

use super::model::RenderState;
use super::render::pixel_size;
use super::theme::{Palette, resolve_dark};
use super::{PillEvent, PillMode, PillOptions};
use std::cell::RefCell;
use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::AtomicU32;

pub(super) struct Inner {
    pub(super) st: RenderState,
}

pub struct Window {
    inner: Rc<RefCell<Inner>>,
}

impl Window {
    pub fn create(_level: Arc<AtomicU32>, opts: PillOptions, _on_event: Box<dyn FnMut(PillEvent)>) -> Result<Window, String> {
        let st = RenderState::new(Palette::get(resolve_dark(opts.theme)), 2.0, opts.position);
        let _ = pixel_size(&st);
        Ok(Window { inner: Rc::new(RefCell::new(Inner { st })) })
    }

    pub fn with<R>(&self, f: impl FnOnce(&mut Inner) -> R) -> R {
        f(&mut self.inner.borrow_mut())
    }
}

impl Inner {
    pub fn set_mode(&mut self, _mode: PillMode) {}
    pub fn set_app(&mut self, _app: Option<super::model::AppBubble>) {}
    pub fn show_copied(&mut self) {}
    pub fn show_error(&mut self, _title: &str, _desc: &str, _retry: bool) {}
    pub fn set_options(&mut self, _opts: PillOptions) {}
    pub fn follow_cursor_display(&mut self) {}
}
