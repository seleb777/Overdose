use overdose_core::usb_pcm::{AsyncPacketClock, PacketClock, UsbPcmFormat};
use overdose_core::GaplessPlayer;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

const MAX_PACKETS: usize = 32; // Up to 4 ms at bInterval=1 (8000 microframes/s)
const DEPTH: usize = 6;
const FB_DEPTH: usize = 2;
const MAX_FRAMES: usize = 2048; // Comfortably covers 384 kHz + async drift across 4 ms URB
const MAX_FRAME_BYTES: usize = 8; // Stereo 32-bit PCM
const FB_TAG_BIT: usize = 0x1000;

/// Configuration for direct Linux `usbdevfs` isochronous UAC2 streaming.
#[derive(Debug, Clone, Copy)]
pub struct UsbStartConfig {
    pub fd: i32,
    pub endpoint: u8,
    pub max_packet: u32,
    pub interval: u8,
    pub pcm_format: UsbPcmFormat,
    /// Explicit feedback IN endpoint address (`0x81..=0x8F`) for Async UAC2, or `0` for Sync/Adaptive.
    pub fb_endpoint: u8,
    pub fb_max_packet: u32,
    pub fb_interval: u8,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod usbfs {
    use super::MAX_PACKETS;
    use std::ffi::c_void;
    use std::mem::size_of;

    pub const USBDEVFS_URB_TYPE_ISO: u8 = 0;
    pub const USBDEVFS_URB_ISO_ASAP: u32 = 0x02;

    #[repr(C)]
    #[derive(Clone, Copy, Default)]
    pub struct UsbdevfsIsoPacketDesc {
        pub length: u32,
        pub actual_length: u32,
        pub status: u32,
    }

    #[repr(C)]
    pub struct UsbdevfsUrb {
        pub urb_type: u8,
        pub endpoint: u8,
        pub status: i32,
        pub flags: u32,
        pub buffer: *mut c_void,
        pub buffer_length: i32,
        pub actual_length: i32,
        pub start_frame: i32,
        pub number_of_packets: i32,
        pub error_count: i32,
        pub signr: u32,
        pub usercontext: *mut c_void,
    }

    impl UsbdevfsUrb {
        pub const fn zeroed() -> Self {
            Self {
                urb_type: 0,
                endpoint: 0,
                status: 0,
                flags: 0,
                buffer: std::ptr::null_mut(),
                buffer_length: 0,
                actual_length: 0,
                start_frame: 0,
                number_of_packets: 0,
                error_count: 0,
                signr: 0,
                usercontext: std::ptr::null_mut(),
            }
        }
    }

    #[repr(C)]
    pub struct IsoUrb {
        pub urb: UsbdevfsUrb,
        pub iso_frame_desc: [UsbdevfsIsoPacketDesc; MAX_PACKETS],
    }

    #[repr(C)]
    pub struct FeedbackIsoUrb {
        pub urb: UsbdevfsUrb,
        pub iso_frame_desc: [UsbdevfsIsoPacketDesc; 1],
    }

    const fn ioc(dir: u32, ty: u8, nr: u8, size: usize) -> u32 {
        (dir << 30) | ((size as u32) << 16) | ((ty as u32) << 8) | (nr as u32)
    }

    const IOC_NONE: u32 = 0;
    const IOC_WRITE: u32 = 1;
    const IOC_READ: u32 = 2;

    pub const USBDEVFS_SUBMITURB: libc::Ioctl =
        ioc(IOC_READ, b'U', 10, size_of::<UsbdevfsUrb>()) as libc::Ioctl;
    pub const USBDEVFS_DISCARDURB: libc::Ioctl = ioc(IOC_NONE, b'U', 11, 0) as libc::Ioctl;
    pub const USBDEVFS_REAPURBNDELAY: libc::Ioctl =
        ioc(IOC_WRITE, b'U', 13, size_of::<*mut c_void>()) as libc::Ioctl;
    pub const USBDEVFS_GET_SPEED: libc::Ioctl = ioc(IOC_NONE, b'U', 31, 0) as libc::Ioctl;

    pub const USB_SPEED_HIGH: i32 = 3;

    #[inline]
    pub fn last_errno() -> i32 {
        std::io::Error::last_os_error()
            .raw_os_error()
            .unwrap_or(libc::EIO)
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
struct AudioTransfer {
    iso: usbfs::IsoUrb,
    bytes: [u8; MAX_FRAMES * MAX_FRAME_BYTES],
    submitted: bool,
    audio: bool,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
impl AudioTransfer {
    fn new() -> Self {
        Self {
            iso: usbfs::IsoUrb {
                urb: usbfs::UsbdevfsUrb::zeroed(),
                iso_frame_desc: [usbfs::UsbdevfsIsoPacketDesc::default(); MAX_PACKETS],
            },
            bytes: [0u8; MAX_FRAMES * MAX_FRAME_BYTES],
            submitted: false,
            audio: false,
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
struct FeedbackTransfer {
    iso: usbfs::FeedbackIsoUrb,
    bytes: [u8; 16],
    submitted: bool,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
impl FeedbackTransfer {
    fn new() -> Self {
        Self {
            iso: usbfs::FeedbackIsoUrb {
                urb: usbfs::UsbdevfsUrb::zeroed(),
                iso_frame_desc: [usbfs::UsbdevfsIsoPacketDesc::default(); 1],
            },
            bytes: [0u8; 16],
            submitted: false,
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
enum StreamClock {
    Sync(PacketClock),
    Async(AsyncPacketClock),
}

#[cfg(any(target_os = "linux", target_os = "android"))]
impl StreamClock {
    #[inline]
    fn next_packet_frames(&mut self) -> u32 {
        match self {
            Self::Sync(c) => c.next(),
            Self::Async(c) => c.next_packet_frames(),
        }
    }

    #[inline]
    fn update_feedback(&mut self, bytes: &[u8]) {
        if let Self::Async(c) = self {
            c.update_feedback(bytes);
        }
    }
}

struct UsbShared {
    player: Arc<GaplessPlayer>,
    running: AtomicBool,
    pending: AtomicBool,
    ready: AtomicBool,
    gain_bits: AtomicU32,
    error: AtomicI32,
}

/// Direct UAC2 stereo PCM (16/24/32-bit) USB DAC output via Linux `usbdevfs` isochronous URBs.
/// Supports both Synchronous/Adaptive endpoints and Asynchronous endpoints with explicit feedback IN.
/// The serial loader owns the Android `UsbDeviceConnection` until `stop()` has joined.
pub struct UsbOutput {
    shared: Arc<UsbShared>,
    thread: Mutex<Option<JoinHandle<()>>>,
}

impl Drop for UsbOutput {
    fn drop(&mut self) {
        self.stop();
    }
}

impl UsbOutput {
    pub fn new(player: Arc<GaplessPlayer>) -> Self {
        Self {
            shared: Arc::new(UsbShared {
                player,
                running: AtomicBool::new(false),
                pending: AtomicBool::new(false),
                ready: AtomicBool::new(false),
                gain_bits: AtomicU32::new(0.01_f32.to_bits()),
                error: AtomicI32::new(0),
            }),
            thread: Mutex::new(None),
        }
    }

    pub fn set_gain(&self, db: f32) {
        let linear = if db.is_finite() && db > -60.0 {
            10.0_f32.powf(db.min(0.0) / 20.0)
        } else {
            0.0
        };
        self.shared
            .gain_bits
            .store(linear.to_bits(), Ordering::Release);
    }

    #[inline]
    pub fn is_running(&self) -> bool {
        self.shared.running.load(Ordering::Acquire)
    }

    #[inline]
    pub fn is_draining(&self) -> bool {
        self.shared.pending.load(Ordering::Acquire) && self.is_running()
    }

    pub fn stop(&self) {
        self.shared.running.store(false, Ordering::Release);
        if let Some(handle) = self.thread.lock().unwrap().take() {
            let _ = handle.join();
        }
        self.shared.pending.store(false, Ordering::Release);
    }

    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    pub fn start(&self, _cfg: UsbStartConfig) -> i32 {
        libc::ENOTSUP
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    pub fn start(&self, cfg: UsbStartConfig) -> i32 {
        self.stop();

        let rate = self.shared.player.active().output_sample_rate();
        let frame_bytes = cfg.pcm_format.bytes_per_stereo_frame() as u32;
        let stride = 1u32 << cfg.interval.saturating_sub(1).min(3);
        let min_pkt_frames = (rate as u64 * stride as u64).div_ceil(8000) as u32;

        if cfg.fd < 0
            || !(1..=15).contains(&cfg.endpoint)
            || !(1..=4).contains(&cfg.interval)
            || !(8000..=384_000).contains(&rate)
            || cfg.max_packet > 1024
            || min_pkt_frames.saturating_mul(frame_bytes) > cfg.max_packet
        {
            return libc::EINVAL;
        }

        if cfg.fb_endpoint != 0 {
            let ep_num = cfg.fb_endpoint & 0x0F;
            if (cfg.fb_endpoint & 0x80) == 0
                || !(1..=15).contains(&ep_num)
                || !(3..=16).contains(&cfg.fb_max_packet)
                || !(1..=16).contains(&cfg.fb_interval)
            {
                return libc::EINVAL;
            }
        }

        let speed = unsafe { libc::ioctl(cfg.fd, usbfs::USBDEVFS_GET_SPEED, 0 as libc::c_int) };
        if speed < 0 {
            return usbfs::last_errno();
        }
        if speed != usbfs::USB_SPEED_HIGH {
            return libc::ENOTSUP;
        }

        self.shared.ready.store(false, Ordering::Release);
        self.shared.error.store(0, Ordering::Release);
        self.shared.running.store(true, Ordering::Release);

        let shared = Arc::clone(&self.shared);
        let spawn = thread::Builder::new()
            .name("overdose-usb".to_owned())
            .spawn(move || {
                stream_usb(&shared, cfg, rate);
                shared.running.store(false, Ordering::Release);
            });

        match spawn {
            Ok(handle) => {
                *self.thread.lock().unwrap() = Some(handle);
            }
            Err(_) => {
                self.shared.running.store(false, Ordering::Release);
                return libc::EAGAIN;
            }
        }

        // Require at least one successful isochronous audio completion before unpausing.
        for _ in 0..250 {
            if self.shared.ready.load(Ordering::Acquire)
                || !self.shared.running.load(Ordering::Acquire)
            {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }

        if self.shared.ready.load(Ordering::Acquire) && self.shared.running.load(Ordering::Acquire) {
            return 0;
        }

        self.stop();
        let err = self.shared.error.load(Ordering::Acquire);
        if err > 0 {
            err
        } else {
            libc::ETIMEDOUT
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn stream_usb(shared: &UsbShared, cfg: UsbStartConfig, rate: u32) {
    use std::ffi::c_void;

    unsafe {
        libc::setpriority(libc::PRIO_PROCESS, 0, -16);
    }

    let frame_bytes = cfg.pcm_format.bytes_per_stereo_frame();
    let max_frames_per_pkt = (cfg.max_packet as usize / frame_bytes).max(1) as u32;
    let packets_per_urb = (MAX_PACKETS >> (cfg.interval.saturating_sub(1).min(3))).clamp(4, MAX_PACKETS);

    let mut clock = if cfg.fb_endpoint != 0 {
        StreamClock::Async(AsyncPacketClock::new(rate, cfg.interval, max_frames_per_pkt))
    } else {
        StreamClock::Sync(PacketClock::with_interval(rate, cfg.interval))
    };

    let mut pool: Vec<Box<AudioTransfer>> = (0..DEPTH).map(|_| Box::new(AudioTransfer::new())).collect();
    let mut fb_pool: Vec<Box<FeedbackTransfer>> = if cfg.fb_endpoint != 0 {
        (0..FB_DEPTH).map(|_| Box::new(FeedbackTransfer::new())).collect()
    } else {
        Vec::new()
    };

    let mut pcm = vec![0.0_f32; MAX_FRAMES * 2];
    let mut gain = f32::from_bits(shared.gain_bits.load(Ordering::Acquire));
    let mut outstanding = 0usize;
    let mut with_audio = 0usize;

    let submit_audio = |idx: usize,
                        x: &mut AudioTransfer,
                        clock: &mut StreamClock,
                        gain: &mut f32,
                        pcm: &mut [f32],
                        outstanding: &mut usize,
                        with_audio: &mut usize|
     -> bool {
        let mut frames = 0usize;
        for desc in &mut x.iso.iso_frame_desc[..packets_per_urb] {
            let mut count = clock.next_packet_frames() as usize;
            let remaining_cap = MAX_FRAMES.saturating_sub(frames);
            if count > remaining_cap {
                count = remaining_cap;
            }
            desc.length = (count * frame_bytes) as u32;
            desc.actual_length = 0;
            desc.status = 0;
            frames += count;
        }

        x.iso.urb.urb_type = usbfs::USBDEVFS_URB_TYPE_ISO;
        x.iso.urb.endpoint = cfg.endpoint;
        x.iso.urb.status = 0;
        x.iso.urb.flags = usbfs::USBDEVFS_URB_ISO_ASAP;
        x.iso.urb.buffer = x.bytes.as_mut_ptr().cast::<c_void>();
        x.iso.urb.buffer_length = (frames * frame_bytes) as i32;
        x.iso.urb.actual_length = 0;
        x.iso.urb.start_frame = 0;
        x.iso.urb.number_of_packets = packets_per_urb as i32;
        x.iso.urb.error_count = 0;
        x.iso.urb.signr = 0;
        x.iso.urb.usercontext = idx as *mut c_void;

        x.audio = shared.player.render(pcm, frames, 2) != 0;
        if x.audio {
            *with_audio += 1;
        }
        shared.pending.store(*with_audio != 0, Ordering::Release);

        let target = f32::from_bits(shared.gain_bits.load(Ordering::Acquire));
        let step = if frames > 0 {
            (target - *gain) / frames as f32
        } else {
            0.0
        };
        for f in 0..frames {
            *gain += step;
            let off = f * frame_bytes;
            cfg.pcm_format.pack_stereo_frame(
                &mut x.bytes[off..off + frame_bytes],
                pcm[2 * f] * *gain,
                pcm[2 * f + 1] * *gain,
            );
        }
        *gain = target;

        let rc = unsafe {
            libc::ioctl(
                cfg.fd,
                usbfs::USBDEVFS_SUBMITURB,
                &mut x.iso.urb as *mut usbfs::UsbdevfsUrb,
            )
        };
        if rc < 0 {
            shared.error.store(usbfs::last_errno(), Ordering::Release);
            return false;
        }
        x.submitted = true;
        *outstanding += 1;
        true
    };

    let submit_feedback = |idx: usize, fb: &mut FeedbackTransfer, outstanding: &mut usize| -> bool {
        let len = cfg.fb_max_packet.min(fb.bytes.len() as u32);
        fb.iso.iso_frame_desc[0].length = len;
        fb.iso.iso_frame_desc[0].actual_length = 0;
        fb.iso.iso_frame_desc[0].status = 0;

        fb.iso.urb.urb_type = usbfs::USBDEVFS_URB_TYPE_ISO;
        fb.iso.urb.endpoint = cfg.fb_endpoint;
        fb.iso.urb.status = 0;
        fb.iso.urb.flags = usbfs::USBDEVFS_URB_ISO_ASAP;
        fb.iso.urb.buffer = fb.bytes.as_mut_ptr().cast::<c_void>();
        fb.iso.urb.buffer_length = len as i32;
        fb.iso.urb.actual_length = 0;
        fb.iso.urb.start_frame = 0;
        fb.iso.urb.number_of_packets = 1;
        fb.iso.urb.error_count = 0;
        fb.iso.urb.signr = 0;
        fb.iso.urb.usercontext = (FB_TAG_BIT | idx) as *mut c_void;

        let rc = unsafe {
            libc::ioctl(
                cfg.fd,
                usbfs::USBDEVFS_SUBMITURB,
                &mut fb.iso.urb as *mut usbfs::UsbdevfsUrb,
            )
        };
        if rc < 0 {
            shared.error.store(usbfs::last_errno(), Ordering::Release);
            return false;
        }
        fb.submitted = true;
        *outstanding += 1;
        true
    };

    // Prime explicit feedback IN URBs first (if async), then audio OUT URBs.
    let mut init_ok = true;
    for (idx, fb) in fb_pool.iter_mut().enumerate() {
        if !submit_feedback(idx, fb, &mut outstanding) {
            init_ok = false;
            break;
        }
    }
    if init_ok {
        for (idx, x) in pool.iter_mut().enumerate() {
            if !submit_audio(
                idx,
                x,
                &mut clock,
                &mut gain,
                &mut pcm,
                &mut outstanding,
                &mut with_audio,
            ) {
                break;
            }
        }
    }

    'outer: while shared.running.load(Ordering::Acquire) && shared.error.load(Ordering::Acquire) == 0 {
        let mut event = libc::pollfd {
            fd: cfg.fd,
            events: libc::POLLOUT,
            revents: 0,
        };
        let ready = unsafe { libc::poll(&mut event, 1, 150) };
        if ready < 0 && usbfs::last_errno() == libc::EINTR {
            continue;
        }
        if ready <= 0 {
            let err = if ready != 0 {
                usbfs::last_errno()
            } else {
                libc::ETIMEDOUT
            };
            shared.error.store(err, Ordering::Release);
            break;
        }

        // Drain all completed IN and OUT URBs ready on this wakeup.
        loop {
            let mut urb_ptr: *mut usbfs::UsbdevfsUrb = std::ptr::null_mut();
            let rc = unsafe {
                libc::ioctl(
                    cfg.fd,
                    usbfs::USBDEVFS_REAPURBNDELAY,
                    &mut urb_ptr as *mut *mut usbfs::UsbdevfsUrb,
                )
            };
            if rc < 0 {
                let e = usbfs::last_errno();
                if e == libc::EAGAIN {
                    break;
                }
                if e == libc::EINTR {
                    continue;
                }
                shared.error.store(e, Ordering::Release);
                break 'outer;
            }
            if urb_ptr.is_null() {
                shared.error.store(libc::EIO, Ordering::Release);
                break 'outer;
            }

            let (status, error_count, actual_length, buffer_length, tag) = unsafe {
                (
                    (*urb_ptr).status,
                    (*urb_ptr).error_count,
                    (*urb_ptr).actual_length,
                    (*urb_ptr).buffer_length,
                    (*urb_ptr).usercontext as usize,
                )
            };
            outstanding = outstanding.saturating_sub(1);

            if (tag & FB_TAG_BIT) != 0 {
                let idx = tag & !FB_TAG_BIT;
                if let Some(fb) = fb_pool.get_mut(idx) {
                    fb.submitted = false;
                    // Fatal disconnect errors terminate streaming; transient single-packet misses keep running.
                    if status == -libc::ENODEV || status == -libc::ESHUTDOWN {
                        shared.error.store(-status, Ordering::Release);
                        break 'outer;
                    }
                    if status == 0 && fb.iso.iso_frame_desc[0].status == 0 {
                        let pkt_len =
                            (fb.iso.iso_frame_desc[0].actual_length as usize).min(fb.bytes.len());
                        if pkt_len >= 3 {
                            clock.update_feedback(&fb.bytes[..pkt_len]);
                        }
                    }
                    if shared.running.load(Ordering::Acquire)
                        && !submit_feedback(idx, fb, &mut outstanding)
                    {
                        break 'outer;
                    }
                }
            } else if let Some(x) = pool.get_mut(tag) {
                x.submitted = false;
                if x.audio {
                    with_audio = with_audio.saturating_sub(1);
                }
                if status != 0 || error_count != 0 || actual_length != buffer_length {
                    shared.error.store(libc::EIO, Ordering::Release);
                    break 'outer;
                }
                if shared.running.load(Ordering::Acquire) {
                    if !submit_audio(
                        tag,
                        x,
                        &mut clock,
                        &mut gain,
                        &mut pcm,
                        &mut outstanding,
                        &mut with_audio,
                    ) {
                        break 'outer;
                    }
                    shared.ready.store(true, Ordering::Release);
                }
            }
        }
    }

    shared.running.store(false, Ordering::Release);
    for x in &mut pool {
        if x.submitted {
            unsafe {
                libc::ioctl(
                    cfg.fd,
                    usbfs::USBDEVFS_DISCARDURB,
                    &mut x.iso.urb as *mut usbfs::UsbdevfsUrb,
                );
            }
        }
    }
    for fb in &mut fb_pool {
        if fb.submitted {
            unsafe {
                libc::ioctl(
                    cfg.fd,
                    usbfs::USBDEVFS_DISCARDURB,
                    &mut fb.iso.urb as *mut usbfs::UsbdevfsUrb,
                );
            }
        }
    }

    let mut retries = 0u32;
    while outstanding > 0 && retries < 200 {
        let mut urb_ptr: *mut usbfs::UsbdevfsUrb = std::ptr::null_mut();
        let rc = unsafe {
            libc::ioctl(
                cfg.fd,
                usbfs::USBDEVFS_REAPURBNDELAY,
                &mut urb_ptr as *mut *mut usbfs::UsbdevfsUrb,
            )
        };
        if rc < 0 {
            let e = usbfs::last_errno();
            if e == libc::EINTR {
                continue;
            }
            if e == libc::EAGAIN {
                retries += 1;
                thread::sleep(Duration::from_millis(1));
                continue;
            }
            break;
        }
        outstanding -= 1;
    }
}

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod tests {
    use super::usbfs::*;
    use std::mem::{offset_of, size_of};

    #[test]
    fn usbdevfs_abi_matches_linux_kernel() {
        assert_eq!(size_of::<UsbdevfsIsoPacketDesc>(), 12);
        assert_eq!(offset_of!(IsoUrb, iso_frame_desc), size_of::<UsbdevfsUrb>());
        assert_eq!(
            offset_of!(FeedbackIsoUrb, iso_frame_desc),
            size_of::<UsbdevfsUrb>()
        );
        #[cfg(target_pointer_width = "64")]
        #[allow(clippy::unnecessary_cast)]
        {
            assert_eq!(size_of::<UsbdevfsUrb>(), 56);
            assert_eq!(USBDEVFS_GET_SPEED as u32, 0x551f);
            assert_eq!(USBDEVFS_SUBMITURB as u32, 0x8038_550a);
            assert_eq!(USBDEVFS_DISCARDURB as u32, 0x550b);
            assert_eq!(USBDEVFS_REAPURBNDELAY as u32, 0x4008_550d);
        }
    }
}
