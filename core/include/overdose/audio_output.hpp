#pragma once

#include "overdose/types.hpp"

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace overdose {

class AudioEngine;

struct AudioOutputConfig {
    std::uint32_t sampleRate = 48000;
    std::uint16_t channels = 2;
    bool exclusiveMode = false;      // WASAPI Exclusive on Windows / AAudio Exclusive on Android
    std::string preferredDeviceName; // Optional substring match (e.g. "MOTU")
};

struct AudioOutputDeviceInfo {
    std::string name;
    bool isDefault = false;
};

class IAudioOutput {
public:
    virtual ~IAudioOutput() = default;

    virtual Result start(AudioEngine& engine, const AudioOutputConfig& config) = 0;
    virtual void stop() noexcept = 0;
    [[nodiscard]] virtual bool isRunning() const noexcept = 0;
    [[nodiscard]] virtual std::uint32_t activeSampleRate() const noexcept = 0;
    [[nodiscard]] virtual std::string activeDeviceName() const = 0;
};

#ifdef OVERDOSE_WITH_DESKTOP_AUDIO
class DesktopAudioOutput final : public IAudioOutput {
public:
    DesktopAudioOutput();
    ~DesktopAudioOutput() override;

    DesktopAudioOutput(const DesktopAudioOutput&) = delete;
    DesktopAudioOutput& operator=(const DesktopAudioOutput&) = delete;

    static std::vector<AudioOutputDeviceInfo> listPlaybackDevices();

    Result start(AudioEngine& engine, const AudioOutputConfig& config) override;
    void stop() noexcept override;
    [[nodiscard]] bool isRunning() const noexcept override;
    [[nodiscard]] std::uint32_t activeSampleRate() const noexcept override;
    [[nodiscard]] std::string activeDeviceName() const override;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
#endif

} // namespace overdose
