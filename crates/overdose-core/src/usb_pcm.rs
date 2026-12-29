/// Supported stereo little-endian PCM wire formats for direct UAC2 USB DAC output.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum UsbPcmFormat {
    /// 16-bit signed LE (2 bytes/sample, 4 bytes/stereo frame)
    Pcm16 = 0,
    /// 24-bit signed packed LE (3 bytes/sample, 6 bytes/stereo frame)
    Pcm24Packed = 1,
    /// 24-bit signed left-justified in 32-bit container (UAC2 bSubslotSize=4, bBitResolution=24)
    Pcm24In32 = 2,
    /// 32-bit signed LE (4 bytes/sample, 8 bytes/stereo frame)
    Pcm32 = 3,
}

impl UsbPcmFormat {
    #[inline]
    pub const fn from_i32(code: i32) -> Option<Self> {
        match code {
            0 => Some(Self::Pcm16),
            1 => Some(Self::Pcm24Packed),
            2 => Some(Self::Pcm24In32),
            3 => Some(Self::Pcm32),
            _ => None,
        }
    }

    #[inline]
    pub const fn bytes_per_sample(self) -> usize {
        match self {
            Self::Pcm16 => 2,
            Self::Pcm24Packed => 3,
            Self::Pcm24In32 | Self::Pcm32 => 4,
        }
    }

    #[inline]
    pub const fn bytes_per_stereo_frame(self) -> usize {
        self.bytes_per_sample() * 2
    }

    /// Packs a single interleaved stereo frame `(left, right)` into `dst` (length >= bytes_per_stereo_frame).
    #[inline]
    pub fn pack_stereo_frame(self, dst: &mut [u8], left: f32, right: f32) {
        match self {
            Self::Pcm16 => {
                pack16((&mut dst[0..2]).try_into().unwrap(), left);
                pack16((&mut dst[2..4]).try_into().unwrap(), right);
            }
            Self::Pcm24Packed => {
                pack24((&mut dst[0..3]).try_into().unwrap(), left);
                pack24((&mut dst[3..6]).try_into().unwrap(), right);
            }
            Self::Pcm24In32 => {
                pack24_in_32((&mut dst[0..4]).try_into().unwrap(), left);
                pack24_in_32((&mut dst[4..8]).try_into().unwrap(), right);
            }
            Self::Pcm32 => {
                pack32((&mut dst[0..4]).try_into().unwrap(), left);
                pack32((&mut dst[4..8]).try_into().unwrap(), right);
            }
        }
    }
}

/// Exact rational packet clock for synchronous / adaptive High-Speed USB endpoints.
/// One high-speed microframe is 125 us (8000 microframes/s).
/// `interval` is the USB descriptor `bInterval` in `1..=4` (1 -> 125us, 2 -> 250us, 3 -> 500us, 4 -> 1ms).
#[derive(Debug, Clone, Copy)]
pub struct PacketClock {
    pub rate: u32,
    pub stride: u32,
    pub remainder: u32,
}

impl PacketClock {
    #[inline]
    pub const fn new(rate: u32) -> Self {
        Self::with_interval(rate, 1)
    }

    #[inline]
    pub const fn with_interval(rate: u32, b_interval: u8) -> Self {
        let shift = if b_interval == 0 {
            0
        } else if b_interval > 4 {
            3
        } else {
            b_interval - 1
        };
        Self {
            rate,
            stride: 1u32 << shift,
            remainder: 0,
        }
    }

    #[inline]
    #[allow(clippy::should_implement_trait)]
    pub fn next(&mut self) -> u32 {
        let step = self.rate as u64 * self.stride as u64 + self.remainder as u64;
        let count = (step / 8000) as u32;
        self.remainder = (step % 8000) as u32;
        count
    }
}

/// Asynchronous UAC2 packet clock locked to the DAC's explicit feedback IN endpoint.
///
/// Tracks feedback in UAC2 High-Speed 16.16 fixed-point frames-per-microframe format,
/// with automatic tolerance for 3-byte 10.14 packets and common XMOS/UAC2 feedback quirks,
/// smooth exponential filtering, and strict bounds against `max_frames_per_packet`.
#[derive(Debug, Clone, Copy)]
pub struct AsyncPacketClock {
    nominal_q16: u64,
    min_q16: u64,
    max_q16: u64,
    current_q16: u64,
    phase_q16: u64,
    stride: u32,
    min_frames: u32,
    max_frames: u32,
    feedback_updates: u64,
}

impl AsyncPacketClock {
    pub fn new(rate: u32, b_interval: u8, max_frames_per_packet: u32) -> Self {
        let shift = b_interval.saturating_sub(1).min(3);
        let stride = 1u32 << shift;
        // Exact rounded 16.16 frames per 125 us microframe: (rate * 65536 + 4000) / 8000
        let nominal_q16 = (((rate as u64) << 16) + 4000) / 8000;
        // Accept ±12.5% clock deviation (USB Audio 2.0 spec allows small ppm drift; ±12.5% catches corrupt packets)
        let min_q16 = (nominal_q16 * 7) / 8;
        let max_q16 = (nominal_q16 * 9) / 8;

        let nominal_pkt_frames = (rate as u64 * stride as u64).div_ceil(8000) as u32;
        let safe_max = max_frames_per_packet.max(nominal_pkt_frames.max(1));
        let safe_min = ((rate as u64 * stride as u64) / 8000).saturating_sub(1).max(1) as u32;

        Self {
            nominal_q16,
            min_q16,
            max_q16,
            current_q16: nominal_q16,
            phase_q16: 0,
            stride,
            min_frames: safe_min.min(safe_max),
            max_frames: safe_max,
            feedback_updates: 0,
        }
    }

    #[inline]
    pub const fn nominal_q16(&self) -> u64 {
        self.nominal_q16
    }

    #[inline]
    pub const fn current_q16(&self) -> u64 {
        self.current_q16
    }

    #[inline]
    pub const fn feedback_updates(&self) -> u64 {
        self.feedback_updates
    }

    /// Parses a raw UAC2 feedback IN packet (3 or 4 bytes little-endian) and updates the clock.
    /// Returns `true` if the feedback value was valid and accepted, `false` if rejected as corrupt/out-of-range.
    pub fn update_feedback(&mut self, bytes: &[u8]) -> bool {
        let candidate_q16 = if bytes.len() >= 4 {
            let raw = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) as u64;
            self.normalize_raw_feedback(raw, false)
        } else if bytes.len() == 3 {
            let raw = (bytes[0] as u64) | ((bytes[1] as u64) << 8) | ((bytes[2] as u64) << 16);
            self.normalize_raw_feedback(raw, true)
        } else {
            return false;
        };

        let Some(valid_q16) = candidate_q16 else {
            return false;
        };

        // First valid feedback locks immediately; subsequent updates apply 1/4 EMA smoothing
        // to reject single-packet jitter while tracking crystal drift tightly.
        if self.feedback_updates == 0 {
            self.current_q16 = valid_q16;
        } else {
            self.current_q16 = (self.current_q16 * 3 + valid_q16 + 2) / 4;
        }
        self.feedback_updates += 1;
        true
    }

    fn normalize_raw_feedback(&self, raw: u64, three_byte: bool) -> Option<u64> {
        if raw == 0 {
            return None;
        }
        // 1. Standard High-Speed UAC2 16.16 fixed-point frames/microframe (4 bytes)
        if !three_byte && (self.min_q16..=self.max_q16).contains(&raw) {
            return Some(raw);
        }
        // 2. 10.14 fixed-point frames/microframe (3 bytes, or padded into 4 bytes) -> shift << 2 to 16.16
        let shifted_10_14 = raw << 2;
        if (self.min_q16..=self.max_q16).contains(&shifted_10_14) {
            return Some(shifted_10_14);
        }
        // 3. Quirk: some firmwares report frames per 1 ms frame (8 microframes) in 16.16 -> divide by 8
        let per_ms_16_16 = raw >> 3;
        if !three_byte && (self.min_q16..=self.max_q16).contains(&per_ms_16_16) {
            return Some(per_ms_16_16);
        }
        // 4. Quirk: 10.14 frames per 1 ms frame -> shift << 2 then >> 3 (i.e. >> 1)
        let per_ms_10_14 = raw >> 1;
        if (self.min_q16..=self.max_q16).contains(&per_ms_10_14) {
            return Some(per_ms_10_14);
        }
        None
    }

    /// Computes frame count for the next OUT isochronous packet, carrying fractional 16.16 phase.
    #[inline]
    pub fn next_packet_frames(&mut self) -> u32 {
        self.phase_q16 += self.current_q16 * self.stride as u64;
        let frames = (self.phase_q16 >> 16) as u32;
        self.phase_q16 &= 0xFFFF;
        frames.clamp(self.min_frames, self.max_frames)
    }
}

/// Pack a normalized float32 sample into little-endian signed 16-bit PCM.
#[inline]
pub fn pack16(out: &mut [u8; 2], sample: f32) {
    let x = if sample.is_finite() {
        sample.clamp(-1.0, 1.0)
    } else {
        0.0
    };
    let rounded = (x * 32_768.0_f32).round_ties_even() as i32;
    let value = rounded.clamp(-32_768, 32_767) as i16;
    *out = value.to_le_bytes();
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

/// Pack a normalized float32 sample into UAC2 24-bit left-justified 32-bit container
/// (`bSubslotSize = 4, bBitResolution = 24`: LSB byte is zero, upper 3 bytes are signed 24-bit PCM).
#[inline]
pub fn pack24_in_32(out: &mut [u8; 4], sample: f32) {
    out[0] = 0;
    let hi: &mut [u8; 3] = (&mut out[1..4]).try_into().unwrap();
    pack24(hi, sample);
}

/// Pack a normalized float32 sample into little-endian signed 32-bit PCM.
#[inline]
pub fn pack32(out: &mut [u8; 4], sample: f32) {
    let x = if sample.is_finite() {
        sample.clamp(-1.0, 1.0) as f64
    } else {
        0.0
    };
    let rounded = (x * 2_147_483_648.0_f64).round_ties_even() as i64;
    let value = rounded.clamp(i32::MIN as i64, i32::MAX as i64) as i32;
    *out = value.to_le_bytes();
}
