//! Lock-free ring between CoreAudio's realtime thread (pushes mono f32) and the engine thread (pops).
use std::cell::UnsafeCell;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};

pub struct Ring {
    /// A power of two long, so an ever-growing position masks to a slot.
    buf: Box<[UnsafeCell<f32>]>,
    /// Total frames written; only the producer stores it.
    head: AtomicUsize,
    /// Total frames read; only the consumer stores it.
    tail: AtomicUsize,
    callbacks: AtomicU64,
    dropped: AtomicU64,
}
// SAFETY: there is one producer (the IOProc) and one consumer (the engine thread). They touch
// disjoint slots, published to each other by `head` and `tail`.
unsafe impl Sync for Ring {}
unsafe impl Send for Ring {}

impl Ring {
    pub fn new(capacity: usize) -> Ring {
        Ring {
            buf: (0..capacity.next_power_of_two()).map(|_| UnsafeCell::new(0.0)).collect(),
            head: AtomicUsize::new(0),
            tail: AtomicUsize::new(0),
            callbacks: AtomicU64::new(0),
            dropped: AtomicU64::new(0),
        }
    }

    /// Producer: append `frames` frames, averaging the `channels` interleaved channels. What does
    /// not fit is dropped and counted. No lock, allocation or system call: runs on the realtime thread.
    ///
    /// # Safety
    /// `data` must hold `frames * channels` readable f32, and only one thread may ever call this.
    pub unsafe fn push(&self, data: *const f32, channels: usize, frames: usize) {
        let head = self.head.load(Ordering::Relaxed);
        let free = self.buf.len() - head.wrapping_sub(self.tail.load(Ordering::Acquire));
        let fits = frames.min(free);
        let (mask, inv) = (self.buf.len() - 1, 1.0 / channels as f32);
        for f in 0..fits {
            let mut sum = 0.0;
            for c in 0..channels {
                // SAFETY: inside the caller's `frames * channels` samples.
                sum += unsafe { *data.add(f * channels + c) };
            }
            // SAFETY: a free slot, which the consumer does not read before `head` is published.
            unsafe { *self.buf[head.wrapping_add(f) & mask].get() = sum * inv };
        }
        self.head.store(head.wrapping_add(fits), Ordering::Release);
        self.dropped.fetch_add((frames - fits) as u64, Ordering::Relaxed);
        self.callbacks.fetch_add(1, Ordering::Release);
    }

    /// Consumer: append everything available to `out`.
    pub fn pop(&self, out: &mut Vec<f32>) {
        let (tail, head) = (self.tail.load(Ordering::Relaxed), self.head.load(Ordering::Acquire));
        let mask = self.buf.len() - 1;
        // SAFETY: slots between `tail` and `head` are written, and not reused before `tail` moves.
        out.extend((0..head.wrapping_sub(tail)).map(|i| unsafe { *self.buf[tail.wrapping_add(i) & mask].get() }));
        self.tail.store(head, Ordering::Release);
    }

    /// Consumer: forget what is left from an earlier recording.
    pub fn clear(&self) {
        self.tail.store(self.head.load(Ordering::Acquire), Ordering::Release);
    }

    /// Callbacks so far.
    pub fn callbacks(&self) -> u64 {
        self.callbacks.load(Ordering::Acquire)
    }

    /// Frames lost so far because the consumer was too slow.
    pub fn dropped(&self) -> u64 {
        self.dropped.load(Ordering::Relaxed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn averages_channels_and_wraps_around() {
        let r = Ring::new(4);
        let mut out = Vec::new();
        for i in 0..5 {
            let v = i as f32;
            let block = [v, v + 1.0, v + 0.5, v + 1.5, 9.0, -9.0]; // three stereo frames
            // SAFETY: three frames of two channels; single-threaded.
            unsafe { r.push(block.as_ptr(), 2, 3) };
            out.clear();
            r.pop(&mut out);
            assert_eq!(out, [v + 0.5, v + 1.0, 0.0]);
        }
        assert_eq!((r.callbacks(), r.dropped()), (5, 0));
    }

    #[test]
    fn a_full_ring_drops_the_newest_and_counts_it() {
        let r = Ring::new(4);
        // SAFETY: six mono frames; single-threaded.
        unsafe { r.push([1.0f32, 2.0, 3.0, 4.0, 5.0, 6.0].as_ptr(), 1, 6) };
        let mut out = Vec::new();
        r.pop(&mut out);
        assert_eq!(out, [1.0, 2.0, 3.0, 4.0]);
        assert_eq!(r.dropped(), 2);
        // SAFETY: as above.
        unsafe { r.push([7.0f32, 8.0].as_ptr(), 1, 2) };
        r.clear();
        out.clear();
        r.pop(&mut out);
        assert!(out.is_empty(), "cleared");
    }

    #[test]
    fn keeps_order_across_threads() {
        let r = Arc::new(Ring::new(1 << 12));
        let p = r.clone();
        const BLOCKS: usize = 400;
        let t = std::thread::spawn(move || {
            for b in 0..BLOCKS {
                let block: Vec<f32> = (0..480).flat_map(|k| [(b * 480 + k) as f32; 2]).collect();
                // SAFETY: 480 stereo frames; this thread is the only producer.
                unsafe { p.push(block.as_ptr(), 2, 480) };
                std::thread::yield_now();
            }
        });
        let mut out = Vec::new();
        while !t.is_finished() {
            r.pop(&mut out);
        }
        t.join().unwrap();
        r.pop(&mut out);
        assert!(out.windows(2).all(|w| w[1] > w[0]));
        assert_eq!(out.len() as u64 + r.dropped(), (BLOCKS * 480) as u64);
        assert_eq!(r.callbacks(), BLOCKS as u64);
    }
}
