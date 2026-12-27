#include "overdose/audio_output.hpp"
#include "overdose/audio_engine.hpp"

#include "miniaudio.h"

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstring>
#include <string>

namespace overdose {
namespace {

bool containsCaseInsensitive(const std::string& haystack, const std::string& needle) {
    if (needle.empty()) {
        return true;
    }
    auto toLower = [](unsigned char c) { return static_cast<char>(std::tolower(c)); };
    std::string h = haystack;
    std::string n = needle;
    std::transform(h.begin(), h.end(), h.begin(), toLower);
    std::transform(n.begin(), n.end(), n.begin(), toLower);
    return h.find(n) != std::string::npos;
}

} // namespace

struct DesktopAudioOutput::Impl {
    ma_context context{};
    bool contextInitialized = false;

    ma_device device{};
    bool deviceInitialized = false;

    AudioEngine* engine = nullptr;
    std::atomic<bool> running{false};
    std::uint32_t activeSampleRate = 0;
    std::string activeDeviceName;

    static void dataCallback(ma_device* device, void* output, const void* /*input*/, ma_uint32 frameCount) {
        auto* self = static_cast<Impl*>(device->pUserData);
        auto* outFloat = static_cast<float*>(output);
        if (self == nullptr || self->engine == nullptr) {
            std::memset(outFloat, 0, static_cast<std::size_t>(frameCount) * device->playback.channels * sizeof(float));
            return;
        }
        self->engine->render(outFloat, static_cast<std::size_t>(frameCount), device->playback.channels);
    }
};

DesktopAudioOutput::DesktopAudioOutput() : impl_(std::make_unique<Impl>()) {}

DesktopAudioOutput::~DesktopAudioOutput() {
    stop();
}

std::vector<AudioOutputDeviceInfo> DesktopAudioOutput::listPlaybackDevices() {
    std::vector<AudioOutputDeviceInfo> devices;
    ma_context ctx{};
    if (ma_context_init(nullptr, 0, nullptr, &ctx) != MA_SUCCESS) {
        return devices;
    }

    ma_device_info* playbackInfos = nullptr;
    ma_uint32 playbackCount = 0;
    if (ma_context_get_devices(&ctx, &playbackInfos, &playbackCount, nullptr, nullptr) == MA_SUCCESS) {
        devices.reserve(playbackCount);
        for (ma_uint32 i = 0; i < playbackCount; ++i) {
            devices.push_back(AudioOutputDeviceInfo{
                std::string(playbackInfos[i].name),
                playbackInfos[i].isDefault != MA_FALSE
            });
        }
    }

    ma_context_uninit(&ctx);
    return devices;
}

Result DesktopAudioOutput::start(AudioEngine& engine, const AudioOutputConfig& config) {
    stop();

    if (ma_context_init(nullptr, 0, nullptr, &impl_->context) != MA_SUCCESS) {
        return Result::failure("Failed to initialize miniaudio context");
    }
    impl_->contextInitialized = true;

    ma_device_id selectedId{};
    bool hasSelectedId = false;
    std::string chosenName = "System Default";

    ma_device_info* playbackInfos = nullptr;
    ma_uint32 playbackCount = 0;
    if (ma_context_get_devices(&impl_->context, &playbackInfos, &playbackCount, nullptr, nullptr) == MA_SUCCESS) {
        for (ma_uint32 i = 0; i < playbackCount; ++i) {
            const std::string devName(playbackInfos[i].name);
            if (!config.preferredDeviceName.empty()) {
                if (containsCaseInsensitive(devName, config.preferredDeviceName)) {
                    selectedId = playbackInfos[i].id;
                    hasSelectedId = true;
                    chosenName = devName;
                    break;
                }
            } else if (playbackInfos[i].isDefault != MA_FALSE) {
                chosenName = devName;
            }
        }
    }

    if (!config.preferredDeviceName.empty() && !hasSelectedId) {
        stop();
        return Result::failure("No playback device matching '" + config.preferredDeviceName + "' was found");
    }

    ma_device_config devCfg = ma_device_config_init(ma_device_type_playback);
    devCfg.playback.format = ma_format_f32;
    devCfg.playback.channels = config.channels;
    devCfg.sampleRate = config.sampleRate;
    devCfg.playback.shareMode = config.exclusiveMode ? ma_share_mode_exclusive : ma_share_mode_shared;
    devCfg.dataCallback = &Impl::dataCallback;
    devCfg.pUserData = impl_.get();
    if (hasSelectedId) {
        devCfg.playback.pDeviceID = &selectedId;
    }

    impl_->engine = &engine;

    const ma_result initRes = ma_device_init(&impl_->context, &devCfg, &impl_->device);
    if (initRes != MA_SUCCESS) {
        stop();
        return Result::failure("Failed to open playback device '" + chosenName +
                               "' (exclusive=" + std::string(config.exclusiveMode ? "true" : "false") +
                               ", ma_result=" + std::to_string(static_cast<int>(initRes)) + ")");
    }
    impl_->deviceInitialized = true;

    const ma_result startRes = ma_device_start(&impl_->device);
    if (startRes != MA_SUCCESS) {
        stop();
        return Result::failure("Failed to start playback device '" + chosenName +
                               "' (ma_result=" + std::to_string(static_cast<int>(startRes)) + ")");
    }

    impl_->activeSampleRate = impl_->device.sampleRate;
    impl_->activeDeviceName = chosenName;
    impl_->running.store(true, std::memory_order_release);
    return Result::success();
}

void DesktopAudioOutput::stop() noexcept {
    impl_->running.store(false, std::memory_order_release);
    if (impl_->deviceInitialized) {
        ma_device_uninit(&impl_->device);
        impl_->deviceInitialized = false;
    }
    if (impl_->contextInitialized) {
        ma_context_uninit(&impl_->context);
        impl_->contextInitialized = false;
    }
    impl_->engine = nullptr;
    impl_->activeSampleRate = 0;
    impl_->activeDeviceName.clear();
}

bool DesktopAudioOutput::isRunning() const noexcept {
    return impl_->running.load(std::memory_order_acquire);
}

std::uint32_t DesktopAudioOutput::activeSampleRate() const noexcept {
    return impl_->activeSampleRate;
}

std::string DesktopAudioOutput::activeDeviceName() const {
    return impl_->activeDeviceName;
}

} // namespace overdose
