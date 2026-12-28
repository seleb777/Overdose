#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>

namespace overdose {

// One audio producer. UI snapshots use a separate FFT scratch buffer.
// Only publish samples while the player is asking for frames.
class Spectrum {
public:
    static constexpr unsigned bands = 32;
    static constexpr unsigned length = 2048;
    static constexpr unsigned mask = (length * 2) - 1;
    using Levels = std::array<float, bands>;

    void push(const float* stereo, unsigned frames) noexcept {
        if (requested_.load(std::memory_order_relaxed)) {
            requested_.store(false, std::memory_order_relaxed);
            remaining_ = length * 3;
        }
        if (remaining_ == 0) return;
        const unsigned start = end_.load(std::memory_order_relaxed);
        for (unsigned i = 0; i < frames; ++i) {
            const unsigned k = ((start + i) & mask) * 2;
            samples_[k].store(stereo[2*i], std::memory_order_relaxed);
            samples_[k+1].store(stereo[2*i+1], std::memory_order_relaxed);
        }
        remaining_ -= std::min(frames, remaining_);
        end_.store(start + frames, std::memory_order_release);
    }

    Levels read(unsigned rate) noexcept {
        requested_.store(true, std::memory_order_relaxed);
        const unsigned start = end_.load(std::memory_order_acquire) - length;
        constexpr float tau = 6.28318530718f;
        std::array<std::complex<float>,length> fft;
        // Pack left and right as real and imaginary parts. Summing mirrored
        // bin powers retains stereo signals even when channels are anti-phase.
        for (unsigned i=0, j=0; i<length; ++i) {
            const unsigned k = ((start + i) & mask) * 2;
            const float w = 0.5f - 0.5f * std::cos(tau * i / length);
            fft[j] = {w*samples_[k].load(std::memory_order_relaxed),
                      w*samples_[k+1].load(std::memory_order_relaxed)};
            unsigned bit = length >> 1;
            for (; bit && (j & bit); bit >>= 1) j ^= bit;
            j ^= bit;
        }
        for (unsigned n=2; n<=length; n*=2) {
            const auto root = std::polar(1.f, -tau / n);
            for (unsigned i=0; i<length; i+=n) {
                std::complex<float> factor{1.f,0.f};
                for (unsigned k=0; k<n/2; ++k) {
                    const auto a = fft[i+k], b = fft[i+k+n/2] * factor;
                    fft[i+k] = a+b;
                    fft[i+k+n/2] = a-b;
                    factor *= root;
                }
            }
        }
        Levels levels{};
        unsigned low = 1;
        for (unsigned i=0; i<bands; ++i) {
            const float hz = 40.f * std::pow(400.f, float(i+1) / bands);
            unsigned high = std::clamp(unsigned(hz * length / std::max(rate,8000u)),low+1,length/2);
            float peak = 0.f;
            for (unsigned k=low; k<high; ++k)
                peak = std::max(peak,std::norm(fft[k]) + std::norm(fft[length-k]));
            const float db = 10.f * std::log10(1e-10f + peak * (4.f / (length*length)));
            levels[i] = std::clamp((db+70.f)/66.f,0.f,1.f);
            low = high;
            if (low >= length/2) break;
        }
        return levels;
    }

private:
    static_assert(std::atomic<float>::is_always_lock_free);
    std::array<std::atomic<float>,length*4> samples_{};
    std::atomic<unsigned> end_{0};
    std::atomic<bool> requested_{false};
    unsigned remaining_ = 0;
};

} // namespace overdose
