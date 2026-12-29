use overdose_core::usb_pcm::{pack24, PacketClock};
use overdose_core::GaplessPlayer;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

const PACKETS: usize = 32; // 4 ms at 8000 high-speed USB microframes/s
const DEPTH: usize = 6;
const MAX_FRAMES: usize = PACKETS * 48; // 384 kHz max

#[cfg(any(target_os = "linux", target_os = "android"))]
mod usbfs {
    use super::PACKETS;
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

    #[repr(C)]
    pub struct IsoUrb {
        pub urb: UsbdevfsUrb,
        pub iso_frame_desc: [UsbdevfsIsoPacketDesc; PACKETS],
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
struct Transfer {
    iso: usbfs::IsoUrb,
    bytes: [u8; MAX_FRAMES * 6],
    submitted: bool,
    audio: bool,
}

#[cfg(any(target_os = "linux", target_os = "android"))]
impl Transfer {
    fn new() -> Self {
        Self {
            iso: usbfs::IsoUrb {
                urb: usbfs::UsbdevfsUrb {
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
                },
                iso_frame_desc: [usbfs::UsbdevfsIsoPacketDesc::default(); PACKETS],
            },
            bytes: [0u8; MAX_FRAMES * 6],
            submitted: false,
            audio: false,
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

/// Direct synchronous UAC2 24-bit stereo USB DAC output via Linux `usbdevfs` isochronous URBs.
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
    pub fn start(&self, _fd: i32, _endpoint: i32, _max_packet: u32) -> i32 {
        libc::ENOTSUP
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    pub fn start(&self, fd: i32, endpoint: i32, max_packet: u32) -> i32 {
        self.stop();

        let rate = self.shared.player.active().output_sample_rate();
        if fd < 0
            || !(1..=15).contains(&endpoint)
            || !(8000..=384_000).contains(&rate)
            || rate.div_ceil(8000) * 6 > max_packet
        {
            return libc::EINVAL;
        }

        let speed = unsafe { libc::ioctl(fd, usbfs::USBDEVFS_GET_SPEED, 0 as libc::c_int) };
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
                stream_usb(&shared, fd, endpoint as u8, rate);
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

        // Require at least one successful isochronous completion before unpausing.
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
fn stream_usb(shared: &UsbShared, fd: i32, endpoint: u8, rate: u32) {
    unsafe {
        libc::setpriority(libc::PRIO_PROCESS, 0, -16);
    }

    // Heap-allocate transfers so every Transfer pointer stays pinned for the entire loop.
    let mut pool: Vec<Box<Transfer>> = (0..DEPTH).map(|_| Box::new(Transfer::new())).collect();
    let mut pcm = vec![0.0_f32; MAX_FRAMES * 2];
    let mut clock = PacketClock::new(rate);
    let mut gain = f32::from_bits(shared.gain_bits.load(Ordering::Acquire));
    let mut outstanding = 0usize;
    let mut with_audio = 0usize;

    let mut submit = |x: &mut Transfer, outstanding: &mut usize, with_audio: &mut usize| -> bool {
        let user_ptr = (x as *mut Transfer).cast::<c_void>();
        let buf_ptr = x.bytes.as_mut_ptr().cast::<c_void>();

        let mut frames = 0usize;
        for desc in &mut x.iso.iso_frame_desc {
            let count = clock.next() as usize;
            desc.length = (count * 6) as u32;
            desc.actual_length = 0;
            desc.status = 0;
            frames += count;
        }

        x.iso.urb.urb_type = usbfs::USBDEVFS_URB_TYPE_ISO;
        x.iso.urb.endpoint = endpoint;
        x.iso.urb.status = 0;
        x.iso.urb.flags = usbfs::USBDEVFS_URB_ISO_ASAP;
        x.iso.urb.buffer = buf_ptr;
        x.iso.urb.buffer_length = (frames * 6) as i32;
        x.iso.urb.actual_length = 0;
        x.iso.urb.start_frame = 0;
        x.iso.urb.number_of_packets = PACKETS as i32;
        x.iso.urb.error_count = 0;
        x.iso.urb.signr = 0;
        x.iso.urb.usercontext = user_ptr;

        x.audio = shared.player.render(&mut pcm, frames, 2) != 0;
        if x.audio {
            *with_audio += 1;
        }
        shared.pending.store(*with_audio != 0, Ordering::Release);

        let target = f32::from_bits(shared.gain_bits.load(Ordering::Acquire));
        let step = if frames > 0 {
            (target - gain) / frames as f32
        } else {
            0.0
        };
        for f in 0..frames {
            gain += step;
            let dst_l: &mut [u8; 3] = (&mut x.bytes[6 * f..6 * f + 3]).try_into().unwrap();
            pack24(dst_l, pcm[2 * f] * gain);
            let dst_r: &mut [u8; 3] = (&mut x.bytes[6 * f + 3..6 * f + 6]).try_into().unwrap();
            pack24(dst_r, pcm[2 * f + 1] * gain);
        }
        gain = target;

        let rc = unsafe {
            libc::ioctl(
                fd,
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

    for x in &mut pool {
        if !submit(x, &mut outstanding, &mut with_audio) {
            break;
        }
    }

    while shared.running.load(Ordering::Acquire) && shared.error.load(Ordering::Acquire) == 0 {
        let mut event = libc::pollfd {
            fd,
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

        let mut urb_ptr: *mut usbfs::UsbdevfsUrb = std::ptr::null_mut();
        let rc = unsafe {
            libc::ioctl(
                fd,
                usbfs::USBDEVFS_REAPURBNDELAY,
                &mut urb_ptr as *mut *mut usbfs::UsbdevfsUrb,
            )
        };
        if rc < 0 {
            let e = usbfs::last_errno();
            if e == libc::EINTR {
                continue;
            }
            shared.error.store(e, Ordering::Release);
            break;
        }
        if urb_ptr.is_null() {
            shared.error.store(libc::EIO, Ordering::Release);
            break;
        }

        let (status, error_count, actual_length, buffer_length, transfer_ptr) = unsafe {
            (
                (*urb_ptr).status,
                (*urb_ptr).error_count,
                (*urb_ptr).actual_length,
                (*urb_ptr).buffer_length,
                (*urb_ptr).usercontext.cast::<Transfer>(),
            )
        };

        let x = unsafe { &mut *transfer_ptr };
        x.submitted = false;
        outstanding = outstanding.saturating_sub(1);
        if x.audio {
            with_audio = with_audio.saturating_sub(1);
        }

        if status != 0 || error_count != 0 || actual_length != buffer_length {
            shared.error.store(libc::EIO, Ordering::Release);
            break;
        }
        if !submit(x, &mut outstanding, &mut with_audio) {
            break;
        }
        shared.ready.store(true, Ordering::Release);
    }

    shared.running.store(false, Ordering::Release);
    for x in &mut pool {
        if x.submitted {
            unsafe {
                libc::ioctl(
                    fd,
                    usbfs::USBDEVFS_DISCARDURB,
                    &mut x.iso.urb as *mut usbfs::UsbdevfsUrb,
                );
            }
        }
    }
    while outstanding > 0 {
        let mut urb_ptr: *mut usbfs::UsbdevfsUrb = std::ptr::null_mut();
        let rc = unsafe {
            libc::ioctl(
                fd,
                usbfs::USBDEVFS_REAPURBNDELAY,
                &mut urb_ptr as *mut *mut usbfs::UsbdevfsUrb,
            )
        };
        if rc < 0 {
            if usbfs::last_errno() == libc::EINTR {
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
