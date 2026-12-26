//! `DwmGetCompositionTimingInfo`: when the next vblank is.
use super::{PaceStats, ms_to_next_vblank, tick_wait_ms, vsync_divisor};
use windows::Win32::Foundation::HWND;
use windows::Win32::Graphics::Dwm::{DWM_TIMING_INFO, DwmGetCompositionTimingInfo};
use windows::Win32::System::Performance::{QueryPerformanceCounter, QueryPerformanceFrequency};

/// The compositor's clock: says when the next vblank is, without ever blocking on it.
pub struct Vsync {
    freq: f64,
    /// Vblanks per tick, from the measured refresh rate.
    divisor: u32,
    period_ms: f64,
    stats: std::sync::Arc<PaceStats>,
    /// When the previous tick was released (for the tick-rate floor).
    last_tick: Option<std::time::Instant>,
}

impl Vsync {
    /// `None` when there is no usable compositor clock (the caller keeps its fixed-rate timer).
    pub fn new(stats: std::sync::Arc<PaceStats>) -> Option<Vsync> {
        let mut f = 0i64;
        // SAFETY: valid out-pointer.
        unsafe { QueryPerformanceFrequency(&mut f) }.ok()?;
        if f <= 0 {
            return None;
        }
        let mut v = Vsync { freq: f as f64, divisor: 1, period_ms: 0.0, stats, last_tick: None };
        let (_, period) = v.timing()?;
        v.period_ms = period;
        v.divisor = vsync_divisor(1000.0 / period);
        Some(v)
    }

    /// `(ms until the next vblank, refresh period in ms)`, or `None` when DWM cannot say.
    fn timing(&self) -> Option<(f64, f64)> {
        let mut ti = DWM_TIMING_INFO { cbSize: std::mem::size_of::<DWM_TIMING_INFO>() as u32, ..Default::default() };
        let mut now = 0i64;
        // SAFETY: valid out-pointers; a null window asks for the system-wide composition timing.
        unsafe {
            DwmGetCompositionTimingInfo(HWND::default(), &mut ti).ok()?;
            QueryPerformanceCounter(&mut now).ok()?;
        }
        let period = if ti.qpcRefreshPeriod > 0 {
            ti.qpcRefreshPeriod as f64 / self.freq * 1000.0
        } else if ti.rateRefresh.uiNumerator > 0 && ti.rateRefresh.uiDenominator > 0 {
            ti.rateRefresh.uiDenominator as f64 / ti.rateRefresh.uiNumerator as f64 * 1000.0
        } else {
            return None;
        };
        if !(2.0..=50.0).contains(&period) {
            return None;
        }
        let now_ms = now as f64 / self.freq * 1000.0;
        let vblank_ms = ti.qpcVBlank as f64 / self.freq * 1000.0;
        Some((ms_to_next_vblank(now_ms, vblank_ms, period), period))
    }

    /// How long to sleep until the next tick (just after a vblank, see [`tick_wait_ms`]); `None`
    /// once the compositor cannot say (then the caller falls back to its fixed-rate timer).
    pub fn next_wait_ms(&mut self) -> Option<f64> {
        let Some((to_next, period)) = self.timing() else {
            self.stats.trip();
            return None;
        };
        self.period_ms = period;
        // a display mode change (another refresh rate) is picked up here
        self.divisor = vsync_divisor(1000.0 / period);
        let since = self.last_tick.map(|t| t.elapsed().as_secs_f64() * 1000.0);
        let wait = tick_wait_ms(to_next, period, self.divisor, since);
        self.stats.record(wait, period);
        Some(wait)
    }

    /// The tick is released now: the forecast `(ms from now until the frame about to be drawn is
    /// shown, period)`.
    pub fn ticked(&mut self) -> (f64, f64) {
        self.last_tick = Some(std::time::Instant::now());
        self.timing().unwrap_or((0.0, self.period_ms))
    }
}
