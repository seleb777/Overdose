mod aaudio_output;
mod usb_output;

use crate::aaudio_output::AaudioOutput;
use crate::usb_output::{UsbOutput, UsbStartConfig};
use jni::objects::{JFloatArray, JIntArray, JObject, JString};
use jni::sys::{jboolean, jfloat, jfloatArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use overdose_core::usb_pcm::UsbPcmFormat;
use overdose_core::{
    AudioBuffer, AudioDecoder, AudioFormat, AudioOutputConfig, CrossfeedPreset, FilterKind,
    GaplessPlayer, PeqBand, PlaybackState, ResamplerPhase, StemId, StemPack, StemPreset,
    StemQualityTier, MAX_EQ_BANDS,
};
use std::f64::consts::TAU;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;

struct OverdoseAndroidSession {
    player: Arc<GaplessPlayer>,
    output: AaudioOutput,
    usb: UsbOutput,
    separation_progress_bits: AtomicU32,
}

impl OverdoseAndroidSession {
    fn new(sample_rate: u32) -> Self {
        let player = Arc::new(GaplessPlayer::new(sample_rate));
        let output = AaudioOutput::new(Arc::clone(&player));
        let usb = UsbOutput::new(Arc::clone(&player));
        Self {
            player,
            output,
            usb,
            separation_progress_bits: AtomicU32::new(0.0_f32.to_bits()),
        }
    }
}

#[inline]
unsafe fn session_from_handle<'a>(handle: jlong) -> Option<&'a OverdoseAndroidSession> {
    if handle == 0 {
        None
    } else {
        Some(unsafe { &*(handle as *const OverdoseAndroidSession) })
    }
}

fn jstring_to_string(env: &mut JNIEnv, js: &JString) -> Option<String> {
    if js.is_null() {
        return None;
    }
    env.get_string(js).ok().map(|s| s.into())
}

fn build_demo_stem(
    sample_rate: u32,
    seconds: f64,
    base_freq: f64,
    amp: f32,
    pulse: bool,
) -> AudioBuffer {
    let frames = (sample_rate as f64 * seconds) as usize;
    let mut samples = vec![0.0_f32; frames * 2];
    for i in 0..frames {
        let t = i as f64 / sample_rate as f64;
        let env = if pulse {
            let beat_phase = (t * 2.0) % 1.0;
            (-beat_phase * 6.5).exp()
        } else {
            1.0
        };
        let s = (amp as f64 * env * (TAU * base_freq * t).sin()) as f32;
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

#[inline]
fn to_jbool(v: bool) -> jboolean {
    if v { JNI_TRUE } else { JNI_FALSE }
}

fn jni_guard<T, F: FnOnce() -> T>(default: T, f: F) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

// ============================================================================
// Lifecycle
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeCreate(
    _env: JNIEnv,
    _this: JObject,
    sample_rate: jint,
) -> jlong {
    jni_guard(0, || {
        let rate = if sample_rate > 0 {
            sample_rate as u32
        } else {
            48_000
        };
        let session = Box::new(OverdoseAndroidSession::new(rate));
        Box::into_raw(session) as jlong
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeDestroy(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if handle != 0 {
            let session = unsafe { Box::from_raw(handle as *mut OverdoseAndroidSession) };
            session.usb.stop();
            session.output.stop();
            drop(session);
        }
    });
}

// ============================================================================
// Direct USB UAC2 output
// ============================================================================

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeStartUsb(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    fd: jint,
    endpoint: jint,
    max_packet: jint,
    interval: jint,
    pcm_format: jint,
    fb_endpoint: jint,
    fb_max_packet: jint,
    fb_interval: jint,
) -> jint {
    jni_guard(libc::EINVAL, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return libc::EINVAL;
        };
        let Some(fmt) = UsbPcmFormat::from_i32(pcm_format) else {
            return libc::EINVAL;
        };
        if max_packet <= 0
            || !(1..=15).contains(&endpoint)
            || !(1..=4).contains(&interval)
            || !(0..=255).contains(&fb_endpoint)
            || fb_max_packet < 0
            || fb_interval < 0
        {
            return libc::EINVAL;
        }
        s.output.stop();
        s.usb.start(UsbStartConfig {
            fd,
            endpoint: endpoint as u8,
            max_packet: max_packet as u32,
            interval: interval as u8,
            pcm_format: fmt,
            fb_endpoint: fb_endpoint as u8,
            fb_max_packet: fb_max_packet as u32,
            fb_interval: fb_interval as u8,
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeStopUsb(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.usb.stop();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeUsbGain(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    db: jfloat,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.usb.set_gain(db);
        }
    });
}

// ============================================================================
// Equalizer & Telemetry
// ============================================================================

#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeConfigurePeq(
    env: JNIEnv,
    _this: JObject,
    handle: jlong,
    enabled: jboolean,
    preamp: jfloat,
    kinds: JIntArray,
    freqs: JFloatArray,
    gains: JFloatArray,
    qs: JFloatArray,
    enabled_mask: jint,
) {
    jni_guard((), || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return;
        };
        if kinds.is_null() || freqs.is_null() || gains.is_null() || qs.is_null() {
            return;
        }
        let n_kinds = env.get_array_length(&kinds).unwrap_or(0).max(0) as usize;
        let n_freqs = env.get_array_length(&freqs).unwrap_or(0).max(0) as usize;
        let n_gains = env.get_array_length(&gains).unwrap_or(0).max(0) as usize;
        let n_qs = env.get_array_length(&qs).unwrap_or(0).max(0) as usize;
        let count = n_kinds
            .min(n_freqs)
            .min(n_gains)
            .min(n_qs)
            .min(MAX_EQ_BANDS);

        let mut kind_buf = [0_i32; MAX_EQ_BANDS];
        let mut freq_buf = [0.0_f32; MAX_EQ_BANDS];
        let mut gain_buf = [0.0_f32; MAX_EQ_BANDS];
        let mut q_buf = [0.0_f32; MAX_EQ_BANDS];

        if count > 0
            && (env
                .get_int_array_region(&kinds, 0, &mut kind_buf[..count])
                .is_err()
                || env
                    .get_float_array_region(&freqs, 0, &mut freq_buf[..count])
                    .is_err()
                || env
                    .get_float_array_region(&gains, 0, &mut gain_buf[..count])
                    .is_err()
                || env
                    .get_float_array_region(&qs, 0, &mut q_buf[..count])
                    .is_err())
        {
            return;
        }

        let mut bands = [PeqBand::default(); MAX_EQ_BANDS];
        for i in 0..count {
            bands[i] = PeqBand {
                kind: FilterKind::from_i32(kind_buf[i]).unwrap_or(FilterKind::Peaking),
                freq_hz: freq_buf[i],
                gain_db: gain_buf[i],
                q: q_buf[i],
                enabled: (enabled_mask & (1 << i)) != 0,
            };
        }
        s.player
            .configure_peq(enabled == JNI_TRUE, preamp, &bands[..count]);
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeConfigureCrossfeed(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    preset_id: jint,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            let preset = CrossfeedPreset::from_i32(preset_id).unwrap_or(CrossfeedPreset::Off);
            s.player.configure_crossfeed(preset);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetResamplerPhase(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    phase_id: jint,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            let phase = ResamplerPhase::from_i32(phase_id).unwrap_or(ResamplerPhase::LinearPhase);
            s.player.set_resampler_phase(phase);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativePeak(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jfloat {
    jni_guard(0.0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| s.player.active().peak())
            .unwrap_or(0.0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeFailed(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(
            unsafe { session_from_handle(handle) }
                .is_some_and(|s| s.player.active().stream_failed()),
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeRunning(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(
            unsafe { session_from_handle(handle) }
                .is_some_and(|s| s.usb.is_running() || s.output.is_running()),
        )
    })
}

// ============================================================================
// Android AAudio Output
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeStartOutput(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    exclusive: jboolean,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let cfg = AudioOutputConfig {
            sample_rate: s.player.active().output_sample_rate(),
            channels: s.player.active().output_channels(),
            exclusive_mode: exclusive == JNI_TRUE,
            preferred_device_name: String::new(),
        };
        to_jbool(s.output.start(cfg).is_ok())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeEnsureOutputStarted(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    exclusive: jboolean,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let cfg = AudioOutputConfig {
            sample_rate: s.player.active().output_sample_rate(),
            channels: s.player.active().output_channels(),
            exclusive_mode: exclusive == JNI_TRUE,
            preferred_device_name: String::new(),
        };
        to_jbool(s.output.ensure_started(cfg).is_ok())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeStopOutput(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.output.stop();
        }
    });
}

// ============================================================================
// Track Loading & Gapless Queue
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeLoadTrack(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    path: JString,
    rate: jint,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let Some(path_str) = jstring_to_string(&mut env, &path) else {
            return JNI_FALSE;
        };
        if rate > 0 {
            s.player.active().set_output_sample_rate(rate as u32);
        }
        to_jbool(
            s.player
                .active()
                .load_track(Path::new(&path_str), rate == 0)
                .is_ok(),
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativePrepareNext(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    path: JString,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let Some(path_str) = jstring_to_string(&mut env, &path) else {
            return JNI_FALSE;
        };
        to_jbool(s.player.prepare(Path::new(&path_str)))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeDiscardStandby(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.discard_standby();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeArmNext(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(unsafe { session_from_handle(handle) }.is_some_and(|s| s.player.arm()))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeTakeTransition(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    cancel: jboolean,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(
            unsafe { session_from_handle(handle) }
                .is_some_and(|s| s.player.take_transition(cancel == JNI_TRUE)),
        )
    })
}

// ============================================================================
// Waveform & Stem Separation / HTDemucs AI Staging
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeExtractWaveform(
    mut env: JNIEnv,
    _this: JObject,
    path: JString,
    bar_count: jint,
) -> jfloatArray {
    jni_guard(std::ptr::null_mut(), || {
        let Some(path_str) = jstring_to_string(&mut env, &path) else {
            return env
                .new_float_array(0)
                .map(|a| a.into_raw())
                .unwrap_or(std::ptr::null_mut());
        };
        if bar_count <= 0 {
            return env
                .new_float_array(0)
                .map(|a| a.into_raw())
                .unwrap_or(std::ptr::null_mut());
        }
        let Ok(peaks) =
            AudioDecoder::extract_waveform_peaks(Path::new(&path_str), bar_count as usize)
        else {
            return env
                .new_float_array(0)
                .map(|a| a.into_raw())
                .unwrap_or(std::ptr::null_mut());
        };
        if peaks.is_empty() {
            return env
                .new_float_array(0)
                .map(|a| a.into_raw())
                .unwrap_or(std::ptr::null_mut());
        }
        match env.new_float_array(peaks.len() as i32) {
            Ok(arr) => {
                if env.set_float_array_region(&arr, 0, &peaks).is_ok() {
                    arr.into_raw()
                } else {
                    std::ptr::null_mut()
                }
            }
            Err(_) => std::ptr::null_mut(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSeparateLoadedTrack(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    quality_tier: jint,
    cache_dir: JString,
    track_key: JString,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let cache_str = jstring_to_string(&mut env, &cache_dir).unwrap_or_default();
        let key_str = jstring_to_string(&mut env, &track_key).unwrap_or_default();
        let tier = StemQualityTier::from_i32(quality_tier);

        s.separation_progress_bits
            .store(0.01_f32.to_bits(), Ordering::Release);
        let progress_cb = |p: f32, _stage: &str| {
            s.separation_progress_bits
                .store(p.to_bits(), Ordering::Release);
        };
        let res = s.player.active().separate_loaded_track(
            tier,
            Path::new(&cache_str),
            &key_str,
            Some(&progress_cb),
        );
        if res.is_ok() {
            s.separation_progress_bits
                .store(1.0_f32.to_bits(), Ordering::Release);
        }
        to_jbool(res.is_ok())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativePrepareAiMix(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    path: JString,
) -> jlong {
    jni_guard(0, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return 0;
        };
        let Some(path_str) = jstring_to_string(&mut env, &path) else {
            return 0;
        };
        s.player
            .active()
            .prepare_ai_mix_44100(Path::new(&path_str))
            .map(|n| n as jlong)
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeReadAiChunkPlanar(
    env: JNIEnv,
    _this: JObject,
    handle: jlong,
    start_frame: jlong,
    chunk_frames: jint,
    out_planar: JFloatArray,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        if out_planar.is_null() || start_frame < 0 || chunk_frames <= 0 {
            return JNI_FALSE;
        }
        let arr_len = env.get_array_length(&out_planar).unwrap_or(0);
        if chunk_frames > arr_len / 2 {
            return JNI_FALSE;
        }
        let chunk = chunk_frames as usize;
        let mut buf = vec![0.0_f32; chunk * 2];
        let ok = s
            .player
            .active()
            .read_ai_chunk_planar(start_frame as usize, chunk, &mut buf);
        if ok && env.set_float_array_region(&out_planar, 0, &buf).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeAccumulateAiChunkPlanar(
    env: JNIEnv,
    _this: JObject,
    handle: jlong,
    start_frame: jlong,
    chunk_frames: jint,
    overlap_frames: jint,
    stems_planar: JFloatArray,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        if stems_planar.is_null() || start_frame < 0 || chunk_frames <= 0 || overlap_frames < 0 {
            return JNI_FALSE;
        }
        let arr_len = env.get_array_length(&stems_planar).unwrap_or(0);
        if chunk_frames > arr_len / 8 || overlap_frames > chunk_frames {
            return JNI_FALSE;
        }
        let chunk = chunk_frames as usize;
        let mut buf = vec![0.0_f32; chunk * 8];
        if env.get_float_array_region(&stems_planar, 0, &mut buf).is_err() {
            return JNI_FALSE;
        }
        to_jbool(s.player.active().accumulate_ai_chunk_planar(
            start_frame as usize,
            chunk,
            overlap_frames as usize,
            &buf,
        ))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeFinalizeAiStems(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    cache_dir: JString,
    track_key: JString,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let cache_str = jstring_to_string(&mut env, &cache_dir).unwrap_or_default();
        let key_str = jstring_to_string(&mut env, &track_key).unwrap_or_default();
        to_jbool(
            s.player
                .active()
                .finalize_ai_stems(Path::new(&cache_str), &key_str)
                .is_ok(),
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeLoadCachedAiStems(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    cache_dir: JString,
    track_key: JString,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let cache_str = jstring_to_string(&mut env, &cache_dir).unwrap_or_default();
        let key_str = jstring_to_string(&mut env, &track_key).unwrap_or_default();
        to_jbool(
            s.player
                .active()
                .load_cached_ai_stems(Path::new(&cache_str), &key_str)
                .is_ok(),
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeReleaseAiStaging(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.active().release_ai_staging_buffers();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetSeparationProgress(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jfloat {
    jni_guard(0.0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| f32::from_bits(s.separation_progress_bits.load(Ordering::Acquire)))
            .unwrap_or(0.0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeLoadDemoStems(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return JNI_FALSE;
        };
        let sr = s.player.active().output_sample_rate();
        let vocals = build_demo_stem(sr, 8.0, 523.25, 0.22, false);
        let drums = build_demo_stem(sr, 8.0, 110.00, 0.30, true);
        let bass = build_demo_stem(sr, 8.0, 65.41, 0.28, false);
        let other = build_demo_stem(sr, 8.0, 329.63, 0.18, false);
        let bypass = vocals.clone();
        let pack = StemPack {
            format: AudioFormat {
                sample_rate: sr,
                channels: 2,
                bits_per_sample: 32,
            },
            stems: [vocals, drums, bass, other],
            ready: true,
        };
        if s.player.active().load_buffer(bypass).is_err() {
            return JNI_FALSE;
        }
        to_jbool(s.player.active().load_stem_pack(pack).is_ok())
    })
}

// ============================================================================
// Transport, Speed, Stem Mixer & Status Queries
// ============================================================================

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativePlay(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.active().play();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativePause(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.pause();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeStop(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.stop();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSeekFrame(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    frame: jlong,
) {
    jni_guard((), || {
        if frame >= 0
            && let Some(s) = unsafe { session_from_handle(handle) }
        {
            s.player.seek_frame(frame as usize);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetPlaybackSpeed(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    speed: jfloat,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.set_playback_speed(speed);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetPreservePitch(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    preserve: jboolean,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.set_preserve_pitch(preserve == JNI_TRUE);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetStemModeActive(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    enabled: jboolean,
) {
    jni_guard((), || {
        if let Some(s) = unsafe { session_from_handle(handle) } {
            s.player.active().set_stem_mode_active(enabled == JNI_TRUE);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetCursorFrame(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jlong {
    jni_guard(0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| s.player.active().cursor_frame() as jlong)
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetTotalFrames(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jlong {
    jni_guard(0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| s.player.active().total_frames() as jlong)
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetSourceSampleRate(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    jni_guard(0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| s.player.active().source_sample_rate() as jint)
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetSourceBitsPerSample(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    jni_guard(0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| s.player.active().source_bits_per_sample() as jint)
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetSourceBitrateKbps(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    jni_guard(0, || {
        unsafe { session_from_handle(handle) }
            .map(|s| s.player.active().source_bitrate_kbps() as jint)
            .unwrap_or(0)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetOutputSampleRate(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    jni_guard(0, || {
        let Some(s) = (unsafe { session_from_handle(handle) }) else {
            return 0;
        };
        let active = s.output.active_sample_rate();
        if active > 0 {
            active as jint
        } else {
            s.player.active().output_sample_rate() as jint
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeIsPlaying(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(unsafe { session_from_handle(handle) }.is_some_and(|s| {
            s.player.active().state() == PlaybackState::Playing || s.usb.is_draining()
        }))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeIsStemModeActive(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(
            unsafe { session_from_handle(handle) }
                .is_some_and(|s| s.player.active().is_stem_mode_active()),
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeHasHqResampler(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        to_jbool(
            unsafe { session_from_handle(handle) }
                .is_some_and(|s| s.player.active().resampler().has_hq_backend()),
        )
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeHasNeonSimd(
    _env: JNIEnv,
    _this: JObject,
) -> jboolean {
    to_jbool(cfg!(any(target_arch = "aarch64", target_feature = "neon")))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeGetOutputDeviceName(
    env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let name = unsafe { session_from_handle(handle) }
            .map(|s| s.output.active_device_name())
            .unwrap_or("AAudio");
        env.new_string(name)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetStemGain(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    stem_index: jint,
    gain: jfloat,
) {
    jni_guard((), || {
        if stem_index >= 0
            && let (Some(s), Some(id)) = (
                unsafe { session_from_handle(handle) },
                StemId::from_index(stem_index as usize),
            )
        {
            s.player.active().stem_mixer().set_gain(id, gain);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetStemMuted(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    stem_index: jint,
    muted: jboolean,
) {
    jni_guard((), || {
        if stem_index >= 0
            && let (Some(s), Some(id)) = (
                unsafe { session_from_handle(handle) },
                StemId::from_index(stem_index as usize),
            )
        {
            s.player
                .active()
                .stem_mixer()
                .set_muted(id, muted == JNI_TRUE);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeSetStemSolo(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    stem_index: jint,
    solo: jboolean,
) {
    jni_guard((), || {
        if stem_index >= 0
            && let (Some(s), Some(id)) = (
                unsafe { session_from_handle(handle) },
                StemId::from_index(stem_index as usize),
            )
        {
            s.player
                .active()
                .stem_mixer()
                .set_solo(id, solo == JNI_TRUE);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_overdose_player_audio_OverdoseNative_nativeApplyStemPreset(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
    preset_id: jint,
) {
    jni_guard((), || {
        if let (Some(s), Some(preset)) = (
            unsafe { session_from_handle(handle) },
            StemPreset::from_id(preset_id),
        ) {
            s.player.active().stem_mixer().apply_preset(preset);
        }
    });
}
