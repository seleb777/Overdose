#include "overdose/equalizer.hpp"

#include <algorithm>
#include <cmath>
#include <numbers>

namespace overdose {

Equalizer::Settings Equalizer::design(std::uint32_t rate, bool enabled, float preamp, Gains bands) noexcept {
    Settings result;
    if (!enabled || rate < 8000 || !std::isfinite(preamp)) return result;
    constexpr int hz[] = {60, 250, 1000, 4000, 12000};
    result.gain = std::pow(10., std::clamp(preamp, -18.f, 0.f) / 20.);
    result.active = preamp < 0;
    for (unsigned i = 0; i < bands.size(); ++i) {
        if (!std::isfinite(bands[i]) || bands[i] == 0 || 2u * hz[i] >= rate) continue;
        const double a = std::pow(10., std::clamp(bands[i], -12.f, 12.f) / 40.);
        const double omega = 2 * std::numbers::pi * hz[i] / rate;
        const double alpha = std::sin(omega) / (2 * 0.8);
        const double norm = 1 / (1 + alpha / a);
        const double b1 = -2 * std::cos(omega) * norm;
        result.filters[i] = {(1 + alpha * a) * norm, b1, (1 - alpha * a) * norm,
                             b1, (1 - alpha / a) * norm};
        result.active = true;
    }
    return result;
}

double Equalizer::Bank::run(double x, unsigned channel) noexcept {
    if (!settings.active) return x;
    x *= settings.gain;
    for (unsigned i = 0; i < settings.filters.size(); ++i) {
        const auto& c = settings.filters[i];
        auto& d = history[channel][i];
        const double y = x * c.b0 + d.z1;
        d.z1 = x * c.b1 - y * c.a1 + d.z2;
        d.z2 = x * c.b2 - y * c.a2;
        x = y;
    }
    // A soft knee only on the processed path. Leave headroom via the preamp.
    if (std::abs(x) > .95) return std::copysign(.95 + .05 * std::tanh((std::abs(x) - .95) * 20), x);
    return x;
}

void Equalizer::reset() noexcept {
    current_ = Bank{target_};
    ramp_ = 0;
    changed_ = false;
}

void Equalizer::process(float* pcm, std::size_t frames, unsigned channels) noexcept {
    if (!pcm || channels > 8) return;
    constexpr unsigned transition = 256;
    if (changed_ && !ramp_) {
        next_ = Bank{target_};
        ramp_ = transition;
        changed_ = false;
    }
    if (!ramp_ && !current_.settings.active) return;
    for (std::size_t f = 0; f < frames; ++f) {
        for (unsigned ch = 0; ch < channels; ++ch) {
            auto& x = pcm[f * channels + ch];
            if (!std::isfinite(x)) x = 0;
            double y = current_.run(x, ch);
            if (ramp_) y += (next_.run(x, ch) - y) * (transition + 1 - ramp_) / transition;
            x = static_cast<float>(y);
        }
        if (ramp_ && --ramp_ == 0) current_ = next_;
    }
}

} // namespace overdose
