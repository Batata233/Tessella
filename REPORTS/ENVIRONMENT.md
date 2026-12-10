# Ambiente de build e validação

Registrado em 2026-12-10 (Fase 0).

## Host
- Linux 7.3.7-2-cachyos, 24 threads, 30 GiB RAM
- JDK 17 (`org.gradle.java.home`), Gradle wrapper 9.6.1, AGP 9.0.1, Kotlin Compose plugin 2.3.0
- Android SDK: platform 36, build-tools 36.0.0, NDK 29.0.14206865, CMake 3.30.3
  (o upstream fixa NDK 29.0.13113456 e CMake 3.31.6, ausentes nesta máquina; trocados por versões
  locais compatíveis, sem mudança de código)
- Sysroot bionic armeabi-v7a: extraído de `system-images;android-24;default;armeabi-v7a` r07
  (SHA-1 `3454546b…6033`) com `runtime/sysroot/tools/fetch-sysroot.sh`; arquivos conferidos
  contra `CHECKSUMS.txt`. A imagem fica em `build/lab/sdk` (ignorado pelo git).

## Baseline
- `./gradlew :app:assembleDebug` do armbat 0.2.1 (commit `794257a`) sem alterações de código:
  **BUILD SUCCESSFUL** (1m29s, build frio com Dynarmic).

## Dispositivos (adb devices -l)
| Aparelho | Transporte | SoC | Android | ABIs | Tela |
|---|---|---|---|---|---|
| AYN Odin 2 Mini | Wi-Fi `192.168.1.68:5555` (serial USB `9cf62eef`) | Snapdragon 8 Gen 2 (kalama) | 13 (API 33) | arm64-v8a, armeabi-v7a, armeabi | 1080x1920 @ 369 dpi |

O prompt cita "AYN Odin 2" e "AYN Thor". O desenvolvedor corrigiu: o aparelho de validação
desta sessão é **somente o AYN Odin 2 Mini**. Nenhum Thor está conectado; outros aparelhos que
aparecem no `adb devices` pertencem a outros projetos e não são usados.

## APKs 32-bit disponíveis para teste in-game
- Ravensword: Shadowlands 1.26 (`lib/armeabi-v7a` apenas, 554 MB) — do próprio desenvolvedor
- Gameloft Classics 20 Years 1.2.5 (`armeabi`, `armeabi-v7a`, `arm64-v8a`; o container usa v7a)
