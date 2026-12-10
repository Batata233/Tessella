# Tessella

**Rode jogos Android 32-bit (ARM) em aparelhos só-64-bit — com recompilação antecipada,
mods, controles físicos e uma interface nova.**
*Run 32-bit ARM Android games on 64-bit-only devices — with ahead-of-time translation,
mods, physical controls and a new interface.*

Tessella é um fork do [armbat](https://github.com/dima-xd/armbat) de dima-xd
(Apache-2.0). O núcleo do armbat — tradução A32→ARM64 pelo Dynarmic, o linker/libc
reais do Android 7 e o HLE de JNI/EGL/GLES/OpenSL — continua sendo a base; a
documentação original está em [docs/ARMBAT_README.md](docs/ARMBAT_README.md).

## O que o Tessella acrescenta

| Área | Recursos |
|---|---|
| **Motor** | Três modos, global ou por jogo: **JIT dinâmico**, **Híbrido automático** (perfil quente por papel de thread, pré-traduzido nas sessões seguintes) e **Recompilação estática** (índice de todo o código das `.so` pré-traduzido antes do jogo), com fallback automático para o JIT. |
| **Game Inspector** | Gera `tessella_map.json` por jogo: assets classificados, motor detectado, funções (`.dynsym`/`.symtab`) com endereços, uso de EGL/GLES/entrada/áudio, pontos de resolução. |
| **Mods** | `/sdcard/Tessella/mods/<pacote>/<mod>/mod.json`: patches binários (JSON/hex e IPS), overlay de assets e de arquivos, **hooks de função por plugins nativos ARM64**, ordem de carga e liga/desliga. Guia: [docs/MODDING_GUIDE.md](docs/MODDING_GUIDE.md). |
| **Controles** | Gamepad físico com remapeamento, zona morta, curva e inversão por jogo; mapeamento gamepad→toque com editor visual de arrastar-e-soltar; overlay de toque personalizável com perfis. |
| **Interface** | Kotlin + Compose + Material 3: estilos Liquid Glass, Frosted Glass (cor livre) e Synthwave (duas cores), vidro com desfoque real, 10 papéis de parede geométricos (5 animados), retrato e paisagem, navegação completa por D-pad/A/B, assistente de primeira execução. |
| **Idiomas** | Inglês, Português (Brasil) e Espanhol, detecção automática e seletor manual. |
| **Atualizador** | Verifica as releases do GitHub ao abrir, notifica, mostra o changelog no idioma ativo (abas para os outros), baixa com progresso, confere SHA-256 e instala. |

Arquitetura: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Requisitos

- Android 12 (API 31) ou mais novo, `arm64-v8a`.
- GPU com EGL e GLES 2.0+.
- Acesso a todos os arquivos (a biblioteca, saves e mods ficam em `/sdcard/Tessella/`).

## Pastas

```
/sdcard/Tessella/
  <pacote>-<versão>.apk        jogos importados
  android/data/<pacote>/       dados do jogo (o /sdcard/Android/data que ele vê)
  android/obb/<pacote>/        arquivos de expansão
  mods/<pacote>/<mod>/         mods (mod.json, assets/, files/, patches/, plugins/)
  controls/<pacote>.json       perfil de controles do jogo
  cache/<pacote>/              tessella_map.json, perfis do motor, relatórios
  logs/                        logs do container
```

## Compilar

```bash
# sysroot bionic do Android 7 (uma vez)
bash runtime/sysroot/tools/fetch-sysroot.sh
./gradlew :app:assembleDebug          # dev.dfd.tessella.debug
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease        # R8; assinatura via ANDROID_KEYSTORE etc.
```

Requer JDK 17, NDK 29.0.14206865 e CMake 3.30.3. O patch do Dynarmic
(`third_party/patches/dynarmic-tessella-aot.patch`) é aplicado pelo CMake.

## Validação

Resultados reais, aparelho e limitações conhecidas: [REPORTS/VALIDATION_REPORT.md](REPORTS/VALIDATION_REPORT.md).

## Licença e créditos

Apache-2.0 ([LICENSE](LICENSE)).
- [armbat](https://github.com/dima-xd/armbat) — dima-xd e colaboradores: o container inteiro.
- [Dynarmic](https://github.com/merryhime/dynarmic) (fork [dima-xd/dynarmic](https://github.com/dima-xd/dynarmic)) — tradutor ARM dinâmico (licença estilo 0BSD), com o patch de pré-tradução do Tessella.
- Sysroot do Android Open Source Project.
