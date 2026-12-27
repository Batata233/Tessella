# Changelog

All notable releases of **Tessella** are documented in this file.

---

# v0.1-beta (build 1)

## Português (PT-BR)

- Primeira beta pública do **Tessella**, container e recompilador de jogos Android ARMv7 (32-bit) para dispositivos ARM64.
- Suporte completo do Android 10 ao Android 17 (API 29–37) com alinhamento ELF nativo de 16 KB (`-Wl,-z,max-page-size=16384`), compatibilidade `SYS_memfd_create` e proteções para Hidden APIs.
- Motor triplo de execução: **JIT Dinâmico**, **Híbrido Automático** (perfis quentes `TSHP` v2) e **Recompilação Estática AOT** (`tessella_map.json` + patch Dynarmic).
- Camada HLE nativa em C++20 (EGL, GLES 1.1/2.0/3.x, OpenSL ES, JNI, AAssetManager, AInputQueue, sensores) com melhorias gráficas (multiplicador de resolução, AF, SMAA, CAS, MSAA, limite de FPS e Unlock FPS).
- Instalador universal (`.apk`, `.xapk`, `.apks`, `.apkm`, `.zip`), reescritor DEX dinâmico com preservação de recursos de split APKs e camada de compatibilidade offline.
- Controles físicos, **TouchComposer** com editor visual sobre o jogo, Menu Rápido (`SELECT + L1`), scanner/congelador de memória (`INT8`, `INT16`, `INT32`, `INT64`, `FLOAT`) e sistema de mods (JSON/IPS, overlays e plugins ARM64).
- Interface Liquid Glass / Frosted Glass / Synthwave em Kotlin + Jetpack Compose com tradução 100% completa (PT-BR, EN, ES), atualizador automático com fallback para pré-releases e links oficiais na seção Sobre.
- Artefato assinado: `tessella-0.1-beta-1.apk` (`16.036.333 bytes`, SHA-256 `c46f562a3d032ac5415d408d701f0e0dd3ba18197eb98b63945a03c3244889a3`).

## English (EN)

- First public beta release of **Tessella**, an ARMv7 (32-bit) to ARM64 Android game container and binary recompiler.
- Broad Android 10 through Android 17 (API 29–37) support with 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`), API 29-safe `SYS_memfd_create` syscalls, and hardened Hidden API guards.
- Triple execution engine: **Dynamic JIT**, **Hybrid Auto** (`TSHP` v2 hot profiles), and **Static AOT Recompilation** (`tessella_map.json` + patched Dynarmic).
- Native C++20 HLE layer (EGL, GLES 1.1/2.0/3.x, OpenSL ES, JNI, AAssetManager, AInputQueue, sensors) with per-game graphics enhancements (resolution multiplier, AF, SMAA, CAS, MSAA, FPS cap, Unlock FPS).
- Universal package installer (`.apk`, `.xapk`, `.apks`, `.apkm`, `.zip`), dynamic DEX rewriter preserving split APK resources, and offline compatibility shims.
- Physical gamepad engine, **TouchComposer** with live drag-and-drop overlay editor, Quick Menu (`SELECT + L1`), live memory scanner/freezer (`INT8`, `INT16`, `INT32`, `INT64`, `FLOAT`), and non-destructive mod loader (JSON/IPS patches, overlays, ARM64 plugins).
- Liquid Glass / Frosted Glass / Synthwave Jetpack Compose UI with 100% EN/PT-BR/ES localization, pre-release-aware auto-updater, and official community links in Settings -> About.
- Signed artifact: `tessella-0.1-beta-1.apk` (`16,036,333 bytes`, SHA-256 `c46f562a3d032ac5415d408d701f0e0dd3ba18197eb98b63945a03c3244889a3`).

## Español (ES)

- Primera beta pública de **Tessella**, contenedor y recompilador binario de juegos Android ARMv7 (32-bit) para dispositivos ARM64.
- Compatibilidad completa desde Android 10 hasta Android 17 (API 29–37) con alineación ELF de 16 KB (`-Wl,-z,max-page-size=16384`), llamadas `SYS_memfd_create` compatibles con API 29 y protección contra restricciones de Hidden APIs.
- Triple motor de ejecución: **JIT Dinámico**, **Híbrido Automático** (perfiles calientes `TSHP` v2) y **Recompilación Estática AOT** (`tessella_map.json` + parche de Dynarmic).
- Capa HLE nativa en C++20 (EGL, GLES 1.1/2.0/3.x, OpenSL ES, JNI, AAssetManager, AInputQueue, sensores) con mejoras gráficas (escalado de resolución, AF, SMAA, CAS, MSAA, límite de FPS y Unlock FPS).
- Instalador universal (`.apk`, `.xapk`, `.apks`, `.apkm`, `.zip`), reescritor DEX dinámico que preserva recursos de split APKs y capa de compatibilidad offline.
- Motor de mando físico, **TouchComposer** con editor visual sobre el juego, Menú Rápido (`SELECT + L1`), escáner/congelador de memoria (`INT8`, `INT16`, `INT32`, `INT64`, `FLOAT`) y cargador de mods no destructivo (parches JSON/IPS, overlays y plugins ARM64).
- Interfaz Liquid Glass / Frosted Glass / Synthwave en Kotlin + Jetpack Compose con localización completa ES/EN/PT-BR, actualizador automático compatible con pre-releases y enlaces oficiales en Ajustes -> Acerca de.
- Artefacto firmado: `tessella-0.1-beta-1.apk` (`16.036.333 bytes`, SHA-256 `c46f562a3d032ac5415d408d701f0e0dd3ba18197eb98b63945a03c3244889a3`).
