# PROGRESS

- **HEAD ativo:** branch `master` após `03272e0` (auditoria técnica + validação cruzada multi-dispositivo fechadas).
- **Marcos recentes (esta rodada):**
  - `1f7f87d`: isolamento estrito de `GuestSysroot` contra bibliotecas do host (crítico no POCO Tango/HBT e Snapdragon 8 Elite 64-bit-only), correção de data race em `GuestArena::Unmap`, normalização `GL_BGRA8_EXT` em `glTexStorage3D`, null-safety JNI e build limpa com `-ParmbatWerror=true`.
  - `bcd1132`: preservação de `ActionBar` pós-reescrita DEX (`GuestActionBar`), `ACTION_MAIN`/`CATEGORY_LAUNCHER` no `Intent` guest (desbloqueou *AAAAXY* / Go Ebitengine) e re-enfileiramento de `JNI_OnLoad <= 0` (`JNI_ERR`).
  - `e7a5bf4`: tema ActionBar padrão a partir de `targetSdk >= 11` (desbloqueou *Scid on the go*) e exposição de `nativeLibraryDir` para Qt5 (`CACHE_VERSION = 56`).
  - `03272e0`: correção do recorte vertical nos chips `"Em foco"` / `"Selecionado"` da `ThemePreview` em celulares retrato.
- **Validação multi-dispositivo (mesmo APK Release R8):**
  - **AYN Thor** (Adreno 740, Android 13), **POCO X6 Pro** (Mali-G615, Android 16) e **HONOR Magic 7 Pro / Snapdragon 8 Elite** (Adreno 830, Android 17, **100% 64-bit-only**).
  - **Catálogo estrito 32-bit-only:** 21 APKs puros coletados do Thor (3 APKs com `arm64-v8a` rejeitados) + 14 novos jogos 32-bit-only do F-Droid (SDL1/SDL3, Godot 2D/3D, libGDX, GZDoom, Go/Ebitengine, Qt5).
  - **Resultados:** **6/6 selftests C++** passando em 8 Elite e POCO; `libtessella_exec.so` provado com ARMv7 PIE no 8 Elite (`EXIT=42`); **19/20 jogos** sem crashes nos 3 dispositivos (17 em menu/gameplay nos 3, 2 Gameloft no launcher de dados por `offlineLicenseCompat` desligado, 1 Qt5 `sudokunst` saindo limpo por `QtQuick.Controls`); **AOT (`static_recomp_full`)** e **Híbrido (`hybrid_auto`)** validados com 0 crashes no 8 Elite.
  - **UI:** retrato/paisagem, Liquid Glass ↔ Synthwave, PT-BR/EN/ES, Página do Jogo, Controles, Mapa AOT e Mods validados com 0 crashes nos 3 aparelhos.
- **Gate técnico & entregável final:**
  - JVM (`:app:testDebugUnitTest`): **35 suítes, 244 testes, 0 falhas, 0 pulados**.
  - Lint (`:app:lintDebug`, `:app:lintVitalRelease`) e Release R8 (`-ParmbatWerror=true`): **BUILD SUCCESSFUL**.
  - APK final assinado: [APK/versao-jogavel/tessella-release-1.0.0.apk](file:///home/dfdx047/AndroidStudioProjects/Tessella/APK/versao-jogavel/tessella-release-1.0.0.apk) (`15.495.246 bytes`, SHA-256 `7078d82ee7d9f937bb3044cdc042a6839330a28444876653a88775b19bf53c42`).
- **Relatório completo:** [REPORTS/NEON_AUDIT_MULTI_DEVICE.md](file:///home/dfdx047/AndroidStudioProjects/Tessella/REPORTS/NEON_AUDIT_MULTI_DEVICE.md).
