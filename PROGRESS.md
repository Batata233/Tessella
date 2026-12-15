# PROGRESS

- **HEAD ativo:** branch `master` após `5fbdcba` (auditoria multi-dispositivo + revalidação zero-trust das funcionalidades centrais fechadas).
- **Marcos recentes:**
  - `1f7f87d`: isolamento estrito de `GuestSysroot` contra libs do host, fix de data race em `GuestArena::Unmap`, normalização `GL_BGRA8_EXT` em `glTexStorage3D`, null-safety JNI e build limpa com `-ParmbatWerror=true`.
  - `bcd1132`: preservação de `ActionBar` pós-reescrita DEX, `ACTION_MAIN`/`CATEGORY_LAUNCHER` (desbloqueou *AAAAXY*) e re-enfileiramento de `JNI_OnLoad <= 0`.
  - `e7a5bf4`: tema ActionBar padrão desde `targetSdk >= 11` (desbloqueou *Scid on the go*) e exposição de `nativeLibraryDir` para Qt5 (`CACHE_VERSION = 56`).
  - `03272e0`: correção do recorte vertical nos chips `"Em foco"` / `"Selecionado"` da `ThemePreview` em celulares retrato.
  - `5948f26`: encaminhamento de `GenericMotionEvent` (analógicos/gatilhos `SOURCE_JOYSTICK`) e fallback de `KeyEvent` também para `hosted.activity` em jogos Java/Unity/SDL/Godot.
  - `5fbdcba`: persistência incremental atômica de `.hot` e `recomp_stats.json` após `profile_scans` periódicos (sobrevive a fechamento pelo Recents / LMK).
- **Validação zero-trust (Snapdragon 8 Elite 64-bit-only + POCO X6 Pro Mali-G615):**
  - **3 Motores (40 runs via UI, 0 crashes):** `dynamic_jit`, `static_recomp_full` (reuso de `static_index.bin` + até `125.000` blocos pré-traduzidos) e `hybrid_auto` (aprendizado `.hot` Run 1 → até `125.000` blocos pré-traduzidos Run 2, reduzindo fallback JIT em até `-50.193` blocos).
  - **Vídeo/Tela/FPS/Filtros (JIT e Estático):** Proporção (`era`, `panel`, `21:9`, `32:9`), Resolução (`Auto`, `720p`, `1080p`, `Nativa`), FPS Unlock (`eglSwapInterval(1) -> 0`), MSAA (`2x`/`4x` nativo + Java), Anisotrópico (`8x`/`16x`), Nitidez CAS e SMAA 1x comprovados por log + print nos dois modos.
  - **Controles (4 frentes):** pass-through físico (teclas + eixos `SOURCE_JOYSTICK`), mapeador gamepad→toque, overlay virtual com toque livre e editor visual via `SELECT+START` com persistência pós-`force-stop` validados nos dois aparelhos.
- **Gate técnico & APK final:**
  - JVM (`:app:testDebugUnitTest`): **35 suítes, 244 testes, 0 falhas, 0 pulados**; `:app:lintDebug`, `:app:lintVitalRelease` e `:app:assembleRelease -ParmbatWerror=true`: **BUILD SUCCESSFUL**.
  - APK final assinado: [APK/versao-jogavel/tessella-release-1.0.0.apk](file:///home/dfdx047/AndroidStudioProjects/Tessella/APK/versao-jogavel/tessella-release-1.0.0.apk) (`15.495.246 bytes`, SHA-256 `c39fc64326a89c3e6165e1bc5f3e43f984b62c4708662523ff90765108d0b203`).
- **Relatório completo:** [REPORTS/NEON_AUDIT_MULTI_DEVICE.md](file:///home/dfdx047/AndroidStudioProjects/Tessella/REPORTS/NEON_AUDIT_MULTI_DEVICE.md).
