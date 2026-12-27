#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace overdose::usb {

// One synchronous high-speed USB interval is 125 us. Carry fractional frames
// across both URBs and track boundaries (44.1 kHz is not a multiple of 8000).
struct PacketClock {
    unsigned rate;
    unsigned remainder = 0;
    unsigned next() noexcept {
        remainder += rate;
        const auto count = remainder / 8000;
        remainder %= 8000;
        return count;
    }
};

inline void pack24(std::uint8_t* out, float sample) noexcept {
    const auto x = std::isfinite(sample) ? std::clamp(sample, -1.f, 1.f) : 0.f;
    const auto value = static_cast<std::uint32_t>(std::min(8388607L, std::lrintf(x * 8388608.f)));
    out[0] = value;
    out[1] = value >> 8;
    out[2] = value >> 16;
}

} // namespace overdose::usb
