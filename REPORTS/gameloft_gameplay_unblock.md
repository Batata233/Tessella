# Gameloft gameplay unblock — 9mm HD / N.O.V.A. 3 / TASM2 no AYN Thor

Ciclo de 2026-12-12. Device: AYN Thor (`adb -s 192.168.1.198:5555`). Regra de
trabalho: nenhum logcat/dump longo no stdout (sempre arquivo em
`/data/local/tmp/` + leitura filtrada); nenhum patch de APK — todas as correções
na camada de runtime/plataforma da Tessella, reutilizáveis para outros jogos
32-bit. Build final: `BUILD SUCCESSFUL`, 174 testes unitários, 0 falhas,
0 warnings novos (o warning pré-existente em `GuestDex.kt:1874` não é deste
ciclo).

## 1. Stubs `android.webkit` + delegação child-first

- `platform/src/android/webkit/{WebView,WebSettings,WebViewClient,SslErrorHandler}.java`:
  `WebView` estende a `View` real do host; `loadUrl` simula o ciclo de vida de
  página (posta `onPageStarted` → `onPageFinished` no looper principal, cada
  callback em try/catch) para clientes webkit do guest que só usam a webview
  como máquina de estados de licence/login.
- `GuestLauncher.GuestClassLoader.loadClass` e `GuestDexClassLoader`: nomes que
  começam com `android.webkit.` são servidos child-first pelo stand-in da
  plataforma dex (`findLoadedClass` → `findClass` → log
  `guest class android.webkit.X: the platform dex stand-in`); no
  `GuestDexClassLoader` o bloco é `synchronized(this)` (o Android não tem
  `getClassLoadingLock`).
- Evidência no aparelho: 9mm HD (`HelloWebViewClient`) e TASM2
  (`guest class android.webkit.WebSettings/WebViewClient: the platform dex
  stand-in`, log `/data/local/tmp/tasm2-v1.log`).

## 2. Stubs de billing/IAB

- `GuestDex.drmCompat` sob `drmGate`: os natives de IAB/GLGame
  (`drmBillingInit`, `drmBillingSendData`, `drmBillingActive`) e os de
  `.../installer/GDRMPolicy;` são redirecionados para stubs em `GuestLicense`
  — elimina o SIGFPE determinístico dos dois jogos offline.
- Logs: `offlineLicenseCompat: GDRMPolicy natives stubbed`,
  `offlineLicenseCompat: IAB natives stubbed`.

## 3. 9mm HD (`Gloft9MHM`) — `InertProgressDialog` e `GLGame` nativo

- `GuestLicense.skipInstaller`: antes de `startGame()`, faz `dismiss()` do
  `ProgressDialog` no campo `v` do installer **e** troca o campo por
  `InertProgressDialog` (subclasse host de `android.app.ProgressDialog` cujo
  `show()` é no-op). As threads do installer reapresentam o diálogo
  (`GameInstaller.access$800` pula a construção enquanto o campo é não-nulo);
  o stand-in invisível impede o roubo de foco que desligava a surface antes do
  `onCompletion` do vídeo.
- Run v10 (`/data/local/tmp/mm9-v10.log`): 0 FATAL;
  `install bypass dismissed the status dialog`; nenhum `host focus: false`
  após o bypass; `gameloft.m4v` (mp4v, `c2.android.mpeg4.decoder`) toca até o
  fim; `MyVideoView.onCompletion()` → `StartGame()` →
  `guest activity shown: GLGame` → `GLGame_nativeInit OK!`. O jogo chega ao
  activity nativo de gameplay.
- **Obstáculo remanescente (documentado, não forçado):** SIGSEGV na render
  thread emulada 33 ms depois: `pc=libCopStory.so+0x280f78`
  (`ldr r3, [r0]` com r0=0), `lr=+0x283dcc`
  (`NVThreadGetCurrentJNIEnv+0x104`). Diagnóstico por disassembly:
  `NVThreadGetCurrentJNIEnv` (0x283cc8) faz `pthread_getspecific(key)`; se 0,
  carrega um global de dupla indireção (a `JavaVM` cacheada no `JNI_OnLoad`);
  se o global é NULL, cai no **caminho de erro 0x283db4** (loga e retorna 0) e
  o chamador dereferencia o env sem checar. O `JNI_OnLoad` do libCopStory
  executou (natives=57); os `GetEnv`/`AttachCurrentThread`/`GetJavaVM` da
  Tessella retornam ponteiros fixos não-nulos; as 10 data-relocations do
  libCopStory são todas libc. Ou seja: o global cacheado do jogo chegou NULL na
  render thread — estado interno do engine, mesma classe do `lockPointer3` do
  NOVA3. Próximo passo: watchpoint de memória no guest (página do arena via
  mprotect) para identificar quem zera o global.
- Capturas: `build/lab/mm9/v10-state.png` (home da Tessella no momento da
  captura — o jogo já havia recuado para o launcher após o fault).

## 4. N.O.V.A. 3 (`GloftN3HM`) — patch em memória do `nativeStart`

- `PatchNativeStartGateAt` (`runtime/src/loader/dynamic_loader.cpp`): casa o
  padrão exato do gate Gameloft (seis words relativas ao gate: `+0x24 cmp`,
  `+0x28 beq`, `+0x2c ldr`, `+0x38 mov`, `+0x3c str`, `+0x58 bl`) e aplica
  `+0x28`→nop, `+0x2c`→`mov r0, #1`, `+0x58`→jump para o epílogo
  (`pop {r4, lr}`), pulando o bloco de callback JNI que o servidor offline
  nunca preenche. Filtro por sufixo de export (`_GameInstaller_nativeStart`);
  `WriteWord` ciente de proteção (o texto fica só-leitura no host: abre a
  página com `mprotect RW`, copia, restaura a proteção lida de
  `/proc/self/maps` — mesmo passo dos mods);
  `machine->InvalidateCacheRange(gate, 0x60)` após o patch.
- **Wiring no bulk load** (`runtime/src/runtime/guest_container.cpp`, lambda
  `open_library`): as libs do archive entram pelo caminho de bulk load do
  bionic `Dlopen`, não pelo `DynamicLoader::Open` onde o hook vivia — por isso
  o run v1 não tinha nenhuma linha `license compat:`. O patch agora dispara
  também nesse caminho quando `LicenseCompatEnabled()` (declarado em
  `runtime/include/armbat/dynamic_loader.h`; hand-over JNI em
  `runtime/src/jni/armbat_container.cpp`).
- Run v2 (`/data/local/tmp/nova3-v2.log`):
  `license compat: native start gate patched in 'lib_Android.so'` **duas
  vezes** (gate=0x23323598 epilogue=0x23323630; gate=0x24b54660
  epilogue=0x233236f8) + `offlineLicenseCompat: patched nativeStart ran the
  allocation`. O crash saiu de `GL2JNILib_init+0xa4` (v1) para `+0x8ac` (v2):
  o gate patchado funcionou e a init progrediu ~2 KB adiante.
- **Diagnóstico do crash `+0x8ac` (resolvido nesta ciclo):**
  `GL2JNILib_init+0x888..0x8ac` é `if (isCheckLicence == 0) { (*lockPointer3)++; }`
  e `+0xa8..0xb8` é `if (isCheckLicence == 0) { *lockPointer4 = 1; }`. Os
  slots GOT `.got+0x9e8`/`.got+0x1210`/`.got+0x13dc` têm `R_ARM_RELATIVE`
  (aplicados corretamente pelo runtime — verificado via `llvm-readelf -r`):
  alvos image-relativos `.bss+0xdc64` = **`isCheckLicence`**,
  `.bss+0x2c7f8` = **`lockPointer3`** e `.bss+0x2c800` = **`lockPointer4`**
  (símbolos GLOBAL OBJECT em `.dynsym`; a família completa é
  `LicenseCheck`, `isCheckLicence`, `lockPointer1..4`). `isCheckLicence` só é
  lido em `GL2JNILib_init`; os `lockPointerN` são preenchidos dentro de
  `GDRMPolicy_nativeAllow` — que o `drmCompat` stuba offline, logo nunca
  rodam. Offline o flag fica 0 e ambos os caminhos de zero dereferenciam
  ponteiros NULL.
- **Fix (runtime, sob `LicenseCompatEnabled()`, sem tocar no APK):**
  `SeedLicenseCompatWord` (`runtime/src/loader/dynamic_loader.cpp`) semeia a
  word exportada `isCheckLicence` com `1` (o valor que um check passado deixa)
  via `WriteWord` ciente de proteção, **somente enquanto lê zero** (a resposta
  de um check real nunca é sobrescrita), chaveada pelo símbolo exportado
  resolvido pelo `Dlsym` do próprio guest em `open_library`
  (`runtime/src/runtime/guest_container.cpp`). Blindagens de revisão no mesmo
  arquivo: `WriteWord` usa `::sysconf(_SC_PAGESIZE)` (fallback 4096) em vez de
  constante, e `FindNativeStartEpilogue` valida `arena.IsMapped(gate+offset, 4)`
  antes de ler cada word.
- Run v3 (`/data/local/tmp/nova3-v3.log`):
  `license compat: seeded 'isCheckLicence' 0x240081dc = 1 (was 0)` e
  `0x258181f4 = 1` (as duas libs) + gate patchado 2x + `GL2JNIActivity` shown
  **sem nenhum fault**; o engine renderiza (`samurai iWidth: 1920 iHeight:
  1080`, `glDrawElements=267928`, `glBindTexture=418178`) e o jogo chega a
  **gameplay** — screenshot em `build/lab/nova3/gameplay.png` (vista em
  primeira pessoa com HUD de munição 18/180 e prompt "Toque para recarregar!").

## 5. TASM2 (`GloftASHM`) — launch registrado, OBB ausente

- Launch com as flags padrão: libs linkam sem erro (`libamr64game.so` 5 ms,
  `libgenerator.so` 18 ms, `libtasm2.so` 316 ms);
  `guest activity shown: org.amr64.probe.GameLauncherActivity`;
  `JNI_OnLoad: tasm2=0x00010004`; stand-ins webkit verificados no log.
- Morte dos processos (32117 e 32350): **SIGKILL do sistema** —
  `libprocessgroup: Successfully killed process cgroup uid 10135` +
  `Zygote: Process ... exited due to signal 9 (Killed)`; ~32 s após o show no
  primeiro run (após `host focus: false`) e ~5 s no segundo. Sem registros de
  lmkd/ANR/`am_kill`; thread guest amostrada em `halt=svc syscall=125`
  (mprotect); nenhum fault do guest — não é crash, é kill lado-sistema.
- **Ausência de OBB registrada:** `/sdcard/Android/obb/com.gameloft.android.ANMP.GloftASHM/`
  → `No such file or directory` (a pasta não existe no Thor) e nada em
  `~/Downloads/`. O probe launcher (`org.amr64.probe`) não encontra os main
  data, logo gameplay é inatingível neste checkpoint sem o OBB.
- Captura: `build/lab/tasm2/state-1410.png` (home da Tessella após a segunda
  morte). Referências anteriores do lab: `tasm2-ingame.png`,
  `tasm2-license.png` (2026-12-11).

## 6. Verificação final

- `./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon`:
  `BUILD SUCCESSFUL`; `tests=174 skipped=0 failures=0 errors=0`; 0 warnings
  novos.
- Commit na `master` com apenas os entregáveis (código Kotlin/C++,
  `platform/src/android/webkit/*.java`, teste, relatório, `PROGRESS.md`);
  `build/lab/` e `third_party/dynarmic` fora do commit.

## 7. 9mm HD — causa raiz do crash NVThread resolvida (`JNI_OnLoad` no bulk load)

Ciclo seguinte do dia. A hipótese registrada na seção 3 (e no hand-over) de que o
global NULL era uma relocation `R_ARM_RELATIVE` não aplicada foi **falsificada pela
RE em nível de instrução**:

- O global que `NVThreadGetCurrentJNIEnv` (0x283cc8) testa NULL é **B = `JavaVM*`
  cacheado em `0xAFCFBC`** e a chave pthread **K = `0xAFCFC0`** — ambos em **`.bss`**
  (zero no startup, sem word de relocation no arquivo). Quem carrega o libCopStory é o
  **linker real do Android emulado** (`/system/bin/linker` mapeado em `0x0a000000`,
  `api_.dlopen` via `BionicBoot::Dlopen`), não o `elf32_loader`/`ApplyRelocations` do
  Tessella (caminho separado). Não há relocation a corrigir.
- `NVThreadInit(r0)` (0x283cb4) faz `str r0 → B`; o `JNI_OnLoad(JavaVM*)` do
  libCopStory (0x27c3f8) chama `NVThreadInit(JavaVM*)` em 0x27c410. **B só é escrito
  quando o `JNI_OnLoad` do libCopStory roda.**
- O `classes.dex` do guest contém a string `"StormGLOFT"` mas **não `"CopStory"`**: o
  Java do jogo só chama `System.loadLibrary("StormGLOFT")`; no device real o
  libCopStory é trazido à vida pelo lado nativo do StormGLOFT. No Tessella o bulk load
  mapeia o libCopStory e enfileira seu `JNI_OnLoad` como pendente, mas entradas
  pendentes só são consumidas via `CallOnLoad` (caminho `System.loadLibrary`). O Java
  nunca nomeia CopStory → **a entrada nunca é consumida → B fica 0 → `NVThread: Error -
  could not find JVM!` → env NULL → SIGSEGV** (o crash `nativeGetVersion`/0x280f78 da
  seção 3).
- **Fix (genérico, runtime, sem endereço por jogo):** ao final dos passes de bulk load
  (`runtime/src/runtime/guest_container.cpp`, lambda `open_library`), roda cada entrada
  `JNI_OnLoad` pendente via `CallOnLoad`. Entradas que leem estado Java ainda não
  preparado recusam, e o próprio `CallOnLoad` as re-enfileira para retry no
  `System.loadLibrary` (rede de segurança já existente); só as entradas que precisam
  apenas do VM (como a do libCopStory) lands aqui.
- **Validação empírica (run v12, `/data/local/tmp/mm9-v12.log`):**
  `startup: JNI_OnLoad libCopStory.so=0x00010004` + `libStormGLOFT.so=0x00010006`;
  **`NVThread: Error - could not find JVM!` e o crash `nativeGetVersion` (0x280f78)
  acabaram** — o obstáculo da seção 3 está resolvido; o jogo progride
  `GameInstaller → MyVideoView → GLGame` (`guest activity shown: ...GLGame`).

### 7.1 Obstáculo remanescente do 9mm HD (documentado, RE não esgotada)

SIGSEGV 33 ms depois de `guest activity shown: GLGame`, na render thread emulada:
`pc=libCopStory.so+0x280354` (`GLGame_nativeInit+0x864`, `str r12, [r3]` com r3=0).

- RE: o bloco (0x280320-0x28035c) loga `"GOOGLE_DRM checkoint 1"` (string 0x9d4cbc) e
  `"GOOGLE_DRM checkoint 1 end"` (0x9d4cd4) — o device logou só o primeiro, logo o fault
  é entre os dois. O bloco é guardado por `*(r8[idx]) != 0` (`cmp` em 0x27fc0c, `bne` em
  0x27fc10) e escreve `*(*(r8[0x2c80])) = 1` via ponteiro duplo resolvido em runtime
  (`r8`=0x23e6f7b4, tabela em dados do libCopStory; o elo interno vem NULL).
- O libCopStory exporta **a mesma família de símbolos de licença do NOVA3**
  (`isCheckLicence`@0xafbb28, `lockPointer1..4`@0xb5f35c-370, `LicenseCheck`,
  `GDRMPolicy_nativeAllow/initNativeAP/...`). O seed `isCheckLicence=1` da seção 4 foi
  aplicado a este jogo (`seeded 'isCheckLicence' 0x23e7ab28 = 1`), mas o crash persiste:
  este é um path de *checkpoint* DRM distinto do zero-path do NOVA3 (`*lockPointer4=1`
  sob `isCheckLicence==0`), e os ponteiros internos/`lockPointerN` só são preenchidos via
  tabela em runtime (não há referência GOT direta na lib — verificado com
  `llvm-objdump`/`llvm-readelf`).
- Próximo passo: watchpoint de memória no guest (página da arena via `mprotect`) para
  identificar quem deveria preencher o elo interno de `r8[0x2c80]`; ou testar se o flag
  do guard é o próprio `isCheckLicence` (polaridade invertida vs NOVA3), o que exigiria
  seed por jogo ou semear o ponteiro interno do bloco DRM.

## 8. Regressão do N.O.V.A. 3 (o fix do bulk load afeta todos os jogos)

- Run v4 (`/data/local/tmp/nova3-v4.log`): **0 faults** (`fault delivered` /
  `Fatal signal` / `could not find JVM`); o engine renderiza gameplay
  (`glDrawElements` 11k→25k+, `glUseProgram` 26k+, `glBindTexture` 25k+, calls=197k). O
  fix do `JNI_OnLoad` no bulk load não regrediu o NOVA3.

## 9. Verificação final deste ciclo

- `./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon`: `BUILD
  SUCCESSFUL`; `tests=174 skipped=0 failures=0 errors=0`; 0 warnings novos.
- Árvore limpa de instrumentação: os 4 pontos `dbg:` do diagnóstico foram removidos;
  `git status` mostra apenas `runtime/src/runtime/guest_container.cpp` (+20) modificado.
- Commit na `master` só com os entregáveis (`guest_container.cpp`, relatório,
  `PROGRESS.md`); `build/lab/` e `third_party/dynarmic` fora do commit.

## Entregáveis reutilizáveis

- `PatchNativeStartGateAt` + `LicenseCompatEnabled` + `SeedLicenseCompatWord`:
  patch em memória do gate de `nativeStart` e seed do flag de licença do
  engine para qualquer build Gameloft 32-bit com o mesmo padrão de instruções
  e a mesma família de símbolos (`isCheckLicence`/`lockPointerN`), nos dois
  caminhos de carga (dlopen e bulk load).
- `JNI_OnLoad` pendente no bulk load (`CallOnLoad` no fim de `open_library`,
  `guest_container.cpp`): qualquer guest cuja lado Java só dá `loadLibrary` do wrapper
  e cujas libs dependentes (cujo `JNI_OnLoad` cachea o `JavaVM*`) só chegam por
  `dlopen` nativo — o VM cacheado é iniciado mesmo sem `loadLibrary` nomear a lib.
- Stand-ins `android.webkit` + delegação child-first: qualquer guest que use
  webview como máquina de estados.
- `InertProgressDialog`: qualquer installer Gameloft que reapresente
  `ProgressDialog` a partir de threads em background.