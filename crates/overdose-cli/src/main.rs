use overdose_core::{
    AudioBuffer, AudioEngine, AudioFormat, AudioOutputConfig, DesktopAudioOutput, PlaybackState,
    StemId, StemPack, StemPreset,
};
use std::env;
use std::f64::consts::TAU;
use std::io::{self, Write};
use std::path::PathBuf;
use std::sync::Arc;
use std::thread;
use std::time::Duration;

fn generate_tone(sample_rate: u32, seconds: f64, freq_hz: f64, amplitude: f32) -> AudioBuffer {
    let frames = (sample_rate as f64 * seconds) as usize;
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

fn compute_rms(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum_sq: f64 = samples.iter().map(|&s| (s as f64) * (s as f64)).sum();
    (sum_sq / samples.len() as f64).sqrt() as f32
}

fn print_usage() {
    println!("Usage:");
    println!("  overdose_cli --devices");
    println!("  overdose_cli <file.(flac|mp3|wav|ogg|m4a|aac|alac|aiff)> [--device <name>] [--rate <Hz>] [--exclusive]");
    println!("  overdose_cli   (runs synthetic 4-stem + Rubato HQ verification demo)");
}

#[cfg(unix)]
struct RawTermGuard {
    orig: Option<libc::termios>,
}

#[cfg(unix)]
impl RawTermGuard {
    fn enter() -> Self {
        unsafe {
            if libc::isatty(libc::STDIN_FILENO) == 0 {
                return Self { orig: None };
            }
            let mut term: libc::termios = std::mem::zeroed();
            if libc::tcgetattr(libc::STDIN_FILENO, &mut term) != 0 {
                return Self { orig: None };
            }
            let orig = term;
            term.c_lflag &= !(libc::ICANON | libc::ECHO);
            term.c_cc[libc::VMIN] = 0;
            term.c_cc[libc::VTIME] = 0;
            if libc::tcsetattr(libc::STDIN_FILENO, libc::TCSANOW, &term) != 0 {
                return Self { orig: None };
            }
            Self { orig: Some(orig) }
        }
    }

    fn poll_key(&self) -> Option<u8> {
        self.orig.as_ref()?;
        let mut ch = 0u8;
        let n = unsafe { libc::read(libc::STDIN_FILENO, (&mut ch as *mut u8).cast(), 1) };
        if n == 1 {
            Some(ch)
        } else {
            None
        }
    }
}

#[cfg(unix)]
impl Drop for RawTermGuard {
    fn drop(&mut self) {
        if let Some(ref orig) = self.orig {
            unsafe {
                libc::tcsetattr(libc::STDIN_FILENO, libc::TCSANOW, orig);
            }
        }
    }
}

#[cfg(not(unix))]
struct RawTermGuard;

#[cfg(not(unix))]
impl RawTermGuard {
    fn enter() -> Self {
        Self
    }
    fn poll_key(&self) -> Option<u8> {
        None
    }
}

fn main() {
    println!("=== Overdose Rust Audio Engine CLI (v{}) ===", env!("CARGO_PKG_VERSION"));

    let args: Vec<String> = env::args().skip(1).collect();
    let mut track_path: Option<PathBuf> = None;
    let mut preferred_device = String::new();
    let mut target_rate: u32 = 48_000;
    let mut exclusive = false;
    let mut list_devices_only = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--devices" => list_devices_only = true,
            "--exclusive" => exclusive = true,
            "--device" if i + 1 < args.len() => {
                i += 1;
                preferred_device = args[i].clone();
            }
            "--rate" if i + 1 < args.len() => {
                i += 1;
                match args[i].parse::<u32>() {
                    Ok(r) if (8000..=384_000).contains(&r) => target_rate = r,
                    _ => {
                        eprintln!("[ERROR] Invalid sample rate: {}", args[i]);
                        std::process::exit(1);
                    }
                }
            }
            "--help" | "-h" => {
                print_usage();
                return;
            }
            other if track_path.is_none() => {
                track_path = Some(PathBuf::from(other));
            }
            other => {
                eprintln!("[WARN] Ignoring unrecognized argument: {other}");
            }
        }
        i += 1;
    }

    if list_devices_only {
        let devices = DesktopAudioOutput::list_playback_devices();
        println!("Available playback devices ({}):", devices.len());
        for (idx, d) in devices.iter().enumerate() {
            println!(
                "  [{idx}] {}{}",
                d.name,
                if d.is_default { " (default)" } else { "" }
            );
        }
        return;
    }

    let engine = Arc::new(AudioEngine::new(target_rate));
    println!(
        "Resampler: {} | Target rate: {} Hz",
        if engine.resampler().has_hq_backend() {
            "Rubato VHQ (f64 FFT/Sinc)"
        } else {
            "Built-in Cubic"
        },
        target_rate
    );

    if let Some(path) = track_path {
        if let Err(err) = engine.load_track(&path, false) {
            eprintln!("[ERROR] {err}");
            std::process::exit(1);
        }

        let total_sec = engine.total_frames() as f64 / engine.output_sample_rate() as f64;
        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("<track>");
        println!(
            "Loaded: {file_name} | Source: {} Hz -> Output: {} Hz | Channels: {} | Duration: {total_sec:.1}s",
            engine.source_sample_rate(),
            engine.output_sample_rate(),
            engine.output_channels(),
        );

        let mut output = DesktopAudioOutput::new();
        let out_cfg = AudioOutputConfig {
            sample_rate: engine.output_sample_rate(),
            channels: engine.output_channels(),
            exclusive_mode: exclusive,
            preferred_device_name: preferred_device,
        };

        if let Err(err) = output.start(Arc::clone(&engine), &out_cfg) {
            eprintln!("[ERROR] {err}");
            std::process::exit(1);
        }

        // If device opened at a different sample rate than requested, sync engine rate and reload.
        if output.active_sample_rate() != 0 && output.active_sample_rate() != engine.output_sample_rate() {
            engine.set_output_sample_rate(output.active_sample_rate());
            if let Err(err) = engine.load_track(&path, false) {
                eprintln!("[ERROR] Failed to adapt track to device rate: {err}");
                output.stop();
                std::process::exit(1);
            }
        }

        println!(
            "Output device: {} ({}, {} Hz)",
            output.active_device_name(),
            if exclusive { "Exclusive" } else { "Shared" },
            output.active_sample_rate()
        );
        println!("Controls: [Space] Pause/Resume | [r] Restart | [q] Quit");

        let term = RawTermGuard::enter();
        engine.play();

        while engine.state() != PlaybackState::Stopped {
            if let Some(key) = term.poll_key() {
                match key {
                    b'q' | b'Q' | 3 => {
                        engine.stop();
                        break;
                    }
                    b' ' => {
                        if engine.state() == PlaybackState::Playing {
                            engine.pause();
                            print!("\r[PAUSED]   ");
                        } else {
                            engine.play();
                            print!("\r[PLAYING]  ");
                        }
                        let _ = io::stdout().flush();
                    }
                    b'r' | b'R' => {
                        engine.seek_frame(0);
                        engine.play();
                        print!("\r[RESTART]  ");
                        let _ = io::stdout().flush();
                    }
                    _ => {}
                }
            }
            thread::sleep(Duration::from_millis(50));
        }

        drop(term);
        output.stop();
        println!("\nPlayback finished.");
        return;
    }

    // Synthetic 4-stem + resampler demo when run with no arguments
    println!("No audio file passed -> running 44.1kHz->48kHz Rubato HQ + 4-stem mixer demo...");

    let pack = StemPack {
        format: AudioFormat {
            sample_rate: 44_100,
            channels: 2,
            bits_per_sample: 32,
        },
        stems: [
            generate_tone(44_100, 0.25, 880.0, 0.30),
            generate_tone(44_100, 0.25, 180.0, 0.25),
            generate_tone(44_100, 0.25, 65.0, 0.35),
            generate_tone(44_100, 0.25, 440.0, 0.20),
        ],
        ready: true,
    };

    if let Err(err) = engine.load_stem_pack(pack) {
        eprintln!("[ERROR] {err}");
        std::process::exit(1);
    }

    let mut block = vec![0.0_f32; 512 * engine.output_channels() as usize];
    let presets = [
        ("Original", StemPreset::Original),
        ("Instrumental", StemPreset::Instrumental),
        ("Acapella", StemPreset::Acapella),
        ("RhythmSection", StemPreset::RhythmSection),
    ];

    for (name, preset) in presets {
        engine.stem_mixer().apply_preset(preset);
        engine.seek_frame(0);
        engine.play();
        let rendered = engine.render(&mut block, 512, 0);
        println!(
            "  Preset [{name}] -> rendered={rendered} frames, RMS={:.6}",
            compute_rms(&block)
        );
    }

    let devices = DesktopAudioOutput::list_playback_devices();
    println!("Detected playback devices: {}", devices.len());
    for d in devices {
        println!(
            "  - {}{}",
            d.name,
            if d.is_default { " [DEFAULT]" } else { "" }
        );
    }

    let _ = StemId::Vocals;
}
