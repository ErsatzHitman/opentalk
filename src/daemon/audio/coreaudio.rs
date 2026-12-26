//! Microphone capture through the CoreAudio HAL.
use super::{CaptureStats, Device, Output, Stop};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

pub(crate) struct Ev { on: Mutex<bool>, cv: Condvar, manual: bool }
impl Ev {
    pub(crate) fn new(manual_reset: bool) -> Result<Ev, String> { Ok(Ev { on: Mutex::new(false), cv: Condvar::new(), manual: manual_reset }) }
    pub(crate) fn set(&self) { *self.on.lock().unwrap_or_else(|e| e.into_inner()) = true; self.cv.notify_all(); }
    pub(crate) fn wait(&self, ms: u32) -> bool {
        let g = self.on.lock().unwrap_or_else(|e| e.into_inner());
        let (mut g, _) = self.cv.wait_timeout_while(g, Duration::from_millis(ms.into()), |on| !*on).unwrap_or_else(|e| e.into_inner());
        let hit = *g;
        if hit && !self.manual { *g = false; }
        hit
    }
}
pub(crate) struct StartReq {
    pub device: Option<String>,
    pub stop: Arc<Stop>,
    pub out: Output,
    pub ready: Sender<Result<f64, String>>,
    pub done: Sender<CaptureStats>,
    pub t0: Instant,
}
pub(crate) fn list_devices() -> Vec<Device> { Vec::new() }
pub(crate) fn warmup(_hold_secs: u32) {}
pub(crate) fn prepare(_device: Option<&str>, _hold_secs: u32) {}
pub(crate) fn hold(_hold_secs: u32) {}
pub(crate) fn release() {}
pub(crate) fn start(_req: StartReq) -> Result<(), String> { Err("stub".into()) }
pub(crate) fn thread_cycles() -> u64 { 0 }
#[cfg(test)]
pub(crate) fn cycles_per_ms() -> f64 { 1.0 }
