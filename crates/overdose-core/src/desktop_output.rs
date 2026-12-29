use crate::engine::AudioEngine;
use crate::types::{AudioOutputConfig, AudioOutputDeviceInfo, Error, Result};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{BufferSize, Sample, SampleFormat, Stream, StreamConfig, I24};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::Arc;

fn contains_case_insensitive(haystack: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return true;
    }
    haystack.to_lowercase().contains(&needle.to_lowercase())
}

fn device_name(device: &cpal::Device) -> String {
    device
        .description()
        .map(|d| d.name().to_owned())
        .unwrap_or_else(|_| device.to_string())
}

pub struct DesktopAudioOutput {
    stream: Option<Stream>,
    running: Arc<AtomicBool>,
    active_sample_rate: AtomicU32,
    active_device_name: String,
    active_exclusive: bool,
}

impl Default for DesktopAudioOutput {
    fn default() -> Self {
        Self::new()
    }
}

impl Drop for DesktopAudioOutput {
    fn drop(&mut self) {
        self.stop();
    }
}

impl DesktopAudioOutput {
    pub fn new() -> Self {
        Self {
            stream: None,
            running: Arc::new(AtomicBool::new(false)),
            active_sample_rate: AtomicU32::new(0),
            active_device_name: String::new(),
            active_exclusive: false,
        }
    }

    pub fn list_playback_devices() -> Vec<AudioOutputDeviceInfo> {
        let host = cpal::default_host();
        let default_id = host.default_output_device().and_then(|d| d.id().ok());
        let mut out = Vec::new();
        if let Ok(devices) = host.output_devices() {
            for dev in devices {
                let is_default = default_id.is_some() && dev.id().ok() == default_id;
                out.push(AudioOutputDeviceInfo {
                    name: device_name(&dev),
                    is_default,
                });
            }
        }
        out
    }

    pub fn start(&mut self, engine: Arc<AudioEngine>, config: &AudioOutputConfig) -> Result<()> {
        self.stop();

        let host = cpal::default_host();
        let device = if !config.preferred_device_name.is_empty() {
            let devices = host
                .output_devices()
                .map_err(|e| Error::new(format!("Failed to enumerate playback devices: {e}")))?;
            let mut found = None;
            for dev in devices {
                if contains_case_insensitive(&device_name(&dev), &config.preferred_device_name) {
                    found = Some(dev);
                    break;
                }
            }
            found.ok_or_else(|| {
                Error::new(format!(
                    "No playback device matching '{}' was found",
                    config.preferred_device_name
                ))
            })?
        } else {
            host.default_output_device()
                .ok_or_else(|| Error::new("No default audio playback device found"))?
        };

        let chosen_name = device_name(&device);

        // Pick best matching supported output format (prefer F32 at requested rate & channels).
        let (stream_config, sample_format) = select_output_config(&device, config)?;
        let actual_channels = stream_config.channels as usize;
        let actual_rate = stream_config.sample_rate;

        let running_flag = Arc::clone(&self.running);
        let err_flag = Arc::clone(&self.running);
        let err_fn = move |err| {
            eprintln!("[Overdose Audio Output Error] {err}");
            err_flag.store(false, Ordering::Release);
        };

        let stream = match sample_format {
            SampleFormat::F32 => {
                let eng = Arc::clone(&engine);
                device.build_output_stream(
                    stream_config,
                    move |data: &mut [f32], _| {
                        let frames = data.len() / actual_channels;
                        eng.render(data, frames, actual_channels);
                    },
                    err_fn,
                    None,
                )
            }
            SampleFormat::I16 => {
                let eng = Arc::clone(&engine);
                let mut scratch = Vec::<f32>::new();
                device.build_output_stream(
                    stream_config,
                    move |data: &mut [i16], _| {
                        let frames = data.len() / actual_channels;
                        scratch.resize(data.len(), 0.0);
                        eng.render(&mut scratch, frames, actual_channels);
                        for (dst, &src) in data.iter_mut().zip(scratch.iter()) {
                            *dst = i16::from_sample(src.clamp(-1.0, 1.0));
                        }
                    },
                    err_fn,
                    None,
                )
            }
            SampleFormat::U16 => {
                let eng = Arc::clone(&engine);
                let mut scratch = Vec::<f32>::new();
                device.build_output_stream(
                    stream_config,
                    move |data: &mut [u16], _| {
                        let frames = data.len() / actual_channels;
                        scratch.resize(data.len(), 0.0);
                        eng.render(&mut scratch, frames, actual_channels);
                        for (dst, &src) in data.iter_mut().zip(scratch.iter()) {
                            *dst = u16::from_sample(src.clamp(-1.0, 1.0));
                        }
                    },
                    err_fn,
                    None,
                )
            }
            SampleFormat::I24 => {
                let eng = Arc::clone(&engine);
                let mut scratch = Vec::<f32>::new();
                device.build_output_stream(
                    stream_config,
                    move |data: &mut [I24], _| {
                        let frames = data.len() / actual_channels;
                        scratch.resize(data.len(), 0.0);
                        eng.render(&mut scratch, frames, actual_channels);
                        for (dst, &src) in data.iter_mut().zip(scratch.iter()) {
                            *dst = I24::from_sample(src.clamp(-1.0, 1.0));
                        }
                    },
                    err_fn,
                    None,
                )
            }
            SampleFormat::I32 => {
                let eng = Arc::clone(&engine);
                let mut scratch = Vec::<f32>::new();
                device.build_output_stream(
                    stream_config,
                    move |data: &mut [i32], _| {
                        let frames = data.len() / actual_channels;
                        scratch.resize(data.len(), 0.0);
                        eng.render(&mut scratch, frames, actual_channels);
                        for (dst, &src) in data.iter_mut().zip(scratch.iter()) {
                            *dst = i32::from_sample(src.clamp(-1.0, 1.0));
                        }
                    },
                    err_fn,
                    None,
                )
            }
            other => {
                return Err(Error::new(format!(
                    "Unsupported playback sample format {other:?} on device '{chosen_name}'"
                )));
            }
        }
        .map_err(|e| {
            Error::new(format!(
                "Failed to open playback device '{chosen_name}': {e}"
            ))
        })?;

        stream.play().map_err(|e| {
            Error::new(format!(
                "Failed to start playback device '{chosen_name}': {e}"
            ))
        })?;

        self.stream = Some(stream);
        self.active_sample_rate.store(actual_rate, Ordering::Release);
        self.active_device_name = chosen_name;
        self.active_exclusive = config.exclusive_mode;
        running_flag.store(true, Ordering::Release);
        Ok(())
    }

    pub fn stop(&mut self) {
        self.running.store(false, Ordering::Release);
        self.stream = None;
        self.active_sample_rate.store(0, Ordering::Release);
        self.active_device_name.clear();
        self.active_exclusive = false;
    }

    #[inline]
    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::Acquire)
    }

    #[inline]
    pub fn active_sample_rate(&self) -> u32 {
        self.active_sample_rate.load(Ordering::Acquire)
    }

    #[inline]
    pub fn active_device_name(&self) -> &str {
        &self.active_device_name
    }

    #[inline]
    pub fn is_exclusive(&self) -> bool {
        self.active_exclusive
    }
}

fn format_priority(fmt: SampleFormat) -> u8 {
    match fmt {
        SampleFormat::F32 => 5,
        SampleFormat::I32 => 4,
        SampleFormat::I24 => 3,
        SampleFormat::I16 => 2,
        SampleFormat::U16 => 1,
        _ => 0,
    }
}

fn select_output_config(
    device: &cpal::Device,
    requested: &AudioOutputConfig,
) -> Result<(StreamConfig, SampleFormat)> {
    let mut best: Option<(u8, StreamConfig, SampleFormat)> = None;

    if let Ok(ranges) = device.supported_output_configs() {
        for range in ranges {
            let prio = format_priority(range.sample_format());
            if prio == 0 {
                continue;
            }
            if range.channels() != requested.channels {
                continue;
            }
            if requested.sample_rate >= range.min_sample_rate()
                && requested.sample_rate <= range.max_sample_rate()
            {
                let cfg = StreamConfig {
                    channels: requested.channels,
                    sample_rate: requested.sample_rate,
                    buffer_size: BufferSize::Default,
                };
                if best.as_ref().is_none_or(|b| prio > b.0) {
                    best = Some((prio, cfg, range.sample_format()));
                }
            }
        }
    }

    if let Some((_, cfg, fmt)) = best {
        return Ok((cfg, fmt));
    }

    let default_cfg = device
        .default_output_config()
        .map_err(|e| Error::new(format!("Failed to query default output config: {e}")))?;
    let fmt = default_cfg.sample_format();
    Ok((default_cfg.into(), fmt))
}
