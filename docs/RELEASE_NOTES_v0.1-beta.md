# Tessella v0.1-beta

First public beta release of **Tessella** — ARMv7 (32-bit) to ARM64 Android game container and JIT/AOT binary recompiler.

## Português (PT-BR)

### Novidades da v0.1-beta

- **Compatibilidade Ampliada (Android 10 ao 17 / API 29–37)**: Suporte completo desde o Android 10 até o Android 17 com alinhamento ELF nativo de 16 KB (`-Wl,-z,max-page-size=16384`), chamadas `SYS_memfd_create` compatíveis com Bionic API 29 e proteção reforçada contra restrições de Hidden APIs.
- **Motor Triplo (JIT Dinâmico, Híbrido Automático e AOT Estático)**: Tradução A32/Thumb para ARM64 via Dynarmic estendido com pré-tradução antecipada, perfis quentes por papel de thread (`TSHP` v2) e mapeamento pelo Game Inspector (`tessella_map.json`).
- **HLE Nativo em C++20 e Melhorias Gráficas**: Shims de plataforma embutidos (EGL, GLES 1.1/2.0/3.x, OpenSL ES, JNI, AAssetManager, AInputQueue, sensores), multiplicador de resolução, filtragem anisotrópica, SMAA, CAS, MSAA, limite de FPS e Unlock FPS.
- **Reescritor DEX Dinâmico e Instalador Universal**: Importação direta de `.apk`, `.xapk`, `.apks`, `.apkm` e `.zip` com preservação de recursos de split APKs (`resources.arsc`) e camadas de compatibilidade offline para títulos clássicos.
- **Controles, TouchComposer e Cheats ao Vivo**: Remapeamento completo de gamepads físicos, mapeamento gamepad-para-toque com editor visual sobre o jogo, Menu Rápido (`SELECT + L1`) e scanner/congelador de memória com suporte a `INT8`, `INT16`, `INT32`, `INT64` e `FLOAT`.
- **Mods Não Destrutivos e Plugins ARM64**: Patches binários em memória (JSON/hex e IPS), overlays de assets/arquivos e hooks por plugins nativos ARM64 sem modificar o APK original.
- **Interface Liquid Glass e Seção Sobre**: Interface em Kotlin + Jetpack Compose com 3 estilos visuais, 10 wallpapers geométricos, suporte total a D-pad/gamepad, tradução 100% completa (PT-BR, EN, ES), atualizador automático com fallback para pré-releases e links oficiais na aba Sobre.

### Verificação do Pacote

- **Arquivo**: `tessella-0.1-beta-1.apk`
- **Tamanho**: `16.036.333 bytes` (`15,29 MiB`)
- **SHA-256**: `c46f562a3d032ac5415d408d701f0e0dd3ba18197eb98b63945a03c3244889a3`
- **Assinatura**: RSA-4096 (APK Signature Scheme v2) — Certificado SHA-256: `6dd9eb54eebdd86daa74fb10bf68bc33b1b7f4dc09f510e001396024093d49b8`

### Comunidade e Links Oficiais

- YouTube: https://www.youtube.com/@DFDX47
- Discord: https://discord.gg/nXSANX9V6k
- Ko-fi: https://ko-fi.com/dfdx047
- GitHub: https://github.com/dfdx047/Tessella

## English (EN)

### Highlights in v0.1-beta

- **Broad Android Support (Android 10–17 / API 29–37)**: Full compatibility from Android 10 through Android 17 with strict 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`), API 29-safe `SYS_memfd_create` syscalls, and hardened Hidden API guards.
- **Triple Translation Engine (Dynamic JIT, Hybrid Auto, Static AOT)**: Patched Dynarmic A32/Thumb-to-ARM64 core with ahead-of-time precompilation, per-thread-role hot profiles (`TSHP` v2), and Game Inspector mapping (`tessella_map.json`).
- **Native C++20 HLE & Graphics Enhancements**: Embedded platform shims (EGL, GLES 1.1/2.0/3.x, OpenSL ES, JNI, AAssetManager, AInputQueue, sensors), per-game resolution scaling, anisotropic filtering, SMAA, CAS, MSAA, FPS cap, and Unlock FPS.
- **Dynamic DEX Rewriter & Universal Installer**: Direct import of `.apk`, `.xapk`, `.apks`, `.apkm`, and `.zip` packages preserving split APK `resources.arsc`, paired with offline compatibility shims for classic single-player titles.
- **Controls, TouchComposer & Live Memory Cheats**: Physical gamepad remapping, gamepad-to-touch mapping with live drag-and-drop overlay editor, In-Game Quick Menu (`SELECT + L1`), and live memory scanner/freezer supporting `INT8`, `INT16`, `INT32`, `INT64`, and `FLOAT`.
- **Non-Destructive Mods & ARM64 Plugins**: In-memory binary patches (JSON/hex and IPS), asset/file overlays, and ARM64 native plugin hooks without modifying original game APKs.
- **Liquid Glass UI & Community About Section**: Kotlin + Jetpack Compose UI with 3 visual styles, 10 geometric wallpapers, full D-pad/gamepad navigation, 100% EN/PT-BR/ES localization, pre-release-aware auto-updater, and official community links in Settings -> About.

### Package Verification

- **File**: `tessella-0.1-beta-1.apk`
- **Size**: `16,036,333 bytes` (`15.29 MiB`)
- **SHA-256**: `c46f562a3d032ac5415d408d701f0e0dd3ba18197eb98b63945a03c3244889a3`
- **Signature**: RSA-4096 (APK Signature Scheme v2) — Certificate SHA-256: `6dd9eb54eebdd86daa74fb10bf68bc33b1b7f4dc09f510e001396024093d49b8`

### Community & Official Links

- YouTube: https://www.youtube.com/@DFDX47
- Discord: https://discord.gg/nXSANX9V6k
- Ko-fi: https://ko-fi.com/dfdx047
- GitHub: https://github.com/dfdx047/Tessella

## Español (ES)

### Novedades en v0.1-beta

- **Compatibilidad Ampliada (Android 10 a 17 / API 29–37)**: Soporte completo desde Android 10 hasta Android 17 con alineación ELF de 16 KB (`-Wl,-z,max-page-size=16384`), llamadas `SYS_memfd_create` compatibles con Bionic API 29 y protección reforzada frente a restricciones de Hidden APIs.
- **Triple Motor de Traducción (JIT Dinámico, Híbrido Automático y AOT Estático)**: Traducción A32/Thumb a ARM64 basada en Dynarmic extendido con pretraducción anticipada, perfiles calientes por rol de hilo (`TSHP` v2) y mapeo mediante Game Inspector (`tessella_map.json`).
- **HLE Nativo en C++20 y Mejoras Gráficas**: Shims de plataforma integrados (EGL, GLES 1.1/2.0/3.x, OpenSL ES, JNI, AAssetManager, AInputQueue, sensores), escalado de resolución por juego, filtrado anisotrópico, SMAA, CAS, MSAA, límite de FPS y Unlock FPS.
- **Reescritor DEX Dinámico e Instalador Universal**: Importación directa de `.apk`, `.xapk`, `.apks`, `.apkm` y `.zip` conservando los recursos (`resources.arsc`) de split APKs, junto con shims de compatibilidad offline para títulos clásicos.
- **Controles, TouchComposer y Trucos en Vivo**: Remapeo de mandos físicos, mapeo gamepad-a-táctil con editor visual sobre el juego, Menú Rápido (`SELECT + L1`) y escáner/congelador de memoria compatible con `INT8`, `INT16`, `INT32`, `INT64` y `FLOAT`.
- **Mods No Destructivos y Plugins ARM64**: Parches binarios en memoria (JSON/hex e IPS), overlays de assets/archivos y hooks mediante plugins nativos ARM64 sin alterar los APKs originales.
- **Interfaz Liquid Glass y Sección Acerca de**: Interfaz en Kotlin + Jetpack Compose con 3 estilos visuales, 10 fondos geométricos, navegación completa con cruceta/mando, localización completa en ES/EN/PT-BR, actualizador automático compatible con pre-releases y enlaces oficiales en Ajustes -> Acerca de.

### Verificación del Paquete

- **Archivo**: `tessella-0.1-beta-1.apk`
- **Tamaño**: `16.036.333 bytes` (`15,29 MiB`)
- **SHA-256**: `c46f562a3d032ac5415d408d701f0e0dd3ba18197eb98b63945a03c3244889a3`
- **Firma**: RSA-4096 (APK Signature Scheme v2) — Certificado SHA-256: `6dd9eb54eebdd86daa74fb10bf68bc33b1b7f4dc09f510e001396024093d49b8`

### Comunidad y Enlaces Oficiales

- YouTube: https://www.youtube.com/@DFDX47
- Discord: https://discord.gg/nXSANX9V6k
- Ko-fi: https://ko-fi.com/dfdx047
- GitHub: https://github.com/dfdx047/Tessella
