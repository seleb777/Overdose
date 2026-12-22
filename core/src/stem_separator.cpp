#include "overdose/stem_separator.hpp"
#include "overdose/audio_decoder.hpp"

#include <algorithm>
#include <cmath>
#include <complex>
#include <numbers>
#include <utility>
#include <vector>

namespace overdose {
namespace {

using Complex = std::complex<float>;

// In-place radix-2 Cooley-Tukey FFT (power-of-two size).
void fft(std::vector<Complex>& a, bool inverse) {
    const std::size_t n = a.size();
    for (std::size_t i = 1, j = 0; i < n; ++i) {
        std::size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) {
            j ^= bit;
        }
        j ^= bit;
        if (i < j) {
            std::swap(a[i], a[j]);
        }
    }

    constexpr float kPi = 3.14159265358979323846f;
    for (std::size_t len = 2; len <= n; len <<= 1) {
        const float angle = (inverse ? 2.0f : -2.0f) * kPi / static_cast<float>(len);
        const Complex wlen(std::cos(angle), std::sin(angle));
        for (std::size_t i = 0; i < n; i += len) {
            Complex w(1.0f, 0.0f);
            for (std::size_t j = 0; j < len / 2; ++j) {
                const Complex u = a[i + j];
                const Complex v = a[i + j + len / 2] * w;
                a[i + j] = u + v;
                a[i + j + len / 2] = u - v;
                w *= wlen;
            }
        }
    }

    if (inverse) {
        const float invN = 1.0f / static_cast<float>(n);
        for (auto& x : a) {
            x *= invN;
        }
    }
}

struct Biquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() noexcept { z1 = 0.0f; z2 = 0.0f; }

    float process(float x) noexcept {
        const float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }

    static Biquad makeLowPass(float sampleRate, float cutoffHz, float q = 0.70710678f) noexcept {
        constexpr float kTwoPi = 6.28318530717958647692f;
        const float w0 = kTwoPi * std::clamp(cutoffHz, 20.0f, sampleRate * 0.45f) / sampleRate;
        const float c = std::cos(w0);
        const float s = std::sin(w0);
        const float alpha = s / (2.0f * q);
        const float a0 = 1.0f + alpha;
        Biquad f;
        f.b0 = ((1.0f - c) * 0.5f) / a0;
        f.b1 = (1.0f - c) / a0;
        f.b2 = ((1.0f - c) * 0.5f) / a0;
        f.a1 = (-2.0f * c) / a0;
        f.a2 = (1.0f - alpha) / a0;
        return f;
    }

    static Biquad makeBandPass(float sampleRate, float centerHz, float q = 0.70710678f) noexcept {
        constexpr float kTwoPi = 6.28318530717958647692f;
        const float w0 = kTwoPi * std::clamp(centerHz, 20.0f, sampleRate * 0.45f) / sampleRate;
        const float c = std::cos(w0);
        const float s = std::sin(w0);
        const float alpha = s / (2.0f * q);
        const float a0 = 1.0f + alpha;
        Biquad f;
        f.b0 = alpha / a0;
        f.b1 = 0.0f;
        f.b2 = -alpha / a0;
        f.a1 = (-2.0f * c) / a0;
        f.a2 = (1.0f - alpha) / a0;
        return f;
    }
};

// Eco tier: Ultra-fast time-domain 4-stem splitter (low RAM, <0.3s even on weak phones).
// Guarantees exact sum reconstruction: vocals + drums + bass + other == input.
Result separateEcoDsp(const AudioBuffer& input, StemPack& outPack, const ProgressCallback& onProgress) {
    const std::size_t frames = input.frameCount();
    const std::uint16_t channels = input.format.channels;
    const float sr = static_cast<float>(input.format.sampleRate);

    if (onProgress) onProgress(0.10f, "Eco DSP: инициализация буферов");

    outPack.format = input.format;
    for (std::size_t s = 0; s < kStemCount; ++s) {
        outPack.stems[s].format = input.format;
        outPack.stems[s].samples.assign(frames * channels, 0.0f);
    }

    // Per-channel filters
    std::vector<Biquad> bassLp1(channels, Biquad::makeLowPass(sr, 175.0f));
    std::vector<Biquad> bassLp2(channels, Biquad::makeLowPass(sr, 175.0f));
    Biquad vocalBp = Biquad::makeBandPass(sr, 1400.0f, 0.55f);

    float fastEnv = 0.0f;
    float slowEnv = 0.0f;
    const float fastAlpha = 1.0f - std::exp(-1.0f / (0.004f * sr)); // 4 ms transient tracker
    const float slowAlpha = 1.0f - std::exp(-1.0f / (0.065f * sr)); // 65 ms sustain tracker

    auto& vocals = outPack.stems[static_cast<std::size_t>(StemId::Vocals)].samples;
    auto& drums  = outPack.stems[static_cast<std::size_t>(StemId::Drums)].samples;
    auto& bass   = outPack.stems[static_cast<std::size_t>(StemId::Bass)].samples;
    auto& other  = outPack.stems[static_cast<std::size_t>(StemId::Other)].samples;

    const std::size_t progressStep = std::max<std::size_t>(1, frames / 20);

    for (std::size_t f = 0; f < frames; ++f) {
        if (onProgress && (f % progressStep == 0)) {
            onProgress(0.10f + 0.85f * (static_cast<float>(f) / static_cast<float>(frames)), "Eco DSP: разделение");
        }

        const std::size_t base = f * channels;
        const float inL = input.samples[base];
        const float inR = (channels >= 2) ? input.samples[base + 1] : inL;

        // 1. Bass (<175 Hz, 4th-order cascaded low-pass)
        const float bL = bassLp2[0].process(bassLp1[0].process(inL));
        const float bR = (channels >= 2) ? bassLp2[1].process(bassLp1[1].process(inR)) : bL;

        const float remL = inL - bL;
        const float remR = inR - bR;

        // 2. Center-panned vocals in vocal frequency range (180 Hz - 6 kHz)
        const float mid = 0.5f * (remL + remR);
        const float side = 0.5f * (remL - remR);
        const float vMid = vocalBp.process(mid);
        const float midEnergy = std::fabs(mid) + 1e-6f;
        const float sideEnergy = std::fabs(side);
        // Stronger vocal mask when center dominates over side
        const float centerRatio = std::clamp((midEnergy - 0.6f * sideEnergy) / (midEnergy + sideEnergy + 1e-6f), 0.0f, 1.0f);
        const float vOut = vMid * centerRatio;

        const float afterVoxL = remL - vOut;
        const float afterVoxR = remR - vOut;

        // 3. Percussive / Drums via fast-vs-slow transient detector
        const float instMag = 0.5f * (std::fabs(afterVoxL) + std::fabs(afterVoxR)) + 0.35f * (std::fabs(bL) + std::fabs(bR));
        fastEnv += fastAlpha * (instMag - fastEnv);
        slowEnv += slowAlpha * (instMag - slowEnv);
        const float transientMask = std::clamp((fastEnv - slowEnv * 1.05f) / (fastEnv + 1e-5f) * 2.2f, 0.0f, 1.0f);

        const float dL = afterVoxL * transientMask;
        const float dR = afterVoxR * transientMask;

        // 4. Residual Other (exact reconstruction!)
        const float oL = afterVoxL - dL;
        const float oR = afterVoxR - dR;

        bass[base]   = bL;
        vocals[base] = vOut;
        drums[base]  = dL;
        other[base]  = oL;

        if (channels >= 2) {
            bass[base + 1]   = bR;
            vocals[base + 1] = vOut;
            drums[base + 1]  = dR;
            other[base + 1]  = oR;
        }
    }

    outPack.ready = true;
    if (onProgress) onProgress(1.0f, "Готово (Eco DSP)");
    return Result::success();
}

// Spectral STFT Separator (Balanced = 1024-pt FFT / 50% overlap; Studio = 2048-pt FFT / 75% overlap + HPSS).
// Uses Wiener-style soft spectral masks so all 4 stems sum cleanly back to the original audio without harsh phasing.
Result separateSpectralStft(
    const AudioBuffer& input,
    StemPack& outPack,
    StemQualityTier tier,
    const ProgressCallback& onProgress
) {
    const std::size_t frames = input.frameCount();
    const std::uint16_t channels = input.format.channels;
    const float sr = static_cast<float>(input.format.sampleRate);

    const std::size_t fftSize = (tier == StemQualityTier::Studio) ? 2048u : 1024u;
    const std::size_t hopSize = (tier == StemQualityTier::Studio) ? (fftSize / 4u) : (fftSize / 2u);
    const std::size_t numBins = fftSize / 2u + 1u;
    const float olaNorm = (tier == StemQualityTier::Studio) ? 0.5f : 1.0f; // sqrt-Hann analysis and synthesis

    if (onProgress) {
        onProgress(0.05f, tier == StemQualityTier::Studio
                              ? "Studio STFT (2048-pt): подготовка"
                              : "Balanced STFT (1024-pt): подготовка");
    }

    outPack.format = input.format;
    for (std::size_t s = 0; s < kStemCount; ++s) {
        outPack.stems[s].format = input.format;
        outPack.stems[s].samples.assign(frames * channels, 0.0f);
    }

    // Periodic Hann window (sqrt-Hann for analysis + synthesis gives flat COLA)
    std::vector<float> win(fftSize);
    constexpr float kTwoPi = 6.28318530717958647692f;
    for (std::size_t i = 0; i < fftSize; ++i) {
        const float h = 0.5f * (1.0f - std::cos(kTwoPi * static_cast<float>(i) / static_cast<float>(fftSize)));
        win[i] = std::sqrt(h);
    }

    const std::size_t numWindows = (frames + hopSize - 1u) / hopSize + 1u;
    std::vector<Complex> specL(fftSize), specR(fftSize);
    std::vector<Complex> vSpecL(fftSize), vSpecR(fftSize);
    std::vector<Complex> dSpecL(fftSize), dSpecR(fftSize);
    std::vector<Complex> bSpecL(fftSize), bSpecR(fftSize);
    std::vector<Complex> oSpecL(fftSize), oSpecR(fftSize);

    // Running temporal magnitude average per bin (for Harmonic vs Percussive separation)
    std::vector<float> smoothMag(numBins, 0.0f);
    std::vector<float> prevMag(numBins, 0.0f);

    auto& vocals = outPack.stems[static_cast<std::size_t>(StemId::Vocals)].samples;
    auto& drums  = outPack.stems[static_cast<std::size_t>(StemId::Drums)].samples;
    auto& bass   = outPack.stems[static_cast<std::size_t>(StemId::Bass)].samples;
    auto& other  = outPack.stems[static_cast<std::size_t>(StemId::Other)].samples;

    const float binHz = sr / static_cast<float>(fftSize);
    const std::size_t progressStep = std::max<std::size_t>(1, numWindows / 25);

    for (std::size_t w = 0; w < numWindows; ++w) {
        if (onProgress && (w % progressStep == 0)) {
            const float p = 0.05f + 0.90f * (static_cast<float>(w) / static_cast<float>(numWindows));
            onProgress(p, tier == StemQualityTier::Studio ? "Studio HQ: спектральное разделение" : "Balanced: спектральное разделение");
        }

        const std::size_t startFrame = w * hopSize;
        for (std::size_t i = 0; i < fftSize; ++i) {
            const std::size_t idx = startFrame + i;
            if (idx < frames) {
                const float l = input.samples[idx * channels];
                const float r = (channels >= 2) ? input.samples[idx * channels + 1] : l;
                specL[i] = Complex(l * win[i], 0.0f);
                specR[i] = Complex(r * win[i], 0.0f);
            } else {
                specL[i] = Complex(0.0f, 0.0f);
                specR[i] = Complex(0.0f, 0.0f);
            }
        }

        fft(specL, false);
        fft(specR, false);

        // Compute bin-level soft masks for Bass / Vocals / Drums / Other
        std::vector<float> mag(numBins);
        for (std::size_t k = 0; k < numBins; ++k) {
            mag[k] = 0.5f * (std::abs(specL[k]) + std::abs(specR[k]));
        }

        for (std::size_t k = 0; k < numBins; ++k) {
            const float freq = static_cast<float>(k) * binHz;
            const Complex L = specL[k];
            const Complex R = specR[k];
            const Complex mid = 0.5f * (L + R);
            const Complex side = 0.5f * (L - R);

            const float mMag = std::abs(mid);
            const float sMag = std::abs(side);

            // Spectral flatness / local frequency smoothness (percussive hits are broadband across adjacent bins)
            const std::size_t kPrev = (k > 0) ? (k - 1) : 0;
            const std::size_t kNext = (k + 1 < numBins) ? (k + 1) : (numBins - 1);
            const float freqAvg = (mag[kPrev] + mag[k] + mag[kNext]) / 3.0f;

            // Temporal smoothness (harmonic tones persist over time; drums spike sharply)
            smoothMag[k] = 0.80f * smoothMag[k] + 0.20f * mag[k];
            const float onsetRatio = std::max(0.0f, mag[k] - prevMag[k]) / (mag[k] + 1e-6f);
            prevMag[k] = mag[k];

            const float percussiveScore = std::clamp(
                (onsetRatio * 1.35f) + (freqAvg / (smoothMag[k] + freqAvg + 1e-6f) - 0.45f) * 1.2f,
                0.0f, 1.0f
            );

            // 1. Bass weight: smooth roll-off between 140 Hz and 260 Hz
            float wBass = 0.0f;
            if (freq <= 140.0f) {
                wBass = 1.0f;
            } else if (freq < 260.0f) {
                wBass = 1.0f - (freq - 140.0f) / 120.0f;
            }
            // Kick transients in bass band share energy with drums
            const float wKickDrum = wBass * percussiveScore * 0.65f;
            wBass *= (1.0f - percussiveScore * 0.65f);

            // 2. Vocal weight: center-panned harmonic content in 190 Hz .. 7500 Hz
            float vBand = 0.0f;
            if (freq >= 190.0f && freq <= 7500.0f) {
                if (freq < 320.0f) {
                    vBand = (freq - 190.0f) / 130.0f;
                } else if (freq > 5500.0f) {
                    vBand = (7500.0f - freq) / 2000.0f;
                } else {
                    vBand = 1.0f;
                }
            }
            // Wiener-like center dominance: center energy^2 / (center^2 + side^2)
            const float m2 = mMag * mMag;
            const float s2 = sMag * sMag;
            const float centerDominance = (m2 > s2 * 1.15f) ? ((m2 - s2) / (m2 + s2 + 1e-10f)) : 0.0f;
            const float harmonicBoost = 1.0f - 0.7f * percussiveScore;
            const float wVocals = std::clamp(vBand * centerDominance * harmonicBoost * 1.35f, 0.0f, 1.0f);

            // 3. Drums weight: percussive broadband energy + kick drum component
            const float wDrums = std::clamp(wKickDrum + (1.0f - wBass) * percussiveScore * (1.0f - 0.6f * wVocals), 0.0f, 1.0f);

            // 4. Other weight: remaining harmonic/stereo instruments (normalize sum == 1.0)
            const float used = wBass + wVocals + wDrums;
            float normBass = wBass;
            float normVocals = wVocals;
            float normDrums = wDrums;
            float normOther = 0.0f;

            if (used > 1.0f) {
                const float inv = 1.0f / used;
                normBass *= inv;
                normVocals *= inv;
                normDrums *= inv;
                normOther = 0.0f;
            } else {
                normOther = 1.0f - used;
            }

            // Apply masks to L & R (vocals drawn primarily from mid channel to preserve stereo image of Other)
            const Complex vComp = mid * normVocals;
            const Complex remL = L - vComp;
            const Complex remR = R - vComp;
            const float remScale = (1.0f - normVocals > 1e-5f) ? (1.0f / (1.0f - normVocals)) : 0.0f;

            vSpecL[k] = vComp;
            vSpecR[k] = vComp;
            bSpecL[k] = remL * (normBass * remScale);
            bSpecR[k] = remR * (normBass * remScale);
            dSpecL[k] = remL * (normDrums * remScale);
            dSpecR[k] = remR * (normDrums * remScale);
            oSpecL[k] = remL * (normOther * remScale);
            oSpecR[k] = remR * (normOther * remScale);

            // Hermitian mirror for real-valued IFFT
            if (k > 0 && k < numBins - 1) {
                const std::size_t mk = fftSize - k;
                vSpecL[mk] = std::conj(vSpecL[k]);
                vSpecR[mk] = std::conj(vSpecR[k]);
                bSpecL[mk] = std::conj(bSpecL[k]);
                bSpecR[mk] = std::conj(bSpecR[k]);
                dSpecL[mk] = std::conj(dSpecL[k]);
                dSpecR[mk] = std::conj(dSpecR[k]);
                oSpecL[mk] = std::conj(oSpecL[k]);
                oSpecR[mk] = std::conj(oSpecR[k]);
            }
        }

        fft(vSpecL, true); fft(vSpecR, true);
        fft(bSpecL, true); fft(bSpecR, true);
        fft(dSpecL, true); fft(dSpecR, true);
        fft(oSpecL, true); fft(oSpecR, true);

        for (std::size_t i = 0; i < fftSize; ++i) {
            const std::size_t idx = startFrame + i;
            if (idx >= frames) {
                break;
            }
            const float scale = win[i] * olaNorm;
            const std::size_t base = idx * channels;

            vocals[base] += vSpecL[i].real() * scale;
            bass[base]   += bSpecL[i].real() * scale;
            drums[base]  += dSpecL[i].real() * scale;
            other[base]  += oSpecL[i].real() * scale;

            if (channels >= 2) {
                vocals[base + 1] += vSpecR[i].real() * scale;
                bass[base + 1]   += bSpecR[i].real() * scale;
                drums[base + 1]  += dSpecR[i].real() * scale;
                other[base + 1]  += oSpecR[i].real() * scale;
            }
        }
    }

    outPack.ready = true;
    if (onProgress) {
        onProgress(1.0f, tier == StemQualityTier::Studio ? "Готово (Studio HQ)" : "Готово (Balanced)");
    }
    return Result::success();
}

} // namespace

StemSeparator::StemSeparator(StemSeparationConfig config)
    : config_(std::move(config)) {}

bool StemSeparator::isOnnxBackendCompiled() const noexcept {
#ifdef OVERDOSE_WITH_ONNXRUNTIME
    return true;
#else
    return false;
#endif
}

Result StemSeparator::loadFromCache(const std::string& trackKey, StemPack& outPack) const {
    if (config_.cacheDir.empty()) {
        return Result::failure("Stem cache directory is not configured");
    }

    const auto trackCacheDir = config_.cacheDir / (trackKey + "_" + stemQualityName(config_.quality));
    if (!std::filesystem::exists(trackCacheDir)) {
        return Result::failure("No cached stems found for track key: " + trackKey);
    }

    bool anyLoaded = false;
    for (std::size_t i = 0; i < kStemCount; ++i) {
        const auto stemId = static_cast<StemId>(i);
        const auto stemPath = trackCacheDir / (std::string(stemName(stemId)) + ".wav");
        if (std::filesystem::exists(stemPath)) {
            const Result res = AudioDecoder::decodeWavFile(stemPath, outPack.stems[i]);
            if (!res.ok) {
                return res;
            }
            outPack.format = outPack.stems[i].format;
            anyLoaded = true;
        }
    }

    if (!anyLoaded) {
        return Result::failure("Stem cache directory exists but contains no WAV stems");
    }

    outPack.ready = true;
    return Result::success();
}

Result StemSeparator::saveToCache(const std::string& trackKey, const StemPack& pack) const {
    if (config_.cacheDir.empty()) {
        return Result::failure("Stem cache directory is not configured");
    }
    if (!pack.ready) {
        return Result::failure("Cannot cache uninitialized StemPack");
    }

    const auto trackCacheDir = config_.cacheDir / (trackKey + "_" + stemQualityName(config_.quality));
    std::error_code ec;
    std::filesystem::create_directories(trackCacheDir, ec);
    if (ec) {
        return Result::failure("Failed to create stem cache directory: " + ec.message());
    }

    for (std::size_t i = 0; i < kStemCount; ++i) {
        if (pack.stems[i].empty()) {
            continue;
        }
        const auto stemId = static_cast<StemId>(i);
        const auto stemPath = trackCacheDir / (std::string(stemName(stemId)) + ".wav");
        const Result res = AudioDecoder::writeWavFile(stemPath, pack.stems[i]);
        if (!res.ok) {
            return res;
        }
    }

    return Result::success();
}

Result StemSeparator::separate(
    const AudioBuffer& input,
    StemPack& outPack,
    const ProgressCallback& onProgress
) const {
    if (input.empty()) {
        return Result::failure("Cannot separate empty AudioBuffer");
    }

#ifdef OVERDOSE_WITH_ONNXRUNTIME
    if (!config_.modelPath.empty() && std::filesystem::exists(config_.modelPath)) {
        // Hook for external ONNX neural models (HTDemucs / MDX-Net) when model file is installed.
    }
#endif

    if (config_.quality == StemQualityTier::Eco) {
        return separateEcoDsp(input, outPack, onProgress);
    }
    return separateSpectralStft(input, outPack, config_.quality, onProgress);
}

} // namespace overdose
