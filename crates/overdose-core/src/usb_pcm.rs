/// One synchronous high-speed USB interval is 125 us (8000 microframes/s).
/// Carries fractional frames across both URBs and track boundaries
/// (44.1 kHz is not a multiple of 8000).
#[derive(Debug, Clone, Copy)]
pub struct PacketClock {
    pub rate: u32,
    pub remainder: u32,
}

impl PacketClock {
    #[inline]
    pub const fn new(rate: u32) -> Self {
        Self { rate, remainder: 0 }
    }

    #[inline]
    #[allow(clippy::should_implement_trait)]
    pub fn next(&mut self) -> u32 {
        self.remainder += self.rate;
        let count = self.remainder / 8000;
        self.remainder %= 8000;
        count
    }
}

/// Pack a normalized float32 sample into little-endian signed 24-bit PCM.
/// Non-finite samples are silenced; every signed 24-bit PCM word survives
/// the float32 round-trip bit-exactly at unity gain.
#[inline]
pub fn pack24(out: &mut [u8; 3], sample: f32) {
    let x = if sample.is_finite() {
        sample.clamp(-1.0, 1.0)
    } else {
        0.0
    };
    let rounded = (x * 8_388_608.0_f32).round_ties_even() as i32;
    let value = rounded.min(8_388_607) as u32;
    out[0] = (value & 0xFF) as u8;
    out[1] = ((value >> 8) & 0xFF) as u8;
    out[2] = ((value >> 16) & 0xFF) as u8;
}
