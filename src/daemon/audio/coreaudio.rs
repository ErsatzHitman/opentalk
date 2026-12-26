//! Microphone capture through the CoreAudio HAL: an IOProc on the device's realtime thread fills a
//! lock-free ring, the engine thread drains it every 10 ms through the shared [`Converter`].
//!
//! A prepared stream has its device resolved, its format read and its IOProc created, but its
//! hardware not started: only a running input lights the orange microphone dot.
//!
//! What differs from Windows, because the Mac differs:
//! - `ready` is sent after the first real audio, not when the start call returns, so the start cue
//!   cannot hold back a microphone that is still coming up;
//! - without permission every call succeeds and delivers silence, so the permission is checked first;
//! - a device may change its sample rate while it runs (a headset changing its profile): the
//!   recording goes on with a new converter, or on a reopened stream if the callbacks stop.
use super::convert::{Converter, SampleFmt};
use super::engine::StartReq;
use super::hal::{self, GLOBAL, INPUT, MAIN, OUTPUT, addr, status};
use super::ring::Ring;
use super::{CaptureStats, Device, Output, SAMPLE_RATE, Stop, lid};
use crate::daemon::mac::permissions::{self, Mic};
use crate::{log_info, log_warn};
use objc2::rc::{Retained, autoreleasepool};
use objc2::runtime::{NSObjectProtocol, ProtocolObject};
use objc2_core_audio::*;
use objc2_core_audio_types::*;
use objc2_foundation::{NSActivityOptions, NSProcessInfo, ns_string};
use std::ffi::c_void;
use std::mem::size_of;
use std::ptr::NonNull;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

/// How often a recording drains the ring (and looks for the stop signal).
const POLL_MS: u32 = 10;
/// Room for more than 5 s at 48 kHz: the engine thread may be busy opening a device.
const RING_FRAMES: usize = 1 << 18;
/// A Bluetooth headset sends near-silence (about -86 dBFS) while it changes its profile. Its
/// microphone is live once it is louder than this (-70 dBFS) ...
const AUDIBLE: f32 = 0.0003;
/// ... or this long after the start: the room may simply be quiet.
const SLOW_START_CAP: Duration = Duration::from_millis(2500);
/// Give up on a microphone that sends nothing, before the caller's 5 s limit does.
const READY_CAP: Duration = Duration::from_millis(4500);
/// A running stream without a callback for this long has stalled.
const STALL: Duration = Duration::from_secs(1);
/// The same before the first callback, and for microphones that start slowly.
const FIRST_CALLBACK: Duration = Duration::from_secs(2);
const FIRST_CALLBACK_SLOW: Duration = Duration::from_secs(4);
/// Reopen a stream that stalls again and again only this often.
const MAX_REOPENS: u32 = 3;
/// A real microphone always has some noise: this much pure digital silence has a cause to report.
const DEAD_SILENCE_SAMPLES: usize = SAMPLE_RATE as usize;

// ---------------------------------------------------------------------------------------------
// Reasons the user can act on
// ---------------------------------------------------------------------------------------------

const NOT_ALLOWED: &str = "OpenTalk is not allowed to use the microphone. Turn it on in System Settings > Privacy & Security > Microphone.";
const NOT_ASKED: &str = "Allow the microphone in the message macOS shows, then try again.";
const LID_CLOSED: &str = "The Mac's own microphone is off while the lid is closed. Open the lid or choose another microphone.";

/// The card title for a start error whose text tells the user what to do.
pub(super) fn error_title(error: &str) -> Option<&'static str> {
    match error {
        NOT_ALLOWED => Some("Microphone not allowed"),
        NOT_ASKED => Some("Allow the microphone"),
        LID_CLOSED => Some("The lid is closed"),
        _ => None,
    }
}

fn mic_permission() -> Mic {
    autoreleasepool(|_| permissions::mic())
}

/// Ask before every start: `AudioDeviceStart` would block on the system's prompt when the user was
/// never asked, and record silence without any error when the answer was no.
pub(super) fn check_permission() -> Result<(), String> {
    match mic_permission() {
        Mic::Granted => Ok(()),
        Mic::Denied => Err(NOT_ALLOWED.into()),
        Mic::NotAsked => {
            autoreleasepool(|_| permissions::request_mic(|granted| log_info!("audio: microphone permission answered: {granted}")));
            Err(NOT_ASKED.into())
        }
    }
}

/// Why a recording from `dev` holds nothing but digital silence.
fn silence_reason(dev: AudioObjectID) -> String {
    if mic_permission() != Mic::Granted {
        NOT_ALLOWED.into()
    } else if hal::is_case_mic(dev) && lid::closed() {
        LID_CLOSED.into()
    } else {
        let name = hal::name(dev).unwrap_or_else(|| "The microphone".into());
        format!("{name} sent no sound at all. Check that it is not muted, or choose another microphone in Settings.")
    }
}

// ---------------------------------------------------------------------------------------------
// Small system pieces
// ---------------------------------------------------------------------------------------------

/// An event like the Win32 one: `set` wakes waiters; without `manual_reset` a wait consumes it.
pub(crate) struct Ev {
    on: Mutex<bool>,
    changed: Condvar,
    manual_reset: bool,
}

impl Ev {
    pub(crate) fn new(manual_reset: bool) -> Result<Ev, String> {
        Ok(Ev { on: Mutex::new(false), changed: Condvar::new(), manual_reset })
    }
    pub(crate) fn set(&self) {
        *self.on.lock().unwrap_or_else(|e| e.into_inner()) = true;
        self.changed.notify_all();
    }
    /// Wait up to `ms`; true when signalled.
    pub(crate) fn wait(&self, ms: u32) -> bool {
        let on = self.on.lock().unwrap_or_else(|e| e.into_inner());
        let (mut on, _) = self.changed.wait_timeout_while(on, Duration::from_millis(ms.into()), |on| !*on).unwrap_or_else(|e| e.into_inner());
        let signalled = *on;
        if signalled && !self.manual_reset {
            *on = false;
        }
        signalled
    }
}

/// While it lives, macOS may not slow this process down (App Nap, coalesced timers).
struct Awake(Retained<ProtocolObject<dyn NSObjectProtocol>>);

impl Awake {
    fn new() -> Awake {
        let options = NSActivityOptions::UserInitiatedAllowingIdleSystemSleep | NSActivityOptions::LatencyCritical;
        autoreleasepool(|_| Awake(NSProcessInfo::processInfo().beginActivityWithOptions_reason(options, ns_string!("Dictation"))))
    }
}

impl Drop for Awake {
    fn drop(&mut self) {
        // SAFETY: the token `beginActivityWithOptions:reason:` returned, ended once.
        autoreleasepool(|_| unsafe { NSProcessInfo::processInfo().endActivity(&self.0) });
    }
}

/// CPU time of the calling thread in nanoseconds. macOS has no cycle counter for a thread, so this
/// stands in for `CaptureStats::thread_cycles` (see [`cycles_per_ms`]).
pub(crate) fn thread_cycles() -> u64 {
    // SAFETY: an all-zero timespec is valid, and the call only writes it.
    unsafe {
        let mut t: libc::timespec = std::mem::zeroed();
        libc::clock_gettime(libc::CLOCK_THREAD_CPUTIME_ID, &mut t);
        t.tv_sec as u64 * 1_000_000_000 + t.tv_nsec as u64
    }
}

#[cfg(test)]
pub(crate) fn cycles_per_ms() -> f64 {
    1_000_000.0
}

// ---------------------------------------------------------------------------------------------
// Stream
// ---------------------------------------------------------------------------------------------

/// Hands the first enabled input stream to the ring. REALTIME THREAD: no locks, no allocation, no
/// logging, nothing that can panic.
unsafe extern "C-unwind" fn io_proc(
    _device: AudioObjectID,
    _now: NonNull<AudioTimeStamp>,
    input: NonNull<AudioBufferList>,
    _input_time: NonNull<AudioTimeStamp>,
    _output: NonNull<AudioBufferList>,
    _output_time: NonNull<AudioTimeStamp>,
    client: *mut c_void,
) -> i32 {
    // SAFETY: `client` is the `Ring` that `Stream` keeps alive beyond the last callback. The list
    // holds `mNumberBuffers` buffers (a C variable-length array), one per stream, each with
    // interleaved f32 (the virtual format, checked in `input_format`) or null when switched off.
    unsafe {
        let ring = &*client.cast_const().cast::<Ring>();
        let list = input.as_ptr();
        let buffers = (&raw const (*list).mBuffers).cast::<AudioBuffer>();
        for i in 0..(*list).mNumberBuffers as usize {
            let b = *buffers.add(i);
            let channels = b.mNumberChannels as usize;
            if !b.mData.is_null() && channels > 0 {
                ring.push(b.mData.cast::<f32>().cast_const(), channels, b.mDataByteSize as usize / size_of::<f32>() / channels);
                break;
            }
        }
    }
    0
}

/// Rings of closed streams. CoreAudio does not promise that no callback is running any more when
/// its stop and destroy calls return, so a ring outlives its stream by at least a second.
static RETIRED: Mutex<Vec<(Instant, Arc<Ring>)>> = Mutex::new(Vec::new());

/// What to watch on an open device: gone, or running at another rate.
const WATCHED: [(u32, u32); 3] =
    [(kAudioDevicePropertyDeviceIsAlive, GLOBAL), (kAudioDevicePropertyNominalSampleRate, GLOBAL), (kAudioStreamPropertyVirtualFormat, INPUT)];

/// An open (but possibly stopped) capture stream on one device.
pub(super) struct Stream {
    dev: AudioObjectID,
    uid: String,
    rate: f64,
    desc: String,
    ring: Arc<Ring>,
    proc_id: AudioDeviceIOProcID,
    started: bool,
    conv: Converter,
    /// Ring counters already accounted for.
    callbacks: u64,
    dropped: u64,
    /// [`hal::changes`] when the device was last looked at, [`hal::restarts`] when it was opened.
    changes: u32,
    restarts: u32,
    mono: Vec<f32>,
}

/// What one [`Stream::drain`] found.
struct Drained {
    callbacks: u64,
    dropped: u64,
    /// Highest absolute sample.
    peak: f32,
}

enum Look {
    Same,
    NewRate(AudioStreamBasicDescription),
    Dead,
}

/// The format every IOProc on `dev` receives for its first input stream.
fn input_format(dev: AudioObjectID) -> Result<AudioStreamBasicDescription, String> {
    let stream = *hal::streams(dev, INPUT).first().ok_or("the device has no input")?;
    let f: AudioStreamBasicDescription = hal::get(stream, addr(kAudioStreamPropertyVirtualFormat, GLOBAL, MAIN)).map_err(|e| format!("input format: {}", status(e)))?;
    let float = f.mFormatID == kAudioFormatLinearPCM && f.mFormatFlags & kAudioFormatFlagIsFloat != 0 && f.mBitsPerChannel == 32;
    if !float || f.mSampleRate < 1.0 {
        return Err(format!("unsupported input format {} flags {:#x}, {} bits, {} Hz", status(f.mFormatID as i32), f.mFormatFlags, f.mBitsPerChannel, f.mSampleRate));
    }
    Ok(f)
}

impl Stream {
    fn open(dev: AudioObjectID) -> Result<Stream, String> {
        let uid = hal::uid(dev).ok_or("the device is gone")?;
        // Read before the format, so a change in between is seen as a change.
        let (changes, restarts) = (hal::changes(), hal::restarts());
        for (selector, scope) in WATCHED {
            hal::listen(dev, selector, scope, true);
        }
        // From here on `Drop` cleans up.
        let mut s = Stream {
            dev,
            uid,
            rate: 0.0,
            desc: String::new(),
            ring: Arc::new(Ring::new(RING_FRAMES)),
            proc_id: None,
            started: false,
            conv: Converter::convert(SampleFmt::F32, 1, 0),
            callbacks: 0,
            dropped: 0,
            changes,
            restarts,
            mono: Vec::new(),
        };
        s.adopt(input_format(dev)?);
        // SAFETY: the ring outlives the IOProc (see `Drop`); the out-pointer is a live field.
        let st = unsafe { AudioDeviceCreateIOProcID(dev, Some(io_proc), Arc::as_ptr(&s.ring).cast_mut().cast(), NonNull::from(&mut s.proc_id)) };
        if st != 0 || s.proc_id.is_none() {
            return Err(format!("AudioDeviceCreateIOProcID: {}", status(st)));
        }
        s.disable_output();
        Ok(s)
    }

    /// Convert from this format from now on.
    fn adopt(&mut self, f: AudioStreamBasicDescription) {
        self.rate = f.mSampleRate;
        self.desc = format!("{} Hz {}ch F32 (CoreAudio, own downmix/resample)", f.mSampleRate, f.mChannelsPerFrame);
        self.conv = Converter::convert(SampleFmt::F32, 1, f.mSampleRate.round() as u32);
    }

    /// A headset can be one device for both directions: do not run its speaker for a recording.
    fn disable_output(&self) {
        let n = hal::streams(self.dev, OUTPUT).len();
        if n == 0 {
            return;
        }
        // AudioHardwareIOProcStreamUsage { void *mIOProc; UInt32 mNumberStreams; UInt32 mStreamIsOn[n]; }
        let bytes = size_of::<usize>() + size_of::<u32>() * (1 + n);
        let mut usage = vec![0u64; bytes.div_ceil(size_of::<u64>())];
        let a = addr(kAudioDevicePropertyIOProcStreamUsage, OUTPUT, MAIN);
        // SAFETY: the zeroed, aligned buffer holds `bytes` bytes; both writes are inside it. The
        // call only copies from it. Best effort: failing means the speaker side runs along.
        unsafe {
            let p = usage.as_mut_ptr();
            p.cast::<AudioDeviceIOProcID>().write(self.proc_id);
            p.add(1).cast::<u32>().write(n as u32);
            AudioObjectSetPropertyData(self.dev, NonNull::from(&a), 0, std::ptr::null(), bytes as u32, NonNull::from(usage.as_mut_slice()).cast());
        }
    }

    /// Forget everything from an earlier recording.
    fn reset(&mut self) {
        self.ring.clear();
        (self.callbacks, self.dropped) = (self.ring.callbacks(), self.ring.dropped());
        self.conv.reset();
    }

    /// Blocks: tens of milliseconds for a built-in microphone, a second or more for Bluetooth.
    fn start(&mut self) -> Result<(), String> {
        // SAFETY: the IOProc was created on this device.
        let st = unsafe { AudioDeviceStart(self.dev, self.proc_id) };
        if st != 0 {
            return Err(format!("AudioDeviceStart: {}", status(st)));
        }
        self.started = true;
        Ok(())
    }

    /// True when the device stopped cleanly.
    fn stop(&mut self) -> bool {
        // SAFETY: as in `start`.
        !std::mem::take(&mut self.started) || unsafe { AudioDeviceStop(self.dev, self.proc_id) } == 0
    }

    /// The device is gone, or coreaudiod restarted and forgot this stream.
    fn dead(&self) -> bool {
        self.restarts != hal::restarts() || !hal::alive(self.dev)
    }

    /// While parked: whether it must be opened again before it can be used.
    fn stale(&self) -> bool {
        self.dead() || !input_format(self.dev).is_ok_and(|f| f.mSampleRate == self.rate)
    }

    /// While recording: look at the device again if some event came in since the last time.
    fn look(&mut self) -> Look {
        let now = hal::changes();
        if self.changes == now {
            return Look::Same;
        }
        if self.dead() {
            return Look::Dead;
        }
        // Unreadable for a moment: look again at the next poll.
        let Ok(f) = input_format(self.dev) else { return Look::Same };
        self.changes = now;
        if f.mSampleRate == self.rate { Look::Same } else { Look::NewRate(f) }
    }

    /// Move everything the callbacks delivered into `out`.
    fn drain(&mut self, out: &mut Output) -> Drained {
        let (callbacks, dropped) = (self.ring.callbacks(), self.ring.dropped());
        self.mono.clear();
        self.ring.pop(&mut self.mono);
        let peak = self.mono.iter().fold(0.0f32, |m, x| m.max(x.abs()));
        if !self.mono.is_empty() {
            // SAFETY: any f32 slice is readable as its bytes (little-endian on every Mac).
            let bytes = unsafe { std::slice::from_raw_parts(self.mono.as_ptr().cast::<u8>(), size_of_val(self.mono.as_slice())) };
            self.conv.push(bytes, self.mono.len(), false, out);
        }
        let d = Drained { callbacks: callbacks - self.callbacks, dropped: dropped - self.dropped, peak };
        (self.callbacks, self.dropped) = (callbacks, dropped);
        d
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        self.stop();
        for (selector, scope) in WATCHED {
            hal::listen(self.dev, selector, scope, false);
        }
        if self.proc_id.is_some() {
            // SAFETY: created on this device, destroyed once.
            unsafe { AudioDeviceDestroyIOProcID(self.dev, self.proc_id) };
        }
        let mut retired = RETIRED.lock().unwrap_or_else(|e| e.into_inner());
        retired.retain(|(at, _)| at.elapsed() < Duration::from_secs(1));
        retired.push((Instant::now(), self.ring.clone()));
    }
}

// ---------------------------------------------------------------------------------------------
// Devices
// ---------------------------------------------------------------------------------------------

pub(crate) fn list_devices() -> Vec<Device> {
    let default = hal::default_input();
    hal::inputs()
        .into_iter()
        .filter_map(|d| {
            let id = hal::uid(d)?;
            Some(Device { name: hal::name(d).unwrap_or_else(|| id.clone()), id, is_default: Some(d) == default })
        })
        .collect()
}

/// The device a request resolves to: the requested one while it is present, otherwise the default
/// input.
fn resolve_device(requested: Option<&str>) -> Result<AudioObjectID, String> {
    if let Some(id) = requested.filter(|s| !s.is_empty()) {
        match hal::by_uid(id) {
            Some(d) if hal::alive(d) && !hal::streams(d, INPUT).is_empty() => return Ok(d),
            Some(_) => log_warn!("audio: selected microphone is not active; using the default one"),
            None => log_warn!("audio: selected microphone not found; using the default one"),
        }
    }
    hal::default_input().ok_or_else(|| "no default capture device".into())
}

/// Run once on the engine thread before it uses anything here.
pub(super) fn enter_engine_thread() {
    // SAFETY: plain call for the current thread. A lower class would let the 10 ms waits slip.
    unsafe { libc::pthread_set_qos_class_self_np(libc::qos_class_t::QOS_CLASS_USER_INTERACTIVE, 0) };
}

/// Make sure `prepared` captures from the device `requested` resolves to. True when it had to
/// (re)open. Never touches a microphone without permission.
pub(super) fn ensure_prepared(prepared: &mut Option<Stream>, requested: Option<&str>) -> Result<bool, String> {
    if mic_permission() != Mic::Granted {
        *prepared = None;
        return Err("no microphone permission yet".into());
    }
    hal::listen_system();
    let dev = resolve_device(requested)?;
    if prepared.as_ref().is_some_and(|s| s.dev == dev && !s.stale()) {
        return Ok(false);
    }
    let old = prepared.take();
    let stream = Stream::open(dev).or_else(|first| {
        log_warn!("audio: device {} failed ({first}); trying the default capture device", hal::uid(dev).unwrap_or_default());
        let default = hal::default_input().filter(|&d| d != dev).ok_or_else(|| first.clone())?;
        Stream::open(default).map_err(|e| format!("{first}; default device: {e}"))
    })?;
    *prepared = Some(stream);
    drop(old);
    Ok(true)
}

/// Take the prepared stream (opened first when missing or stale) and start it.
fn start_stream(prepared: &mut Option<Stream>, device: Option<&str>) -> Result<Stream, String> {
    let mut again = true;
    loop {
        ensure_prepared(prepared, device)?;
        let Some(mut s) = prepared.take() else { return Err("no stream".into()) };
        if hal::is_case_mic(s.dev) && lid::closed() {
            return Err(LID_CLOSED.into());
        }
        s.reset();
        match s.start() {
            Ok(()) => return Ok(s),
            // The first start after a long idle time can fail; a moment later it works.
            Err(e) if std::mem::take(&mut again) => {
                log_warn!("audio: {e}; re-opening the device");
                drop(s);
                std::thread::sleep(Duration::from_millis(120));
            }
            Err(e) => return Err(e),
        }
    }
}

/// Open and start the device `uid` again in the middle of a recording. `None` when it is gone or
/// the recording was stopped meanwhile.
fn reopen(uid: &str, restarted: bool, stop: &Stop) -> Option<Stream> {
    hal::listen_system();
    for _ in 0..5 {
        match hal::by_uid(uid).filter(|&d| hal::alive(d)) {
            Some(dev) => match Stream::open(dev).and_then(|mut s| s.start().map(|()| s)) {
                Ok(s) => return Some(s),
                Err(e) => log_warn!("audio: cannot re-open the device: {e}"),
            },
            // After a restart of coreaudiod the devices need a moment to come back.
            None if !restarted => return None,
            None => {}
        }
        if stop.wait(200) {
            return None;
        }
    }
    None
}

// ---------------------------------------------------------------------------------------------
// Recording
// ---------------------------------------------------------------------------------------------

/// Whether a stream counts as live, so that the caller may play its start cue and show "Recording".
fn is_live(has_audio: bool, slow: bool, audible: bool, since_start: Duration, since_request: Duration) -> bool {
    has_audio && (!slow || audible || since_start >= SLOW_START_CAP || since_request >= READY_CAP)
}

/// How long to wait for the next callback before the stream counts as stalled.
fn patience(has_audio: bool, slow: bool) -> Duration {
    match (has_audio, slow) {
        (_, true) => FIRST_CALLBACK_SLOW,
        (false, false) => FIRST_CALLBACK,
        (true, false) => STALL,
    }
}

/// One recording: start, capture until `req.stop`, report, then park the stream stopped.
pub(super) fn run_session(prepared: &mut Option<Stream>, req: StartReq) {
    let StartReq { device, stop, mut out, ready, done, t0 } = req;
    let mut stats = CaptureStats { backend: "coreaudio", ..CaptureStats::default() };
    if stop.wait(0) {
        // The caller gave up (timeout / cancel) before we got to it.
        let _ = done.send(stats);
        return;
    }
    let _awake = Awake::new();
    let was_prepared = prepared.is_some();
    let t_start = Instant::now();
    let stream = match start_stream(prepared, device.as_deref()) {
        Ok(s) => s,
        Err(e) => {
            let _ = ready.send(Err(e));
            let _ = done.send(stats);
            return;
        }
    };
    let start_ms = t_start.elapsed().as_secs_f64() * 1000.0;
    stats.format = stream.desc.clone();
    let (dev, slow) = (stream.dev, hal::starts_slowly(stream.dev));

    let cpu0 = thread_cycles();
    let started = Instant::now();
    // Sent (and taken) once the stream is live.
    let mut ready = Some(ready);
    let (mut audible, mut silent, mut reopens) = (false, true, 0);
    // Of the current stream: whether it delivered anything, and when it last did (or was started).
    let (mut has_audio, mut last_sign) = (false, started);
    // First and last delivery of the whole recording.
    let mut packets: Option<(Instant, Instant)> = None;
    // `None` once the device is lost.
    let mut current = Some(stream);
    while let Some(stream) = current.as_mut() {
        let stopping = stop.wait(POLL_MS);
        // Always drain: after stop it picks up the last packets.
        let got = stream.drain(&mut out);
        if got.callbacks > 0 {
            let now = Instant::now();
            let (first, last) = packets.unwrap_or((now, now));
            stats.max_gap_ms = stats.max_gap_ms.max(now.duration_since(last).as_secs_f64() * 1000.0);
            stats.packets += got.callbacks;
            packets = Some((first, now));
            (has_audio, last_sign, reopens) = (true, now, 0);
        }
        stats.discontinuities += u64::from(got.dropped > 0);
        audible |= got.peak > AUDIBLE;
        silent &= got.peak == 0.0;

        if is_live(has_audio, slow, audible, started.elapsed(), t0.elapsed())
            && let Some(ready) = ready.take()
        {
            stats.activation_ms = t0.elapsed().as_secs_f64() * 1000.0;
            log_info!(
                "audio: capture live after {:.1} ms ({} stream, start {start_ms:.1} ms) {}",
                stats.activation_ms,
                if was_prepared { "prepared" } else { "cold" },
                stream.desc
            );
            let _ = ready.send(Ok(stats.activation_ms));
        }
        if stopping {
            break;
        }
        if ready.is_some() && t0.elapsed() >= READY_CAP {
            log_warn!("audio: the microphone started but sends nothing");
            current = None;
            break;
        }
        match stream.look() {
            // Not reopened: a headset would change its profile, and its rate, once more.
            Look::NewRate(f) => {
                log_info!("audio: the device changed from {} to {} Hz", stream.rate, f.mSampleRate);
                stream.conv.finish(&mut out);
                stream.adopt(f);
                stats.discontinuities += 1;
                continue;
            }
            Look::Same if last_sign.elapsed() < patience(has_audio, slow) => continue,
            Look::Same => log_warn!("audio: no audio is arriving; re-opening the device"),
            Look::Dead => log_warn!("audio: the device went away; trying to re-open it"),
        }
        reopens += 1;
        stats.discontinuities += 1;
        stream.conv.finish(&mut out);
        let (uid, restarted) = (stream.uid.clone(), stream.restarts != hal::restarts());
        // Closed before it is opened again: a second stream would keep a stuck device stuck.
        drop(current.take());
        current = if reopens > MAX_REOPENS { None } else { reopen(&uid, restarted, &stop) };
        (has_audio, last_sign) = (false, Instant::now());
        if current.is_none() {
            log_warn!("audio: capture device lost; keeping {} ms captured", out.len() / 16);
        }
    }

    stats.thread_cycles = thread_cycles().saturating_sub(cpu0);
    stats.thread_cpu_ms = stats.thread_cycles as f64 / 1e6;
    if let Some((first, last)) = packets.filter(|_| stats.packets > 1) {
        stats.mean_gap_ms = last.duration_since(first).as_secs_f64() * 1000.0 / (stats.packets - 1) as f64;
    }
    match current.as_mut() {
        Some(stream) => {
            stream.conv.finish(&mut out);
            if silent && out.len() >= DEAD_SILENCE_SAMPLES {
                stats.silence = Some(silence_reason(dev));
            }
        }
        None => {
            out.mark_lost();
            stats.device_lost = true;
        }
    }
    let keep = stats.silence.is_none();
    if let Some(ready) = ready {
        let _ = ready.send(Err("the microphone sent no audio".into()));
    }
    // The caller is waiting for this: report before the teardown.
    let _ = done.send(stats);
    drop(out);
    // A device that sent pure silence may be stuck: open it anew next time.
    if let Some(mut stream) = current.filter(|_| keep)
        && stream.stop()
    {
        *prepared = Some(stream);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn live_after_the_first_audio_and_for_a_headset_after_audible_audio_or_the_cap() {
        let ms = Duration::from_millis;
        assert!(!is_live(false, false, false, ms(3000), ms(3000)), "nothing arrived yet");
        assert!(is_live(true, false, false, ms(1), ms(1)), "a quiet room is fine for a normal microphone");
        assert!(!is_live(true, true, false, ms(900), ms(1900)), "a headset still changing its profile");
        assert!(is_live(true, true, true, ms(900), ms(1900)));
        assert!(is_live(true, true, false, SLOW_START_CAP, ms(3000)), "a headset in a quiet room");
        assert!(is_live(true, true, false, ms(500), READY_CAP), "the caller stops waiting soon");
        assert!(!is_live(false, true, false, SLOW_START_CAP, READY_CAP));
    }

    #[test]
    fn a_stream_gets_more_time_for_its_first_audio() {
        assert!(patience(true, false) < patience(false, false));
        assert!(patience(false, false) < patience(false, true));
        assert!(READY_CAP > patience(false, true), "one stall is noticed before the request is given up");
    }

    #[test]
    fn errors_the_user_can_act_on_have_their_own_title() {
        for e in [NOT_ALLOWED, NOT_ASKED, LID_CLOSED] {
            assert!(error_title(e).is_some(), "{e}");
        }
        assert!(NOT_ALLOWED.contains("System Settings > Privacy & Security > Microphone"));
        assert_eq!(error_title("AudioDeviceStart: 'nope'"), None);
    }

    #[test]
    fn an_event_keeps_or_consumes_its_signal() {
        let e = Ev::new(true).unwrap();
        assert!(!e.wait(0));
        e.set();
        assert!(e.wait(0) && e.wait(0), "manual reset: stays signalled");
        let e = Arc::new(Ev::new(false).unwrap());
        let other = e.clone();
        let t = std::thread::spawn(move || other.wait(5000));
        e.set();
        assert!(t.join().unwrap(), "wakes a waiter");
        assert!(!e.wait(0), "auto reset: consumed");
    }

    #[test]
    fn status_codes_read_as_four_characters() {
        assert_eq!(status(i32::from_be_bytes(*b"nope")), "'nope'");
        assert_eq!(status(-50), "-50");
    }

    // ---- real devices ---------------------------------------------------------------------

    use super::super::hal::testing::{DefaultOutput, blackhole, level_at, wait_for};
    use super::super::{Recorder, serial_guard};
    use std::sync::atomic::AtomicU32;

    /// Plays a 1 kHz tone with the system's own player until dropped.
    struct Tone(std::process::Child, std::path::PathBuf);
    impl Tone {
        fn play() -> Tone {
            static N: AtomicU32 = AtomicU32::new(0);
            let n = N.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("opentalk-tone-{}-{n}.wav", std::process::id()));
            let samples = (0..48_000 * 5).map(|i| (0.5 * 32767.0 * (2.0 * std::f64::consts::PI * 1000.0 * i as f64 / 48_000.0).sin()) as i16).collect();
            std::fs::write(&path, crate::stt::Audio { samples, sample_rate: 48_000 }.to_wav()).expect("write the tone");
            Tone(std::process::Command::new("/usr/bin/afplay").arg(&path).spawn().expect("afplay"), path)
        }
    }
    impl Drop for Tone {
        fn drop(&mut self) {
            let _ = self.0.kill();
            let _ = self.0.wait();
            let _ = std::fs::remove_file(&self.1);
        }
    }

    fn record_from(dev: AudioObjectID) -> Recorder {
        let id = hal::uid(dev).expect("uid");
        Recorder::start(Some(&id), Arc::new(AtomicU32::new(0)), None).expect("record from BlackHole")
    }

    #[test]
    #[ignore = "desktop: makes the BlackHole loopback device the default output for a few seconds"]
    fn desktop_records_what_is_played() {
        let Some(dev) = blackhole() else { return };
        let _serial = serial_guard();
        let _output = DefaultOutput::set(dev);
        let tone = Tone::play();
        let rec = record_from(dev);
        std::thread::sleep(Duration::from_millis(2000));
        let (audio, stats) = rec.stop_with_stats();
        drop(tone);
        println!("{stats:?}");
        assert_eq!(stats.backend, "coreaudio");
        assert!(!stats.device_lost && stats.discontinuities == 0);
        assert_eq!(stats.silence, None);
        assert!((1900..=2600).contains(&audio.duration_ms()), "{} ms", audio.duration_ms());
        let tail = &audio.samples[audio.samples.len() - 8000..];
        let (at, off) = (level_at(tail, 1000.0), level_at(tail, 1500.0));
        println!("1000 Hz: {at:.3}, 1500 Hz: {off:.5}");
        assert!(at > 0.02, "the tone was not recorded");
        assert!(off < at / 50.0, "distorted");
    }

    /// Another app (or a headset changing its profile) may switch the rate under a recording.
    #[test]
    #[ignore = "desktop: changes the sample rate of the BlackHole device and puts it back"]
    fn desktop_recording_survives_a_rate_change() {
        struct Rate(AudioObjectID, f64);
        impl Rate {
            fn addr() -> AudioObjectPropertyAddress {
                addr(kAudioDevicePropertyNominalSampleRate, GLOBAL, MAIN)
            }
        }
        impl Drop for Rate {
            fn drop(&mut self) {
                let _ = hal::set(self.0, Rate::addr(), &self.1);
            }
        }
        let Some(dev) = blackhole() else { return };
        let _serial = serial_guard();
        let _output = DefaultOutput::set(dev);
        let before = Rate(dev, hal::get(dev, Rate::addr()).expect("rate"));
        let other = if before.1 == 44_100.0 { 48_000.0 } else { 44_100.0 };
        let rec = record_from(dev);
        std::thread::sleep(Duration::from_millis(500));
        hal::set(dev, Rate::addr(), &other).expect("change the rate");
        wait_for("the new rate", || hal::get(dev, Rate::addr()) == Ok(other));
        std::thread::sleep(Duration::from_millis(500));
        let tone = Tone::play();
        std::thread::sleep(Duration::from_millis(2000));
        let (audio, stats) = rec.stop_with_stats();
        drop(tone);
        println!("{} -> {other} Hz: {stats:?}", before.1);
        assert!(!stats.device_lost, "the recording went on");
        assert!(stats.discontinuities >= 1, "the change was noticed");
        // At the right pitch: resampled from the new rate.
        let tail = &audio.samples[audio.samples.len() - 8000..];
        assert!(level_at(tail, 1000.0) > 0.02, "no tone after the change");
    }

    /// Nothing plays: a loopback device then delivers exact zeros, which gets a reason.
    #[test]
    #[ignore = "desktop: records from the BlackHole device"]
    fn desktop_dead_silence_is_explained() {
        let Some(dev) = blackhole() else { return };
        let _serial = serial_guard();
        let rec = record_from(dev);
        std::thread::sleep(Duration::from_millis(1500));
        let (_, stats) = rec.stop_with_stats();
        let why = stats.silence.expect("a reason");
        println!("{why}");
        assert!(why.contains("BlackHole"), "{why}");
    }

    /// Prepared is not recording: the device must not run (that would light the orange dot).
    #[test]
    #[ignore = "desktop: opens the default microphone without starting it"]
    fn desktop_a_prepared_stream_does_not_run_the_microphone() {
        let _serial = serial_guard();
        super::super::engine::release();
        let running = |d| hal::get::<u32>(d, addr(kAudioDevicePropertyDeviceIsRunningSomewhere, GLOBAL, MAIN)).expect("running") != 0;
        let mut prepared = None;
        assert!(ensure_prepared(&mut prepared, None).expect("prepare the default microphone"));
        let dev = prepared.as_ref().expect("stream").dev;
        wait_for("other recordings to end", || !running(dev));
        std::thread::sleep(Duration::from_millis(500));
        assert!(!running(dev), "a prepared stream runs the device");
        assert!(!ensure_prepared(&mut prepared, None).expect("still prepared"), "reused");
        let mut s = prepared.take().expect("stream");
        s.start().expect("start");
        assert!(running(dev));
        assert!(s.stop());
    }
}
