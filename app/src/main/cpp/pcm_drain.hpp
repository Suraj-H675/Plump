#pragma once

#include <jni.h>

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <mutex>

namespace plump {

template<std::size_t Capacity>
jint drainPcm(JNIEnv* env, jshortArray destination, std::mutex& mutex,
              const std::array<int16_t, Capacity>& ring, std::size_t& read, std::size_t& pending) {
    if (!destination) return 0;
    const auto requested = static_cast<std::size_t>(env->GetArrayLength(destination));
    // Both AudioTrack pumps request 2048 PCM values. Larger diagnostics can
    // drain successive chunks without allocating in the frame producer's lock.
    std::array<jshort, 2048> samples;
    jint count;
    {
        std::lock_guard<std::mutex> lock(mutex);
        const auto available = std::min({requested, pending, samples.size()}) & ~std::size_t{1};
        for (std::size_t i = 0; i < available; ++i) {
            samples[i] = ring[read];
            read = (read + 1) % Capacity;
        }
        pending -= available;
        count = static_cast<jint>(available);
    }
    if (count != 0) env->SetShortArrayRegion(destination, 0, count, samples.data());
    return count;
}

}  // namespace plump
