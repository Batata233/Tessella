// Tessella — ajustes por jogo lidos pelo HLE (destravar FPS, e próximos).
// Valores do processo inteiro: um processo hospeda um jogo por vez, e cada
// um é gravado pelo lado Java antes de o jogo começar.
#pragma once

#include <atomic>

namespace armbat::tessella {

inline std::atomic<bool>& FpsUnlockFlag() {
    static std::atomic<bool> flag{false};
    return flag;
}

/** Se o limite de quadros do próprio jogo via eglSwapInterval é ignorado. */
inline bool FpsUnlocked() { return FpsUnlockFlag().load(std::memory_order_relaxed); }

inline void SetFpsUnlocked(bool on) { FpsUnlockFlag().store(on, std::memory_order_relaxed); }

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
