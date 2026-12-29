use crate::types::{soft_limit, StemId, StemPreset, STEM_COUNT};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct StemControlSnapshot {
    pub gain: f32,
    pub muted: bool,
    pub solo: bool,
}

impl Default for StemControlSnapshot {
    fn default() -> Self {
        Self {
            gain: 1.0,
            muted: false,
            solo: false,
        }
    }
}

struct AtomicStemControl {
    gain_bits: AtomicU32,
    muted: AtomicBool,
    solo: AtomicBool,
}

impl AtomicStemControl {
    fn new() -> Self {
        Self {
            gain_bits: AtomicU32::new(1.0_f32.to_bits()),
            muted: AtomicBool::new(false),
            solo: AtomicBool::new(false),
        }
    }
}

/// Real-time safe 4-stem mixer supporting lock-free parameter updates (gain, mute, solo, presets).
pub struct StemMixer {
    controls: [AtomicStemControl; STEM_COUNT],
}

impl Default for StemMixer {
    fn default() -> Self {
        Self::new()
    }
}

impl StemMixer {
    pub fn new() -> Self {
        Self {
            controls: std::array::from_fn(|_| AtomicStemControl::new()),
        }
    }

    pub fn set_gain(&self, stem: StemId, gain: f32) {
        if !gain.is_finite() {
            return;
        }
        let clamped = gain.clamp(0.0, 2.0);
        self.controls[stem.index()]
            .gain_bits
            .store(clamped.to_bits(), Ordering::Release);
    }

    pub fn gain(&self, stem: StemId) -> f32 {
        f32::from_bits(self.controls[stem.index()].gain_bits.load(Ordering::Acquire))
    }

    pub fn set_muted(&self, stem: StemId, muted: bool) {
        self.controls[stem.index()]
            .muted
            .store(muted, Ordering::Release);
    }

    pub fn is_muted(&self, stem: StemId) -> bool {
        self.controls[stem.index()].muted.load(Ordering::Acquire)
    }

    pub fn set_solo(&self, stem: StemId, solo: bool) {
        self.controls[stem.index()]
            .solo
            .store(solo, Ordering::Release);
    }

    pub fn is_solo(&self, stem: StemId) -> bool {
        self.controls[stem.index()].solo.load(Ordering::Acquire)
    }

    pub fn reset(&self) {
        for c in &self.controls {
            c.gain_bits.store(1.0_f32.to_bits(), Ordering::Release);
            c.muted.store(false, Ordering::Release);
            c.solo.store(false, Ordering::Release);
        }
    }

    pub fn apply_preset(&self, preset: StemPreset) {
        self.reset();
        match preset {
            StemPreset::Original => {}
            StemPreset::Instrumental => self.set_muted(StemId::Vocals, true),
            StemPreset::Acapella => self.set_solo(StemId::Vocals, true),
            StemPreset::RhythmSection => {
                self.set_solo(StemId::Drums, true);
                self.set_solo(StemId::Bass, true);
            }
        }
    }

    pub fn snapshot(&self, stem: StemId) -> StemControlSnapshot {
        StemControlSnapshot {
            gain: self.gain(stem),
            muted: self.is_muted(stem),
            solo: self.is_solo(stem),
        }
    }

    pub fn effective_gain(&self, stem: StemId) -> f32 {
        let idx = stem.index();
        let any_solo = self.controls.iter().any(|c| c.solo.load(Ordering::Acquire));
        let muted = self.controls[idx].muted.load(Ordering::Acquire);
        let solo = self.controls[idx].solo.load(Ordering::Acquire);

        if any_solo && !solo {
            return 0.0;
        }
        if muted {
            return 0.0;
        }
        f32::from_bits(self.controls[idx].gain_bits.load(Ordering::Acquire))
    }

    /// Mixes up to 4 synchronized interleaved stem slices into `out_interleaved` with soft-clip protection.
    pub fn mix_interleaved(
        &self,
        stem_slices: [Option<&[f32]>; STEM_COUNT],
        frame_count: usize,
        channels: u16,
        out_interleaved: &mut [f32],
    ) {
        if frame_count == 0 || channels == 0 {
            return;
        }
        let total_samples = frame_count * channels as usize;
        if out_interleaved.len() < total_samples {
            return;
        }

        let mut gains = [0.0_f32; STEM_COUNT];
        let mut active_ptrs: [Option<&[f32]>; STEM_COUNT] = [None; STEM_COUNT];
        for s in 0..STEM_COUNT {
            if let Some(slice) = stem_slices[s]
                && slice.len() >= total_samples
            {
                let g = self.effective_gain(StemId::ALL[s]);
                if g > 0.0 {
                    gains[s] = g;
                    active_ptrs[s] = Some(slice);
                }
            }
        }

        let mut i = 0;

        #[cfg(target_arch = "aarch64")]
        unsafe {
            use std::arch::aarch64::*;
            let v_gain = [
                vdupq_n_f32(gains[0]),
                vdupq_n_f32(gains[1]),
                vdupq_n_f32(gains[2]),
                vdupq_n_f32(gains[3]),
            ];
            let v_thresh = vdupq_n_f32(0.95);
            let v_neg_thresh = vdupq_n_f32(-0.95);

            while i + 4 <= total_samples {
                let mut acc = vdupq_n_f32(0.0);
                for s in 0..STEM_COUNT {
                    if let Some(slice) = active_ptrs[s] {
                        let v = vld1q_f32(slice.as_ptr().add(i));
                        acc = vfmaq_f32(acc, v, v_gain[s]);
                    }
                }
                let over = vorrq_u32(vcgtq_f32(acc, v_thresh), vcltq_f32(acc, v_neg_thresh));
                if vmaxvq_u32(over) == 0 {
                    vst1q_f32(out_interleaved.as_mut_ptr().add(i), acc);
                } else {
                    let mut tmp = [0.0_f32; 4];
                    vst1q_f32(tmp.as_mut_ptr(), acc);
                    for k in 0..4 {
                        out_interleaved[i + k] = soft_limit(tmp[k]);
                    }
                }
                i += 4;
            }
        }

        while i < total_samples {
            let mut sum = 0.0_f32;
            for s in 0..STEM_COUNT {
                if let Some(slice) = active_ptrs[s] {
                    sum += slice[i] * gains[s];
                }
            }
            out_interleaved[i] = soft_limit(sum);
            i += 1;
        }
    }
}
