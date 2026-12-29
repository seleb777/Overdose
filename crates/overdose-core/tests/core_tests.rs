use overdose_core::usb_pcm::{
    pack16, pack24, pack24_in_32, pack32, AsyncPacketClock, PacketClock, UsbPcmFormat,
};
use overdose_core::{
    AudioBuffer, AudioDecoder, AudioEngine, AudioFormat, Crossfeed, CrossfeedPreset, Equalizer,
    FilterKind, GaplessPlayer, PeqBand, PlaybackState, Resampler, ResamplerPhase,
    ResamplerQuality, StemId, StemPack, StemPreset, StemQualityTier, StemSeparationConfig,
    StemSeparator, SymphoniaStream, MAX_EQ_BANDS,
};
use std::f64::consts::TAU;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

fn near(a: f32, b: f32, eps: f32) -> bool {
    (a - b).abs() <= eps
}

fn temp_file(name: &str) -> PathBuf {
    std::env::temp_dir().join(format!("overdose_rust_{}_{name}", std::process::id()))
}

fn make_constant_buffer(sample_rate: u32, frames: usize, value: f32) -> AudioBuffer {
    AudioBuffer::new(
        AudioFormat {
            sample_rate,
            channels: 2,
            bits_per_sample: 32,
        },
        vec![value; frames * 2],
    )
}

fn make_sine_buffer(sample_rate: u32, frames: usize, freq_hz: f64, amplitude: f32) -> AudioBuffer {
    let mut samples = vec![0.0_f32; frames * 2];
    for i in 0..frames {
        let s = amplitude * (TAU * freq_hz * i as f64 / sample_rate as f64).sin() as f32;
        samples[i * 2] = s;
        samples[i * 2 + 1] = s;
    }
    AudioBuffer::new(
        AudioFormat {
            sample_rate,
            channels: 2,
            bits_per_sample: 32,
        },
        samples,
    )
}

fn buffer_rms(buf: &AudioBuffer) -> f32 {
    if buf.samples.is_empty() {
        return 0.0;
    }
    let sq: f64 = buf.samples.iter().map(|&s| (s as f64) * (s as f64)).sum();
    (sq / buf.samples.len() as f64).sqrt() as f32
}

#[test]
fn test_wav_and_symphonia_decode_round_trip() {
    let temp_path = temp_file("roundtrip.wav");
    let src = make_constant_buffer(44_100, 256, 0.25);

    AudioDecoder::write_wav_file(&temp_path, &src).expect("WAV write should succeed");

    let decoded = AudioDecoder::decode_file(&temp_path, 0).expect("decode_file should succeed on WAV");
    let stream = SymphoniaStream::open(&temp_path, 0).expect("SymphoniaStream open WAV");
    assert_eq!(stream.bits_per_sample(), 32, "32-bit float WAV must report 32 bps");
    assert!(stream.bitrate_kbps() > 2000, "44.1k stereo float WAV bitrate must be >2000 kbps");
    drop(stream);
    let _ = std::fs::remove_file(&temp_path);

    assert_eq!(decoded.format.sample_rate, 44_100, "Decoded sample rate must preserve native 44100 Hz");
    assert_eq!(decoded.format.channels, 2, "Decoded channel count must match");
    assert_eq!(decoded.frame_count(), 256, "Decoded frame count must match");
    assert!(near(decoded.samples[0], 0.25, 1e-4), "Decoded PCM sample must match");
}

#[test]
fn test_hq_resampler() {
    let resampler = Resampler::new(ResamplerQuality::HighPrecision);
    assert!(resampler.has_hq_backend(), "High-precision Rubato backend must be active");

    let src_up = make_sine_buffer(44_100, 4410, 1000.0, 0.8);
    let dst_up = resampler
        .process(&src_up, 48_000)
        .expect("44.1kHz -> 48kHz HQ resampling should succeed");
    assert_eq!(dst_up.format.sample_rate, 48_000, "Target sample rate must be 48000");
    assert!(
        (4790..=4810).contains(&dst_up.frame_count()),
        "Resampled frame count should be ~4800, got {}",
        dst_up.frame_count()
    );

    let mut sum_sq = 0.0_f64;
    let mut count = 0usize;
    for f in 1000..3800 {
        let s = dst_up.samples[f * 2] as f64;
        sum_sq += s * s;
        count += 1;
    }
    let rms = (sum_sq / count as f64).sqrt() as f32;
    let expected_rms = 0.8 / 2.0_f32.sqrt();
    assert!(
        near(rms, expected_rms, 0.02),
        "HQ resampled sine RMS ({rms}) must match input sine RMS ({expected_rms})"
    );
}

#[test]
fn test_declick_seek_and_stem_mixer_presets() {
    let engine = AudioEngine::new(48_000);

    let pack = StemPack {
        format: AudioFormat {
            sample_rate: 48_000,
            channels: 2,
            bits_per_sample: 32,
        },
        stems: [
            make_constant_buffer(48_000, 1024, 0.10),
            make_constant_buffer(48_000, 1024, 0.20),
            make_constant_buffer(48_000, 1024, 0.30),
            make_constant_buffer(48_000, 1024, 0.15),
        ],
        ready: true,
    };

    engine.load_stem_pack(pack).expect("Loading StemPack should succeed");
    assert!(engine.is_stem_mode_active(), "Stem mode should be active");

    let mut out = vec![0.0_f32; 512 * 2];

    // Original: frame 0 ramps gently (de-click), steady-state after ~288 frames == 0.75
    engine.stem_mixer().apply_preset(StemPreset::Original);
    engine.seek_frame(0);
    engine.play();
    assert_eq!(engine.render(&mut out, 512, 0), 512);
    assert!(out[0] < 0.05, "De-click fade-in must ramp gently on frame 0 after seek");
    assert!(near(out[400 * 2], 0.75, 1e-4), "Original preset sum must be 0.75");

    // Instrumental (Minus): 0.20 + 0.30 + 0.15 = 0.65
    engine.stem_mixer().apply_preset(StemPreset::Instrumental);
    engine.seek_frame(0);
    engine.render(&mut out, 512, 0);
    assert!(near(out[400 * 2], 0.65, 1e-4), "Instrumental preset must mute vocals");

    // Acapella: 0.10
    engine.stem_mixer().apply_preset(StemPreset::Acapella);
    engine.seek_frame(0);
    engine.render(&mut out, 512, 0);
    assert!(near(out[400 * 2], 0.10, 1e-4), "Acapella preset must solo vocals");

    // Rhythm section (Bass + Drums): 0.20 + 0.30 = 0.50
    engine.stem_mixer().apply_preset(StemPreset::RhythmSection);
    engine.seek_frame(0);
    engine.render(&mut out, 512, 0);
    assert!(near(out[400 * 2], 0.50, 1e-4), "RhythmSection preset must solo drums + bass");
}

#[test]
fn test_playback_speed_modes() {
    let engine = AudioEngine::new(48_000);
    engine
        .load_buffer(make_constant_buffer(48_000, 4800, 0.4))
        .expect("Load buffer for speed test");

    let mut out = vec![0.0_f32; 512 * 2];

    // Pitch-preserving 1.5x speed: 512 output frames advance cursor by ~768 source frames
    engine.set_preserve_pitch(true);
    engine.set_playback_speed(1.5);
    engine.seek_frame(0);
    engine.play();
    assert_eq!(engine.render(&mut out, 512, 0), 512);
    assert!((760..=776).contains(&engine.cursor_frame()));
    assert!(near(out[400 * 2], 0.4, 0.03), "OLA pitch-lock must maintain steady amplitude");

    // Varispeed 0.75x (Slowed)
    engine.set_preserve_pitch(false);
    engine.set_playback_speed(0.75);
    engine.seek_frame(0);
    engine.play();
    assert_eq!(engine.render(&mut out, 512, 0), 512);
    assert!((380..=388).contains(&engine.cursor_frame()));
}

#[test]
fn test_stem_separation_tiers() {
    let frames = 12_000;
    let mut samples = vec![0.0_f32; frames * 2];
    for i in 0..frames {
        let t = i as f64 / 48_000.0;
        let bass = 0.35 * (TAU * 70.0 * t).sin() as f32;
        let vox = 0.30 * (TAU * 1200.0 * t).sin() as f32;
        let inst_l = 0.25 * (TAU * 400.0 * t).sin() as f32;
        let inst_r = -inst_l;
        samples[i * 2] = bass + vox + inst_l;
        samples[i * 2 + 1] = bass + vox + inst_r;
    }
    let mix = AudioBuffer::new(
        AudioFormat {
            sample_rate: 48_000,
            channels: 2,
            bits_per_sample: 32,
        },
        samples,
    );

    for tier in [
        StemQualityTier::Eco,
        StemQualityTier::Balanced,
        StemQualityTier::Studio,
    ] {
        let sep = StemSeparator::new(StemSeparationConfig {
            quality: tier,
            ..Default::default()
        });
        let pack = sep
            .separate(&mix, None)
            .expect("Stem separation must succeed for all quality tiers");
        assert!(pack.ready);
        let bass_rms = buffer_rms(&pack.stems[StemId::Bass.index()]);
        let vox_rms = buffer_rms(&pack.stems[StemId::Vocals.index()]);
        assert!(bass_rms > 0.08, "Bass stem must capture low-frequency energy ({tier:?})");
        assert!(vox_rms > 0.05, "Vocals stem must capture centered vocal energy ({tier:?})");
    }
}

#[test]
fn test_stem_cache() {
    let cache_root = temp_file("stem_cache");
    let _ = std::fs::remove_dir_all(&cache_root);

    let separator = StemSeparator::new(StemSeparationConfig {
        cache_dir: cache_root.clone(),
        quality: StemQualityTier::Studio,
        ..Default::default()
    });

    let mut src = StemPack {
        format: AudioFormat {
            sample_rate: 48_000,
            channels: 2,
            bits_per_sample: 32,
        },
        stems: std::array::from_fn(|_| AudioBuffer::default()),
        ready: true,
    };
    src.stems[StemId::Vocals.index()] = make_constant_buffer(48_000, 64, 0.42);

    separator
        .save_to_cache("track_demo_01", &src)
        .expect("Saving stem cache should succeed");

    let loaded = separator
        .load_from_cache("track_demo_01")
        .expect("Loading stem cache should succeed");
    assert!(loaded.ready);
    assert!(near(
        loaded.stems[StemId::Vocals.index()].samples[0],
        0.42,
        1e-4
    ));

    let _ = std::fs::remove_dir_all(&cache_root);
}

#[test]
fn test_streaming_and_waveform_and_ai_staging() {
    let temp_wav = temp_file("stream.wav");
    let ai_cache = temp_file("ai_cache");
    let _ = std::fs::remove_dir_all(&ai_cache);

    let src = make_sine_buffer(44_100, 22_050, 440.0, 0.5);
    AudioDecoder::write_wav_file(&temp_wav, &src).expect("Write WAV for streaming test");

    // 1. Waveform peaks extraction
    let peaks = AudioDecoder::extract_waveform_peaks(&temp_wav, 32)
        .expect("extract_waveform_peaks must succeed");
    assert_eq!(peaks.len(), 32);
    assert!((0.08..=1.0).contains(&peaks[10]));

    // 2. Instant streaming playback + seek
    let engine = AudioEngine::new(48_000);
    engine.load_track(&temp_wav, false).expect("Streaming load_track must succeed");
    assert!(engine.is_streaming_mode());
    assert!((23_800..=24_200).contains(&engine.total_frames()));

    let mut out = vec![0.0_f32; 512 * 2];
    engine.play();
    assert_eq!(engine.render(&mut out, 512, 0), 512);
    assert!(out[0] < 0.05, "Streaming start must de-click ramp gently");

    engine.seek_frame(12_000);
    assert_eq!(engine.cursor_frame(), 12_000);

    // 3. AI HTDemucs planar chunk round-trip
    let ai_frames = engine
        .prepare_ai_mix_44100(&temp_wav)
        .expect("prepare_ai_mix_44100 must succeed");
    assert_eq!(ai_frames, 22_050);

    const CHUNK: usize = 8192;
    let mut in_planar = vec![0.0_f32; 2 * CHUNK];
    assert!(engine.read_ai_chunk_planar(0, CHUNK, &mut in_planar));

    // Mock ONNX output [4, 2, CHUNK] where 0=Drums, 1=Bass, 2=Other, 3=Vocals
    let mut mock_out = vec![0.0_f32; 4 * 2 * CHUNK];
    for i in 0..CHUNK {
        mock_out[3 * 2 * CHUNK + i] = 0.25;
        mock_out[3 * 2 * CHUNK + CHUNK + i] = 0.25;
    }
    assert!(engine.accumulate_ai_chunk_planar(0, CHUNK, 1024, &mock_out));
    assert!(engine.accumulate_ai_chunk_planar(CHUNK - 1024, CHUNK, 1024, &mock_out));
    assert!(engine.accumulate_ai_chunk_planar(2 * (CHUNK - 1024), CHUNK, 1024, &mock_out));

    engine
        .finalize_ai_stems(&ai_cache, "unit_ai_01")
        .expect("finalize_ai_stems must succeed");
    assert!(engine.is_stem_mode_active());

    engine.stem_mixer().apply_preset(StemPreset::Acapella);
    engine.seek_frame(1000);
    engine.play();
    assert_eq!(engine.render(&mut out, 512, 0), 512);
    assert!(
        near(out[400 * 2], 0.25, 0.02),
        "Finalized ONNX index 3 must map to Vocals stem (0.25), got {}",
        out[400 * 2]
    );

    engine
        .load_cached_ai_stems(&ai_cache, "unit_ai_01")
        .expect("load_cached_ai_stems must succeed");

    let _ = std::fs::remove_dir_all(&ai_cache);
    let _ = std::fs::remove_file(&temp_wav);
}

#[test]
fn test_equalizer() {
    let signal = make_sine_buffer(48_000, 48_000, 1000.0, 0.1);
    let mut pcm = signal.samples.clone();
    let mut eq = Equalizer::new();

    eq.process(&mut pcm, signal.frame_count(), 2);
    assert_eq!(pcm, signal.samples, "Disabled EQ preserves float samples exactly");

    eq.set(Equalizer::design(48_000, true, 0.0, [0.0, 0.0, 6.0, 0.0, 0.0]));
    eq.process(&mut pcm, signal.frame_count(), 2);
    let mut wet = 0.0_f64;
    let mut dry = 0.0_f64;
    for i in 48_000..pcm.len() {
        wet += (pcm[i] as f64) * (pcm[i] as f64);
        dry += (signal.samples[i] as f64) * (signal.samples[i] as f64);
    }
    let db = 10.0 * (wet / dry).log10();
    assert!((db - 6.0).abs() < 0.01, "1 kHz gain {db} dB must match +6 dB design");

    pcm = signal.samples.clone();
    eq.set(Equalizer::design(48_000, true, -6.0, [0.0; 5]));
    eq.process(&mut pcm, 512, 2);
    assert!(near(pcm[984], 0.05, 0.001), "Preamp attenuates");

    eq.set(Equalizer::design(48_000, true, 0.0, [12.0; 5]));
    eq.reset();
    pcm = vec![1.0_f32; 2048];
    eq.process(&mut pcm, 1024, 2);
    for &x in &pcm {
        assert!(x.is_finite() && x.abs() <= 1.0, "Overload bounded");
    }

    eq.set(Equalizer::design(48_000, false, -6.0, [0.0; 5]));
    eq.process(&mut pcm, 256, 2);
    pcm = signal.samples.clone();
    eq.process(&mut pcm, signal.frame_count(), 2);
    assert_eq!(pcm, signal.samples, "Live bypass exact after transition");
}

#[test]
fn test_stream_integrity() {
    let path = temp_file("seek.wav");
    {
        let mut samples = vec![0.25_f32; 48_000];
        samples[24_000..].fill(-0.5);
        let src = AudioBuffer::new(
            AudioFormat {
                sample_rate: 48_000,
                channels: 1,
                bits_per_sample: 32,
            },
            samples,
        );
        AudioDecoder::write_wav_file(&path, &src).expect("Mono fixture");

        let e = AudioEngine::new(48_000);
        e.load_track(&path, false).expect("Open mono fixture");
        assert_eq!(e.output_channels(), 2, "Stereo output contract");
        e.play();
        let mut out = vec![9.0_f32; 1026];
        e.render(&mut out, 512, 0);
        assert_eq!(out[1024], 9.0);
        assert!(near(out[1022], 0.25, 1e-4) && out[1022] == out[1023]);

        for i in 0..80 {
            e.seek_frame(if i % 2 == 1 { 30_000 } else { 1000 });
        }
        let mut got = 0;
        for _ in 0..500 {
            got = e.render(&mut out, 512, 0);
            if got > 0 {
                break;
            }
            thread::sleep(Duration::from_millis(1));
        }
        assert_eq!(got, 512);
        assert!(near(out[1022], -0.5, 1e-4), "No stale PCM after seek, got {}", out[1022]);
        assert_eq!(e.cursor_frame(), 30_512);
    }

    for rate in [44_100u32, 96_000, 192_000] {
        let src = make_sine_buffer(rate, rate as usize, 1000.0, 0.2);
        AudioDecoder::write_wav_file(&path, &src).expect("SRC fixture");
        let e = AudioEngine::new(48_000);
        e.load_track(&path, false).expect("Open SRC fixture");
        e.play();
        let mut out = vec![0.0_f32; 512];
        let mut count = 0usize;
        for _ in 0..1500 {
            if e.state() != PlaybackState::Playing {
                break;
            }
            let n = e.render(&mut out, 256, 0);
            count += n;
            if n == 0 {
                thread::sleep(Duration::from_millis(1));
            }
        }
        assert_eq!(count, 48_000, "Drain all resampled PCM for {rate} Hz");
        assert!(!e.stream_failed());
    }
    let _ = std::fs::remove_file(&path);
}

#[test]
fn test_speed_transition_and_pause() {
    let path = temp_file("speed.wav");
    let mut src = make_constant_buffer(48_000, 48_000, 0.6);
    src.samples[..3000].fill(-0.2);
    AudioDecoder::write_wav_file(&path, &src).expect("Speed fixture");

    let e = AudioEngine::new(48_000);
    e.load_track(&path, false).expect("Load speed fixture");
    e.set_playback_speed(0.75);
    e.play();

    let mut out = [0.0_f32; 1024];
    assert_eq!(e.render(&mut out, 512, 0), 512, "Pitch playback");
    e.set_playback_speed(1.0);
    assert_eq!(e.render(&mut out, 512, 0), 512);
    assert!(near(*out.last().unwrap(), -0.2, 1e-4), "Do not skip prefetch on speed reset");

    e.pause();
    let paused = e.cursor_frame();
    assert_eq!(e.render(&mut out, 512, 0), 0);
    assert_eq!(e.cursor_frame(), paused, "Pause freezes transport");
    assert!(out.iter().all(|&s| s == 0.0), "Pause clears entire block");

    e.play();
    assert_eq!(e.render(&mut out, 512, 0), 512, "Resume");
    e.stop();
    let _ = std::fs::remove_file(&path);
}

#[test]
fn test_concurrent_control() {
    let path = temp_file("stress.wav");
    AudioDecoder::write_wav_file(&path, &make_constant_buffer(44_100, 150_000, 0.1))
        .expect("Stress fixture");

    let e = Arc::new(AudioEngine::new(48_000));
    e.load_track(&path, false).expect("Load stress fixture");

    let done = Arc::new(AtomicBool::new(false));
    let done_t = Arc::clone(&done);
    let e_t = Arc::clone(&e);

    let audio = thread::spawn(move || {
        let mut pcm = [0.0_f32; 386];
        pcm[384] = 5.0;
        while !done_t.load(Ordering::Acquire) {
            e_t.render(&mut pcm, 192, 0);
            assert_eq!(pcm[384], 5.0, "Transport must not overwrite next buffer");
            for &sample in &pcm {
                assert!(sample.is_finite(), "Finite PCM under concurrent control");
            }
            thread::yield_now();
        }
    });

    for i in 0..100usize {
        if i % 10 == 0 {
            e.load_track(&path, false).expect("Concurrent replacement");
        }
        e.play();
        e.seek_frame(i * 480);
        e.set_playback_speed(if i % 2 == 1 { 0.5 } else { 2.0 });
        e.configure_eq(i % 2 == 1, -3.0, [0.0, 3.0, 0.0, 0.0, -6.0]);
        if i % 3 == 0 {
            e.pause();
        }
    }

    done.store(true, Ordering::Release);
    audio.join().unwrap();
    let _ = std::fs::remove_file(&path);
}

#[test]
fn test_invalid_pcm() {
    let path = temp_file("invalid_samples.wav");
    let mut input = make_constant_buffer(48_000, 4096, 0.25);
    input.samples[1024] = f32::NAN;
    input.samples[1025] = f32::INFINITY;
    AudioDecoder::write_wav_file(&path, &input).expect("Write float fixture");

    let e = AudioEngine::new(48_000);
    let mut pcm = vec![0.0_f32; 4096];

    let check = |e: &AudioEngine, pcm: &mut [f32]| {
        e.play();
        assert_eq!(e.render(pcm, 2048, 0), 2048, "Render through invalid samples");
        assert_eq!(pcm[1024], 0.0);
        assert_eq!(pcm[1025], 0.0);
        assert_eq!(pcm[1026], 0.25);
        assert_eq!(e.peak(), 0.25, "Peak must remain finite");
    };

    e.load_track(&path, false).expect("Open float stream");
    check(&e, &mut pcm);

    let mut broken = input.clone();
    broken.samples.pop();
    assert!(e.load_buffer(broken).is_err());
    assert!(e.is_streaming_mode(), "Reject partial stereo frame");

    let mut mono = [5.0_f32; 129];
    assert_eq!(e.render(&mut mono, 128, 1), 0);
    assert_eq!(mono[128], 5.0);
    assert_eq!(mono[127], 0.0);
    assert_eq!(e.cursor_frame(), 2048, "Device mismatch must not advance or overwrite output");

    e.load_buffer(input).expect("Load float buffer");
    check(&e, &mut pcm);

    let peaks = AudioDecoder::extract_waveform_peaks(&path, 16).expect("Read damaged waveform");
    for &v in &peaks {
        assert!(v.is_finite() && v <= 1.0, "Finite waveform");
    }

    let decoded = AudioDecoder::decode_file(&path, 2).expect("Finite PCM for separation");
    assert_eq!(decoded.samples[1024], 0.0);

    let decoded_wav = AudioDecoder::decode_wav_file(&path).expect("Finite cached stems");
    assert_eq!(decoded_wav.samples[1025], 0.0);

    let _ = std::fs::remove_file(&path);
}

#[test]
fn test_large_stream_render() {
    let path = temp_file("large_block.wav");
    AudioDecoder::write_wav_file(&path, &make_constant_buffer(48_000, 96_000, 0.2))
        .expect("Long fixture");

    for pitch in [false, true] {
        let e = AudioEngine::new(48_000);
        e.load_track(&path, false).expect("Open long stream");
        e.set_preserve_pitch(pitch);
        e.set_playback_speed(2.0);
        e.play();
        thread::sleep(Duration::from_millis(30));

        let mut out = vec![3.0_f32; 2 * 65_536 + 1];
        let mut count = 0usize;
        for _ in 0..200 {
            if e.state() != PlaybackState::Playing {
                break;
            }
            let got = e.render(&mut out, 65_536, 0);
            assert_eq!(*out.last().unwrap(), 3.0, "Large callback boundary");
            for &s in &out[got * 2..65_536 * 2] {
                assert_eq!(s, 0.0, "Zero callback tail");
            }
            count += got;
            if got == 0 {
                thread::sleep(Duration::from_millis(1));
            }
        }
        assert_eq!(count, 48_000, "Do not stop at work window boundary (pitch={pitch})");
        assert_eq!(e.cursor_frame(), 96_000);
    }

    let _ = std::fs::remove_file(&path);
}

#[test]
fn test_pitch_lock_continuity() {
    let path = temp_file("pitch_lock.wav");
    let mut tone = make_sine_buffer(48_000, 48_000, 440.0, 0.5);
    // Opposite polarity catches implementations that collapse to mono for alignment.
    for i in (1..tone.samples.len()).step_by(2) {
        tone.samples[i] *= -1.0;
    }
    AudioDecoder::write_wav_file(&path, &tone).expect("Pitch lock fixture");

    for speed in [0.5_f32, 0.75, 1.25, 2.0] {
        for source in 0..3 {
            let e = AudioEngine::new(48_000);
            match source {
                0 => e.load_track(&path, false).expect("Pitch lock stream"),
                1 => e.load_buffer(tone.clone()).expect("Pitch lock buffer"),
                2 => {
                    let mut pack = StemPack {
                        format: tone.format,
                        stems: std::array::from_fn(|_| AudioBuffer::default()),
                        ready: true,
                    };
                    pack.stems[0] = tone.clone();
                    e.load_stem_pack(pack).expect("Pitch lock stems");
                }
                _ => unreachable!(),
            }

            e.set_playback_speed(speed);
            e.set_preserve_pitch(true);
            e.play();

            let mut out = [0.0_f32; 384];
            let mut left = Vec::new();
            for _ in 0..1200 {
                if e.state() != PlaybackState::Playing {
                    break;
                }
                let n = e.render(&mut out, 192, 0);
                if n == 0 {
                    thread::sleep(Duration::from_millis(1));
                }
                for j in 0..n {
                    assert!(
                        near(out[2 * j], -out[2 * j + 1], 1e-4),
                        "Stereo phase lock"
                    );
                    left.push(out[2 * j]);
                }
            }

            assert_eq!(
                left.len(),
                (48_000.0 / speed) as usize,
                "Tempo must set exact duration (speed={speed}, source={source})"
            );

            let mut cycles = 0u32;
            for i in 2400..(left.len() - 2400) {
                if left[i - 1] < 0.0 && left[i] >= 0.0 {
                    cycles += 1;
                }
            }
            let hz = cycles as f64 * 48_000.0 / (left.len() - 4800) as f64;
            assert!(
                (hz - 440.0).abs() < 4.0,
                "Preserve pitch on steady tone: got {hz} Hz"
            );

            let mut i = 2400;
            while i + 240 < left.len() - 2400 {
                let sum: f64 = left[i..i + 240]
                    .iter()
                    .map(|&v| (v as f64) * (v as f64))
                    .sum();
                assert!(
                    (sum / 240.0).sqrt() > 0.30,
                    "Avoid periodic cancellation between overlapping grains"
                );
                i += 120;
            }
        }
    }

    let _ = std::fs::remove_file(&path);
}

#[test]
fn test_gapless_queue() {
    let first = temp_file("gapless_a.wav");
    let second = temp_file("gapless_b.wav");
    let whole = temp_file("gapless_ab.wav");
    const BURST: usize = 192;

    for split in [83usize, 960, 1003] {
        let mut a = make_constant_buffer(48_000, split, 0.25);
        let b = make_constant_buffer(48_000, 997, -0.375);
        AudioDecoder::write_wav_file(&first, &a).expect("Gapless first WAV");
        AudioDecoder::write_wav_file(&second, &b).expect("Gapless second WAV");
        a.samples.extend_from_slice(&b.samples);
        AudioDecoder::write_wav_file(&whole, &a).expect("Gapless reference WAV");

        let queue = GaplessPlayer::new(48_000);
        let reference = AudioEngine::new(48_000);
        queue.active().load_track(&first, false).expect("Load gapless first");
        reference.load_track(&whole, false).expect("Load gapless ref");
        queue.configure_eq(true, -4.0, [0.0, 3.0, 0.0, 0.0, -6.0]);
        reference.configure_eq(true, -4.0, [0.0, 3.0, 0.0, 0.0, -6.0]);
        queue.active().play();
        reference.play();

        assert!(queue.prepare(&second) && queue.arm(), "Preload following track");
        assert!(!queue.prepare(&first), "Never overwrite an armed track");

        let mut joined = vec![0.0_f32; BURST * 2];
        let mut expected = vec![0.0_f32; BURST * 2];
        let mut total = 0usize;
        let mut changes = 0;

        while total < a.frame_count() {
            let count = queue.render(&mut joined, BURST, 2);
            let ref_count = reference.render(&mut expected, BURST, 2);
            assert!(count > 0 && count == ref_count, "No missing frames");
            assert_eq!(joined, expected, "PCM and EQ history must match the unsplit stream");
            total += count;
            if queue.take_transition(false) {
                changes += 1;
                assert!(total > split && queue.active().cursor_frame() == total - split);
                queue.discard_standby();
            }
        }
        assert_eq!(changes, 1);
        assert_eq!(total, a.frame_count());
    }

    let queue = Arc::new(GaplessPlayer::new(48_000));
    queue.active().load_track(&first, false).expect("Load cancellation test");
    queue.active().play();
    assert!(queue.prepare(&second) && queue.arm());
    assert!(!queue.take_transition(true), "Editing a queue disarms the old entry");
    assert!(!queue.arm(), "Cancelled entry stays cancelled");

    let missing = PathBuf::from(format!("{}.missing", first.display()));
    assert!(queue.prepare(&second) && !queue.prepare(&missing) && !queue.arm());

    let mut out = vec![0.0_f32; 2048 * 2];
    assert_eq!(queue.render(&mut out, 2048, 2), 1003);
    assert!(!queue.take_transition(false));
    queue.discard_standby();

    queue.active().load_track(&first, false).expect("Reload after cancelled handoff");
    queue.active().play();
    assert!(queue.prepare(&second) && queue.arm());
    queue.pause();
    assert_eq!(queue.render(&mut out, BURST, 2), 0);
    assert!(!queue.take_transition(false));

    queue.active().play();
    queue.set_playback_speed(0.75);
    queue.set_preserve_pitch(false);
    assert_eq!(queue.render(&mut out, 2048, 2), 2048);
    assert!(queue.take_transition(false), "Varispeed handoff");
    assert!(near(queue.active().playback_speed(), 0.75, 1e-4) && !queue.active().preserve_pitch());
    queue.discard_standby();

    assert!(queue.prepare(&first) && queue.arm());
    queue.stop();
    assert_eq!(queue.render(&mut out, BURST, 2), 0);
    assert!(!queue.take_transition(false));
    queue.discard_standby();

    // Recycle both decoders while the output device continues requesting buffers.
    let done = Arc::new(AtomicBool::new(false));
    let done_t = Arc::clone(&done);
    let q_t = Arc::clone(&queue);
    let callback = thread::spawn(move || {
        let mut pcm = [0.0_f32; 2 * BURST];
        while !done_t.load(Ordering::Acquire) {
            q_t.render(&mut pcm, BURST, 2);
            thread::sleep(Duration::from_micros(250));
        }
    });

    for _ in 0..10 {
        queue.pause();
        assert!(queue.active().load_track(&whole, false).is_ok() && queue.prepare(&second));
        queue.set_playback_speed(1.0);
        queue.active().play();
        assert!(queue.arm());
        let limit = Instant::now() + Duration::from_secs(2);
        while !queue.take_transition(false) {
            assert!(Instant::now() < limit, "Handoff timeout");
            thread::yield_now();
        }
        queue.discard_standby();
        assert!(!queue.take_transition(false), "A handoff is reported once");
    }

    done.store(true, Ordering::Release);
    callback.join().unwrap();

    let _ = std::fs::remove_file(&first);
    let _ = std::fs::remove_file(&second);
    let _ = std::fs::remove_file(&whole);
}

#[test]
fn test_usb_pcm() {
    for rate in [16_000u32, 32_000, 44_100, 48_000, 96_000, 192_000, 384_000] {
        let mut clock = PacketClock::new(rate);
        let mut frames = 0u64;
        for i in 0..8000u64 {
            let packet = clock.next();
            assert!(packet * 6 <= 288, "USB packet fits stereo 24-bit endpoint");
            frames += packet as u64;
            assert_eq!(frames, (i + 1) * rate as u64 / 8000, "USB packet clock must not drift");
        }
        assert_eq!(frames, rate as u64, "USB frames per second");
    }

    // At unity gain every signed 24-bit PCM word must survive the float32 path.
    let mut out = [0u8; 3];
    for v in -8_388_608i32..8_388_608 {
        pack24(&mut out, v as f32 / 8_388_608.0_f32);
        let word = (out[0] as u32) | ((out[1] as u32) << 8) | ((out[2] as u32) << 16);
        assert_eq!(word, (v as u32) & 0xFF_FFFF, "Exact PCM24 packing for {v}");
    }

    pack24(&mut out, 1.5);
    assert_eq!(out, [255, 255, 127], "Positive PCM24 clamp");

    pack24(&mut out, f32::NAN);
    assert_eq!(out, [0, 0, 0], "Invalid samples must be silent");
}

#[test]
fn test_usb_pcm_multiformat_and_async_clock() {
    // 1. Multi-format PCM packing: PCM16, PCM24_in_32, PCM32
    let mut b16 = [0u8; 2];
    for v in i16::MIN..=i16::MAX {
        pack16(&mut b16, v as f32 / 32_768.0_f32);
        assert_eq!(i16::from_le_bytes(b16), v, "Exact PCM16 round-trip for {v}");
    }
    pack16(&mut b16, 1.5);
    assert_eq!(i16::from_le_bytes(b16), i16::MAX);
    pack16(&mut b16, f32::NAN);
    assert_eq!(b16, [0, 0]);

    let mut b24_32 = [0u8; 4];
    pack24_in_32(&mut b24_32, 0.5);
    assert_eq!(b24_32[0], 0, "UAC2 24-in-32 LSB pad byte must be 0");
    assert_eq!(i32::from_le_bytes(b24_32) >> 8, 4_194_304);

    let mut b32 = [0u8; 4];
    pack32(&mut b32, 0.5);
    assert_eq!(i32::from_le_bytes(b32), 1 << 30);
    pack32(&mut b32, -1.0);
    assert_eq!(i32::from_le_bytes(b32), i32::MIN);
    pack32(&mut b32, 1.0);
    assert_eq!(i32::from_le_bytes(b32), i32::MAX);
    pack32(&mut b32, f32::INFINITY);
    assert_eq!(b32, [0, 0, 0, 0]);

    // Stereo frame packing wrapper
    let mut frame = [0u8; 8];
    UsbPcmFormat::Pcm32.pack_stereo_frame(&mut frame, 0.5, -0.5);
    assert_eq!(i32::from_le_bytes(frame[0..4].try_into().unwrap()), 1 << 30);
    assert_eq!(i32::from_le_bytes(frame[4..8].try_into().unwrap()), -(1 << 30));

    // 2. Sync PacketClock with bInterval 1..=4
    for interval in 1u8..=4 {
        let stride = 1u64 << (interval - 1);
        let pkts_per_sec = 8000 / stride;
        let mut clock = PacketClock::with_interval(44_100, interval);
        let mut total = 0u64;
        for _ in 0..pkts_per_sec {
            total += clock.next() as u64;
        }
        assert_eq!(total, 44_100, "Exact 44.1 kHz frames/sec for bInterval={interval}");
    }

    // 3. AsyncPacketClock: 16.16 High-Speed feedback (+1000 ppm fast DAC at 48 kHz -> 48048 Hz)
    let mut async_clk = AsyncPacketClock::new(48_000, 1, 8);
    let fast_q16 = (((48_048u64) << 16) + 4000) / 8000; // 6.006 frames/uframe in 16.16
    let fb_bytes = (fast_q16 as u32).to_le_bytes();
    assert!(async_clk.update_feedback(&fb_bytes));
    assert_eq!(async_clk.feedback_updates(), 1);
    let mut frames = 0u64;
    for _ in 0..8000 {
        let n = async_clk.next_packet_frames();
        assert!((5..=8).contains(&n));
        frames += n as u64;
    }
    assert!(
        (48_046..=48_050).contains(&frames),
        "Async clock must track +1000 ppm DAC feedback closely, got {frames}"
    );

    // 4. Reject corrupt/zero/wildly out-of-range feedback packets
    let before = async_clk.current_q16();
    assert!(!async_clk.update_feedback(&[0, 0, 0, 0]));
    assert!(!async_clk.update_feedback(&0xFFFF_FFFFu32.to_le_bytes()));
    assert!(!async_clk.update_feedback(&[1, 2]));
    assert_eq!(async_clk.current_q16(), before);

    // 5. Tolerate 3-byte 10.14 feedback & 16.16 frames-per-ms quirk (XMOS style)
    let mut clk44 = AsyncPacketClock::new(44_100, 1, 8);
    let q10_14 = ((((44_100u64) << 14) + 4000) / 8000) as u32;
    assert!(clk44.update_feedback(&q10_14.to_le_bytes()[..3]));
    let per_ms_q16 = ((((44_100u64) << 16) + 500) / 1000) as u32;
    assert!(clk44.update_feedback(&per_ms_q16.to_le_bytes()));
    assert_eq!(clk44.feedback_updates(), 2);
}

#[test]
fn test_rubato_vhq_f64_passband_and_stopband() {
    let resampler = Resampler::new(ResamplerQuality::HighPrecision);

    // 1. Passband flatness at 20 kHz (90.7% of 44.1 kHz Nyquist) -> 48 kHz: must be flat within 0.02 dB!
    let src_20k = make_sine_buffer(44_100, 44_100, 20_000.0, 0.5);
    let dst_20k = resampler
        .process(&src_20k, 48_000)
        .expect("44.1kHz -> 48kHz 20kHz tone");
    assert_eq!(dst_20k.frame_count(), 48_000);
    let mut sum_sq = 0.0_f64;
    let mut n = 0usize;
    for f in 8000..40_000 {
        let s = dst_20k.samples[f * 2] as f64;
        sum_sq += s * s;
        n += 1;
    }
    let rms = (sum_sq / n as f64).sqrt();
    let expected = 0.5 / 2.0_f64.sqrt();
    let err_db = 20.0 * (rms / expected).log10();
    assert!(
        err_db.abs() < 0.02,
        "20 kHz passband droop must be < 0.02 dB, got {err_db:.4} dB"
    );

    // 2. Stopband attenuation on 96 kHz -> 48 kHz for an ultrasonic 28 kHz tone (above 24 kHz Nyquist):
    // must be attenuated by > 135 dB (limited only by f32 output representation).
    let src_28k = make_sine_buffer(96_000, 96_000, 28_000.0, 1.0);
    let dst_28k = resampler
        .process(&src_28k, 48_000)
        .expect("96kHz -> 48kHz 28kHz stopband");
    assert_eq!(dst_28k.frame_count(), 48_000);
    let mut peak = 0.0_f64;
    for f in 8000..40_000 {
        peak = peak.max((dst_28k.samples[f * 2] as f64).abs());
    }
    let atten_db = if peak > 0.0 { -20.0 * peak.log10() } else { 200.0 };
    assert!(
        atten_db > 135.0,
        "28 kHz ultrasonic stopband attenuation must exceed 135 dB, got {atten_db:.1} dB (peak={peak:e})"
    );
}

fn measure_sine_gain_db(settings: overdose_core::EqSettings, rate: u32, freq_hz: f64) -> f64 {
    let frames = rate as usize;
    let signal = make_sine_buffer(rate, frames, freq_hz, 0.1);
    let mut pcm = signal.samples.clone();
    let mut eq = Equalizer::new();
    eq.set(settings);
    eq.reset();
    eq.process(&mut pcm, frames, 2);

    let start = frames; // skip first half (0.5s settling) in interleaved stereo samples
    let mut wet = 0.0_f64;
    let mut dry = 0.0_f64;
    for i in start..pcm.len() {
        wet += (pcm[i] as f64) * (pcm[i] as f64);
        dry += (signal.samples[i] as f64) * (signal.samples[i] as f64);
    }
    10.0 * (wet / dry).log10()
}

#[test]
fn test_parametric_eq_10_band_and_shelves() {
    let rate = 48_000u32;

    // 1. LowShelf +6 dB @ 200 Hz, Q = 0.7071: +6 dB deep bass, ~+3 dB at corner, ~0 dB in treble
    let ls = Equalizer::design_peq(
        rate,
        true,
        0.0,
        &[PeqBand::new(
            FilterKind::LowShelf,
            200.0,
            6.0,
            std::f32::consts::FRAC_1_SQRT_2,
        )],
    );
    assert_eq!(ls.active_count, 1);
    let ls_low = measure_sine_gain_db(ls, rate, 30.0);
    let ls_corner = measure_sine_gain_db(ls, rate, 200.0);
    let ls_high = measure_sine_gain_db(ls, rate, 8000.0);
    assert!((ls_low - 6.0).abs() < 0.15, "LowShelf 30 Hz expected ~+6 dB, got {ls_low:.3}");
    assert!((ls_corner - 3.0).abs() < 0.1, "LowShelf corner expected ~+3 dB, got {ls_corner:.3}");
    assert!(ls_high.abs() < 0.05, "LowShelf 8 kHz expected ~0 dB, got {ls_high:.3}");
    assert!(
        (ls.magnitude_db(rate, 200.0) - ls_corner).abs() < 0.05,
        "Analytical LowShelf magnitude must match measured steady-state gain"
    );

    // 2. HighShelf -6 dB @ 4000 Hz, Q = 0.7071: ~0 dB in bass, ~-3 dB at corner, ~-6 dB in air
    let hs = Equalizer::design_peq(
        rate,
        true,
        0.0,
        &[PeqBand::new(
            FilterKind::HighShelf,
            4000.0,
            -6.0,
            std::f32::consts::FRAC_1_SQRT_2,
        )],
    );
    let hs_low = measure_sine_gain_db(hs, rate, 200.0);
    let hs_corner = measure_sine_gain_db(hs, rate, 4000.0);
    let hs_high = measure_sine_gain_db(hs, rate, 15_000.0);
    assert!(hs_low.abs() < 0.05, "HighShelf 200 Hz expected ~0 dB, got {hs_low:.3}");
    assert!((hs_corner + 3.0).abs() < 0.1, "HighShelf corner expected ~-3 dB, got {hs_corner:.3}");
    assert!((hs_high + 6.0).abs() < 0.25, "HighShelf 15 kHz expected ~-6 dB, got {hs_high:.3}");

    // 3. Narrow Peaking Q = 4.0 (+8 dB @ 2000 Hz)
    let pk = Equalizer::design_peq(
        rate,
        true,
        0.0,
        &[PeqBand::new(FilterKind::Peaking, 2000.0, 8.0, 4.0)],
    );
    let pk_center = measure_sine_gain_db(pk, rate, 2000.0);
    let pk_off = measure_sine_gain_db(pk, rate, 1000.0);
    assert!((pk_center - 8.0).abs() < 0.05, "Narrow peak center expected +8 dB, got {pk_center:.3}");
    assert!(pk_off.abs() < 0.4, "Narrow Q=4 peak must leave 1 kHz nearly flat, got {pk_off:.3}");

    // 4. 10-band AutoEQ-like cascade, disabled band ignored, zero-gain bands skipped
    let mut bands = PeqBand::default_bands();
    bands[0] = PeqBand::new(FilterKind::LowShelf, 105.0, 5.5, 0.71);
    bands[3] = PeqBand::new(FilterKind::Peaking, 250.0, -2.5, 1.8);
    bands[5] = PeqBand {
        kind: FilterKind::Peaking,
        freq_hz: 1000.0,
        gain_db: 9.0,
        q: 1.0,
        enabled: false, // must be ignored!
    };
    bands[7] = PeqBand::new(FilterKind::Peaking, 4000.0, 3.0, 2.5);
    bands[9] = PeqBand::new(FilterKind::HighShelf, 10_000.0, -2.0, 0.71);

    let full = Equalizer::design_peq(rate, true, -6.0, &bands);
    assert_eq!(full.active_count, 4, "Zero-gain and disabled bands must be packed out");
    assert_eq!(bands.len(), MAX_EQ_BANDS);

    for probe_hz in [60.0, 250.0, 1000.0, 4000.0, 12_000.0] {
        let predicted = full.magnitude_db(rate, probe_hz) - 6.0;
        let measured = measure_sine_gain_db(full, rate, probe_hz);
        assert!(
            (predicted - measured).abs() < 0.08,
            "10-band cascade @ {probe_hz} Hz: predicted {predicted:.3} dB vs measured {measured:.3} dB"
        );
    }
}

fn ogg_crc32(data: &[u8]) -> u32 {
    let mut crc = 0u32;
    for &byte in data {
        crc ^= (byte as u32) << 24;
        for _ in 0..8 {
            if (crc & 0x8000_0000) != 0 {
                crc = (crc << 1) ^ 0x04c1_1db7;
            } else {
                crc <<= 1;
            }
        }
    }
    crc
}

fn build_ogg_page(
    header_type: u8,
    granule_pos: u64,
    serial: u32,
    seq: u32,
    packets: &[&[u8]],
) -> Vec<u8> {
    let mut segments = Vec::new();
    let mut body = Vec::new();
    for pkt in packets {
        let mut rem = pkt.len();
        while rem >= 255 {
            segments.push(255u8);
            rem -= 255;
        }
        segments.push(rem as u8);
        body.extend_from_slice(pkt);
    }

    let mut page = Vec::with_capacity(27 + segments.len() + body.len());
    page.extend_from_slice(b"OggS");
    page.push(0); // stream_structure_version
    page.push(header_type);
    page.extend_from_slice(&granule_pos.to_le_bytes());
    page.extend_from_slice(&serial.to_le_bytes());
    page.extend_from_slice(&seq.to_le_bytes());
    page.extend_from_slice(&0u32.to_le_bytes()); // CRC placeholder
    page.push(segments.len() as u8);
    page.extend_from_slice(&segments);
    page.extend_from_slice(&body);

    let crc = ogg_crc32(&page);
    page[22..26].copy_from_slice(&crc.to_le_bytes());
    page
}

#[test]
fn test_opus_ogg_decode_and_seek() {
    let opus_path = temp_file("test_pure.opus");
    let raw_path = temp_file("test_pure.pcm-source"); // mimics Android staged cache path

    let pre_skip: u16 = 312;
    let mut opus_head = Vec::with_capacity(19);
    opus_head.extend_from_slice(b"OpusHead");
    opus_head.push(1); // version
    opus_head.push(2); // stereo
    opus_head.extend_from_slice(&pre_skip.to_le_bytes());
    opus_head.extend_from_slice(&48_000u32.to_le_bytes());
    opus_head.extend_from_slice(&0i16.to_le_bytes()); // output gain 0 dB
    opus_head.push(0); // mapping family 0

    let mut opus_tags = Vec::new();
    opus_tags.extend_from_slice(b"OpusTags");
    let vendor = b"overdose-test";
    opus_tags.extend_from_slice(&(vendor.len() as u32).to_le_bytes());
    opus_tags.extend_from_slice(vendor);
    opus_tags.extend_from_slice(&0u32.to_le_bytes()); // 0 user comments

    // Valid RFC 6716 20 ms Fullband stereo CELT frame (960 frames @ 48 kHz)
    let celt_frame: [u8; 3] = [0xFC, 0xFF, 0xFE];
    let packet_refs: Vec<&[u8]> = vec![&celt_frame; 10]; // 10 * 960 = 9600 raw frames

    let serial = 0x5150_4F4Eu32;
    let mut ogg_bytes = Vec::new();
    ogg_bytes.extend_from_slice(&build_ogg_page(0x02, 0, serial, 0, &[&opus_head]));
    ogg_bytes.extend_from_slice(&build_ogg_page(0x00, 0, serial, 1, &[&opus_tags]));
    ogg_bytes.extend_from_slice(&build_ogg_page(0x04, 9600, serial, 2, &packet_refs));

    std::fs::write(&opus_path, &ogg_bytes).expect("Write Ogg Opus fixture");
    std::fs::write(&raw_path, &ogg_bytes).expect("Write extensionless Opus fixture");

    // 1. Decode .opus via AudioDecoder::decode_file
    let decoded = AudioDecoder::decode_file(&opus_path, 2).expect("Decode Ogg Opus file");
    assert_eq!(decoded.format.sample_rate, 48_000, "Opus decodes at 48 kHz");
    assert_eq!(decoded.format.channels, 2, "Stereo Opus output");
    assert_eq!(
        decoded.frame_count(),
        9600 - pre_skip as usize,
        "Ogg Opus pre_skip (312 samples) must be trimmed for exact gapless length"
    );

    // 2. Content-probe without .opus extension (Android scoped-storage cache path)
    let mut stream = SymphoniaStream::open(&raw_path, 2).expect("Probe Opus without extension");
    assert_eq!(stream.sample_rate(), 48_000);
    stream.seek_to_frame(1920).expect("Seek inside Ogg Opus stream");
    let mut buf = vec![0.0_f32; 960 * 2];
    let n = stream.read_frames(&mut buf, 960).expect("Read after Opus seek");
    assert_eq!(n, 960);

    // 3. Full streaming AudioEngine playback of .opus
    let engine = AudioEngine::new(48_000);
    engine.load_track(&opus_path, false).expect("Stream load Ogg Opus");
    engine.play();
    let mut out = vec![0.0_f32; 512 * 2];
    assert_eq!(engine.render(&mut out, 512, 0), 512);
    assert!(!engine.stream_failed());

    let _ = std::fs::remove_file(&opus_path);
    let _ = std::fs::remove_file(&raw_path);
}

#[test]
fn test_crossfeed_bs2b() {
    let rate = 48_000u32;
    let frames = 48_000usize;

    // 1. Off is bit-exact bypass
    let mono = make_sine_buffer(rate, frames, 1000.0, 0.4);
    let mut pcm = mono.samples.clone();
    let mut cf = Crossfeed::new();
    cf.process(&mut pcm, frames, 2);
    assert_eq!(pcm, mono.samples, "Disabled crossfeed must be bit-exact bypass");

    // 2. Mono invariance (L == R) across all presets & frequencies: < 0.001 dB error
    for preset in [
        CrossfeedPreset::Default,
        CrossfeedPreset::Cmoy,
        CrossfeedPreset::Jmeier,
    ] {
        for freq in [100.0, 1000.0, 10_000.0] {
            let sig = make_sine_buffer(rate, frames, freq, 0.3);
            let mut buf = sig.samples.clone();
            let mut xfeed = Crossfeed::new();
            xfeed.set(Crossfeed::design(rate, preset));
            xfeed.reset();
            xfeed.process(&mut buf, frames, 2);
            let mut wet = 0.0_f64;
            let mut dry = 0.0_f64;
            for i in frames..buf.len() {
                wet += (buf[i] as f64) * (buf[i] as f64);
                dry += (sig.samples[i] as f64) * (sig.samples[i] as f64);
            }
            let diff_db = (10.0 * (wet / dry).log10()).abs();
            assert!(
                diff_db < 0.001,
                "BS2B {preset:?} @ {freq} Hz mono invariance violated: {diff_db:.6} dB"
            );
        }
    }

    // 3. Hard-panned Left (L = sin, R = 0): exact DC separation & high-frequency isolation
    for (preset, expected_sep_db) in [
        (CrossfeedPreset::Default, 4.5_f64),
        (CrossfeedPreset::Cmoy, 6.0_f64),
        (CrossfeedPreset::Jmeier, 9.5_f64),
    ] {
        let mut low = vec![0.0_f32; frames * 2];
        for i in 0..frames {
            low[i * 2] = 0.4 * (TAU * 30.0 * i as f64 / rate as f64).sin() as f32;
        }
        let mut xfeed = Crossfeed::new();
        xfeed.set(Crossfeed::design(rate, preset));
        xfeed.reset();
        xfeed.process(&mut low, frames, 2);

        let mut l_sq = 0.0_f64;
        let mut r_sq = 0.0_f64;
        for f in (frames / 2)..frames {
            let l = low[f * 2] as f64;
            let r = low[f * 2 + 1] as f64;
            l_sq += l * l;
            r_sq += r * r;
        }
        let sep_db = 10.0 * (l_sq / r_sq).log10();
        assert!(
            (sep_db - expected_sep_db).abs() < 0.2,
            "BS2B {preset:?} 30 Hz L/R separation expected {expected_sep_db} dB, got {sep_db:.3} dB"
        );

        let mut high = vec![0.0_f32; frames * 2];
        for i in 0..frames {
            high[i * 2] = 0.4 * (TAU * 10_000.0 * i as f64 / rate as f64).sin() as f32;
        }
        xfeed.reset();
        xfeed.process(&mut high, frames, 2);
        let mut hl_sq = 0.0_f64;
        let mut hr_sq = 0.0_f64;
        for f in (frames / 2)..frames {
            let l = high[f * 2] as f64;
            let r = high[f * 2 + 1] as f64;
            hl_sq += l * l;
            hr_sq += r * r;
        }
        let hi_sep_db = 10.0 * (hl_sq / hr_sq).log10();
        assert!(
            hi_sep_db > 20.0,
            "BS2B {preset:?} 10 kHz high-frequency isolation must exceed 20 dB, got {hi_sep_db:.1} dB"
        );
    }

    // 4. Live bypass transition returns to bit-exact output after 256 frames
    let mut xfeed = Crossfeed::new();
    xfeed.set(Crossfeed::design(rate, CrossfeedPreset::Default));
    xfeed.reset();
    let mut drain = vec![0.1_f32; 512];
    xfeed.set(Crossfeed::design(rate, CrossfeedPreset::Off));
    xfeed.process(&mut drain, 256, 2);
    let mut check = mono.samples.clone();
    xfeed.process(&mut check, frames, 2);
    assert_eq!(check, mono.samples, "Live BS2B bypass must be bit-exact after ramp");

    // 5. GaplessPlayer continuity with BS2B enabled matches unsplit stream
    let first = temp_file("xfeed_gap_a.wav");
    let second = temp_file("xfeed_gap_b.wav");
    let whole = temp_file("xfeed_gap_ab.wav");
    let mut a_samples = vec![0.0_f32; 600 * 2];
    for i in 0..600 {
        a_samples[i * 2] = 0.3;
        a_samples[i * 2 + 1] = -0.1;
    }
    let mut b_samples = vec![0.0_f32; 600 * 2];
    for i in 0..600 {
        b_samples[i * 2] = -0.25;
        b_samples[i * 2 + 1] = 0.2;
    }
    let fmt = AudioFormat {
        sample_rate: rate,
        channels: 2,
        bits_per_sample: 32,
    };
    AudioDecoder::write_wav_file(&first, &AudioBuffer::new(fmt, a_samples.clone())).unwrap();
    AudioDecoder::write_wav_file(&second, &AudioBuffer::new(fmt, b_samples.clone())).unwrap();
    a_samples.extend_from_slice(&b_samples);
    AudioDecoder::write_wav_file(&whole, &AudioBuffer::new(fmt, a_samples)).unwrap();

    let queue = GaplessPlayer::new(rate);
    let reference = AudioEngine::new(rate);
    queue.active().load_track(&first, false).unwrap();
    reference.load_track(&whole, false).unwrap();
    queue.configure_crossfeed(CrossfeedPreset::Default);
    reference.configure_crossfeed(CrossfeedPreset::Default);
    queue.active().play();
    reference.play();
    assert!(queue.prepare(&second) && queue.arm());

    let mut joined = vec![0.0_f32; 192 * 2];
    let mut expected = vec![0.0_f32; 192 * 2];
    let mut total = 0usize;
    while total < 1200 {
        let n = queue.render(&mut joined, 192, 2);
        let rn = reference.render(&mut expected, 192, 2);
        assert_eq!(n, rn);
        assert_eq!(joined, expected, "Gapless BS2B state must match unsplit stream");
        total += n;
    }
    let _ = std::fs::remove_file(&first);
    let _ = std::fs::remove_file(&second);
    let _ = std::fs::remove_file(&whole);
}

#[test]
fn test_resampler_minimum_phase() {
    let min_resampler =
        Resampler::with_phase(ResamplerQuality::HighPrecision, ResamplerPhase::MinimumPhase);

    // 1. Impulse response: ZERO pre-ringing before impulse arrival
    let mut imp_samples = vec![0.0_f32; 1024 * 2];
    imp_samples[500 * 2] = 1.0;
    imp_samples[500 * 2 + 1] = 1.0;
    let imp = AudioBuffer::new(
        AudioFormat {
            sample_rate: 44_100,
            channels: 2,
            bits_per_sample: 32,
        },
        imp_samples,
    );
    let out_imp = min_resampler
        .process(&imp, 48_000)
        .expect("Minimum-phase impulse resample");
    let arrival = ((500.0_f64 * 48_000.0) / 44_100.0).floor() as usize; // 544
    let mut max_pre = 0.0_f32;
    for f in 0..arrival {
        max_pre = max_pre.max(out_imp.samples[f * 2].abs());
    }
    assert_eq!(
        max_pre, 0.0,
        "Minimum-phase resampler must have ZERO pre-ringing before impulse arrival (got {max_pre})"
    );
    let (peak_frame, peak_val) = (0..out_imp.frame_count())
        .map(|f| (f, out_imp.samples[f * 2].abs()))
        .max_by(|a, b| a.1.total_cmp(&b.1))
        .unwrap();
    assert!(peak_val > 0.5, "Impulse peak must be preserved (got {peak_val})");
    assert!(
        peak_frame >= arrival && peak_frame <= arrival + 8,
        "Minimum-phase peak must occur immediately after arrival ({arrival}..={}, got {peak_frame})",
        arrival + 8
    );

    // 2. Passband flatness at 1 kHz & 18 kHz (44.1 kHz -> 48 kHz)
    for freq in [1000.0, 18_000.0] {
        let src = make_sine_buffer(44_100, 44_100, freq, 0.5);
        let dst = min_resampler.process(&src, 48_000).expect("MinPhase passband");
        assert_eq!(dst.frame_count(), 48_000);
        let mut sum_sq = 0.0_f64;
        let mut n = 0usize;
        for f in 8000..40_000 {
            let s = dst.samples[f * 2] as f64;
            sum_sq += s * s;
            n += 1;
        }
        let rms = (sum_sq / n as f64).sqrt();
        let expected = 0.5 / 2.0_f64.sqrt();
        let err_db = 20.0 * (rms / expected).log10();
        assert!(
            err_db.abs() < 0.1,
            "MinPhase {freq} Hz passband error must be < 0.1 dB, got {err_db:.4} dB"
        );
    }

    // 3. Stopband attenuation at 28 kHz (96 kHz -> 48 kHz) > 115 dB
    let src_28k = make_sine_buffer(96_000, 96_000, 28_000.0, 1.0);
    let dst_28k = min_resampler
        .process(&src_28k, 48_000)
        .expect("MinPhase 96k->48k stopband");
    assert_eq!(dst_28k.frame_count(), 48_000);
    let mut peak = 0.0_f64;
    for f in 8000..40_000 {
        peak = peak.max((dst_28k.samples[f * 2] as f64).abs());
    }
    let atten_db = if peak > 0.0 { -20.0 * peak.log10() } else { 200.0 };
    assert!(
        atten_db > 115.0,
        "MinPhase 28 kHz stopband attenuation must exceed 115 dB, got {atten_db:.1} dB"
    );

    // 4. Streaming AudioEngine drain in MinimumPhase mode
    let path = temp_file("minphase_stream.wav");
    AudioDecoder::write_wav_file(&path, &make_sine_buffer(44_100, 44_100, 1000.0, 0.2)).unwrap();
    let e = AudioEngine::new(48_000);
    e.set_resampler_phase(ResamplerPhase::MinimumPhase);
    e.load_track(&path, false).expect("Load MinPhase stream");
    e.play();
    let mut out = vec![0.0_f32; 512];
    let mut count = 0usize;
    for _ in 0..1500 {
        if e.state() != PlaybackState::Playing {
            break;
        }
        let n = e.render(&mut out, 256, 0);
        count += n;
        if n == 0 {
            thread::sleep(Duration::from_millis(1));
        }
    }
    assert_eq!(count, 48_000, "MinPhase stream must drain exact 48000 frames");
    assert!(!e.stream_failed());
    let _ = std::fs::remove_file(&path);
}
