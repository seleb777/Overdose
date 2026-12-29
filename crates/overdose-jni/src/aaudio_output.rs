use overdose_core::{AudioOutputConfig, Error, GaplessPlayer, Result};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};

#[cfg(target_os = "android")]
mod sys {
    use std::ffi::{c_char, c_void};

    #[repr(C)]
    pub struct AAudioStreamBuilder {
        _private: [u8; 0],
    }

    #[repr(C)]
    pub struct AAudioStream {
        _private: [u8; 0],
    }

    pub type AaudioResult = i32;
    pub type AaudioDirection = i32;
    pub type AaudioFormat = i32;
    pub type AaudioSharingMode = i32;
    pub type AaudioPerformanceMode = i32;
    pub type AaudioStreamState = i32;
    pub type AaudioDataCallbackResult = i32;

    pub const AAUDIO_OK: AaudioResult = 0;

    pub const AAUDIO_DIRECTION_OUTPUT: AaudioDirection = 0;
    pub const AAUDIO_FORMAT_PCM_FLOAT: AaudioFormat = 2;

    pub const AAUDIO_SHARING_MODE_EXCLUSIVE: AaudioSharingMode = 0;
    pub const AAUDIO_SHARING_MODE_SHARED: AaudioSharingMode = 1;

    pub const AAUDIO_PERFORMANCE_MODE_LOW_LATENCY: AaudioPerformanceMode = 12;

    pub const AAUDIO_STREAM_STATE_UNKNOWN: AaudioStreamState = 1;
    pub const AAUDIO_STREAM_STATE_STARTING: AaudioStreamState = 3;
    pub const AAUDIO_STREAM_STATE_STARTED: AaudioStreamState = 4;

    pub const AAUDIO_CALLBACK_RESULT_CONTINUE: AaudioDataCallbackResult = 0;

    pub type DataCallback = extern "C" fn(
        stream: *mut AAudioStream,
        user_data: *mut c_void,
        audio_data: *mut c_void,
        num_frames: i32,
    ) -> AaudioDataCallbackResult;

    pub type ErrorCallback =
        extern "C" fn(stream: *mut AAudioStream, user_data: *mut c_void, error: AaudioResult);

    #[link(name = "aaudio")]
    unsafe extern "C" {
        pub fn AAudio_convertResultToText(return_code: AaudioResult) -> *const c_char;
        pub fn AAudio_createStreamBuilder(builder: *mut *mut AAudioStreamBuilder) -> AaudioResult;
        pub fn AAudioStreamBuilder_delete(builder: *mut AAudioStreamBuilder) -> AaudioResult;
        pub fn AAudioStreamBuilder_setDirection(
            builder: *mut AAudioStreamBuilder,
            direction: AaudioDirection,
        );
        pub fn AAudioStreamBuilder_setPerformanceMode(
            builder: *mut AAudioStreamBuilder,
            mode: AaudioPerformanceMode,
        );
        pub fn AAudioStreamBuilder_setSharingMode(
            builder: *mut AAudioStreamBuilder,
            sharing_mode: AaudioSharingMode,
        );
        pub fn AAudioStreamBuilder_setFormat(
            builder: *mut AAudioStreamBuilder,
            format: AaudioFormat,
        );
        pub fn AAudioStreamBuilder_setChannelCount(
            builder: *mut AAudioStreamBuilder,
            channel_count: i32,
        );
        pub fn AAudioStreamBuilder_setSampleRate(
            builder: *mut AAudioStreamBuilder,
            sample_rate: i32,
        );
        pub fn AAudioStreamBuilder_setDataCallback(
            builder: *mut AAudioStreamBuilder,
            callback: Option<DataCallback>,
            user_data: *mut c_void,
        );
        pub fn AAudioStreamBuilder_setErrorCallback(
            builder: *mut AAudioStreamBuilder,
            callback: Option<ErrorCallback>,
            user_data: *mut c_void,
        );
        pub fn AAudioStreamBuilder_openStream(
            builder: *mut AAudioStreamBuilder,
            stream: *mut *mut AAudioStream,
        ) -> AaudioResult;

        pub fn AAudioStream_requestStart(stream: *mut AAudioStream) -> AaudioResult;
        pub fn AAudioStream_requestStop(stream: *mut AAudioStream) -> AaudioResult;
        pub fn AAudioStream_close(stream: *mut AAudioStream) -> AaudioResult;
        pub fn AAudioStream_getState(stream: *mut AAudioStream) -> AaudioStreamState;
        pub fn AAudioStream_waitForStateChange(
            stream: *mut AAudioStream,
            input_state: AaudioStreamState,
            next_state: *mut AaudioStreamState,
            timeout_nanoseconds: i64,
        ) -> AaudioResult;
        pub fn AAudioStream_getSampleRate(stream: *mut AAudioStream) -> i32;
        pub fn AAudioStream_getChannelCount(stream: *mut AAudioStream) -> i32;
        pub fn AAudioStream_getSharingMode(stream: *mut AAudioStream) -> AaudioSharingMode;
    }

    pub fn result_text(res: AaudioResult) -> String {
        unsafe {
            let ptr = AAudio_convertResultToText(res);
            if ptr.is_null() {
                format!("AAudio error {res}")
            } else {
                std::ffi::CStr::from_ptr(ptr).to_string_lossy().into_owned()
            }
        }
    }
}

#[cfg(target_os = "android")]
mod android_impl {
    use super::sys::*;
    use super::*;
    use std::ffi::c_void;

    struct ActiveStream {
        stream: *mut AAudioStream,
        ctx: *mut Arc<AaudioShared>,
        exclusive: bool,
    }

    // Safety: AAudioStream handles are thread-safe to stop/close from any thread when serialized by `stream_mutex`.
    unsafe impl Send for ActiveStream {}

    struct StreamSlot {
        active: Option<ActiveStream>,
        last_config: AudioOutputConfig,
    }

    struct AaudioShared {
        player: Arc<GaplessPlayer>,
        slot: Mutex<StreamSlot>,
        running: AtomicBool,
        active_sample_rate: AtomicU32,
    }

    extern "C" fn on_audio_ready(
        stream: *mut AAudioStream,
        user_data: *mut c_void,
        audio_data: *mut c_void,
        num_frames: i32,
    ) -> AaudioDataCallbackResult {
        if user_data.is_null() || audio_data.is_null() || num_frames <= 0 {
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
            let shared = &*(user_data as *const Arc<AaudioShared>);
            let channels = AAudioStream_getChannelCount(stream).max(1) as usize;
            let frames = num_frames as usize;
            let out = std::slice::from_raw_parts_mut(audio_data as *mut f32, frames * channels);
            shared.player.render(out, frames, channels);
        }));
        AAUDIO_CALLBACK_RESULT_CONTINUE
    }

    extern "C" fn on_stream_error(
        stream: *mut AAudioStream,
        user_data: *mut c_void,
        _error: AaudioResult,
    ) {
        if user_data.is_null() {
            return;
        }
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
            let shared = Arc::clone(&*(user_data as *const Arc<AaudioShared>));
            // Never auto-resume through a speaker after a headset disconnect.
            shared.running.store(false, Ordering::Release);
            shared.active_sample_rate.store(0, Ordering::Release);
            shared.player.pause();

            let stream_addr = stream as usize;
            // AAudio forbids closing the stream inside the error callback itself.
            let _ = std::thread::Builder::new()
                .name("overdose-aaudio-close".to_owned())
                .spawn(move || {
                    let taken = {
                        let mut guard = shared.slot.lock().unwrap();
                        if guard
                            .active
                            .as_ref()
                            .is_some_and(|a| a.stream as usize == stream_addr)
                        {
                            guard.active.take()
                        } else {
                            None
                        }
                    };
                    if let Some(active) = taken {
                        close_active_stream(active);
                    }
                });
        }));
    }

    fn close_active_stream(active: ActiveStream) {
        unsafe {
            let _ = AAudioStream_requestStop(active.stream);
            let _ = AAudioStream_close(active.stream);
            // AAudioStream_close joins all callbacks, so reclaiming ctx here is safe.
            drop(Box::from_raw(active.ctx));
        }
    }

    /// Android real-time audio output powered directly by NDK AAudio (Float32, LowLatency / Exclusive).
    pub struct AaudioOutput {
        shared: Arc<AaudioShared>,
    }

    impl Drop for AaudioOutput {
        fn drop(&mut self) {
            self.stop();
        }
    }

    impl AaudioOutput {
        pub fn new(player: Arc<GaplessPlayer>) -> Self {
            Self {
                shared: Arc::new(AaudioShared {
                    player,
                    slot: Mutex::new(StreamSlot {
                        active: None,
                        last_config: AudioOutputConfig::default(),
                    }),
                    running: AtomicBool::new(false),
                    active_sample_rate: AtomicU32::new(0),
                }),
            }
        }

        fn open_stream(&self, config: AudioOutputConfig) -> Result<()> {
            let mut builder: *mut AAudioStreamBuilder = std::ptr::null_mut();
            let create_res = unsafe { AAudio_createStreamBuilder(&mut builder) };
            if create_res != AAUDIO_OK || builder.is_null() {
                return Err(Error::new(format!(
                    "AAudio_createStreamBuilder failed: {}",
                    result_text(create_res)
                )));
            }

            let ctx_ptr = Box::into_raw(Box::new(Arc::clone(&self.shared)));
            let mut stream: *mut AAudioStream = std::ptr::null_mut();

            let open_res = unsafe {
                AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
                AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
                AAudioStreamBuilder_setSharingMode(
                    builder,
                    if config.exclusive_mode {
                        AAUDIO_SHARING_MODE_EXCLUSIVE
                    } else {
                        AAUDIO_SHARING_MODE_SHARED
                    },
                );
                AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
                AAudioStreamBuilder_setChannelCount(builder, config.channels as i32);
                AAudioStreamBuilder_setSampleRate(builder, config.sample_rate as i32);
                AAudioStreamBuilder_setDataCallback(
                    builder,
                    Some(on_audio_ready),
                    ctx_ptr.cast::<c_void>(),
                );
                AAudioStreamBuilder_setErrorCallback(
                    builder,
                    Some(on_stream_error),
                    ctx_ptr.cast::<c_void>(),
                );

                let mut res = AAudioStreamBuilder_openStream(builder, &mut stream);
                if res != AAUDIO_OK && config.exclusive_mode {
                    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
                    res = AAudioStreamBuilder_openStream(builder, &mut stream);
                }
                let _ = AAudioStreamBuilder_delete(builder);
                res
            };

            if open_res != AAUDIO_OK || stream.is_null() {
                unsafe {
                    drop(Box::from_raw(ctx_ptr));
                }
                return Err(Error::new(format!(
                    "AAudio openStream failed: {}",
                    result_text(open_res)
                )));
            }

            let start_res = unsafe { AAudioStream_requestStart(stream) };
            if start_res != AAUDIO_OK {
                unsafe {
                    let _ = AAudioStream_close(stream);
                    drop(Box::from_raw(ctx_ptr));
                }
                return Err(Error::new(format!(
                    "AAudio requestStart failed: {}",
                    result_text(start_res)
                )));
            }

            let negotiated_rate = unsafe { AAudioStream_getSampleRate(stream).max(0) as u32 };
            let actual_exclusive =
                unsafe { AAudioStream_getSharingMode(stream) == AAUDIO_SHARING_MODE_EXCLUSIVE };

            let old = {
                let mut guard = self.shared.slot.lock().unwrap();
                guard.last_config = config;
                guard.active.replace(ActiveStream {
                    stream,
                    ctx: ctx_ptr,
                    exclusive: actual_exclusive,
                })
            };
            if let Some(prev) = old {
                close_active_stream(prev);
            }

            self.shared
                .active_sample_rate
                .store(negotiated_rate, Ordering::Release);
            if negotiated_rate >= 8000 {
                self.shared
                    .player
                    .active()
                    .set_output_sample_rate(negotiated_rate);
            }
            self.shared.running.store(true, Ordering::Release);
            Ok(())
        }

        pub fn start(&self, config: AudioOutputConfig) -> Result<()> {
            self.stop();
            self.open_stream(config)
        }

        /// Ensures the AAudio stream is open and started; reopens cleanly if suspended/disconnected.
        pub fn ensure_started(&self, config: AudioOutputConfig) -> Result<()> {
            let stale = {
                let mut guard = self.shared.slot.lock().unwrap();
                if let Some(ref active) = guard.active {
                    let mut st = unsafe { AAudioStream_getState(active.stream) };
                    let mut refreshed = st;
                    if unsafe {
                        AAudioStream_waitForStateChange(
                            active.stream,
                            AAUDIO_STREAM_STATE_UNKNOWN,
                            &mut refreshed,
                            0,
                        )
                    } == AAUDIO_OK
                    {
                        st = refreshed;
                    }
                    let mode_matches = guard.last_config.exclusive_mode == config.exclusive_mode;
                    let same_format = guard.last_config.sample_rate == config.sample_rate
                        && guard.last_config.channels == config.channels;
                    if mode_matches
                        && same_format
                        && (st == AAUDIO_STREAM_STATE_STARTED || st == AAUDIO_STREAM_STATE_STARTING)
                    {
                        self.shared.running.store(true, Ordering::Release);
                        return Ok(());
                    }
                    guard.active.take()
                } else {
                    None
                }
            };

            if let Some(prev) = stale {
                close_active_stream(prev);
            }
            self.shared.running.store(false, Ordering::Release);
            self.open_stream(config)
        }

        pub fn stop(&self) {
            self.shared.running.store(false, Ordering::Release);
            let taken = {
                let mut guard = self.shared.slot.lock().unwrap();
                guard.active.take()
            };
            if let Some(active) = taken {
                close_active_stream(active);
            }
            self.shared.active_sample_rate.store(0, Ordering::Release);
        }

        #[inline]
        pub fn is_running(&self) -> bool {
            self.shared.running.load(Ordering::Acquire)
        }

        #[inline]
        pub fn active_sample_rate(&self) -> u32 {
            self.shared.active_sample_rate.load(Ordering::Acquire)
        }

        pub fn active_device_name(&self) -> &'static str {
            let guard = self.shared.slot.lock().unwrap();
            match guard.active.as_ref() {
                None => "AAudio",
                Some(a) if a.exclusive => "AAudio Excl",
                Some(_) => "AAudio",
            }
        }
    }
}

#[cfg(not(target_os = "android"))]
mod stub_impl {
    use super::*;

    /// Non-Android stub so `overdose-jni` compiles and can be unit-tested on desktop hosts.
    pub struct AaudioOutput {
        _player: Arc<GaplessPlayer>,
        running: AtomicBool,
        active_sample_rate: AtomicU32,
        _lock: Mutex<()>,
    }

    impl AaudioOutput {
        pub fn new(player: Arc<GaplessPlayer>) -> Self {
            Self {
                _player: player,
                running: AtomicBool::new(false),
                active_sample_rate: AtomicU32::new(0),
                _lock: Mutex::new(()),
            }
        }

        pub fn start(&self, _config: AudioOutputConfig) -> Result<()> {
            Err(Error::new("AAudio is only available on Android"))
        }

        pub fn ensure_started(&self, _config: AudioOutputConfig) -> Result<()> {
            Err(Error::new("AAudio is only available on Android"))
        }

        pub fn stop(&self) {
            self.running.store(false, Ordering::Release);
            self.active_sample_rate.store(0, Ordering::Release);
        }

        pub fn is_running(&self) -> bool {
            self.running.load(Ordering::Acquire)
        }

        pub fn active_sample_rate(&self) -> u32 {
            self.active_sample_rate.load(Ordering::Acquire)
        }

        pub fn active_device_name(&self) -> &'static str {
            "AAudio"
        }
    }
}

#[cfg(target_os = "android")]
pub use android_impl::AaudioOutput;
#[cfg(not(target_os = "android"))]
pub use stub_impl::AaudioOutput;
