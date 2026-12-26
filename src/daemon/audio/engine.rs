//! The one audio thread and the life of its prepared microphone stream, shared by both systems.
//!
//! The platform module (`wasapi`) supplies `Stream` (opened, maybe not started), `ensure_prepared`
//! (open it, or keep the one that still fits) and `run_session` (one recording on it).
use super::wasapi::{Stream, ensure_prepared, enter_engine_thread, run_session};
use super::{CaptureStats, Output, Stop};
use crate::{log_info, log_warn};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// A recording request handed to the engine thread.
pub(crate) struct StartReq {
    pub device: Option<String>,
    pub stop: Arc<Stop>,
    pub out: Output,
    pub ready: Sender<Result<f64, String>>,
    pub done: Sender<CaptureStats>,
    pub t0: Instant,
}

enum Cmd {
    /// Initialise `device` (None = default) and park it for `hold_secs` after the last use.
    Prepare(Option<String>, u32),
    /// Re-check the prepared stream against the current devices.
    Revalidate,
    /// A recording ended: park the stream for `hold_secs` more, or drop it now (`0`).
    Hold(u32),
    Release,
    Start(Box<StartReq>),
}

static ENGINE: Mutex<Option<Sender<Cmd>>> = Mutex::new(None);

fn send(cmd: Cmd) -> Result<(), String> {
    let mut slot = ENGINE.lock().unwrap_or_else(|e| e.into_inner());
    let mut cmd = Some(cmd);
    for _ in 0..2 {
        if slot.is_none() {
            let (tx, rx) = mpsc::channel();
            std::thread::Builder::new()
                .name("opentalk-audio".into())
                .spawn(move || engine_main(rx))
                .map_err(|e| format!("cannot spawn audio thread: {e}"))?;
            *slot = Some(tx);
        }
        let Some(tx) = slot.as_ref() else { break };
        match tx.send(cmd.take().unwrap_or(Cmd::Release)) {
            Ok(()) => return Ok(()),
            // Engine thread died (should not happen): drop the dead channel and respawn once.
            Err(e) => {
                cmd = Some(e.0);
                *slot = None;
            }
        }
    }
    Err("audio thread unavailable".into())
}

/// Warm COM + the device enumerator and initialise the default microphone stream in the
/// background, so the first `start` only pays for `IAudioClient::Start`. `hold_secs` is how long
/// the parked stream may live after the last use (`0` = keep it until [`release`]); dropping it
/// lets the Windows audio engine free the endpoint's effect memory. Returns immediately and never
/// opens the microphone for capture (no mic indicator).
pub(crate) fn warmup(hold_secs: u32) {
    let _ = send(Cmd::Prepare(None, hold_secs));
}

/// Device set / default changed: let a running engine re-check its prepared stream. Does not
/// spawn the engine (nothing to keep fresh if audio was never used).
pub(super) fn revalidate() {
    let slot = ENGINE.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(tx) = slot.as_ref() {
        let _ = tx.send(Cmd::Revalidate);
    }
}

/// Initialise `device` (None = default) in the background and park it for `hold_secs` after the
/// last use (`0` = keep it until [`release`]).
pub(crate) fn prepare(device: Option<&str>, hold_secs: u32) {
    let _ = send(Cmd::Prepare(device.map(str::to_owned), hold_secs));
}

/// A recording just ended: park the stream for `hold_secs` more (back-to-back dictations stay
/// fast), or drop it immediately when the hold is `0`.
pub(crate) fn hold(hold_secs: u32) {
    let _ = send(Cmd::Hold(hold_secs));
}

/// Drop the idle prepared stream (the next `start` will be slow again).
pub(crate) fn release() {
    let _ = send(Cmd::Release);
}

/// When an idle parked stream is dropped (`0` = no deadline).
fn hold_deadline(secs: u32) -> Option<Instant> {
    (secs > 0).then(|| Instant::now() + Duration::from_secs(u64::from(secs)))
}

/// Queue a recording on the engine thread.
pub(crate) fn start(req: StartReq) -> Result<(), String> {
    send(Cmd::Start(Box::new(req)))
}

fn engine_main(rx: mpsc::Receiver<Cmd>) {
    enter_engine_thread();
    let mut prepared: Option<Stream> = None;
    // What the user last asked to be kept ready (None = default device).
    let mut wanted: Option<String> = None;
    // How long an idle parked stream is kept (0 = until told to release).
    let mut hold_secs = 0u32;
    // When the idle parked stream is dropped.
    let mut release_at: Option<Instant> = None;
    loop {
        // Sleep until the release deadline; with no deadline only a command can wake us.
        let wait = release_at.map_or(Duration::from_secs(3600), |t| t.saturating_duration_since(Instant::now()));
        match rx.recv_timeout(wait) {
            Ok(Cmd::Prepare(dev, secs)) => {
                wanted = dev;
                hold_secs = secs;
                prepare_now(&mut prepared, wanted.as_deref());
                release_at = hold_deadline(hold_secs);
            }
            Ok(Cmd::Revalidate) => {
                // Only follow device changes when something is being kept ready.
                if prepared.is_some() {
                    prepare_now(&mut prepared, wanted.as_deref());
                    release_at = hold_deadline(hold_secs);
                }
            }
            Ok(Cmd::Hold(secs)) => {
                hold_secs = secs;
                if hold_secs == 0 {
                    // Dropping the stream here is what makes audiodg give its memory back.
                    prepared = None;
                    release_at = None;
                } else if prepared.is_some() {
                    release_at = hold_deadline(hold_secs);
                }
            }
            Ok(Cmd::Release) => {
                prepared = None;
                release_at = None;
            }
            Ok(Cmd::Start(req)) => {
                wanted = req.device.clone();
                run_session(&mut prepared, *req);
                // The stream is worth keeping only while it is used: restart the idle countdown.
                if prepared.is_some() && hold_secs > 0 {
                    release_at = hold_deadline(hold_secs);
                } else {
                    prepared = None;
                    release_at = None;
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {
                if release_at.is_some_and(|t| Instant::now() >= t) {
                    if prepared.take().is_some() {
                        log_info!("audio: released the idle prepared stream (the audio engine can free its memory)");
                    }
                    release_at = None;
                }
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
}

fn prepare_now(prepared: &mut Option<Stream>, device: Option<&str>) {
    let t = Instant::now();
    match ensure_prepared(prepared, device) {
        Ok(true) => log_info!("audio: stream prepared in {:.1} ms", t.elapsed().as_secs_f64() * 1000.0),
        Ok(false) => {}
        Err(e) => log_warn!("audio: prepare failed: {e}"),
    }
}
