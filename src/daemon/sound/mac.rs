//! Plays a cue from memory with an AudioQueue, which resamples it to the output device.
//!
//! Each cue gets a new queue: it opens on the default output of that moment and ends by itself after
//! the last sample, so no output device is kept awake between cues. (`NSSound` and system sounds
//! would follow the alert volume and the "play user interface sounds" switch instead.)
use crate::daemon::audio::hal::status;
use crate::log_warn;
use objc2_audio_toolbox::*;
use objc2_core_audio_types::*;
use std::cell::Cell;
use std::ffi::c_void;
use std::ptr::{NonNull, null, null_mut};

thread_local! {
    /// The queue of the last cue. Cues play on one thread ("cue-player"), which owns it.
    static LAST: Cell<AudioQueueRef> = const { Cell::new(null_mut()) };
}

/// `wav` is one of our own images: a 44-byte header and 16-bit mono PCM. Returns at once; like
/// `PlaySound`, a new sound cuts off the one still playing.
pub fn play(wav: &'static [u8]) {
    let last = LAST.take();
    if !last.is_null() {
        // SAFETY: created by `start` on this thread and disposed of only here.
        unsafe { AudioQueueDispose(last, true) };
    }
    let (Some(rate), Some(pcm)) = (wav.get(24..28).and_then(|b| b.try_into().ok()).map(u32::from_le_bytes), wav.get(44..)) else { return };
    if let Err((call, st)) = start(rate, pcm) {
        log_warn!("sound: {call} failed: {}", status(st));
    }
}

/// The buffer is not refilled: a cue fits into one.
unsafe extern "C-unwind" fn buffer_done(_: *mut c_void, _: AudioQueueRef, _: AudioQueueBufferRef) {}

fn start(rate: u32, pcm: &[u8]) -> Result<(), (&'static str, i32)> {
    let check = |call: &'static str, st: i32| if st == 0 { Ok(()) } else { Err((call, st)) };
    let mut format = AudioStreamBasicDescription {
        mSampleRate: f64::from(rate),
        mFormatID: kAudioFormatLinearPCM,
        mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
        mBytesPerPacket: 2,
        mFramesPerPacket: 1,
        mBytesPerFrame: 2,
        mChannelsPerFrame: 1,
        mBitsPerChannel: 16,
        mReserved: 0,
    };
    let mut queue: AudioQueueRef = null_mut();
    let mut buffer: AudioQueueBufferRef = null_mut();
    // SAFETY: documented call order on a queue this thread owns (kept in LAST and disposed of by
    // the next `play`). Without a run loop the callback runs on the queue's own thread. The buffer
    // was allocated with room for all of `pcm`.
    unsafe {
        check("AudioQueueNewOutput", AudioQueueNewOutput(NonNull::from(&mut format), Some(buffer_done), null_mut(), None, None, 0, NonNull::from(&mut queue)))?;
        LAST.set(queue);
        check("AudioQueueAllocateBuffer", AudioQueueAllocateBuffer(queue, pcm.len() as u32, NonNull::from(&mut buffer)))?;
        std::ptr::copy_nonoverlapping(pcm.as_ptr(), (*buffer).mAudioData.as_ptr().cast(), pcm.len());
        (*buffer).mAudioDataByteSize = pcm.len() as u32;
        check("AudioQueueEnqueueBuffer", AudioQueueEnqueueBuffer(queue, buffer, 0, null()))?;
        check("AudioQueueStart", AudioQueueStart(queue, null()))?;
        check("AudioQueueFlush", AudioQueueFlush(queue))?;
        // Not immediate: the queue stops after its last sample.
        check("AudioQueueStop", AudioQueueStop(queue, false))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::daemon::audio::hal::testing::{DefaultOutput, blackhole, level_at};
    use crate::daemon::audio::{self, Recorder};
    use std::sync::Arc;
    use std::sync::atomic::AtomicU32;
    use std::time::{Duration, Instant};

    /// Whether the last cue of this thread is still playing.
    fn playing() -> bool {
        let (mut on, mut size) = (0u32, 4u32);
        // SAFETY: the queue of this thread; the out-pointers reference live locals.
        let st = unsafe { AudioQueueGetProperty(LAST.get(), kAudioQueueProperty_IsRunning, NonNull::from(&mut on).cast(), NonNull::from(&mut size)) };
        assert_eq!(st, 0, "IsRunning: {}", status(st));
        on != 0
    }

    fn wait_until(what: &str, max: Duration, f: impl Fn() -> bool) {
        let t = Instant::now();
        while !f() {
            assert!(t.elapsed() < max, "{what}: not within {max:?}");
            std::thread::sleep(Duration::from_millis(5));
        }
        println!("{what} after {:?}", t.elapsed());
    }

    #[test]
    #[ignore = "desktop: plays a cue through the default output device"]
    fn desktop_cue_plays_and_stops_by_itself() {
        let wav = &super::super::cues().start;
        let t = Instant::now();
        play(wav);
        println!("play returned after {:?}", t.elapsed());
        wait_until("playing", Duration::from_secs(2), playing);
        wait_until("stopped", Duration::from_secs(3), || !playing());
        // The next cue cuts off the one still playing.
        play(wav);
        play(wav);
        wait_until("stopped again", Duration::from_secs(3), || !playing());
    }

    /// The cue really comes out of the default output: both notes, in order.
    #[test]
    #[ignore = "desktop: makes the BlackHole loopback device the default output for two seconds"]
    fn desktop_cue_is_heard_on_the_default_output() {
        let Some(dev) = blackhole() else { return };
        let _serial = audio::serial_guard();
        let _output = DefaultOutput::set(dev);
        let id = audio::hal::uid(dev).expect("uid");
        let rec = Recorder::start(Some(&id), Arc::new(AtomicU32::new(0)), None).expect("record from BlackHole");
        std::thread::sleep(Duration::from_millis(200));
        play(&super::super::cues().start);
        std::thread::sleep(Duration::from_millis(1000));
        let (heard, stats) = rec.stop_with_stats();
        println!("{stats:?}");
        // Loudest 30 ms of each note.
        let loudest = |hz: f64| {
            heard.samples.chunks_exact(480).enumerate().map(|(i, w)| (i * 30, level_at(w, hz))).max_by(|a, b| a.1.total_cmp(&b.1)).expect("audio")
        };
        let (first, second) = (loudest(523.25), loudest(659.25));
        println!("523 Hz: {first:?}, 659 Hz: {second:?} (ms, level)");
        assert!(first.1 > 0.01 && second.1 > 0.01, "the cue was not heard");
        assert!((60..=180).contains(&(second.0 as i64 - first.0 as i64)), "the notes are 115 ms apart");
    }
}
