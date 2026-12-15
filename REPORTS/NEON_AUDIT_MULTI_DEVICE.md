# Auditoria Técnica & Validação Multi-Dispositivo — Tessella

**Data:** 2026-12-15  
**Branch:** `master` (commits locais, sem `git push`)  
**APK Final (Release R8 assinado):** [`APK/versao-jogavel/tessella-release-1.0.0.apk`](file:///home/dfdx047/AndroidStudioProjects/Tessella/APK/versao-jogavel/tessella-release-1.0.0.apk)  
**Tamanho:** `15.495.246 bytes` (`14,78 MiB`)  
**SHA-256:** `c39fc64326a89c3e6165e1bc5f3e43f984b62c4708662523ff90765108d0b203`

---

## 1. Dispositivos Alvo Validados

| Dispositivo | Conexão ADB | SoC / GPU | Android | Suporte ABI do Hardware | Perfil |
|---|---|---|---|---|---|
| **AYN Thor** | `192.168.1.198:5555` | Snapdragon 8 Gen 2 (`kalama`) / Adreno 740 | Android 13 | `arm64-v8a`, `armeabi-v7a`, `armeabi` | Handheld paisagem (`1920x1080`) |
| **POCO X6 Pro 5G** | `192.168.1.212:5555` | MediaTek Dimensity 8300-Ultra (`duchamp`) / Mali-G615 MC6 | Android 16 | `arm64-v8a` + Tango/HBT (`/system/lib` presente) | Smartphone retrato (`1220x2712`) |
| **HONOR Magic 7 Pro (`PTP-N49`)** | `adb-AQCK024C17035586-iLE6hc._adb-tls-connect._tcp` | **Snapdragon 8 Elite** (`sun` / SM8750) / Adreno 830 | Android 17 | **100% 64-bit-only** (`arm64-v8a` apenas; zero AArch32 em hardware, `/system/bin/linker` ausente) | Smartphone retrato (`1280x2800`) |

---

## 2. Auditoria do Código & Bugs Ocultos Corrigidos

O diff de `third_party/dynarmic` foi conferido contra `third_party/patches/dynarmic-tessella-aot.patch` com **0 divergências**. Durante a auditoria estática, compilação com `-ParmbatWerror=true` e testes em hardware real, foram corrigidos 4 grupos de problemas estruturais em commits granulares:

1. **`1f7f87d` — `fix(runtime): isolate sysroot from host lib trees, fix arena race and JNI/GLES guards`**
   - **Isolamento estrito do sysroot 32-bit (`guest_sysroot.h/.cpp`):** normalização de barras duplicadas, mapeamento de `/system/lib` para o sysroot materializado e retorno de sentinela `.missing` para `.so` desconhecidos em `/system/lib*`, `/vendor/lib*`, `/product/lib*`, `/system_ext/lib*`, `/odm/lib*` e `/apex/*/lib*`, preservando `/apex/*/etc/` (tzdata/icu) e `/system/fonts/`. Evita vazamento para bibliotecas 32-bit do Tango/HBT no POCO X6 Pro e falhas por ausência de linker/libs no Snapdragon 8 Elite. Coberto por asserções novas em `tests/guest_probe_test.cpp`.
   - **Data race em `GuestArena::Unmap` (`guest_arena.cpp`):** `kept.reserve(mapped_.size() + 1)` movido para dentro do lock `ranges_mutex_`.
   - **GLES 3D texture format (`guest_gles.cpp`):** normalização de `GL_BGRA8_EXT -> GL_RGBA8` via `RgbaInternal()` em `glTexStorage3D` (equiparando a `glTexStorage2D`).
   - **Segurança JNI (`tessella_jni.cpp`) e `-Werror` (`guest_kernel.cpp`):** null-safety em `loadPlugins`, limite `std::min` em `setFileOverlay` e remoção do helper não utilizado `IsRegularFile`.

2. **`bcd1132` — `fix(launcher,jni): preserve ActionBar after DEX rewrite, set ACTION_MAIN intent, and requeue JNI_ERR OnLoad`**
   - **`GuestLauncher.kt`:** `GuestDexScan` passou a buscar também `Ldev/armbat/GuestActionBar;` (pois `GuestDex.prepare()` reescreve `getActionBar()` antes da varredura).
   - **`GuestLauncher.kt`:** `Intent` inicial da `Activity` guest passou a incluir `Intent.ACTION_MAIN` + `Intent.CATEGORY_LAUNCHER` — **desbloqueou *AAAAXY* (Go / Ebitengine)** nos 3 aparelhos.
   - **`guest_container.cpp` / `armbat_container.cpp`:** valores de retorno não-positivos (`<= 0`, incluindo `JNI_ERR = -1`) de `JNI_OnLoad` no preload em lote passaram a recolocar a biblioteca na fila para `System.loadLibrary`/`System.load` e limpar exceções pendentes.

3. **`e7a5bf4` — `fix(dex,launcher): enable ActionBar default theme from API 11 and expose unpacked nativeLibraryDir to Qt5`**
   - **`GuestLauncher.kt`:** tema padrão com ActionBar para activities sem tema explícito passou a valer a partir de `targetSdkVersion >= 11` (Honeycomb, antes `>= 14`) — **desbloqueou *Scid on the go*** nos 3 aparelhos.
   - **`GuestDex.kt`:** adicionado `Lorg/qtproject/qt5/android/` em `LIBRARY_LISTER_PACKAGES` (bump `CACHE_VERSION` `55 -> 56`), expondo o `nativeLibraryDir` real ao `QtLoader` e eliminando a falha `Can't find 'nulllibc++_shared.so'` em apps Qt5.

4. **`03272e0` — `fix(ui): prevent vertical clipping in stacked ThemePreview on portrait phones`**
   - **`ThemeCustomizer.kt`:** substituído `.aspectRatio(16f / 10f)` por `.heightIn(min = 240.dp)` com centralização natural no modo empilhado, eliminando o recorte vertical dos chips `"Em foco"` e `"Selecionado"` na prévia ao vivo em celulares retrato (confirmado antes/depois no HONOR Magic 7 Pro).

---

## 3. Validação Nativa (C++ Selftests + `libtessella_exec.so` em 64-bit-only)

### 3.1 Selftests Nativos `arm64-v8a` em Hardware Real
Todos os 6 executáveis nativos compilados com `-ParmbatWerror=true` passaram com **0 falhas** tanto no **Snapdragon 8 Elite (Adreno 830, Android 17)** quanto no **POCO X6 Pro (Mali-G615 MC6, Android 16)**:
- `armbat-selftest` — **PASS**
- `guest_probe_test` (incluindo isolamento de `GuestSysroot`) — **PASS**
- `gles_compressed_test` — **PASS**
- `gles_precision_test` — **PASS**
- `legacy_font_compat_test` — **PASS**
- `native_start_gate_test` — **PASS**

### 3.2 Subprocesso ARM32 via `libtessella_exec.so`
- **Binário ARMv7 PIE (`hello32`, compilado com NDK r29):**
  - Execução direta no **Snapdragon 8 Elite**: falha do kernel/linker (`not executable: 32-bit ELF file`, `EXIT=1`).
  - Execução via `libtessella_exec.so` no **Snapdragon 8 Elite** e **POCO X6 Pro**: saída exata `ARM32_EXEC_OK argc=2 arg1=emulated`, `EXIT=42`.
- **Motor de xadrez real ARM32 não-PIE (`critter-12-arm`, extraído de `org.scid.android_42.apk`):**
  - Execução direta no Snapdragon 8 Elite: `not executable: 32-bit ELF file` (`EXIT=1`).
  - Execução via `libtessella_exec.so`: rejeição limpa e diagnóstica (`is not position independent`, `EXIT=127`), pois o loader atual exige executáveis PIE (`ET_DYN`), como no Android 5.0+.

---

## 4. Inventário Estrito 32-bit-Only (Verificado via `unzip -l`)

### 4.1 Coleta do AYN Thor (`build/lab/bench_apks/thor_32bit_only/`)
Foram puxados 24 APKs do Thor. **21 passaram no filtro estrito 32-bit-only** e **3 foram rejeitados** por conterem `lib/arm64-v8a/`:

- **Rejeitados (contêm `arm64-v8a`, excluídos de todos os testes):**
  1. `com.gameloft.android.ANMP.GloftA3HM-1.5.4a.apk` (Brothers in Arms 3) — `['arm64-v8a', 'armeabi-v7a']`
  2. `com.gameloft.android.ANMP.GloftAGHM-1.7.6a.apk` (Asphalt Nitro) — `['arm64-v8a', 'armeabi-v7a']`
  3. `com.gameloft.android.ANMP.GloftNOHM-5.8.3c.apk` (N.O.V.A. Legacy) — `['arm64-v8a', 'armeabi-v7a']`

- **21 APKs puros 32-bit coletados do Thor:**
  1. `com.polarbit.rthunder2lite-1.0.16.apk` (`armeabi`, `x86`) — *sincronizado nos 3*
  2. `com.crescentmoongames.neonshadow-1.40.apk` (`armeabi-v7a`, `x86` + OBB 92 MB) — *sincronizado nos 3*
  3. `com.madfingergames.shadowgun-1.7.0.apk` (`armeabi-v7a`, `x86` + OBB 292 MB) — *sincronizado nos 3*
  4. `com.gameloft.android.GAND.GloftMCHP-3.4.2.apk` (`armeabi` + dados 154 MB) — *sincronizado nos 3*
  5. `com.gameloft.android.GAND.GloftAVHP-1.0.2.apk` (`armeabi-v7a` + dados 192 MB) — *sincronizado nos 3*
  6. `com.gameloft.android.GAND.GloftBPHP.ML-1.0.5.apk` (`armeabi-v7a` + dados 414 MB) — *sincronizado nos 3*
  7. `com.ea.game.fifa14_row-1.3.6.apk` (`armeabi`)
  8. `com.ea.game.realracing2_OTD_row-000851.apk` (`armeabi`)
  9. `com.eamobile.sims3_row_qwf-1.6.11.apk` (`armeabi`)
  10. `com.gameloft.android.AMAZ.GloftKRAS-1.1.6.apk` (`armeabi-v7a`)
  11. `com.gameloft.android.ANMP.Gloft9MHM-1.0.1.apk` (`armeabi-v7a`)
  12. `com.gameloft.android.ANMP.GloftA7HM-1.1.2h.apk` (`armeabi-v7a`)
  13. `com.gameloft.android.ANMP.GloftAMHM-1.2.3e.apk` (`armeabi-v7a`)
  14. `com.gameloft.android.ANMP.GloftASHM-1.2.8d.apk` (`armeabi-v7a`)
  15. `com.gameloft.android.ANMP.GloftCAHM-1.3.4d.apk` (`armeabi-v7a`, `x86`)
  16. `com.gameloft.android.ANMP.GloftM3HM-1.1.7g.apk` (`armeabi`, `armeabi-v7a`, `x86`)
  17. `com.gameloft.android.ANMP.GloftN3HM-1.0.7.apk` (`armeabi-v7a`, `x86`)
  18. `com.gameloft.android.ANMP.GloftSDHM-1.2.8d.apk` (`armeabi-v7a`)
  19. `com.gameloft.android.GAND.GloftA8SS-1.9.0f.apk` (`armeabi-v7a`)
  20. `com.gameloft.android.GAND.GloftN2HP-1.0.5.apk` (`armeabi-v7a`)
  21. `com.pixelherogames.xenos-1.0.apk` (`armeabi-v7a`)

### 4.2 Expansão F-Droid 32-bit-Only (`build/lab/bench_apks/fdroid_32bit/` — 14 jogos, zero `arm64-v8a`)
Todos os 14 baixados via `build/lab/fetch_32bit_only.py`, auditados com `unzip -l` e sincronizados nos 3 dispositivos:

| # | APK | Engine / Stack | ABIs | Qtd `.so` |
|---|---|---|---|---|
| 1 | `com.drodin.tuxrider_11.apk` | Native C/C++ + GLES 3D | `armeabi` | 1 |
| 2 | `net.asceai.meritous_2.apk` | SDL 1.2 + NDK | `armeabi` | 5 |
| 3 | `net.nullsum.freedoom_19.apk` | GZDoom + SDL + OpenAL | `armeabi-v7a` | 5 |
| 4 | `org.scid.android_42.apk` | Xadrez Java/NDK + ActionBar | `armeabi`, `armeabi-v7a`, `x86` | 3 |
| 5 | `org.pipoypipagames.towerjumper_13.apk` | Godot 3D | `armeabi-v7a` | 1 |
| 6 | `org.pipoypipagames.cowsrevenge_9.apk` | Godot 2D | `armeabi-v7a` | 1 |
| 7 | `ir.hsn6.tpb_2.apk` | Godot 2D | `armeabi-v7a` | 2 |
| 8 | `com.kaeruct.glxy_1.apk` | libGDX GLES2 | `armeabi`, `armeabi-v7a` | 4 |
| 9 | `com.xenris.liquidwarsos_11.apk` | Native C/GLES | `armeabi`, `armeabi-v7a` | 2 |
| 10 | `se.tube42.kidsmem.android_14.apk` | libGDX + FreeType | `armeabi`, `armeabi-v7a`, `x86` | 6 |
| 11 | `io.github.divverent.aaaaxy_108300343.apk` | Go / Ebitengine (`libgojni.so`) | `armeabi-v7a` | 1 |
| 12 | `org.wesnoth.Wesnoth_1192900001.apk` | SDL3 + 61 bibliotecas nativas | `armeabi-v7a` | 61 |
| 13 | `org.opensgolf.game_901.apk` | Native C++/GLES | `armeabi-v7a` | 1 |
| 14 | `de.asmw.sudokunst_2.apk` | Qt5 / QML | `armeabi-v7a` | 38 |

---

## 5. Matriz Comparativa Real (20 Jogos 32-bit-Only × 3 Dispositivos × JIT / AOT / Híbrido)

Todos os veredictos abaixo foram confirmados por **logcat + inspeção visual de screenshots** (`build/lab/multi_bench/`), com o mesmo APK Release R8 compilado:

| Jogo | Engine / ABI | AYN Thor (Adreno 740, A13) | POCO X6 Pro (Mali-G615, A16) | Snapdragon 8 Elite (Adreno 830, A17, 64-bit-only) | JIT vs AOT / Híbrido |
|---|---|---|---|---|---|
| **Tux Rider** | GLES 3D (`armeabi`) | PASS (3D menu, 0 crashes) | PASS (3D menu, 0 crashes) | PASS (3D menu, 0 crashes) | JIT OK; **AOT OK** no 8 Elite (0 crashes) |
| **Meritous** | SDL1 (`armeabi`) | PASS (render 2D, 0 crashes) | PASS (render 2D, 0 crashes) | PASS (render 2D, 0 crashes) | JIT OK nos 3 |
| **Freedoom** | GZDoom + OpenAL (`v7a`) | PASS (launcher/menu, 0 crashes) | PASS (launcher/menu, 0 crashes) | PASS (launcher/menu, 0 crashes) | JIT OK nos 3 |
| **Scid on the go** | NDK + ActionBar (`v7a`) | PASS (tabuleiro + ActionBar)* | PASS (tabuleiro + ActionBar)* | PASS (tabuleiro + ActionBar)* | JIT OK nos 3 (*desbloqueado por `bcd1132`+`e7a5bf4`) |
| **TowerJumper** | Godot 3D (`v7a`) | PASS (3D jogável, 0 crashes) | PASS (3D jogável, 0 crashes) | PASS (3D jogável, 0 crashes) | JIT OK; **AOT OK** no 8 Elite (`25.000` blocos em `992,7 ms`); **Híbrido OK** |
| **Cow's Revenge** | Godot 2D (`v7a`) | PASS (menu 2D, 0 crashes) | PASS (menu 2D, 0 crashes) | PASS (menu 2D, 0 crashes) | JIT OK nos 3 |
| **2 Player Battle** | Godot 2D (`v7a`) | PASS (menu 2D, 0 crashes) | PASS (menu 2D, 0 crashes) | PASS (menu 2D, 0 crashes) | JIT OK nos 3 |
| **GLXY** | libGDX (`v7a`) | PASS (menu GLES2, 0 crashes) | PASS (menu GLES2, 0 crashes) | PASS (menu GLES2, 0 crashes) | JIT OK; **AOT OK** no 8 Elite (`3.544` blocos em `113,3 ms`) |
| **Liquid Wars OS** | NDK GLES (`v7a`) | PASS (render ok, 0 crashes) | PASS (render ok, 0 crashes) | PASS (render ok, 0 crashes) | JIT OK nos 3 |
| **Candy Memory** | libGDX (`v7a`) | PASS c/ ressalva visual** | PASS (fundo preto limpo)** | PASS c/ ressalva visual** | JIT OK (**ver §7 sobre memória de textura não inicializada em Adreno) |
| **AAAAXY** | Go / Ebitengine (`v7a`) | PASS (0 crashes)* | PASS (0 crashes)* | PASS (0 crashes)* | JIT OK; **Híbrido OK** no 8 Elite (*desbloqueado por `bcd1132`) |
| **The Battle for Wesnoth** | SDL3 + 61 `.so` (`v7a`) | PASS (carrega 61 `.so`, 0 crashes) | PASS (carrega 61 `.so`, 0 crashes) | PASS (carrega 61 `.so`, 0 crashes) | JIT OK nos 3 |
| **OpenSGolf** | Native C++/GLES (`v7a`) | PASS (render após load ~25s) | PASS (render após load ~25s) | PASS (render após load ~25s) | JIT OK nos 3 |
| **sudokunst** | Qt5 / QML + 38 `.so` (`v7a`) | PARCIAL (`exit app 0`) | PARCIAL (`exit app 0`) | PARCIAL (`exit app 0`) | Carrega todas 38 `.so` + `QtActivity`, mas fecha limpo sem `QtQuick.Controls` (§7) |
| **Raging Thunder 2** | Polarbit 3D (`armeabi`) | PASS (3D, 0 crashes) | PASS (3D, 0 crashes) | PASS (3D, 0 crashes) | JIT OK; **AOT OK** nos 3 dispositivos (0 crashes) |
| **Neon Shadow** | Unity 3D (`v7a` + OBB) | PASS (3D, 0 crashes) | PASS (3D, 0 crashes) | PASS (3D, 0 crashes) | JIT OK; **AOT OK** nos 3; **Híbrido OK** no 8 Elite |
| **Shadowgun** | Unity 3D (`v7a` + OBB) | PASS (menu 3D, 0 crashes) | PASS (menu 3D, 0 crashes) | PASS (menu 3D, 0 crashes) | JIT OK; **AOT OK** nos 3; **Híbrido OK** no 8 Elite |
| **MC Sandstorm HD** | Gameloft PVRTC (`armeabi`) | PASS (vídeo/menu, 0 crashes) | PASS (vídeo/menu, 0 crashes) | PASS (vídeo/menu, 0 crashes) | JIT OK; **AOT OK** no 8 Elite (0 crashes) |
| **Avatar HD** | Gameloft (`v7a`) | PASS (menu/intro, 0 crashes) | LAUNCHER OK (pede dados/licença)*** | LAUNCHER OK (pede dados/licença)*** | JIT OK (***Thor já tinha `offlineLicenseCompat` ativo) |
| **MC2: Black Pegasus HD** | Gameloft (`v7a`) | PASS (menu 3D, 0 crashes) | LAUNCHER OK (pede dados/licença)*** | LAUNCHER OK (pede dados/licença)*** | JIT OK (***Thor já tinha `offlineLicenseCompat` ativo) |

**Resumo quantitativo:** **19/20 jogos** abriram e renderizaram com **0 crashes** nos 3 aparelhos (sendo **17/20** em tela de jogo/menu completo em todos os 3, **2/20** Gameloft no launcher de dados por `offlineLicenseCompat` padrão desligado no POCO/8 Elite, e **1/20** Qt5 encerrando limpo sem crash por módulo QML). Nos modos **AOT (`static_recomp_full`)** e **Híbrido (`hybrid_auto`)**, **100% dos títulos testados no Snapdragon 8 Elite (7 AOT + 4 Híbrido)** rodaram sem regressões ou crashes.

---

## 6. Validação de UI, Fluxos & Gate Final

- **Ciclo de UI nos 3 dispositivos (0 crashes em `logcat -b crash`):**
  - **Paisagem (AYN Thor) e Retrato (POCO X6 Pro & HONOR Magic 7 Pro 8 Elite):** Onboarding completo (`Passo 1` → `Passo 6: Começar a jogar`), Biblioteca, Configurações.
  - **Temas:** alternância ao vivo **Liquid Glass ↔ Synthwave ↔ Liquid Glass** nos 3 aparelhos, com prévia em retrato corrigida em `03272e0`.
  - **Idiomas:** alternância **PT-BR → English → Español → Português (Brasil)** verificada visualmente nos 3 dispositivos.
  - **Página do Jogo:** modos de execução (`JIT`, `Recompilação estática`, `Híbrido`), **Ajustes do jogo**, **Controles** (modo de entrada, remapeamento, zonas mortas e curvas), **Mapear jogo / Inspecionar Mapa AOT** e seção **Mods** verificados sem crashes.
- **Gate Gradle & Limpeza:**
  - `./gradlew :app:testDebugUnitTest`: **35 suítes, 244 testes, 0 falhas, 0 erros, 0 pulados**.
  - `./gradlew :app:lintDebug :app:lintVitalRelease`: **BUILD SUCCESSFUL**.
  - `./gradlew :app:assembleRelease -ParmbatWerror=true`: **BUILD SUCCESSFUL** (0 warnings C++, R8 ativo).
  - Todos os 3 dispositivos finalizados limpos (`am force-stop`, temporários removidos, `ZERO_ORPHANS` no `ps -A`, configurações do usuário intactas).

---

## 7. Limitações Pendentes (Honestas)

1. **`de.asmw.sudokunst` (Qt5 / QML):** após `bcd1132` e `e7a5bf4`, todas as 38 `.so` carregam, `JNI_OnLoad` sucede (`0x00010006`) e `QtActivity` inicializa o `QQmlApplicationEngine`, porém falha com `qrc:/main.qml:2:1: module "QtQuick.Controls" is not installed` e `Native registration unable to find class ' org/qtproject/qt5/android/QtNativeInputConnection '`, encerrando limpo (`exit app 0`). Exige investigação futura do carregador de `assets/android_rcc_bundle.rcc` no plugin Qt5.
2. **`se.tube42.kidsmem.android` (Candy Memory — artefato visual Adreno vs Mali):** renderiza botões e céu azul perfeitamente nos 3 dispositivos, sem erros GLES no logcat, mas a região inferior de textura/FBO não inicializada exibe ruído de memória GPU em Adreno (740 e 830) enquanto no Mali-G615 (POCO) fica preta sólida.
3. **`libtessella_exec.so` com binários ARM32 pré-Android 5.0 não-PIE:** rejeita corretamente `ET_EXEC` não-PIE (`critter-12-arm`) com mensagem clara (`is not position independent`); suporta executáveis ARMv7 PIE (`ET_DYN`).
4. **Navegação `Voltar` após troca de idioma nas Configurações em retrato:** ao trocar o idioma em `Configurações` nos celulares retrato, a recriação da activity faz o botão `<` sair para o launcher em vez de voltar para a Biblioteca (não há crash, mas merece ajuste de back stack em uma próxima rodada).
5. **Gameloft *Avatar HD* e *MC2* em instalações novas:** no POCO X6 Pro e no HONOR 8 Elite (com `offlineLicenseCompat` no padrão desligado), os dois títulos abrem o launcher limpo sem crash e solicitam verificação/dados adicionais, enquanto no Thor (com compatibilidade offline habilitada) entram direto no menu 3D.

---

## 8. Revalidação Zero-Trust das Funcionalidades Centrais (Snapdragon 8 Elite + POCO X6 Pro)

Todas as configurações abaixo foram ativadas **pela própria UI do Tessella** (*Página do jogo*, *Ajustes do jogo*, *Controles* e *Editor Visual In-Game* via acorde `SELECT+START` 1,25s) e validadas no **Snapdragon 8 Elite (HONOR Magic 7 Pro, Android 17, Adreno 830, 100% 64-bit-only)** e no **POCO X6 Pro (Dimensity 8300-Ultra, Android 16, Mali-G615 MC6)**.

### 8.1 Correções na Raiz Descobertas e Validadas nesta Rodada
1. **`5948f26` — `fix(input): forward gamepad motion and key events to hosted guest Activity`**
   - **Problema real encontrado:** em jogos não-`NativeActivity` (Unity, SDL, Godot, libGDX, Java `Activity`), `forwardControllerMotion` chamava apenas `deliverMotionQueue` (retornando `false` sempre que `native == false`), descartando eixos analógicos (`SOURCE_JOYSTICK`) no pass-through; e `forwardControllerKey` não fazia fallback para `hosted.activity.dispatchKeyEvent`.
   - **Correção e prova:** adicionado `deliverMotion` e `deliverKeyToActivity` com guarda anti-reentrância em `GuestLauncher.kt`. Revalidado em ambos os aparelhos com `controllerCompat: first gamepad axes event (action=2 source=16777232 device=-1) delivered to the archive (java)` e detecção ativa na Unity (`SHADOWGUN`).
2. **`5fbdcba` — `fix(aot): persist hot-block profile incrementally after periodic scans`**
   - **Problema real encontrado:** em `tessella_aot.cpp`, os perfis `.hot` e `recomp_stats.json` só eram gravados no `Flush()` de `onPause`/`onDestroy`; se o usuário fechasse o jogo pelo Recents ou o Android LMK matasse o processo `:guest`, o aprendizado do modo `hybrid_auto`/`static_recomp_full` era perdido.
   - **Correção e prova:** `OnSlice` passou a chamar `Flush()` (gravação atômica `.tmp` + `rename`) quando `profile_scans` (a cada 15s) adiciona novos blocos quentes. Revalidado no Snapdragon 8 Elite com `am force-stop` direto após 18s em `GLXY` (`hybrid_auto`), mantendo `recomp_stats.json` (`742 B`) e os dois arquivos `.hot` (`496 B` + `2396 B`) gravados em disco sem `onPause`.

### 8.2 Matriz Objetiva Zero-Trust (JIT · Estático AOT · Híbrido)

| Recurso | JIT (Dinâmico) | Estático (AOT) | Híbrido | Evidência (Log + Print) | Observações |
|---|---|---|---|---|---|
| **Motores de execução (4 jogos × 2 aparelhos = 40 runs via UI)** | **PASS** (0 crashes; sem artefatos AOT) | **PASS** (Run 1 gera `tessella_map.json` + `static_index.bin`; Run 2 reutiliza cache e pré-traduz `3.572`–`125.000` blocos) | **PASS** (Run 1 grava `.hot` + `profileScans`; Run 2 pré-traduz `61`–`125.000` blocos quentes e reduz fallback JIT em até `-50.193` blocos) | `build/lab/zero_trust/engines/{elite17,poco16}/summary.json` + 40 PNGs + logs (`SHADOWGUN` 8 Elite: AOT Run 2 `100.000` blocos, Híbrido Run 2 `125.000` blocos; `TowerJumper` Híbrido Run 2 `25.000` blocos) | Código ARM64 emitido não vai para disco (limite estrutural do Dynarmic com ponteiros de host); o cache persistente guarda análise estática (`static_index.bin`) e perfil quente (`.hot`), agora também salvo incrementalmente em `5fbdcba`. |
| **Proporção de tela (`era`, `panel`, `21:9`, `32:9`)** | **PASS** | **PASS** | Herda mesmo container | `build/lab/zero_trust/video/{elite17,poco16}/sg_*aspect*.png` + logs (`1280x720` → `1574x720`/`1600x720` → `1680x720` → `2560x720`, `glViewport` + mudança real de enquadramento nos 4 prints) | Idêntico entre `dynamic_jit` e `static_recomp_full` em ambos os aparelhos. |
| **Resolução virtual (`Auto`, `720p`, `1080p`, `Nativa`)** | **PASS** | **PASS** | Herda mesmo container | `build/lab/zero_trust/video/{elite17,poco16}/sg_*res*.png` + logs (`P720 1600x720`, `AUTO/P1080 2362x1080`/`2400x1080`, `NATIVE 2712x1220` / `2800x1280`) | Alteração real de `guest screen` / DPI / framebuffer em JIT e Estático. |
| **Desbloqueio de FPS (`fpsUnlock` + 120 Hz)** | **PASS** (fiação + `eglSwapInterval`) | **PASS** (fiação + `eglSwapInterval`) | Herda mesmo container | Logs POCO & 8 Elite: `fps: eglSwapInterval(1) -> 0 (destravado)` e `fps: measured 60.2 fps (target=0, unlock=1)` em JIT e Estático | Toggle chega intacto ao backend EGL nos dois modos. **Nota honesta:** *SHADOWGUN* mantém cadência interna de ~60 FPS mesmo com `eglSwapInterval(0)` e janela a 120 Hz. |
| **MSAA (`Off` → `2x` → `4x`, nativo + Java)** | **PASS** | **PASS** | Herda mesmo container | Logs `SHADOWGUN` (nativo): `msaa: 2/4 amostras forçadas (10 configurações)`; `GLXY` (Java `GLSurfaceView`): `msaa: 4 amostras forçadas (java)` em JIT e Estático | Guarda intencional desativa FBO 1x de pós-processamento quando MSAA está ativo (`image: sharpening/SMAA FBO 1x desabilitado porque MSAA está ativo`). |
| **Filtro Anisotrópico (`Off` → `8x` → `16x`)** | **PASS** | **PASS** | Herda mesmo container | Logs `SHADOWGUN` (GLES3): `anisotrópico (ctx=..., gles=3): pedido 8/16, driver até 16` idêntico em JIT e Estático | Aplicado via `glTexParameterf` e `glSamplerParameterf` com probe seguro por contexto EGL. |
| **Pós-processamento: Nitidez (FidelityFX CAS)** | **PASS** (com `MSAA=Off`) | **PASS** (com `MSAA=Off`) | Herda mesmo container | `build/lab/zero_trust/filters/{elite17,poco16}/sg_*sharpen.png` + logs (`image: offscreen frame`, `image: sharpening pass ready`, `image: sharpening the presented frame`); diff pixel a pixel vs Off: 8 Elite `72,5%` (JIT) / `79,7%` (AOT), POCO `71,7%` (JIT) / `86,0%` (AOT) | Em jogos `GLSurfaceView` puros (ex.: *GLXY*), `PresentNow()` não intercepta `EGL10.eglSwapBuffers` interno do framework Android — pós-processamento cobre engines nativas EGL e apps Java que chamam `eglSwapBuffers` no próprio DEX. |
| **Pós-processamento: SMAA 1x (3 passos)** | **PASS** (com `MSAA=Off`) | **PASS** (com `MSAA=Off`) | Herda mesmo container | `build/lab/zero_trust/filters/{elite17,poco16}/sg_*smaa.png` + logs (`image: smaa passes ready`, `image: smoothing the presented frame`); diff pixel a pixel vs Off: 8 Elite `22,3%` (JIT) / `54,8%` (AOT), POCO `43,2%` (JIT) / `80,9%` (AOT) | Pipeline completo de 3 passes ativo em Adreno 830 e Mali-G615 tanto em JIT quanto em Estático. |
| **Controles 1 — Pass-through físico nativo** | **PASS** (após `5948f26`) | **PASS** | **PASS** | `build/lab/zero_trust/controls/{elite17,poco16}/f1_passthrough_*` + revalidação `5948f26`: `controllerCompat: first gamepad key 20/23/96` (*Freedoom* + *SHADOWGUN*), `first gamepad axes event (source=16777232) delivered to the archive (java)` + banner nativo *"New gamepad detected"* dentro do *SHADOWGUN* | Corrigido na raiz em `5948f26` para entregar eixos `SOURCE_JOYSTICK` também a jogos Java/Unity/SDL/Godot. |
| **Controles 2 — Mapeador Gamepad → Toque** | **PASS** | **PASS** | **PASS** | `f2_touch_mapper_after_btnA_setup.png` (8 Elite + POCO): apertar `KEYCODE_BUTTON_A` físico abriu a tela `SETUP / CONTROLS` do *SHADOWGUN*; log `controles: primeiro toque entregue ao jogo 0 1 ponteiro(s) em 422,756 (pixels do guest)` + perfil com `deadzone` (`0.20`/`0.15`) e `invertX`/`invertY` | Alternância via tela *Controles* (`Mapear toque` / `TOUCH_MAPPING`) persistida em `/sdcard/Tessella/controls/<pkg>.json`. |
| **Controles 3 — Overlay Touch Virtual + Toque Livre** | **PASS** | **PASS** | **PASS** | `f34_overlay_editor_01_overlay_visible.png` (stick `MOVE` escala `1.15` opacidade `0.80` + botão `A` escala `1.20` opacidade `0.85`) + `02_after_free_touch.png` (toque fora dos botões abriu tela `ABOUT` do *SHADOWGUN*) | `OverlayHost` + `TouchComposer` preservam multitoque simultâneo e passam toques livres com conversão `GuestFit` para áreas letterbox. |
| **Controles 4 — Editor Visual In-Game + Persistência** | **PASS** | **PASS** | **PASS** | `f34_overlay_editor_04_editor_open.png` (aberto pelo acorde real `SELECT+START` 1,25s) → arraste do botão `A` → `Salvar` → `am force-stop` completo → `07_reopened_persisted.png`: botão `A` restaurado exatamente nas coordenadas salvas (8 Elite: `0.767, 0.471`; POCO: `0.765, 0.464`) | Troca de modos (`Direto` / `Mapear toque` / `Ambos`) por jogo validada sem conflito e sem crashes nos dois aparelhos. |
