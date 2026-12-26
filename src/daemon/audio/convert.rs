//! Device packets (any sample format, rate and channel count) to 16 kHz mono i16.
use super::resample::Resampler;
use super::{Output, SAMPLE_RATE};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[cfg_attr(target_os = "macos", allow(dead_code))] // CoreAudio always delivers f32
pub(crate) enum SampleFmt {
    F32,
    I16,
    I24,
    I32,
}

impl SampleFmt {
    pub(crate) fn bytes(self) -> usize {
        match self {
            SampleFmt::F32 | SampleFmt::I32 => 4,
            SampleFmt::I24 => 3,
            SampleFmt::I16 => 2,
        }
    }

    /// Decode sample `idx` of an interleaved little-endian buffer to [-1, 1].
    #[inline]
    pub(crate) fn decode(self, data: &[u8], idx: usize) -> f32 {
        let o = idx * self.bytes();
        match self {
            SampleFmt::F32 => f32::from_le_bytes([data[o], data[o + 1], data[o + 2], data[o + 3]]),
            SampleFmt::I16 => i16::from_le_bytes([data[o], data[o + 1]]) as f32 / 32768.0,
            SampleFmt::I24 => (i32::from_le_bytes([0, data[o], data[o + 1], data[o + 2]]) >> 8) as f32 / 8_388_608.0,
            SampleFmt::I32 => i32::from_le_bytes([data[o], data[o + 1], data[o + 2], data[o + 3]]) as f32 / 2_147_483_648.0,
        }
    }
}

#[inline]
pub(crate) fn f32_to_i16(x: f32) -> i16 {
    (x * 32768.0).round().clamp(-32768.0, 32767.0) as i16
}

/// Turns raw device packets into 16 kHz mono i16.
#[cfg_attr(target_os = "macos", allow(dead_code))] // ... and never at 16 kHz mono i16
pub(crate) enum Converter {
    /// The OS already delivers 16 kHz mono i16.
    Native { scratch: Vec<i16> },
    /// Mix-format packets: downmix by averaging channels, then resample.
    Convert { fmt: SampleFmt, channels: usize, rate: u32, resampler: Option<Resampler>, mono: Vec<f32>, resampled: Vec<f32>, scratch: Vec<i16> },
}

impl Converter {
    pub(crate) fn convert(fmt: SampleFmt, channels: usize, rate: u32) -> Converter {
        Converter::Convert {
            fmt,
            channels: channels.max(1),
            rate,
            resampler: Resampler::new(rate, SAMPLE_RATE),
            mono: Vec::new(),
            resampled: Vec::new(),
            scratch: Vec::new(),
        }
    }

    /// Convert one packet (`data` holds `frames` interleaved frames, or is empty when `silent`)
    /// and append the result to `out`.
    pub(crate) fn push(&mut self, data: &[u8], frames: usize, silent: bool, out: &mut Output) {
        match self {
            Converter::Native { scratch } => {
                scratch.clear();
                if silent || data.len() < frames * 2 {
                    scratch.resize(frames, 0);
                } else {
                    scratch.extend(data[..frames * 2].chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])));
                }
                out.push(scratch);
            }
            Converter::Convert { fmt, channels, resampler, mono, resampled, scratch, .. } => {
                mono.clear();
                if silent || data.len() < frames * *channels * fmt.bytes() {
                    mono.resize(frames, 0.0);
                } else {
                    let inv = 1.0 / *channels as f32;
                    for f in 0..frames {
                        let mut acc = 0.0f32;
                        for c in 0..*channels {
                            acc += fmt.decode(data, f * *channels + c);
                        }
                        mono.push(acc * inv);
                    }
                }
                scratch.clear();
                match resampler {
                    Some(r) => {
                        resampled.clear();
                        r.process(mono, resampled);
                        scratch.extend(resampled.iter().map(|&x| f32_to_i16(x)));
                    }
                    None => scratch.extend(mono.iter().map(|&x| f32_to_i16(x))),
                }
                out.push(scratch);
            }
        }
    }

    /// Forget resampler history (new recording on a reused stream).
    pub(crate) fn reset(&mut self) {
        if let Converter::Convert { resampler, rate, .. } = self {
            *resampler = Resampler::new(*rate, SAMPLE_RATE);
        }
    }

    /// Flush filter state at the end of the stream.
    pub(crate) fn finish(&mut self, out: &mut Output) {
        if let Converter::Convert { resampler: Some(r), resampled, scratch, .. } = self {
            resampled.clear();
            r.finish(resampled);
            scratch.clear();
            scratch.extend(resampled.iter().map(|&x| f32_to_i16(x)));
            out.push(scratch);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::sync::atomic::AtomicU32;

    fn out() -> Output {
        Output::new(Arc::new(AtomicU32::new(0)), None, Arc::new(super::super::Shared::default()))
    }

    fn f32_bytes(v: &[f32]) -> Vec<u8> {
        v.iter().flat_map(|x| x.to_le_bytes()).collect()
    }

    #[test]
    fn stereo_float_downmix_averages_channels() {
        let mut c = Converter::convert(SampleFmt::F32, 2, 16_000);
        let mut o = out();
        // L=0.5, R=-0.1 -> 0.2
        let data = f32_bytes(&[0.5, -0.1, 0.5, -0.1]);
        c.push(&data, 2, false, &mut o);
        let s = o.snapshot();
        assert_eq!(s, vec![f32_to_i16(0.2), f32_to_i16(0.2)]);
    }

    #[test]
    fn silent_flag_yields_zeros() {
        let mut c = Converter::convert(SampleFmt::F32, 2, 16_000);
        let mut o = out();
        c.push(&[], 160, true, &mut o);
        let mut n = Converter::Native { scratch: Vec::new() };
        n.push(&[], 160, true, &mut o);
        let s = o.snapshot();
        assert_eq!(s.len(), 320);
        assert!(s.iter().all(|&x| x == 0));
    }

    #[test]
    fn int_formats_decode_to_full_scale() {
        let mut o = out();
        let mut c = Converter::convert(SampleFmt::I16, 1, 16_000);
        c.push(&i16::MAX.to_le_bytes(), 1, false, &mut o);
        let mut c = Converter::convert(SampleFmt::I24, 1, 16_000);
        c.push(&[0xFF, 0xFF, 0x7F], 1, false, &mut o); // 0x7FFFFF
        let mut c = Converter::convert(SampleFmt::I32, 1, 16_000);
        c.push(&i32::MIN.to_le_bytes(), 1, false, &mut o);
        assert_eq!(o.snapshot(), vec![32767, 32767, -32768]);
    }

    #[test]
    fn short_buffer_is_treated_as_silence_not_panic() {
        let mut c = Converter::convert(SampleFmt::F32, 2, 16_000);
        let mut o = out();
        c.push(&[1, 2, 3], 10, false, &mut o);
        assert_eq!(o.snapshot().len(), 10);
    }

    #[test]
    fn mix_format_48k_resamples_to_16k() {
        let mut c = Converter::convert(SampleFmt::F32, 2, 48_000);
        let mut o = out();
        let tone: Vec<f32> = (0..48_000).flat_map(|n| {
            let v = 0.5 * (2.0 * std::f32::consts::PI * 1000.0 * n as f32 / 48_000.0).sin();
            [v, v]
        }).collect();
        // Feed in 10 ms packets like WASAPI does.
        for chunk in tone.chunks(480 * 2) {
            c.push(&f32_bytes(chunk), chunk.len() / 2, false, &mut o);
        }
        c.finish(&mut o);
        let s = o.snapshot();
        assert!((s.len() as i64 - 16_000).abs() < 100, "{}", s.len());
        let mid = &s[2_000..s.len() - 2_000];
        let rms = (mid.iter().map(|&x| (x as f64 / 32768.0).powi(2)).sum::<f64>() / mid.len() as f64).sqrt();
        assert!((rms - 0.5 / 2f64.sqrt()).abs() < 0.01, "{rms}");
    }
}
