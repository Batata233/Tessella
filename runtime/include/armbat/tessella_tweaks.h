// Tessella — ajustes por jogo lidos pelo HLE (destravar FPS, e próximos).
// Valores do processo inteiro: um processo hospeda um jogo por vez, e cada
// um é gravado pelo lado Java antes de o jogo começar.
#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <thread>

namespace armbat::tessella {

inline std::atomic<bool>& FpsUnlockFlag() {
    static std::atomic<bool> flag{false};
    return flag;
}

/** Se o limite de quadros do próprio jogo via eglSwapInterval é ignorado. */
inline bool FpsUnlocked() { return FpsUnlockFlag().load(std::memory_order_relaxed); }

inline void SetFpsUnlocked(bool on) { FpsUnlockFlag().store(on, std::memory_order_relaxed); }

inline std::atomic<int>& TargetFpsFlag() {
    static std::atomic<int> value{0};
    return value;
}

/** Trava real de FPS em eglSwapBuffers (0 = sem limite do container). */
inline int TargetFps() { return TargetFpsFlag().load(std::memory_order_relaxed); }

inline void SetTargetFps(int fps) {
    TargetFpsFlag().store(fps > 0 ? fps : 0, std::memory_order_relaxed);
}

inline std::atomic<std::uint64_t>& SwapCountFlag() {
    static std::atomic<std::uint64_t> count{0};
    return count;
}

inline std::uint64_t SwapCount() { return SwapCountFlag().load(std::memory_order_relaxed); }

inline void ResetSwapCount() { SwapCountFlag().store(0, std::memory_order_relaxed); }

inline std::uint64_t RecordSwap() {
    return SwapCountFlag().fetch_add(1, std::memory_order_relaxed) + 1;
}

/**
 * Conta o quadro apresentado e, se [TargetFps] > 0, aplica espera precisa no
 * steady_clock até o próximo instante de apresentação.
 */
inline std::uint64_t PaceFrame() {
    const std::uint64_t swaps = RecordSwap();
    const int target = TargetFps();
    thread_local std::int64_t t_next_frame_ns = 0;
    if (target <= 0) {
        t_next_frame_ns = 0;
        return swaps;
    }
    using Clock = std::chrono::steady_clock;
    const std::int64_t period_ns = 1'000'000'000LL / target;
    const auto now_tp = Clock::now();
    const std::int64_t now_ns =
        std::chrono::duration_cast<std::chrono::nanoseconds>(now_tp.time_since_epoch()).count();
    if (t_next_frame_ns == 0 || now_ns - t_next_frame_ns > period_ns * 4) {
        t_next_frame_ns = now_ns + period_ns;
        return swaps;
    }
    if (now_ns < t_next_frame_ns) {
        std::this_thread::sleep_until(Clock::time_point(std::chrono::nanoseconds(t_next_frame_ns)));
    }
    t_next_frame_ns += period_ns;
    return swaps;
}

/** Amostra a cadência real de apresentação a cada 5 segundos quando há tweak ativo. */
inline bool SampleSwapCadence(std::uint64_t total_swaps, double* out_fps, int* out_target,
                              bool* out_unlock) {
    const int target = TargetFps();
    const bool unlocked = FpsUnlocked();
    if (target <= 0 && !unlocked) {
        return false;
    }
    using Clock = std::chrono::steady_clock;
    static std::mutex mutex;
    static Clock::time_point last_time = Clock::now();
    static std::uint64_t last_swaps = 0;
    const auto now = Clock::now();
    const std::lock_guard lock(mutex);
    const auto elapsed_ms =
        std::chrono::duration_cast<std::chrono::milliseconds>(now - last_time).count();
    if (elapsed_ms < 5000) {
        return false;
    }
    const std::uint64_t delta = total_swaps >= last_swaps ? total_swaps - last_swaps : total_swaps;
    *out_fps = static_cast<double>(delta) * 1000.0 / static_cast<double>(elapsed_ms);
    *out_target = target;
    *out_unlock = unlocked;
    last_time = now;
    last_swaps = total_swaps;
    return true;
}

inline std::atomic<int>& MsaaFlag() {
    static std::atomic<int> value{0};
    return value;
}

inline std::atomic<int>& AnisotropyFlag() {
    static std::atomic<int> value{0};
    return value;
}

/** Amostras de MSAA forçadas na configuração EGL do jogo (0 = a do jogo). */
inline int Msaa() { return MsaaFlag().load(std::memory_order_relaxed); }
inline void SetMsaa(int samples) { MsaaFlag().store(samples, std::memory_order_relaxed); }

/** Filtro anisotrópico forçado nas texturas com mipmap (0 = o do jogo). */
inline int Anisotropy() { return AnisotropyFlag().load(std::memory_order_relaxed); }
inline void SetAnisotropy(int level) { AnisotropyFlag().store(level, std::memory_order_relaxed); }

}  // namespace armbat::tessella
