#include "usb_output.hpp"
#include "usb_pcm.hpp"

#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <poll.h>
#include <array>
#include <cerrno>
#include <chrono>

namespace overdose {
namespace {
constexpr unsigned packets = 32; // 4 ms
constexpr unsigned depth = 6;
constexpr unsigned maxFrames = packets * 48; // 384 kHz
struct Transfer {
    alignas(usbdevfs_urb) std::uint8_t header[sizeof(usbdevfs_urb) +
        packets * sizeof(usbdevfs_iso_packet_desc)]{};
    std::uint8_t bytes[maxFrames * 6];
    bool submitted = false;
    bool audio = false;
    usbdevfs_urb* urb() { return reinterpret_cast<usbdevfs_urb*>(header); }
};
}

void UsbOutput::setGain(float db) noexcept {
    gain_ = std::isfinite(db) && db > -60 ? std::pow(10.f, std::min(db, 0.f) / 20) : 0.f;
}

int UsbOutput::start(int fd, int endpoint, unsigned maxPacket) {
    stop();
    const unsigned rate = player_.active().outputSampleRate();
    if (fd < 0 || endpoint < 1 || endpoint > 15 || rate < 8000 || rate > 384000 ||
        (rate + 7999) / 8000 * 6 > maxPacket) return EINVAL;
    const int speed = ioctl(fd, USBDEVFS_GET_SPEED, 0);
    if (speed < 0) return errno;
    if (speed != 3) return ENOTSUP; // USB_SPEED_HIGH
    ready_ = false;
    error_ = 0;
    running_ = true;
    try {
        thread_ = std::thread([this, fd, endpoint, rate] {
            stream(fd, endpoint, rate);
            running_ = false;
        });
    } catch (...) {
        running_ = false;
        return EAGAIN;
    }
    // Require at least one successful isochronous completion before unpausing.
    for (int i = 0; i < 250 && !ready_ && running_; ++i)
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    if (ready_ && running_) return 0;
    stop();
    return error_ > 0 ? error_.load() : ETIMEDOUT;
}

void UsbOutput::stop() noexcept {
    running_ = false;
    if (thread_.joinable()) thread_.join();
    pending_ = false;
}

void UsbOutput::stream(int fd, int endpoint, unsigned rate) {
    setpriority(PRIO_PROCESS, 0, -16);
    std::array<Transfer, depth> pool{};
    std::array<float, maxFrames * 2> pcm{};
    usb::PacketClock clock{rate};
    float gain = gain_;
    unsigned outstanding = 0, withAudio = 0;
    auto submit = [&](Transfer& x) {
        auto* u = x.urb();
        u->status = u->actual_length = u->error_count = 0;
        u->type = USBDEVFS_URB_TYPE_ISO;
        u->endpoint = endpoint;
        u->flags = USBDEVFS_URB_ISO_ASAP;
        u->number_of_packets = packets;
        u->usercontext = &x;
        u->buffer = x.bytes;
        unsigned frames = 0;
        for (unsigned i = 0; i < packets; ++i) {
            const unsigned count = clock.next();
            u->iso_frame_desc[i].length = count * 6;
            frames += count;
        }
        u->buffer_length = frames * 6;
        x.audio = player_.render(pcm.data(), frames, 2) != 0;
        if (x.audio) ++withAudio;
        pending_ = withAudio != 0;
        const float target = gain_;
        const float step = (target - gain) / frames;
        for (unsigned f = 0; f < frames; ++f) {
            gain += step;
            usb::pack24(x.bytes + 6 * f, pcm[2 * f] * gain);
            usb::pack24(x.bytes + 6 * f + 3, pcm[2 * f + 1] * gain);
        }
        gain = target;
        if (ioctl(fd, USBDEVFS_SUBMITURB, u) < 0) {
            error_ = errno;
            return false;
        }
        x.submitted = true;
        ++outstanding;
        return true;
    };
    for (auto& x : pool) if (!submit(x)) break;
    while (running_ && !error_) {
        pollfd event{fd, POLLOUT, 0};
        const int ready = poll(&event, 1, 150);
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) { error_ = ready ? errno : ETIMEDOUT; break; }
        usbdevfs_urb* u = nullptr;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &u) < 0) {
            if (errno == EINTR) continue;
            error_ = errno;
            break;
        }
        auto& x = *static_cast<Transfer*>(u->usercontext);
        x.submitted = false;
        --outstanding;
        if (x.audio) --withAudio;
        if (u->status || u->error_count || u->actual_length != u->buffer_length) {
            error_ = EIO;
            break;
        }
        if (!submit(x)) break;
        ready_ = true;
    }
    running_ = false;
    for (auto& x : pool) if (x.submitted) ioctl(fd, USBDEVFS_DISCARDURB, x.urb());
    while (outstanding) {
        usbdevfs_urb* u = nullptr;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &u) < 0) {
            if (errno == EINTR) continue;
            break;
        }
        --outstanding;
    }
}

} // namespace overdose
