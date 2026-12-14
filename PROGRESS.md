# PROGRESS

## 2026-12-13 — Fase 4: Editor de Controles ao Vivo, Sensibilidade/Câmera e Mapa AOT Estruturado

- **Commit 1 (`c70d7f3`)**: `AxisSettings` recebe `sensitivityX`/`sensitivityY` independentes, `TouchTarget` recebe `recenter` para `CAMERA_DRAG` com proteção anti-tranco (`MAX_CAMERA_DT_MS=64 ms`) e margem de borda (`2 px`); `ControlEditor` expõe tuning X/Y + deadzone + curva + preset **FPS Dual-Stick** em um toque sobre o jogo (`AxisMathTest`, `InputMapperTest`, `ProfileJsonTest` verdes).
- **Commit 2 (`373fb5c`)**: `AotMapSummary.kt` classifica `tessella_map_summary.json` / `tessella_map.json` por lib, blocos Thumb/ARM, JNI (`JNI_OnLoad`, `Java_*`), Render (`eglSwapBuffers`, `glDraw*`) e Input/Timers (`AInputQueue*`, `AMotionEvent*`, clocks/sleeps) sem afetar `dynamic_jit`; seção **Mapa AOT** + visualização/cópia/exportação JSON em `GameSettingsScreen` e atalho em `GamePageScreen` (`AotMapSummaryTest` verde).
- **Gate & Validação no AYN Thor**: `222` testes unitários JVM verdes (`0` falhas, `0` skipped, `0` avisos novos). Em **MC Sandstorm HD** (Missão 1), o `ControlEditor` aplicou o Preset FPS ao vivo e salvou sem reiniciar (`build/lab/ui/control-editor-live.png`, `glDrawElements=59916`, `0` faults). O **Mapa AOT** exibiu `libsandstorm.so` (`17.874` funções, `83.910` blocos, `Java_* (22)`, `glDrawArrays`/`glDrawElements`) em `build/lab/ui/aot-map-inspector.png`.

## 2026-12-13 — Fase 3: Configurações Globais, Monitor de Hardware Arrastável e Menu Lateral In-Game

- **Commit 1 (`a64513a`)**: Herança global `override(pkg) ?: global()` em `GuestScreen`/`GuestController`/`GuestLicense`/`GuestNetwork`/`GuestImage`/`EngineSettings`/`HardwareMonitorSettings` (com `.commit()` entre processos); `SettingsScreen` e `GameSettingsScreen` com herança `Global (<valor>)` e reset para global (`SettingsInheritanceTest` verde).
- **Commit 2 (`811d26e`)**: Monitor de Hardware rootless (`HardwareTelemetry` + `HardwareMonitorOverlay`, sampling 500 ms com `SwapCount()` JNI, `/proc/self/stat`, bateria/potência, térmica API 29+/30+ e probe único sysfs KGSL/Mali com fallback silencioso), arrastável com layouts Horizontal/Vertical (`HardwareTelemetryTest` verde).
- **Commit 3 (Menu Lateral In-Game)**: `InGameOverlayHost` + `InGameDrawer` sobre `stageRoot` (abertura via `KEYCODE_BACK`, alça discreta de borda ou `SELECT+L1`), pass-through total fora do HUD/alça, seção Ao Vivo (`targetFps`, `fpsUnlocked`, monitor, Editar Controles, Sair) e seção Requer Reinício com `"Aplicar e reiniciar"` (`InGameMenuStateTest` verde).
- **Gate & Validação no AYN Thor**: `214` testes unitários JVM verdes (`0` falhas, `0` avisos novos); no Thor, **Neon Shadow** validou arrasto do HUD Horizontal (`62 FPS`), abertura do Menu Rápido, queda ao vivo `60 → 30.0 fps` sem reiniciar (`SwapCadence`) e modo Vertical (`30 FPS`, `33.6 ms`); **MC3** validou HUD (`119 FPS`, `8.4 ms`, `GPU 23%`) + Menu Rápido (`0` faults/crashes).

## 2026-12-13 — Fase 2: Gameplay 3D MC3/Sandstorm, FPS Limiter, EGL14 MSAA e AOT limpo (relatório §9.14)

- **Commit 1 (`launchMode`)**: `GuestLauncher` implementa `singleTop`/`singleTask`/`singleInstance` (`onNewIntent` sem duplicar Activity); MC3 passa da cutscene para Missão 1 em 3D no Thor (`build/lab/mc3/ingame-post-cutscene.png`, **0 faults**).
- **Commit 2 (Touch + GLES 1.1)**: `GuestMotionEvent` + `TouchComposer` compacto (`0..31`) eliminam `IllegalArgumentException` em Sandstorm Missão 1 (`build/lab/sandstorm/ingame-fixed.png`); core ES1/ES2 via `GlForVersion` e `ForceAnisotropy` por contexto (`gles_compressed_test` `PASS (0 failures)`). Listras horizontais em palmeiras distantes do Sandstorm registradas como artefato aberto.
- **Commit 3 (FPS/MSAA/AOT)**: `TargetFps`/`PaceFrame()` limita swaps em HLE/Java-EGL, `EGL14` MSAA + bypass do sharpening 1x, e `tessella_aot.cpp` exclui blocos pré-compilados de `.hot` e dispensa threads de áudio (`FMODAudioDevice`) com orçamento `1500 ms`/`25k` em `StaticFull` (`dynamic_jit` padrão).
- **Validação**: `201` testes JVM verdes (`0` falhas), `guest_probe_test` + `gles_compressed_test` verdes no Thor; Neon Shadow `--ei targetFps 30` mediu exatamente **30.0 fps** e `hybrid_auto` gerou `.hot` limpo sem travar FMOD.

## 2026-12-13 — Dead Space (1.2.0): `cacheDir` POSIX em `native-host` e cena 3D no Thor (relatório §9.13)

- **Causa raiz**: `Arm32Bridge` cria `$TMPDIR/arm32-cpuinfo-XXXXXX`, chama `unlink` com
  `fd` aberto e exige `st_nlink == 0`; em `/sdcard` (FUSE), o `.fuse_hidden` quebrava o
  `ARMv7 cpuinfo selfcheck`.
- **Fix genérico (`GuestLauncher.kt`)**: em modo `native-host`, `GuestContext.getCacheDir()`
  e `getCodeCacheDir()` apontam para `host.{cacheDir,codeCacheDir}/guest/<pkg>` (ext4/f2fs
  privado), mantendo `externalCacheDir` e todos os jogos 32-bit inalterados.
- **Gate**: `./gradlew :app:assembleDebug :app:testDebugUnitTest` verde (`193` testes, `0` falhas,
  incluindo `GuestCacheDirTest`).
- **Thor (`deadspace-v2`)**: `ARMv7 cpuinfo selfcheck uid=10135 result=PASS`,
  `DeadSpaceGLES3: OpenGL ES 3.2`, menu `//Select Difficulty` → cena 3D em tempo real
  com texturas corretas e **0 faults** (`build/lab/deadspace/gameplay.png`).

## 2026-12-13 — MC3: `isInstallScreen` estrutural, `drmNativeStart` por manifest e menu 3D no Thor (relatório §9.12)

- **Fixes genéricos**: `GuestDex.kt` (v51) torna `isInstallScreen(method)` estrutural
  (exige `setContentView`/`addContentView`, preserva `Dialog.dismiss()`);
  `GuestLicense.drmNativeStart()` resolve a activity alvo pelo manifest (`GL2JNIActivity`
  ou `MAIN`/`LAUNCHER`) evitando relançar se já viva na pilha; `GuestLauncher.kt` fecha
  diálogos órfãos da activity destruída em `destroyHosted()` e suporta `REORDER_TO_FRONT`/`CLEAR_TOP`.
- **Gate**: `./gradlew :app:assembleDebug :app:testDebugUnitTest` verde (`190` testes, `0` falhas),
  com cobertura `dexlib2` para `installer/s.run()` e resolução de manifest.
- **Thor (`mc3-v2`)**: modal `"Verificando licença..."` eliminado (`v2-title.png`),
  `0` `ActivityNotFoundException`, menu 3D interativo (`CAMPANHA`/`MULTIJOGADOR`,
  `glDrawElements=169167`, `0` faults, `build/lab/mc3/gameplay.png`).
- **Smoke 9mm HD**: `skipInstaller` sem regressão (`skipInstaller` → `MyVideoView` → `GLGame`).

## 2026-12-13 — MC Sandstorm HD: handoff pós-intro e menu interativo validados no Thor (relatório §9.11)

- **Build testado (`7db7e53`)**: lançado no Thor (`192.168.1.198:5555`) com
  `--es license on --es controller native --es mode dynamic_jit`.
- **Intro & foreground**: `GuestTask.moveTaskToBack(true)` absorvido para
  `Sandstorm` na ida para `MyVideoView` (`MediaPlayerNative` info `(3, 0)`).
  Toque revelou `id/skip` (`[883,916][1037,1053]`), fechando `MyVideoView` com
  handoff limpo de volta para `com.gameloft.android.GAND.GloftMCHP.Sandstorm`.
- **Menu & render**: tela de título e menu principal interativo (`НОВАЯ ИГРА`,
  `ВЫБОР УРОВНЯ`, `СЕТЕВАЯ ИГРА`, `ВЫХОД`) renderizados com texturas intactas
  (`glDrawElements=13861`, `glDrawArrays=15`, `glGenTextures=6`,
  `glTexImage2D=15`, `glBindTexture=6625`, 0 faults).
- **Evidência**: `build/lab/sandstorm/gameplay.png` e `/data/local/tmp/sandstorm-v5.log`.

## 2026-12-13 — Avatar HD: texturas S3TC/DXT corrigidas via decodificador SW + dispatch GLES 1.x (relatório §9.10)

- **Causa raiz**: `libavatar.so` (`GLES11Texture::Load`) envia todas as
  texturas via `glCompressedTexImage2D` em S3TC (`0x83f0` DXT1 / `0x83f2` DXT3 /
  `0x83f3` DXT5) sob contexto GLES 1.1 e apaga qualquer textura com
  `glGetError() != 0` (`glGenTextures=56`, `glDeleteTextures=57`).
- **Fix genérico (`runtime/src/hle/guest_gles.cpp`, `hle.h`)**: decodificador SW
  `DecodeCompressedTexture` (ETC1 + DXT1/DXT3/DXT5 → RGBA8888 sob `TightUnpack`)
  e dispatch consciente de versão (`GlForVersion` → `libGLESv1_CM` quando
  `CurrentContextVersion() == 1`) em uploads, queries e `glGetError`.
- **Gate & Thor**: `./gradlew :app:assembleDebug :app:testDebugUnitTest` verde
  (`187` testes, 0 falhas); `gles_compressed_test` (17 checks, 0 falhas) e
  `guest_probe_test` (0 falhas) no Thor. Avatar HD mantém 55/56 texturas vivas
  (`glBindTexture=9465`, `glDeleteTextures=1`) com menu 3D e UI texturizados
  (`build/lab/avatar/gameplay-textured.png`); N.O.V.A. 3 sem regressão.

## 2026-12-12 — Avatar HD: in-game com texturas brancas; corrida nativa corrigida (relatório §9.9)

- **v49**: `videoFocusChanged` absorve o `onWindowFocusChanged` do vídeo de
  intro (a task não vai mais pro back no handoff vídeo→`Avatar`).
- **Causa real do "volta pra home"**: SIGSEGV do guest em `ScanClientIndices`
  (`glDrawElements` race: loader munmapando o buffer enquanto o renderer
  desenha). Fix: `BeginGuestReadProbe`/`EndGuestReadProbe` — fault sob probe
  descarta o draw e não mata o container.
- **Thor v12**: guest vivo em foreground, renderer rodando (17k+
  `glDrawElements`), menu interativo próprio; texturas renderizam branco
  (obstáculo estrutural novo = ciclo dedicado seguinte).
- Gate: `BUILD SUCCESSFUL`, 180 testes verdes; `build/lab/avatar/gameplay.png`.

## 2026-12-12 — Avatar HD: gate do installer quebrado; handoff para a activity do jogo (relatório §9.8)

- **Três armadilhas decodificadas do bytecode**: `e(29)` re-exibe a pergunta
  (loop v6), `e(21)` redireciona para 23 (`.bl`/`.o`), o launch espera `.u`
  (foco de janela nunca devolvido).
- **Fix só runtime**: `skipUpdateCheck` escreve `l=21` direto + restaura
  guards `.U`/`.o` + limpa `.u` (6 re-limpezas) + dump de estado;
  `skipInstallerDialog` somente-log. 179 testes verdes.
- **Thor v10**: `l=21` → handoff `GameInstaller→Avatar→MyVideoView→Avatar`,
  lifecycle completo, contexto GL + 784 `glDrawArrays` — o jogo roda sob o
  tradutor; gate do installer quebrado.
- **Limite**: após o handoff a UI do guest sai do foreground sem crash
  (9 live/6 blocked); stall na activity `Avatar` = ciclo dedicado seguinte.
- Árvore de dados restaurada no aparelho (324 arquivos, bate com o zip).

## 2026-12-12 — GT2 pós-`onAllow` documentado + Avatar `pack.info` presente (relatório §9.6-9.7)

- **GT2 causa exata**: `ao.a(I)` reconcilia a fila `DownloadComponent` com a
  resposta LVL e encaminha à etapa de download/verificação do guest; offline a
  etapa nunca recebe tarefas (workers parked em futex por tarefa, main em
  `svc 125`) porque o modelo de resposta vem do caminho de licença ignorado.
  Fix limpo = fabricar resposta/completion do downloader = ciclo dedicado.
- **Avatar**: `pack.info` **existe** (15,9 KB binário, `DataInputStream`); o
  gate é o check de completude/versão com `version` vazio (0 bytes). RE do
  formato/ writer do `version` é o ciclo dedicado seguinte.
- Commit `70424fc` (ciclo LVL: `codedAllowSlot` + 2 testes, 176 verdes).

## 2026-12-12 — GT2 ciclo dedicado: callback LVL só-coded mapeado e disparando (relatório §9.2)

- **Slot allow mapeado pelo bytecode** de `installer.ao`: `a(I)` = allow/sucesso
  (remove `main`/`patch` da fila de download + grava `TimeStamp`), `b(I)` =
  onError (`sparse-switch` → tela de erro), `c(I)` = terceiro slot.
- **Fix**: `fireValid` + `codedAllowSlot` — alvo sem void no-arg que implementa
  interface de `com.google.android.vending.licensing.*` dispara `a` com
  `POLICY_LICENSED`; slot de erro nunca disparado às cegas. 2 testes novos.
- **Thor v6**: `LVL success fired (…installer.ao.a())` — fix confirmado. Mas o
  guest congela idêntico ao v5 (`calls=44614`, 6 threads futex): o LicenseChecker
  **não** era o bloqueio da progressão; obstáculo seguinte = progressão do
  installer (fila de download/OBB guest-host), ciclo dedicado.
- Gate: `BUILD SUCCESSFUL`, testes verdes (174+2).

## 2026-12-12 — Lote 6 jogos: Neon Shadow IN GAME + diagnóstico fino dos gates (relatório §9)

- **Neon Shadow in-game**: menu → tap NEW GAME → prólogo in-game, 0 faults
  (`build/lab/neonshadow/v6-ingame.png`). 3/6 in-game (RR2, NOVA3, Neon).
- **GT2**: installer spinner = callback LVL obfuscado `installer.ao` só-coded
  (`a/b/c(I)V`, nenhum no-arg) → `fireValid` não reconhece; mapear slot "allow"
  antes de disparar (RE dedicado). Sem espera de rede no host.
- **Sandstorm**: o vídeo INICIA (codecs vorbis/aac do host sobem); falta codec de
  vídeo / `onCompletion`; tap não pula a intro (v3). Stand-in de `VideoView` é
  alternativa.
- **Avatar**: gate valida `pack.info` (CRC32 por arquivo) ausente na ingestão.
- Gate: `BUILD SUCCESSFUL`, 174 testes verdes. Relatório §9 consolidado.

## 2026-12-12 — Lote 6 jogos: fase de correções fechada (relatório §8)

- **Fixes de runtime:** `KILL_BACKGROUND_PROCESSES` no manifest; `undeclaredArchiveActivity()`
  (classe no dex fora do manifest → ActivityInfo default); loader no bulk load
  (`loadArchive(..., loader)` + `RegisterExports` antes do `LoadApk`); fallback
  `GuestPackageManager.getPackageInfo` (hook binmt quebra em Android 13); stand-ins
  `android.webkit.*` (`WebChromeClient` novo + `WebView`/`WebSettings` completados via dexdump).
- **Neon Shadow: menu principal a ~60 fps, 0 faults** (v1 SIGABRT → v5; `build/lab/neonshadow/v5.png`).
- **Sandstorm:** handoff sobrevive; trava em `MyVideoView` (playback não inicia). **Avatar:** fallback
  validado; installer pede 32 MB apesar de 137 MB (check de completude). **GT2:** `VerifyError` só com
  spoof xbox (colisão `InputEvent.getDevice()` boot vs stand-in); em `controller native` sobe até o
  spinner do installer. **MC3:** splash + trava no diálogo de licença. **Dead Space:** AssetManager já
  correto; falha é protocolo do tradutor EA → ciclo dedicado (§8.4).
- **Regressão NOVA3:** 0 faults, gameplay intacto. Gate: `BUILD SUCCESSFUL`, 174 testes verdes.

## 2026-12-12 — 9mm HD: causa raiz do crash NVThread resolvida (`JNI_OnLoad` no bulk load)

- **Causa raiz (hipótese `R_ARM_RELATIVE` falsificada):** B=`JavaVM*`@0xAFCFBC e a key
  K@0xAFCFC0 (lidos por `NVThreadGetCurrentJNIEnv`) estão em `.bss` (sem relocation); B só é
  escrito pelo `JNI_OnLoad` do libCopStory. O Java do guest só chama `loadLibrary("StormGLOFT")`
  (dex sem "CopStory") → a entry pendente do libCopStory nunca é consumida → B=0 → `could not
  find JVM` → env NULL → SIGSEGV.
- **Fix (genérico):** ao final do bulk load roda as entries `JNI_OnLoad` pendentes via
  `CallOnLoad` (`guest_container.cpp` +20); as que precisam de estado Java recusam e re-enfileiram.
- **v12:** `JNI_OnLoad libCopStory.so=0x00010004`; erro NVThread e crash `nativeGetVersion`
  acabaram; o jogo chega a `GLGame`.
- **Obstáculo novo (documentado):** SIGSEGV em `GLGame_nativeInit+0x864` (bloco `GOOGLE_DRM
  checkoint 1`: `*(*(r8[0x2c80]))=1`, interno NULL, guard `*(r8[idx])!=0`); libCopStory exporta a
  família de licença do NOVA3; seed `isCheckLicence=1` não basta. Próximo: watchpoint da arena.
- **Regressão NOVA3 v4:** 0 faults, gameplay renderizando. Gate: `BUILD SUCCESSFUL`, 174 testes 0
  falhas. Mantidos: NOVA3 (`SeedLicenseCompatWord`), stubs webkit/billing, `InertProgressDialog`,
  TASM2 (sem OBB). Relatório §7-9.

## 2026-12-13 — Ciclo P1–P5 de compatibilidade do catálogo

- **P1 (`81f252f`) & P3 (`573bb0c`):** `WebSettings.getDefaultUserAgent(Context)` + paridade WebKit/AdMob no
  stand-in e delegação parent-first `org.apache.http.` no `GuestClassLoader`; *Asphalt 8* sai do crash
  `MobileAds` e *GT Racing 2* sai de `DefaultHttpClient Stub!` (para depois em `eve.gameloft.com`).
- **P2 (`c0b3667`):** `setResult(1)` em `GameInstaller` + seed do slot GOT `LicenseCheck` em
  `PatchNativeStartGateAt`. **BackStab HD** promovido a `PASS (GAMEPLAY)` (0 faults, 0 `SIG: 9`);
  *Spider-Man HD* sem auto-kill `SIG: 9` (encerra depois por `MISSING DATA`).
- **P4 (`bc33713`):** Decodificador PVRTC1 SW (2bpp/4bpp + mipmaps) e extensões HDR/sRGB/depth driver-gated
  em `guest_gles.cpp`. **MC Sandstorm HD** e **Eisenhorn: XENOS** promovidos a `PASS (GAMEPLAY)` (0 faults).
- **P5 (`fa64f25`):** Gate `nativeStart` pre-NOP'd (`libCopStory.so`) + execução em `skipInstaller()`, bypass
  genérico `GAND/.../installer/GameInstaller` e `GuestContentQuery` (`projection=["*"]`→`null`). **9mm HD**
  promovido a `PASS (GAMEPLAY)` (`glDrawElements=153649`); **MC2** alcança `GameRenderer_nativeInit`
  (11 shaders) até bloqueio separado de FreeType 2010 (`gameswf::font::get_units_per_em` no Android 13).
- **Gate final:** 231 testes JVM (0 falhas), `guest_probe_test`/`gles_compressed_test`/`native_start_gate_test`
  (0 falhas no Thor) e smoke test verde em N.O.V.A. 3, Neon Shadow, Avatar HD, MC3 e Dead Space.
  Catálogo: **12 `PASS (GAMEPLAY)`**, **0 `VISUAL BUG`** (vs. 8+2 antes); [catalog_triage.md](REPORTS/catalog_triage.md).

## 2026-12-13 — Fontes legadas (`f93cd11`) & Gate Release (`R8`)

- **Fontes FreeType legado (`f93cd11`):** criado `legacy_font_compat.cpp/.h` integrado ao
  `GuestKernel::MapPath`/`open`/`openat` (detecção SFNT `fvar`/TTF variável em `/system/fonts/` +
  fallback somente-leitura para fontes ausentes), com `legacy_font_compat_test` verde no Thor;
  **MC2** sai do crash `get_units_per_em` e entra no Menu 3D (`MENU ONLY`; Missão 1 depende de
  `HUDList.array`/`HUD*.swf` ausentes no ZIP de cache local).
- **Gate Release (`R8`):** `app/proguard-rules.pro` blindado para `dev.armbat.**`, `com.nvidia.nvsi.**`,
  `dev.tessella.engine/inspector/input/monitor/ingame/mods` e enums; `tessella-release.apk` caiu de
  `27.60 MiB` (`28,937,843 B`) para `14.71 MiB` (`15,425,614 B`, **-46.69%**, 0 warnings R8).
- **Validação Release no Thor:** 4/4 binários nativos verdes, suíte JVM verde, 0 erros R8/JSON/JNI em
  gameplay 3D (*Neon Shadow*, *MC Sandstorm HD*, *MC3*) e Menu 3D (*MC2*), mais Mapa AOT, Menu Rápido,
  trava `30/60 FPS`, Monitor HW arrastável e Editor de Controles; [catalog_triage.md](REPORTS/catalog_triage.md).

## 2026-12-14 — Instalador Universal de Pacotes

- **Suporte multi-formato (`PackageInstaller.kt`, `GuestData.kt`, `Library.kt`, `MainActivity.kt`):**
  detecção e extração em streaming de `.apk`, instaladores empacotados (`.apk` sem libs com payload em
  `assets/` + `info.json`/`parts/*`), `.xapk`, `.apks`/`.apkm` (merge automático priorizando `armeabi-v7a`),
  `.zip` combinados (`Android/{obb,data}` + `gameloft/games`), `.obb` e seleção múltipla.
- **Validação:** `238` testes JVM (`0` falhas) e teste real no Thor com `tasm2-v1.2.8d-mod_installer.apk`
  extraindo o APK 32-bit (`v7a · 2`, `15,7 MB`) e os 2 OBBs (`main.12032` + `patch.12723`) em fluxo único.