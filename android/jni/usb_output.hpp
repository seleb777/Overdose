#pragma once

#include "overdose/gapless_player.hpp"
#include <atomic>
#include <thread>

namespace overdose {

// The serial loader owns the UsbDeviceConnection until stop() has joined.
class UsbOutput {
public:
    explicit UsbOutput(GaplessPlayer& player) : player_(player) {}
    ~UsbOutput() { stop(); }
    int start(int fd, int endpoint, unsigned maxPacket);
    void stop() noexcept;
    void setGain(float db) noexcept;
    bool running() const noexcept { return running_.load(); }
    bool draining() const noexcept { return pending_.load() && running(); }

private:
    GaplessPlayer& player_;
    std::thread thread_;
    std::atomic<bool> running_{false}, pending_{false}, ready_{false};
    std::atomic<float> gain_{0.01f};
    std::atomic<int> error_{0};
    void stream(int fd, int endpoint, unsigned rate);
};

} // namespace overdose
