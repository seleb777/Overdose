#pragma once

#include <array>
#include <cstddef>
#include <cstdint>

namespace overdose {

// Five peaking filters. Coefficients are prepared on the control thread.
// The owner serializes publication, reset and process at buffer boundaries.
class Equalizer {
public:
    using Gains = std::array<float, 5>;
    struct Filter {
        double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    };
    struct Settings {
        std::array<Filter, 5> filters{};
        double gain = 1;
        bool active = false;
    };
    static Settings design(std::uint32_t rate, bool enabled, float preamp, Gains bands) noexcept;
    void set(Settings next) noexcept { target_ = next; changed_ = true; }
    void reset() noexcept;
    void process(float* pcm, std::size_t frames, unsigned channels) noexcept;

private:
    struct Delay { double z1 = 0, z2 = 0; };
    struct Bank {
        Settings settings;
        std::array<std::array<Delay, 5>, 8> history{};
        double run(double x, unsigned channel) noexcept;
    };
    Bank current_{}, next_{};
    Settings target_{};
    unsigned ramp_ = 0;
    bool changed_ = false;
};

} // namespace overdose
