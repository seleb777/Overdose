use crate::crossfeed::{Crossfeed, CrossfeedPreset};
use crate::engine::AudioEngine;
use crate::equalizer::{EqGains, Equalizer, PeqBand};
use crate::resampler::ResamplerPhase;
use crate::types::PlaybackState;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Mutex;

struct GaplessGate {
    armed: bool,
    prepared: bool,
}

/// Double-deck gapless player.
/// The control thread stages one file at a time. Both engines outlive the audio
/// callback, so even the last buffer of a track never joins or destroys a decoder.
pub struct GaplessPlayer {
    decks: [AudioEngine; 2],
    index: AtomicUsize,
    gate: Mutex<GaplessGate>,
    changed: AtomicBool,
}

impl GaplessPlayer {
    pub fn new(sample_rate: u32) -> Self {
        Self {
            decks: [AudioEngine::new(sample_rate), AudioEngine::new(sample_rate)],
            index: AtomicUsize::new(0),
            gate: Mutex::new(GaplessGate {
                armed: false,
                prepared: false,
            }),
            changed: AtomicBool::new(false),
        }
    }

    #[inline]
    pub fn active(&self) -> &AudioEngine {
        &self.decks[self.index.load(Ordering::Acquire)]
    }

    #[inline]
    fn standby(&self) -> &AudioEngine {
        &self.decks[1 - self.index.load(Ordering::Relaxed)]
    }

    pub fn prepare(&self, path: &Path) -> bool {
        {
            let mut gate = self.gate.lock().unwrap();
            if gate.armed || self.changed.load(Ordering::Acquire) {
                return false;
            }
            gate.prepared = false;
        }
        // Only the serial loader can call prepare/arm. Nothing is published during I/O.
        let next = self.standby();
        next.set_output_sample_rate(self.active().output_sample_rate());
        if next.load_track(path, false).is_err() || next.ring_available_read_frames() == 0 {
            return false;
        }
        next.play(); // wake and prefill on the loader, never from the audio thread
        let mut gate = self.gate.lock().unwrap();
        gate.prepared = true;
        true
    }

    /// Serial loader only.
    pub fn discard_standby(&self) {
        {
            let mut gate = self.gate.lock().unwrap();
            if gate.armed || self.changed.load(Ordering::Acquire) {
                return;
            }
            gate.prepared = false;
        }
        self.standby().reset_idle_standby();
    }

    pub fn arm(&self) -> bool {
        let mut gate = self.gate.lock().unwrap();
        let active = self.active();
        let standby = self.standby();
        if !gate.prepared
            || gate.armed
            || self.changed.load(Ordering::Acquire)
            || active.state() != PlaybackState::Playing
            || standby.state() != PlaybackState::Playing
            || standby.stream_failed()
            || active.output_sample_rate() != standby.output_sample_rate()
            || active.output_channels() != standby.output_channels()
        {
            return false;
        }
        gate.prepared = false;
        gate.armed = true;
        true
    }

    pub fn take_transition(&self, cancel_next: bool) -> bool {
        // A routine position poll must never contend with the output callback.
        if !cancel_next
            && self.active().state() == PlaybackState::Playing
            && !self.changed.load(Ordering::Acquire)
        {
            return false;
        }
        let mut gate = self.gate.lock().unwrap();
        if cancel_next {
            gate.armed = false;
            gate.prepared = false;
        }
        self.changed.swap(false, Ordering::AcqRel)
    }

    pub fn stop(&self) {
        let mut gate = self.gate.lock().unwrap();
        gate.armed = false;
        gate.prepared = false;
        self.active().stop();
    }

    pub fn pause(&self) {
        let _gate = self.gate.lock().unwrap();
        self.active().pause();
    }

    pub fn seek_frame(&self, frame: usize) {
        let _gate = self.gate.lock().unwrap();
        self.active().seek_frame(frame);
    }

    pub fn set_playback_speed(&self, speed: f32) {
        let _gate = self.gate.lock().unwrap();
        self.active().set_playback_speed(speed);
    }

    pub fn set_preserve_pitch(&self, preserve: bool) {
        let _gate = self.gate.lock().unwrap();
        self.active().set_preserve_pitch(preserve);
    }

    pub fn configure_eq(&self, enabled: bool, preamp: f32, gains: EqGains) {
        let settings = Equalizer::design(self.active().output_sample_rate(), enabled, preamp, gains);
        let _gate = self.gate.lock().unwrap();
        self.active().set_eq_settings(settings);
    }

    pub fn configure_peq(&self, enabled: bool, preamp: f32, bands: &[PeqBand]) {
        let settings =
            Equalizer::design_peq(self.active().output_sample_rate(), enabled, preamp, bands);
        let _gate = self.gate.lock().unwrap();
        self.active().set_eq_settings(settings);
    }

    pub fn configure_crossfeed(&self, preset: CrossfeedPreset) {
        let settings = Crossfeed::design(self.active().output_sample_rate(), preset);
        let _gate = self.gate.lock().unwrap();
        self.active().set_crossfeed_settings(settings);
    }

    pub fn set_resampler_phase(&self, phase: ResamplerPhase) {
        let _gate = self.gate.lock().unwrap();
        self.decks[0].set_resampler_phase(phase);
        self.decks[1].set_resampler_phase(phase);
    }

    pub fn render(&self, pcm: &mut [f32], frames: usize, channels: usize) -> usize {
        if channels == 0 || frames == 0 || pcm.len() < frames * channels {
            return 0;
        }
        let Ok(mut gate) = self.gate.try_lock() else {
            pcm[..frames * channels].fill(0.0);
            return 0;
        };

        let old_idx = self.index.load(Ordering::Acquire);
        let old = &self.decks[old_idx];
        let n = old.render(pcm, frames, channels);
        if !gate.armed
            || n == frames
            || old.state() != PlaybackState::Stopped
            || old.stream_failed()
            || channels != old.output_channels() as usize
        {
            return n;
        }

        let next_idx = 1 - old_idx;
        let next = &self.decks[next_idx];
        if next.stream_failed() {
            return n;
        }

        // Keep filter delay lines, crossfeed, tempo, and gain continuous across the boundary.
        if let Some((eq, xfeed, fade_gain)) = old.snapshot_handoff() {
            next.apply_handoff(
                eq,
                xfeed,
                fade_gain,
                old.playback_speed(),
                old.preserve_pitch(),
            );
        }
        let rest = next.render(&mut pcm[n * channels..], frames - n, channels);
        self.index.store(next_idx, Ordering::Release);
        gate.armed = false;
        self.changed.store(true, Ordering::Release);
        n + rest
    }
}
