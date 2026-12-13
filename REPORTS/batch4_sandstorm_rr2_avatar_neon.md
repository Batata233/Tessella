# Lote 6 jogos — Sandstorm HD, Real Racing 2, Avatar, Neon Shadow, Dead Space, GT Racing 2

Data: 2026-12-12. Aparelho: AYN Thor (`adb -s 192.168.1.198:5555`, Android 13,
root via KernelSU). Flags de lançamento idênticas às dos ciclos anteriores:
`--es license on --es controller xbox --es mode dynamic_jit`. Build: HEAD
`de9e25e` (fix `JNI_OnLoad` pendente no bulk load + seed de licença).
Dead Space e GT Racing 2 entraram no lote a pedido do desenvolvedor, testados
antes das correções (mesma diretriz: testar tudo primeiro, corrigir depois).

Procedimento: testar todos os jogos primeiro (sem correções no meio), registrar
tudo, depois corrigir — decisão do desenvolvedor para não presa num único jogo.

## 0. Ingestão (os 4 jogos instalados)

Biblioteca = `/sdcard/Tessella/` (`GuestStorage.root()`); dados em
`android/data/<pkg>/`, obb em `android/obb/<pkg>/`, dados legados Gameloft em
`gameloft/games/<nome>/` (mesmo padrão do 9mm HD). Zips de cache extraídos
on-device (`/system/bin/unzip`) e limpos em seguida.

| Jogo | Pacote | ABI | Launchable activity | Dados |
|---|---|---|---|---|
| Modern Combat Sandstorm HD 3.4.2 | `com.gameloft.android.GAND.GloftMCHP` | armeabi (sdkVersion **5**) | `GameInstaller` | `gameloft/games/sandstorm/` (22 arquivos: `data_*.pak`, SWF, fonts) |
| Real Racing 2 v000851 | `com.ea.game.realracing2_OTD_row` | armeabi | `RealRacing2Activity` | `android/data/<pkg>/files/res/` (2457 `.dat`/`.pvr`) |
| Avatar: The Last Airbender HD 1.0.2 | `com.gameloft.android.GAND.GloftAVHP` | armeabi-v7a | `.Avatar` | `gameloft/games/Avatar/` (data/, anims, sounds…) |
| Neon Shadow 1.40 | `com.crescentmoongames.neonshadow` | armeabi-v7a (+x86) | `com.CFM.EGPG.GPGSActivity` | `android/obb/<pkg>/main.140.…obb` (96 MB, Unity 4.7.2f1) |
| Dead Space 1.2.0.1 | `com.eamobile.deadspace_full_azn` | **arm64-v8a apenas** (+ ELF32 interno) | `DeadSpaceActivity` | APK auto-contido (220 MB, `assets/published/`); sem OBB |
| GT Racing 2 1.6.1b | `com.gameloft.android.ANMP.GloftRAHM` | armeabi-v7a (+arm64) | `GameActivity` | `android/obb/<pkg>/main.15927….obb` (1.13 GB) + `patch.16121….obb` (39 MB) |

RE dos caminhos de dados (antes de posicionar os arquivos):

- **Sandstorm**: `libsandstorm.so` contém o caminho hardcoded
  `/sdcard/gameloft/games/sandstorm/data_*.pak` (6 referências completas) e o
  dex tem `DATA_PATH = /sdcard/gameloft/games/sandstorm/`. O zip vinha com a
  raiz dupla `sandstorm/sandstorm/` → achatado para `gameloft/games/sandstorm/`.
- **Avatar**: `libavatar.so` referencia `/sdcard/gameloft/games/Avatar/data/`
  e `…/data/intro/logo.mp4` — bate com a estrutura do zip.
- **RR2**: `libEAMRealRacing2.so` referencia `/mnt/sdcard/`, `/mnt/sdcard-ext/`,
  `/mnt/sdcard/_External_SD/` (mount points antigos) e a camada Java
  `com.ea.rwfilesystem.rwfilesystem` lê via `AssetFileDescriptor` do diretório
  `files/` do app. O runtime do guest mapeia só `/sdcard`,
  `/storage/emulated/0/` e `/storage/self/primary/` — `/mnt/sdcard` **não** é
  mapeado. Na prática o jogo não precisou desses paths (ver §2): o
  rwfilesystem cobre via `files/res/`.
- **Neon Shadow**: OBB Unity padrão → `android/obb/<pkg>/`.

Observação de infraestrutura: o push dos 4 APKs usou o nome
`<pacote>-<versão>.apk` (convenção da `Library.import`); `scan()` independe do
nome (lê o manifest). As árvores `data/{files,cache,databases,shared_prefs,
external/{files,cache}}` + `obb/` foram criadas manualmente (espelhando
`GuestStorage.ensure`) antes do primeiro launch.

## 1. Avatar — boota limpo, morre no handoff do installer

Run v1 (`/data/local/tmp/avatar-v1.log`):

- Manifest: só **duas** activities declaradas — `.Avatar` (launcher) e
  `.MyVideoView`.
- Boot completo: `activity in manifest: …GloftAVHP.Avatar` → theme aplicado →
  `startup: libavatar.so linked` + `libStormGLOFT.so linked` →
  **`startup: JNI_OnLoad libStormGLOFT.so=0x00010006`** (o fix do bulk load do
  ciclo anterior funciona também neste jogo) → `onCreate Avatar====` (log do
  próprio jogo).
- 2 ms depois: `guest activity requested:
  com.gameloft.android.GAND.GloftAVHP.installer.GameInstaller` →
  `IllegalStateException: … não está declarada no manifesto`
  (`GuestLauncher.createHosted`, via `archiveActivity` =
  `getPackageArchiveInfo(GET_ACTIVITIES)`).

RE (dexdump):

- `installer.GameInstaller` **existe no dex**: `extends android.app.Activity`,
  `implements Runnable`. O jogo o instancia via `new Intent(context,
  GameInstaller.class)` (explícito por classe).
- O jogo também lança `Billing.AndroidBilling` e `IGP` pelo mesmo padrão
  (`Intent(context, Class)` + `startActivity`) — **nenhuma das três está no
  manifesto**. É padrão de repack: as classes de activity existem no dex mas a
  entrada de manifesto foi perdida (ou o APK original as declarava e o re-pack
  reescreveu o manifest).
- Em hardware real, `startActivity` com component não declarado no manifest
  lança `ActivityNotFoundException` — ou seja, este APK exato não rodaria em
  nenhum aparelho como está; o container precisa ser mais tolerante que o
  platform para este lote.

Plano de correção (genérico, sem patch de APK): fallback em
`createHosted`/`archiveActivity` — quando a activity não tem entrada no
manifest, mas a classe existe no dex do archive, construir um `ActivityInfo`
default (theme=0, sem meta-data, orientação/config da application) em vez de
abortar. Vale para qualquer repack com manifest incompleto.

## 2. Real Racing 2 — **funciona de primeira** (gameplay renderizando)

Run v1 (`/data/local/tmp/rr2-v1.log`):

- `activity in manifest: …RealRacing2Activity` theme=0x7f040000 →
  `startup: libEAMRealRacing2.so linked in 49 ms` →
  **`startup: JNI_OnLoad libEAMRealRacing2.so=0x00010004`** (JNI 1.6, sucesso
  — o bulk load roda o JNI_OnLoad e o jogo aceita) →
  **`guest activity shown: RealRacing2Activity`**.
- 100 s depois: **0 faults** (`fault delivered`/`Fatal signal`/`could not find
  JVM` = 0), 0 ANR. Engine renderizando contínuo:
  `glDrawElements` 675k→886k, `glDrawArrays` 198k→222k, `glUseProgram`
  187k→228k, `glBindTexture` 470k→642k, calls=564k→579k em 25 s.
- Screenshot `build/lab/rr2/v1.png` (1920×1080, mean=130.7, stdev=66.6 — frame
  real, não tela preta).

Os paths `/mnt/sdcard*` do `.so` não foramNeeded: a camada Java
`com.ea.rwfilesystem` resolve os recursos via `files/res/` (que está no lugar
certo), e nenhum fault de arquivo apareceu. **Nenhuma correção necessária.**
Validação mais profunda (menu→corrida via input) fica opcional.

## 3. MC Sandstorm HD — morre 1 ms depois do handoff: `restartPackage`

Run v1 (`/data/local/tmp/mcsandstorm-v1.log`):

- Manifest completo (6 activities): `MyVideoView`, `GameInstaller`,
  `GLiveMain`, `IGP`, `Sandstorm`, `Billing.AndroidBilling`.
- `guest activity: …GloftMCHP.GameInstaller theme=0x0` →
  `startup: libsandstorm.so linked in 51 ms` →
  **`guest activity shown: …GameInstaller`** →
  `guest activity requested: …GloftMCHP.Sandstorm` (o installer funcionou e
  fez o handoff — sem necessidade de OBB, os dados em
  `gameloft/games/sandstorm/` foram aceitos).
- 1 ms depois: `FATAL EXCEPTION: Thread-9`:

  ```
  java.lang.SecurityException: Permission Denial: killBackgroundProcesses()
    from pid=16222, uid=10135 requires android.permission.KILL_BACKGROUND_PROCESSES
    at android.app.IActivityManager$Stub$Proxy.killBackgroundProcesses
    at android.app.ActivityManager.killBackgroundProcesses(ActivityManager.java:3945)
    at android.app.ActivityManager.restartPackage(ActivityManager.java:3927)
    at com.gameloft.android.GAND.GloftMCHP.GameInstaller.run(GameInstaller.java:888)
    at java.lang.Thread.run(Thread.java:1012)
  ```

- RE: o `GameInstaller.run()` (Runnable em thread própria) chama
  `ActivityManager.restartPackage()` — API deprecated do período 2011-2013
  (limpeza de memória), que por dentro chama `killBackgroundProcesses`. O jogo
  chama o `android.app.ActivityManager` **real do framework** (boot
  classpath do processo hospedeiro) — não há ponte/stand-in Tessella nesse
  caminho (grep: nem o app nem o APK referenciam `killBackgroundProcesses`;
  é chamada direta de framework). O app hospedeiro
  (`dev.dfd.tessella.debug`) não declara
  `android.permission.KILL_BACKGROUND_PROCESSES` → SecurityException →
  não capturada na Thread-9 → processo inteiro morre
  (`Force finishing activity …GuestActivity`).

Plano de correção: declarar `android.permission.KILL_BACKGROUND_PROCESSES`
no manifest do Tessella (permissão `normal`, auto-concedida). Semântica segura:
`killBackgroundProcesses(<pacote do jogo>)` só mata processos cujo nome case
com o pacote informado; os processos do container são
`dev.dfd.tessella.debug{,:guest}` — nenhum casa com `com.gameloft…`, logo a
chamada vira no-op idêntico ao que o jogo espera num aparelho real sem o
processo de destino. Alternativa descartada: stand-in child-first de
`android.app.ActivityManager` inteiro (superfície enorme, risco de regredir
outros jogos).

## 4. Neon Shadow — SIGABRT no JNI_OnLoad: classe do dex ainda não resolvível

Run v1 (`/data/local/tmp/neonshadow-v1.log`):

- Manifest (5 activities): `com.CFM.EGPG.GPGSActivity` (launcher),
  `com.unity3d.player.VideoPlayer`, `UnityDownloaderActivity`, AppLovin ×2.
- `startup: libmain.so linked` + `libmono.so linked` + `libunity.so linked`
  (todas as natives do Unity 4.7.2f1 linkaram).
- Imediatamente: `jni: no class com/unity3d/player/NativeLoader from
  libmain.so+0x32dc (JNI_OnLoad+0x44)` — o `JNI_OnLoad` do `libmain.so`
  procura a classe e o bridge do guest responde null.
- Segundos depois: `JNI DETECTED ERROR IN APPLICATION: java_class == null in
  call to RegisterNatives from dev.armbat.GuestNatives.loadArchive(…)` →
  **SIGABRT** (o check de JNI do ART aborta o processo; o native passou o
  null de FindClass direto para `RegisterNatives`).

RE:

- `com/unity3d/player/NativeLoader` **existe no `classes.dex` do APK**
  (confirmado com strings no dex; o dex traz a família `com.unity3d.player.*`
  completa). Ou seja: a classe existe, mas **não está resolvível no momento do
  bulk-load JNI_OnLoad** — mesma categoria de problema do ciclo anterior
  (disponibilidade de estado durante o bulk load), agora do lado das classes
  do dex do archive.
- Consequência em cascata: FindClass → null → `RegisterNatives(null)` → abort.
  Mesmo que o RegisterNatives fosse absorvido, o JNI_OnLoad do libmain não
  terminaria corretamente sem a classe.

Plano de correção (ainvestigar na fase de fix): garantir que as classes do dex
do archive estejam resolvíveis pelo `FindClass` do bridge JNI quando o bulk
load roda os `JNI_OnLoad` pendentes — seja adiantando a preparação/attach do
dex do archive antes do passe de JNI_OnLoad, seja fazendo o FindClass do
bridge delegar ao classloader do archive. O log `jni: no class … from
lib+0xoff (JNI_OnLoad+0xoff)` vem do bridge (`guest_container.cpp`/
`jni_bridge`); o ponto de decisão está lá.

## 5. Dead Space 1.2.0.1 — APK só 64-bit; o tradutor embutido da EA não acha o próprio guest

Run v1 (`/data/local/tmp/deadspace-v1.log`):

- **APK 64-bit apenas** (`lib/arm64-v8a/libDeadSpace.so`, ELF64, 4.4 MB) — o
  gate `only64Bit` do launcher mostra o diálogo "APK 64-bit"; confirmado via
  `input tap` no "Abrir mesmo assim" (`run(app, accepted64Bit = true)`).
- RE da biblioteca: **não é o jogo** — é um **tradutor/emulador ARM32 embutido**
  (strings: `Guest ELF load failed`, `Guest entry is not executable`, `Guest
  instruction exception`, `Guest trampoline page exhausted`, `host pointer
  cannot be a guest pointer`…). O jogo de verdade é o **ELF32** em
  `assets/guest_libs/libDeadSpace.so` (6.6 MB, com
  `Java_com_ea_DeadSpace_DeadSpace_runEntryPoint`, Bullet, EAOS — código do
  motor de 2011-2013). A EA empacotou o jogo 32-bit dentro de um host 64-bit
  que o emula: em qualquer aparelho 64-bit o host carrega e executa o guest.
- O caminho do guest é passado pelo próprio jogo: o dex de
  `DeadSpaceActivity` chama `nativeSetPaths(<path>, getExternalFilesDir())` e
  em seguida `getAssets()` + a string `"guest_libs/libDeadSpace.so"` para um
  método nativo; o host abre o guest via **AAssetManager** (símbolos
  `AAssetManager_fromJava`, `AAssetManager_open`, strings `assets/guest_libs/`,
  `assets/%s`).
- No Tessella (modo **native-host** — archive 64-bit roda no processo host com
  os drivers do aparelho): `native: 64-bit archive without a native activity
  image` (a activity não declara `lib_name` no manifest; mesmo assim a lib é
  extraída para `code_cache/native-host/<apk>/` e carregada nativa). O framework
  Java do jogo **inicializa de verdade**: `DeadSpaceStorage` (save OK em
  `…/external/files`), `DeadSpaceDisplay` (2022x1080@60), `DeadSpaceAudio`
  (48 kHz), `guest activity shown`, surface 2022x1080 e
  **`DeadSpaceGLES3: OpenGL ES 3.2` na GPU real do aparelho** — o host 64-bit
  funciona.
- 5 ms depois do shown: `libc++abi: terminating due to uncaught exception of
  type std::logic_error: **Guest ELF is not loaded**` (frames dentro do
  `libDeadSpace.so` nativo-host) → SIGABRT. O host não conseguiu carregar o
  guest ELF: o `AAssetManager_fromJava`/`AAssetManager_open` do host nativo
  recebe o AssetManager do ambiente emulado da Tessella, que não atende a
  chamada nativa real (ou o passo `nativeLoadGuest` do Java não chega intacto).

Plano de correção (ainda em investigação): garantir que, no modo native-host,
o AssetManager que chega às chamadas AAsset da lib 64-bit seja um
`android.content.res.AssetManager` real apontando para o APK do archive (para
`assets/guest_libs/…` resolver), ou entregar o bytes do guest ELF pelo caminho
que o host espera.深度 da RE do host (protocolo exato do `nativeLoadGuest`)
pendente.

## 6. GT Racing 2 1.6.1b — mesma causa raiz do Neon Shadow: classe do dex não resolvível no JNI_OnLoad

Run v1 (`/data/local/tmp/gt2-v1.log`):

- Manifest com 20+ activities (GameActivity launcher, `installer.GameInstaller`,
  `MyVideoView`, `IGPActivity`, GLads/AdActivity/GMS…). Engine **GLLegacy**:
  `libGT2.so` = `lib_GLLegacy_Android.so` (mesma família dos jogos Gameloft já
  corrigidos) + `libgenerator.so`; OBB main 1.13 GB + patch 39 MB no lugar.
- `startup: libgenerator.so linked` + `libGT2.so … linked in 1006 ms` →
  **`jni: no class com/gameloft/android/ANMP/GloftRAHM/GLUtils/SUtils from
  libGT2.so+0x1c77d8`** (FindClass durante o `JNI_OnLoad` do bulk load) →
  **`exit group: … (JNI_OnLoad+0x18)`** → `guest process: exited with code 0`
  → `Process 19204 exited cleanly (0)`: o jogo **desiste silenciosamente**
  quando não acha a classe.
- RE: `Lcom/gameloft/android/ANMP/GloftRAHM/GLUtils/SUtils;` **existe no
  `classes.dex` do APK** (6 MB, família GLUtils completa: Config, Device,
  HTTP, Encoder, XPlayer, ZipFile…). Mesma categoria do Neon Shadow (§4):
  classe do dex do archive não resolvível pelo FindClass do bridge JNI quando
  o bulk load roda o `JNI_OnLoad`.
- Detalhe do log: o bridge reportou `libGT2.so JNI_OnLoad natives=109` e depois
  `natives: 92 registered, 19 skipped` — o registro em si funciona; o que falta
  é a resolução de classe durante o initializer.

**Convergência**: Neon Shadow (§4) + GT Racing 2 (§6) = **um único bug de
runtime** (classes do dex do archive fora do FindClass do bulk-load JNI_OnLoad)
que barra dois jogos. Prioridade máxima da fase de correção.

## 7. Quadro consolidado do v1

| Jogo | Estado v1 | Obstáculo | Correção planejada |
|---|---|---|---|
| Real Racing 2 | **gameplay renderizando, 0 faults** | — (nenhuma) | nenhuma |
| MC Sandstorm HD | GameInstaller shown → handoff → FATAL | `restartPackage`→`killBackgroundProcesses` SecurityException mata o processo | permissão `KILL_BACKGROUND_PROCESSES` no manifest do host (aplicada) |
| Avatar | boot limpo (JNI_OnLoad StormGLOFT ok) → FATAL | `installer.GameInstaller` (+`AndroidBilling`, `IGP`) no dex, fora do manifest | fallback ActivityInfo default quando a classe existe no dex (aplicada) |
| Neon Shadow | libs linkam → SIGABRT no JNI_OnLoad | `FindClass(NativeLoader)`=null no bulk load → `RegisterNatives(null)` | dex do archive resolvível no JNI_OnLoad do bulk load |
| GT Racing 2 | libs linkam → JNI_OnLoad → `exit_group(0)` | `FindClass(GLUtils/SUtils)`=null no bulk load → o jogo desiste | **mesma correção do Neon Shadow** |
| Dead Space | native-host carrega, GLES 3.2 na GPU real, Java inicializa → SIGABRT | `std::logic_error: Guest ELF is not loaded` — AAssetManager do host nativo não resolve `assets/guest_libs/` no ambiente emulado | investigar o protocolo do `nativeLoadGuest`/AAsset no modo native-host |

Logs no aparelho:
`/data/local/tmp/{avatar,mcsandstorm,rr2,neonshadow,deadspace,gt2}-v1.log`.
Screenshot RR2: `build/lab/rr2/v1.png`.

## 8. Fase de correções (pós-fix, runs v2–v5)

Correções de runtime aplicadas (todas no container, nenhuma no APK do jogo):

1. **`KILL_BACKGROUND_PROCESSES`** no `AndroidManifest.xml` do host (permissão
   normal; o stand-in de `ActivityManager` ficou de fora por ser no-op perigoso).
2. **`undeclaredArchiveActivity()`** em `GuestLauncher.kt`: classe existente no
   dex mas ausente do manifest → `ActivityInfo` default (Activity não declarada
   não precisa de registro para ser instanciada).
3. **Loader no bulk load**: `GuestNatives.loadArchive(..., loader)` +
   `RegisterExports(env, loader)` em `armbat_container.cpp` antes do `LoadApk`,
   para o `FindClass` do `JNI_OnLoad` do bulk load resolver o dex do archive
   (causa raiz única de Neon Shadow + GT2).
4. **Fallback `GuestPackageManager.getPackageInfo`**: parse local via
   `base.getPackageArchiveInfo(archivePath, flags)` quando o delegate lança
   `RuntimeException` (hook binmt quebra em Android 13: `flags` alargado para
   `long` em `IPackageManager.getPackageInfo`; MC3 §apêndice).
5. **Stand-ins `android.webkit.*`** no `platform/`: `WebChromeClient.java`
   (novo, com `CustomViewCallback` aninhada), `WebView` ganhou
   `setWebChromeClient/getWebChromeClient`, `loadDataWithBaseURL` (com
   `notifyPage` compartilhado com `loadUrl`), `goForward`; `WebSettings` ganhou
   `setSupportMultipleWindows/supportMultipleWindows`,
   `setLoadWithOverviewMode`, `setUseWideViewPort`, `setBuiltInZoomControls`,
   `setDisplayZoomControls`. Superfície completa extraída via dexdump do APK.

Gate: `./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon` →
`BUILD SUCCESSFUL`, 174 testes verdes, 0 erros, 0 warnings novos.

### 8.1 Quadro pós-correções

| Jogo | Run | Estado | Obstáculo seguinte (se houver) |
|---|---|---|---|
| Real Racing 2 | v1 | **gameplay, 0 faults** (sem correção) | — |
| MC Sandstorm HD | v2 | handoff installer→jogo **sobrevive** (sem SecurityException); `MyVideoView` shown | trava em `MyVideoView`: `LOGO.mp4` existe em `gameloft/games/sandstorm/` mas o playback nunca inicia (sem logs de MediaPlayer, 6 threads guest em futex); ~60 s o stack colapsa e volta ao menu (`build/lab/mcsandstorm/v2.png` = menu) |
| Avatar HD | v2 | fallback de activity **validado**: `installer.GameInstaller` shown (v1 = FATAL) | installer pede "dados adicionais (32 MB)" apesar de 137 MB em `gameloft/games/Avatar/data/`; tap NÃO → diálogo OK, sem handoff; check de completude do installer procura outra coisa (RE pendente) (`build/lab/avatar/v2.png`, `v2b.png`) |
| Neon Shadow | v2→v5 | **menu principal a ~60 fps, 0 faults** (`build/lab/neonshadow/v5.png`) | cadeia: v2 `JNI_OnLoad libmain/libunity=0x00010006` (fix 3 validado) → `NoSuchMethodError WebSettings.setSupportMultipleWindows` → v3 → `LinkageError onJsConfirm` (WebView de dois loaders) → v4/v5 stand-ins webkit (fix 5) → menu |
| GT Racing 2 | v3/v4 | v3: bloqueio real aparece = `VerifyError` em `GL2JNIActivity`; v4 (`--es controller native`): **sem VerifyError**, installer renderiza | spoof `xbox` colide: `GL2JNIActivity.a(InputEvent)` chama `InputEvent.getDevice()` (boot → `InputDevice` boot) enquanto campo/`check-cast`/`getDevice(int)` resolvem via `GuestClassLoader` → stand-in; duas identidades → verificador rejeita. Em `native` o jogo sobe até o spinner do installer e trava em `halt=svc syscall=125` (espera rede/OBB) (`build/lab/gtracing2/v4-native.png`) |
| Dead Space | v1 | diagnóstico fechado (§8.4) | protocolo proprietário do tradutor EA (`nativeLoadGuest`/AAsset) = ciclo dedicado |

Regressão N.O.V.A. 3 (`GloftN3HM`, `--es controller xbox`): **0 faults**,
`JNI_OnLoad libNOVA3{,_8_neon}.so=0x00010004`, `GameInstaller` →
`GL2JNIActivity` shown, `InputDevice stand-in answering 11 device(s)`, GL
contínuo (`glDrawElements` 14,9k→20,9k). A mudança de ordem do `JNI_OnLoad` e os
stand-ins webkit **não regrediram** a baseline; o `GL2JNIActivity` do NOVA3 não
colide com o stand-in (não chama `InputEvent.getDevice()` num campo tipado).

Logs: `/data/local/tmp/{mcsandstorm,avatar,neonshadow,gt2}-v2*.log`,
`/data/local/tmp/{neonshadow-v3,neonshadow-v4,neonshadow-v5,gt2-v3,gt2-v4-native,nova3-v2}.log`.

### 8.2 GT Racing 2 — requisito de modo de controle

O `VerifyError` **só** aparece com `--es controller xbox` (stand-in
`InputDevice`). Com `--es controller native` (keys/axes encaminhados, identidade
não alterada) a classe verifica e o installer aparece. Qualquer correção futura
precisa ou (a) encapsular o stand-in de forma que a identidade não colida com
`InputEvent.getDevice()` do boot (exigiria stand-in de toda a hierarquia
`InputEvent/KeyEvent/MotionEvent` — mudança estrutural), ou (b) documentar o
requisito: **GT2 roda com `controller native`**. Obstáculo seguinte em modo
native: o installer fica no spinner (espera rede/OBB), padrão MC3.

### 8.3 MC3 Fallen Nation (apêndice, 7º jogo)

Splash renderizando (`build/lab/mc3/v2.png`); trava no diálogo "Verificando
licença..." (main thread guest `halt=svc syscall=125`). `offlineLicenseCompat`
atuou (`GDRMPolicy` stubbed, gate bypassed, `LVL success fired`); aviso
`native start relaunch failed` (nome `GL2JNIActivity` hardcoded em
`GuestLicense.kt`, inofensivo aqui). `kill -3` exige `su -c` (sem root =
"Operation not permitted"). Causa do binmt: `IPackageManager.getPackageInfo`
com `flags` `long` em Android 13; hook faz `(Integer) args[1]` → fallback
`getPackageInfo` local (fix 4).

### 8.4 Dead Space — protocolo documentado para ciclo dedicado

- O APK é **apenas 64-bit** (`lib/arm64-v8a/libDeadSpace.so`, ELF64): na verdade
  um **tradutor ARM32 embutido** (strings `Guest ELF load failed`, `Guest entry
  is not executable`…). O jogo real é o ELF32 em `assets/guest_libs/
  libDeadSpace.so` (6,6 MB, `Java_com_ea_DeadSpace_DeadSpace_runEntryPoint`,
  Bullet, EAOS).
- Protocolo do host 64-bit: o dex de `DeadSpaceActivity` chama
  `nativeSetPaths(<internal>, getExternalFilesDir())` e depois passa
  `getAssets()` + a string `"guest_libs/libDeadSpace.so"` a um método nativo; o
  host abre o guest via `AAssetManager_fromJava` + `AAssetManager_open`
  (símbolos e strings `assets/guest_libs/`, `assets/%s` no ELF).
- Estado no modo native-host: o framework Java inicializa de verdade
  (`DeadSpaceStorage` save OK, `DeadSpaceDisplay` 2022x1080@60,
  `DeadSpaceAudio` 48 kHz, surface entregue, **GLES 3.2 na GPU real**); 5 ms
  depois do shown: `std::logic_error: Guest ELF is not loaded` → SIGABRT.
- O que **já está correto** no container: `ApkResources.of` constrói um
  `AssetManager` real (construtor sem-arg + `addAssetPath(framework)` +
  `addAssetPath(<apk do archive>)`); esse Resources é injetado no `mResources`
  da activity (`GuestLauncher.kt:2399`, logo `getAssets()` da activity devolve
  o AssetManager do archive) **e** é entregue ao struct `ANativeActivity`
  (`hostImage`, `GuestLauncher.kt:2055` → `AAssetManager_fromJava` em
  `armbat_container.cpp:539`). Portanto o objeto AssetManager que chega à lib
  64-bit é real e aponta para o APK do archive.
- O que falta (RE do tradutor EA, ciclo dedicado): determinar o caminho exato
  que o `nativeLoadGuest` usa (`AAssetManager_open` com prefixo `assets/`?
  abertura por path do `nativeSetPaths`? dlopen do guest a partir de fd?) e por
  que falha nesse ambiente — o asset existe e o AssetManager é o correto, então
  a falha está no protocolo interno do tradutor, não no container.

## 9. Rodada seguinte (pós-commit `f6c8961`): Neon in-game + diagnóstico fino dos 4 gates

### 9.1 Neon Shadow — **IN GAME**

Run v6: launch → menu (v5) → tap NEW GAME → cena de prólogo in-game
("ARE YOU JUST GOING TO ABANDON HUMANITY?" com NO WAY!/YES, cena 3D completa),
0 faults, GL contínuo. Screenshots `build/lab/neonshadow/v6-menu.png` e
`v6-ingame.png`. Lote 3 de 6 jogos confirmados in-game (RR2, NOVA3, Neon).

### 9.2 GT Racing 2 — installer spinner: callback de licença em formato novo

Run v5 limpo (`/data/local/tmp/gt2-v5-native.log`, modo `native`):
`GameInstaller` shown → stand-ins webkit carregados
(`WebSettings/WebViewClient/WebChromeClient`) → `bindService refused`
(GMS AnalyticsService, esperado) → **`offlineLicenseCompat: no license callback
found on …installer.ao`** → 6 threads guest em futex, main `halt=svc
syscall=125`, `calls` congelado em 44614 (determinístico, igual v4). Nenhuma
tentativa de socket no host: o installer **não** espera rede, espera o callback
de licença que o compat não soube disparar.

RE do callback (`dexdump` do APK): `installer.ao` implementa
`com.google.android.vending/licensing/e` (o callback LVL obfuscado) e expõe
`a(I)V`, `b(I)V`, `c(I)V` — **todos com `int`, nenhum void sem argumento**.
`GuestLicense.fireValid` escolhe entre `allow`, no-arg com "valid" no nome,
no-arg que comparte nome com coded, ou o menor no-arg — e devolve `false`
quando a classe não tem nenhum no-arg. Este formato (só coded) é uma variante
nova.

Mapeamento dos slots pelo bytecode de `ao`:
- `a(I)` = **allow/sucesso**: percorre a fila de `DownloadComponent` do
  installer e **remove** os componentes `main`/`patch` (os dados já existem),
  grava `TimeStamp` em `ExpansionPrefs` e parseia a versão da resposta;
- `b(I)` = **onError**: `sparse-switch` sobre o código →
  `GameInstaller.show(3|5)` (tela de erro);
- `c(I)` = terceiro slot (`show(4)`).

**Fix aplicado** (`GuestLicense.fireValid` + `codedAllowSlot`): quando o alvo
não tem nenhum void no-arg e implementa uma interface de
`com.google.android.vending.licensing.*`, dispara o slot coded `(I)V` nomeado
`a` com `POLICY_LICENSED`; o slot de erro nunca é disparado às cegas.
Coberto por teste unitário (`GuestLicenseDrmTest`: `a` dispara com 256 e `b`
não; alvo coded fora do pacote licensing é ignorado).

**Validação no Thor (v6, `--es controller native`)**:
`offlineLicenseCompat: LVL success fired (…installer.ao.a())` — o fix funciona.
Porém o guest congela **idêntico** ao v5 (`calls=44614`, mesmas 6 threads em
futex, main `halt=svc syscall=125`): o callback de licença **não** era o
bloqueio da progressão do guest. O obstáculo seguinte da progressão do
installer é outro (a fila de download / verificação OBB no lado guest-host),
não o LicenseChecker — ciclo dedicado seguinte.

### 9.3 MC Sandstorm HD — o vídeo **inicia**; o travamento é outro

Correção do diagnóstico anterior (§8.1): o log v2 mostra a pilha de mídia real
subindo — `CCodec: allocate(c2.android.vorbis.decoder)` + `c2.android.aac` às
17:11:33.5 (o `VideoView`/`MediaPlayer` do guest resolve para o framework real
do host; não há stand-in de `android.widget`/`android.media` no `platform/`).
O que falta é o codec de **vídeo** do `LOGO.mp4` (nenhum `h264`/`vp*` alocado)
e/ou o `onCompletion` nunca chegar: o gfx fica chato e ~60 s depois o guest
colapsa para o menu. Tap no meio da tela **não** pula a intro (run v3,
`mcsandstorm-v3.log`: gfx `1,1,1,1`, sem handoff). Próximos passos: (a) verificar
se o `LOGO.mp4` tem trilha de vídeo suportada e se o SurfaceView do VideoView
recebe surface no mundo guest; (b) alternativa: stand-in de `VideoView` que
dispara `onPrepared`+`onCompletion` (pula intro) — superfície de membros a
extrair do dex antes.

### 9.4 Avatar HD — gate do installer aponta para `pack.info`

Strings do dex: `/sdcard/gameloft/games/Avatar/data/…`,
`/data/data/com.gameloft.android.GAND.GloftAVHP/pack.info`, `crc32`,
`FileExists`, `downloadFinishTracker`. O installer valida a ingestão por um
manifesto `pack.info` (CRC32 por arquivo) que a ingestão do cache zip não
trouxe; sem ele, `FileExists` falha e o gate pede download. Próximo passo:
reconstruir `pack.info` a partir dos arquivos presentes (ou hook do check),
ciclo dedicado.

### 9.5 Estado consolidado do lote após a rodada

| Jogo | Estado | Bloqueio seguinte |
|---|---|---|
| Real Racing 2 | **in game** | — |
| N.O.V.A. 3 | **in game** (regressão verde) | — |
| Neon Shadow | **in game** (prólogo, v6) | — |
| MC Sandstorm HD | intro `MyVideoView` | codec de vídeo / `onCompletion`; tap não pula |
| Avatar HD | installer | `pack.info` (CRC32) ausente na ingestão |
| GT Racing 2 | installer spinner | callback LVL `ao` só-coded (`a/b/c(I)V`) |
| MC3 Fallen Nation | splash + diálogo licença | `offlineLicenseCompat` parcial (apêndice §8.3) |
| Dead Space | SIGABRT no tradutor EA | protocolo `nativeLoadGuest` (§8.4) |

## 9.6 GT Racing 2 — causa exata do travamento pós-`onAllow` (ciclo dedicado)

Corpo completo de `installer.ao.a(I)` (o slot allow) lido no bytecode:
1. grava `TimeStamp = System.currentTimeMillis()` em `ExpansionPrefs`;
2. **remove** da fila do installer os `DownloadComponent` cujo nome começa com
   `patch`/`main` desatualizados;
3. para cada entrada da resposta LVL (`licensing/a`: `f()` = contagem,
   `b(I)` = nome do arquivo, `a(I)` = url, `c(I)` = tamanho): regex
   `(\w+).(\d{1,3})` separa nome/versão, grava `<nome>FileName` em
   `ExpansionPrefs` e **atualiza ou cria** o `DownloadComponent` com url,
   tamanho e nome;
4. encaminha para a etapa de download/verificação do installer.

O travamento está **depois** desse encaminhamento: os 6 workers guest ficam
parked em condições futex por tarefa (palavras em `0x00d00000` + stride
`0x14`) e a main thread para em `halt=svc syscall=125` — a etapa de
download/verificação dentro do guest nunca recebe tarefas porque o modelo de
resposta que a alimenta vem do caminho do servidor de licença que o compat
offline ignora; sem resposta, a fila reconciliada não gera trabalho e o
installer espera indefinidamente um sinal de conclusão que não vem.

**Por que não é fix rápido**: corrigir limpo exigiria fabricar o modelo de
resposta LVL (ou o completion da etapa de download) no container — RE profundo
do downloader da Gameloft dentro do guest, fora do escopo de um ciclo rápido.
Registrado para ciclo dedicado. O fix do callback (§9.2) permanece correto e
necessário (o slot allow agora dispara; o travamento seguinte é independente dele).

## 9.7 Avatar HD — `pack.info` existe; o gate é o check de completude/versão

Descoberta que muda o diagnóstico (§9.4): `pack.info` **está presente** na
árvore ingerida — `/sdcard/Tessella/android/data/com.gameloft.android.
GAND.GloftAVHP/pack.info` (15.916 bytes, formato binário: o dex lê via
`DataInputStream.readInt()` e reescreve via `FileOutputStream`; o método
`q()Z` do `installer.GameInstaller` consome e reescreve o manifesto).
Arquivos vizinhos: `version` **vazio** (0 bytes), `InsTime=1533310457/`, e a
árvore de dados completa (`anims`, `clev`, `gui`, `heightmaps`, `intro`,
`modelsNew`, `soundraw`, `states`, `textures`, `data/`).

Leitura atual do gate: o installer compara o estado ingestado contra o que a
resposta espera (versão/conteúdo) e, com o `version` vazio, pede os 32 MB de
"additional data". O fix limpo exige o conteúdo esperado do `version` (ou o
check exato de completude) — RE do método que compara e do writer do
`version`, ciclo dedicado seguinte. Não é patch no APK: é RE do formato do
manifesto para gerar os arquivos que a ingestão não trouxe.

## 9.8 Avatar HD — gate do installer quebrado; handoff para a activity do jogo (checkpoint v7–v10)

- **Restauração da árvore de dados no aparelho**: a árvore ingerida faltava
  `data/fonts|sounds|sprites|texts` e trazia `soundraw` divergente do zip
  original; restore limpo feito (305 arquivos; árvore final = 324 arquivos,
  bate com o zip). O diálogo de "additional data" caiu 32→25 MB antes do
  restore completo — o gate nunca foi só disco.
- **RE do dispatcher (`run()`, a própria thread do `GameInstaller`)**: 31
  casos; pré-chave `.l == 21` **antes de tudo** → caminho de launch `|02a9`
  (guards `.U == 0 && .o == true`, wifi off, `createNoMedia`,
  `Tracking.onLaunchGame`, `startActivity` para a activity `Avatar`,
  `finish()`). Dispatcher por `.l`: 23..30 → `k()` (update-check); o
  `e(I)` genérico = `.aR = .l; .l = arg; .i = -1`. Dialeto do dex: o campo
  `size` dos payloads de switch carrega o **número de alvos** (não units).
- **Três armadilhas, na ordem em que apareceram**:
  1. `e(29)` **não** é transição de sucesso: o caso 29 = `.l = 29` +
     `b(0x7f03002b)` — re-exibe a pergunta. No v6 o dispatcher re-invocava
     `k()` a cada 50 ms em `l = 29` (loop infinito, tela preta).
  2. `e(21)` **redireciona**: o caso 21, com `.bl == false && .o == true`,
     re-switcha para 23 → genérico → `.l = 23`. E `.o == true` (exigido pelo
     launch) é exatamente o que dispara o redirect. Confirmado pelo dump de
     estado do v9 (`l = 23` após `e(21)`).
  3. O caminho de launch espera a static `.u` (setada por
     `onWindowFocusChanged(false)`, nunca devolvida neste ambiente) em loop
     de `sleep(100)` — `startActivity` nunca chegava (v7/v8).
- **Fix (só runtime, sem patch no APK)**: `skipUpdateCheck` one-shot escreve
  `l = 21` **direto no campo** (o pre-check lê `.l` antes de tudo), restaura
  os guards `.U = 0` / `.o = true` e limpa `.u` (uma vez + 6 re-limpezas a
  cada 500 ms enquanto o handoff assenta); dump de estado a +3 s
  (`l i U o u W be n a m`) torna qualquer stall seguinte atribuível pelo
  log. `skipInstallerDialog` virou somente-log (um gatilho só).
  `CACHE_VERSION` fica 48 — o bytecode do rewrite não muda.
- **Thor v10 (evidência)**: `bypass set launch screen l=21` →
  `guest activity requested: …GloftAVHP.Avatar` → `MyVideoView` (intro) →
  `Avatar` shown 8 s depois; lifecycle completo (`onCreate`/`onStart`/
  `onResume`, `launch stage: READY`), surface 898×480, contexto GL na thread
  8387, `first glDrawArrays` + 784 draws — **o código do próprio jogo roda
  sob o tradutor; o gate do installer está quebrado**.
- **Limite do checkpoint (regra de escopo)**: após o handoff a UI do guest
  sai do foreground sem log de crash (guest vivo: 9 live / 6 blocked,
  `sample: pc=0x00f00004`); a tela volta para a home do Tessella
  (`build/lab/avatar/state-v10.png`). O stall dentro da activity `Avatar`
  (libs `.so` do jogo / re-check próprio) é o ciclo dedicado seguinte; este
  commit fecha o checkpoint já validado.
- Gate: `BUILD SUCCESSFUL`, 179 testes, 0 falhas; APK instalado no Thor.

## 9.9 Avatar HD — do handoff ao in-game: `moveTaskToBack` e a corrida nativa (checkpoint v49 + probe GLES)

- **O segundo "volta pra home" não era `moveTaskToBack`**: no v11 o absorvedor
  de foco do vídeo funcionou (`video focus=true/false absorbed, task kept`) e a
  task ficou em foreground — mas o processo guest **morreu de SIGSEGV**
  (`SEGV_ACCERR` numa página `---p`, `tombstone_20`, `Process …:guest has
  died`) ~4,4 s após `Avatar` shown; o host voltou à home porque o processo
  morreu, não porque alguém mandou a task pro back.
- **Causa exata (symbolização do backtrace)**: `memcpy` dentro de
  `ScanClientIndices` (`runtime/src/hle/guest_gles.cpp`), no caminho
  `glDrawElements` sem element buffer; os args do draw crashed vieram dos
  regs guest: `GL_TRIANGLES, 3168, GL_UNSIGNED_SHORT, 0x201fd000`. A tabela de
  páginas dizia "mapped" enquanto a página host já era `PROT_NONE`: **corrida
  do próprio guest** (loader munmapando o buffer enquanto o renderer desenha) —
  `IsMapped` passa, `Unmap` concorrente withdraw+mprotect, `memcpy` faulta e
  mata o container.
- **Fix (só runtime)**: `BeginGuestReadProbe`/`EndGuestReadProbe`
  (`crash_handler.h/.cpp`): um fault host sob probe ativo faz `siglongjmp` de
  volta ao leitor antes de qualquer relatório; `ScanClientIndices` roda sob
  `sigsetjmp` e, em fault, **descarta o draw** com log limitado
  (`index scan faulted … draw dropped (guest race)`) em vez de matar o
  processo.
- **v49**: `videoFocusChanged` absorve `MyVideoView.onWindowFocusChanged` — o
  vídeo de intro não manda mais a task pro back no handoff vídeo→`Avatar`.
- **Thor v12**: sem SIGSEGV, sem `has died`, guest em foreground contínuo; o
  renderer roda (`glDrawElements` 475→17247 em ~2,5 min, `glClear`/
  `glViewport` por frame); o jogo chega ao **menu interativo próprio** (o tap
  muda a tela) — mas as texturas renderizam **branco** (56
  `glCompressedTexImage2D` sem efeito visível; UI toda branca com contornos
  azuis). **Obstáculo estrutural novo** (formato de textura/material), fora do
  escopo deste checkpoint: ciclo dedicado seguinte, antes da fila
  (Sandstorm → MC3 → Dead Space).
- Gate: `BUILD SUCCESSFUL`, 180 testes, 0 falhas; APK instalado no Thor.
  Evidência: `build/lab/avatar/gameplay.png` (menu in-game, texturas brancas).

## 9.10 Avatar HD — texturas S3TC/DXT corrigidas de forma genérica (GLES 1.x dispatch + decodificador BC1/BC2/BC3)

- **Diagnóstico (`libavatar.so` + assets no aparelho)**:
  - `pig::video::GLES11Texture::Load` (`0x112328`) roda em contexto **GLES 1.1**
    (`CurrentContextVersion() == 1`), importa apenas `glCompressedTexImage2D`
    (sem `glTexImage2D`), lê cabeçalhos DDS (`data/textures`, `sprites`, `fonts`)
    e envia todas as texturas como S3TC: `0x83f0` (`DXT1`), `0x83f2` (`DXT3`) e
    `0x83f3` (`DXT5`).
  - Logo após `glCompressedTexImage2D`, o jogo chama `glGetError()` e executa
    `glDeleteTextures` sempre que há erro (`glGenTextures=56 glDeleteTextures=57`),
    deixando todos os quads com textura 0 (branco sólido).
- **Correção genérica (`runtime/include/armbat/hle.h`, `runtime/src/hle/guest_gles.cpp`)**:
  - **Decodificador S3TC em software (`DecodeCompressedTexture`)**: além de ETC1
    (`0x8d64`), `glCompressedTexImage2D` e `glCompressedTexSubImage2D` agora
    decodificam `0x83f0` (`DXT1_RGB`), `0x83f1` (`DXT1_RGBA`), `0x83f2` (`DXT3`)
    e `0x83f3` (`DXT5`) para `RGBA8888` sob `TightUnpack`, tratando níveis MIP
    pequenos/NPOT e mantendo interpolação 4-cores obrigatória em DXT3/DXT5 e
    alfa punchthrough em `0x83f1`.
  - **Dispatch ES1/ES2 (`GlForVersion`)**: `StashHostError`, `glGetError`,
    `DriverCompressedFormatCountRaw`, `DriverCompressedFormats`, `ValueCountQuery`,
    `Etc1MaxDimension`, `guest_integer`, `glGetIntegerv`, `glTexImage2D`,
    `glTexSubImage2D`, `glCompressedTexImage2D`, `glCompressedTexSubImage2D`,
    `glTexParameteri`, `glTexParameterf` e `ForceAnisotropy` agora selecionam
    `libGLESv1_CM` quando `CurrentContextVersion() == 1` (com fallback para
    `libGLESv2`/`libGLESv3`), preservando também `state->pending_error` via
    `StashHostError` + CAS no caminho passthrough.
- **Testes e validação no Thor (`192.168.1.198:5555`)**:
  - JVM + build: `./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon`
    → `BUILD SUCCESSFUL` (`tests=187, failures=0, errors=0, skipped=0`);
    APK salvo em `APK/debug/tessella-debug.apk` e instalado no Thor.
  - Nativo no Thor (`Adreno (TM) 740, OpenGL ES-CM 1.1`):
    - `tests/gles_compressed_test.cpp` (`PASS (0 failures)`, 17 checks): cobre
      DXT1 RGB/RGBA (4 cores e 3 cores), DXT3, DXT5 (ambos ramos de alfa e
      empacotamento 48-bit), NPOT/sub-bloco (`1x1`, `2x2`, `5x5`), ETC1, entrada
      truncada/formato inválido e upload real via `A32Machine` + `HleRegistry` em
      pbuffer GLES 1.1 com `glGetError() == 0` e leitura por `glReadPixels`.
    - `guest_probe_test`: `0 failure(s)` (33 checks).
  - **Avatar HD (`com.gameloft.android.GAND.GloftAVHP`)**:
    `gles: software-decoding S3TC format=0x83f3 512x512 (es1)`,
    `glGenTextures=56 glCompressedTexImage2D=56 glBindTexture=9465 glDeleteTextures=1`,
    `glDrawElements=24090`, 0 faults. Evidência visual:
    `build/lab/avatar/gameplay-textured.png` (`1920x1080`, cena 3D e UI
    completamente texturizadas).
  - **Regressão N.O.V.A. 3 (`com.gameloft.android.ANMP.GloftN3HM`)**:
    `glDrawElements=1817`, `glCompressedTexImage2D=623`, `glDeleteTextures=3`,
    0 faults.

## 9.11 MC Sandstorm HD — validação `sandstorm-v5` no build `7db7e53` (intro → menu interativo)

- **Setup no AYN Thor (`192.168.1.198:5555`)**: build `7db7e53` com
  `--es launch com.gameloft.android.GAND.GloftMCHP --es license on --es controller native --es mode dynamic_jit`
  (log em `/data/local/tmp/sandstorm-v5.log`).
- **Transição & controle de task**:
  - `GameInstaller` → `Sandstorm` → `MyVideoView`, com
    `guest task: moveTaskToBack(true) absorbed for com.gameloft.android.GAND.GloftMCHP.Sandstorm`
    mantendo a task em foreground contínuo (`GuestActivity` em `topResumedActivity`).
  - `state-v4.png` mostrou o vídeo de intro em execução sem `mSkip` inicialmente
    visível; em `sandstorm-v5`, o toque na tela revelou
    `com.gameloft.android.GAND.GloftMCHP:id/skip` em `[883,916][1037,1053]`.
  - O `input tap 960 985` encerrou `MyVideoView` e devolveu foco limpo para
    `com.gameloft.android.GAND.GloftMCHP.Sandstorm`.
- **Renderização e interação**:
  - Tela inicial ("MODERN COMBAT SANDSTORM" / "НАЖМИТЕ НА ЭКРАН") avançou com
    toque em `960 540` para o menu principal completo (`НОВАЯ ИГРА`,
    `ВЫБОР УРОВНЯ`, `СЕТЕВАЯ ИГРА`, `ВЫХОД`, `Gameloft LIVE`).
  - `gfx counts`: `glDrawElements=13861`, `glDrawArrays=15`, `glGenTextures=6`,
    `glTexImage2D=15`, `glBindTexture=6625`, **0 faults**.
  - Evidência visual: `build/lab/sandstorm/gameplay.png`.

## 9.12 Modern Combat 3 (MC3) — `isInstallScreen` estrutural, `drmNativeStart` por manifest e validação `mc3-v2`

- **Causa raiz (`mc3-v1` no build `43fb4fe`)**:
  - Colisão de nome ProGuard em `GuestDex.isInstallScreen`: o padrão por nome
    `.../installer/s;` capturava o `Runnable` do MC3 que apenas chama
    `ProgressDialog.dismiss()` para fechar o modal `"Verificando licença..."`
    (no **9mm HD**, `installer/s.run()` constrói a tela com `GameInstaller.setContentView`).
  - `GuestLicense.drmNativeStart()` hardcodava `"$pkg.GL2JNIActivity"`, ausente no
    manifest do MC3 (cuja `MAIN`/`LAUNCHER` é `GloftM3HM`), gerando `ActivityNotFoundException`.
  - Diálogos de uma `Hosted` activity filha permaneciam sem varredura em `destroyHosted()`.
- **Correções genéricas aplicadas**:
  - `GuestDex.kt` (`CACHE_VERSION` `50 -> 51`): `isInstallScreen(method)` estrutural —
    rejeita métodos que chamam `Dialog*.dismiss()` e exige `setContentView`/`addContentView`.
  - `GuestLicense.kt`: `drmNativeStart()` resolve o alvo pelo manifest
    (`GL2JNIActivity` se declarada, senão `MAIN`/`LAUNCHER`), pula relançamento se já
    estiver vivo na pilha e aplica `REORDER_TO_FRONT | CLEAR_TOP | SINGLE_TOP`.
  - `GuestLauncher.kt`: `bindLaunchContext()`/`clearLaunchContext()`, suporte a
    `REORDER_TO_FRONT` / `CLEAR_TOP | SINGLE_TOP` em `open()`, e
    `dismissOrphanedDialogs(hosted)` em `destroyHosted()` escopado por `contextBelongsTo`.
- **Gate unitário**: `./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon`
  verde (`190` testes, `0` falhas), incluindo testes reais via `dexlib2` em
  `GuestDexRewriteTest` (`Gloft9MHM/installer/s` vs `GloftM3HM/installer/s`) e resolução
  de manifest em `GuestLicenseDrmTest`.
- **Validação no AYN Thor (`192.168.1.198:5555`)**:
  - **MC3 (`mc3-v2`, `--es license on --es controller native --es mode dynamic_jit`)**:
    zero `ActivityNotFoundException`, zero captura indevida de `s.run()`,
    `native start target com.gameloft.android.ANMP.GloftM3HM.GloftM3HM already alive on stack; finishing installer`,
    sem janela `ProgressDialog` órfã (`build/lab/mc3/v2-title.png` limpa). Após toque na
    tela inicial (`960 540`), entra no menu 3D principal interativo (`CAMPANHA` /
    `MULTIJOGADOR`, texturas normais, `glDrawElements=169167`, `glCompressedTexImage2D=371`,
    **0 faults**, `build/lab/mc3/gameplay.png`, `/data/local/tmp/mc3-v2.log`).
  - **Smoke check 9mm HD (`com.gameloft.android.ANMP.Gloft9MHM`, `/data/local/tmp/mm9-regression.log`)**:
    `skipInstaller` continua disparando normalmente em `Gloft9MHM/installer/s.run()`
    (`install bypass dismissed the status dialog` → `install bypass fired startGame()` →
    `MyVideoView` → `GLGame`); o abort subsequente em `GameRenderer.nativeInit`
    (`GetArrayLength` em `GOOGLE_DRM checkoint 1`) é pré-existente do `nativeStart` não
    patcheado em `libCopStory.so`.

## 9.13 Dead Space (1.2.0) — `cacheDir` POSIX em modo `native-host` e validação `deadspace-v2`

- **Causa raiz (`deadspace-v1` no build `b6fe2a2`)**:
  - `com.eamobile.BridgeInit.init()` define `TMPDIR = activity.getCacheDir()` antes do
    self-check do `Arm32Bridge` embutido em `lib/arm64-v8a/libDeadSpace.so`.
  - O `Arm32Bridge_CPU` abre `$TMPDIR/arm32-cpuinfo-XXXXXX` via `mkstemp`, reabre com
    `open`, chama `unlink()` e valida `fstat(fd)->st_nlink == 0`. No `GuestContext.getCacheDir()`
    anterior (`/storage/emulated/0/Tessella/android/data/.../cache`), o FUSE/MediaProvider
    mantinha `st_nlink == 1` (`.fuse_hidden*`), causando `ARMv7 cpuinfo selfcheck result=FAIL`
    e `std::logic_error: Guest ELF is not loaded` (`SIGABRT`).
- **Correção genérica (`GuestLauncher.kt`)**:
  - Helpers `GuestLauncher.resolveGuestCacheDir` e `GuestLauncher.resolveGuestCodeCacheDir`:
    quando `nativeHost == true`, `GuestContext.getCacheDir()` e `getCodeCacheDir()` passam
    a responder com diretórios privados internos do host
    (`File(host.cacheDir, "guest/$guestPackage")` e
    `File(host.codeCacheDir, "guest/$guestPackage")`, ext4/f2fs com semântica POSIX),
    preservando `getExternalCacheDir()` e todos os paths dos jogos 32-bit emulados.
  - Gate unitário: [GuestCacheDirTest.kt](app/src/test/java/dev/armbat/GuestCacheDirTest.kt)
    cobre `nativeHost == true` vs `false` e contrato de `unlink` com arquivo aberto
    (`193` testes no total, `0` falhas).
- **Validação no AYN Thor (`192.168.1.198:5555`, `deadspace-v2`)**:
  - `--es launch com.eamobile.deadspace_full_azn --es license on --es controller native --es mode dynamic_jit`,
    confirmação no modal `"APK 64-bit"` (`"Abrir mesmo assim"`).
  - Log (`/data/local/tmp/deadspace-v2.log`): `Arm32Bridge_CPU: ARMv7 cpuinfo selfcheck uid=10135 result=PASS`,
    `guest activity shown: com.eamobile.deadspace_full_azn.DeadSpaceActivity`,
    `DeadSpaceGLES3: OpenGL ES 3.2`, **0 faults**.
  - Evidência visual: tela de dicas (`v2-25s.png`) → `//Select Difficulty` → cena 3D em
    tempo real completamente texturizada (`build/lab/deadspace/gameplay.png`).

## 9.14 Fase 2 — Blindagem in-game (MC3 pós-cutscene, Sandstorm, FPS/MSAA/AOT)

1. **Commit 1 — Contrato `launchMode` (`GuestLauncher.kt`, `GuestActivityLaunchModeTest.kt`)**:
   - `hostedInfo()` copia `archive.launchMode` e `open()` aplica `REUSE_TOP` (`singleTop`),
     `CLEAR_TO_EXISTING` (`singleTask`/`singleInstance`/`CLEAR_TOP|SINGLE_TOP`) e
     `REORDER_TO_FRONT` (`onNewIntent` em vez de duplicar a Activity).
   - **MC3 no Thor**: transição `MyVideoView` → `GloftM3HM` reutilizou a instância viva
     (`guest activity reused (REUSE_TOP, launchMode=1)`), eliminando a tela preta; Missão 1
     em 3D confirmada visualmente (`build/lab/mc3/ingame-post-cutscene.png`, `glDrawElements`
     `2306738 -> 2465012`, **0 faults**).
2. **Commit 2 — Touch legado + dispatch GLES 1.1 (`GuestMotionEvent.kt`, `GuestDex.kt` v52, `TouchComposer.kt`, `guest_gles.cpp`)**:
   - `MotionEvent.getX(I)/getY(I)/getPointerId(I)` redirecionados para `GuestMotionEvent`;
     `TouchComposer` unificado em IDs compactos `0..31`; core compartilhado ES1/ES2
     (`glPixelStorei`, `glEnable/Disable/IsEnabled`, `glBlendFunc`, `glTexParameteriv/fv`,
     `glGenTextures`, `glBindTexture`, `glDrawArrays`, `glDrawElements`, etc.) roteado via
     `GlForVersion(CurrentContextVersion(), es1, es2)`; `ForceAnisotropy` verifica
     `GL_EXT_texture_filter_anisotropic` e sonda `0x84FE` uma vez por contexto sob
     `StashHostError` (evitando `GL_INVALID_ENUM` no wrapper ES1 do Adreno 740).
   - **Thor**: `gles_compressed_test` `PASS (0 failures)` (inclui upload 3×2 RGB com
     `UNPACK_ALIGNMENT=1`, `ForceAnisotropy` sem erro e `glEnable(GL_ALPHA_TEST)` no ES1).
     **MC Sandstorm HD** entrou na Missão 1 com swipes multitoque sem crashes
     (`glDrawElements` `100059 -> 110595`/`19846`, 0 exceções em `/data/local/tmp/sandstorm-commit2.log`),
     com cercas/palmeira próxima recortadas (`GL_ALPHA_TEST`); artefato aberto em análise
     futura: billboards de palmeiras distantes e faixas do HUD ainda exibem listras horizontais
     apesar de todos os 40 formatos `glTexImage2D` (`0x1908`/`0x1401`, `0x8033`, `0x1906`)
     terem `err=0x0` com `align=1`.
3. **Commit 3 — FPS Limiter real, EGL14 MSAA/Sharpening, AOT sem auto-envenenamento (`tessella_tweaks.h`, `guest_android.cpp`, `armbat_container.cpp`, `GuestPresent.kt`, `GuestDex.kt` v53, `image_enhance.cpp`, `tessella_aot.cpp`)**:
   - Atomics `TargetFps`/`SwapCount`/`PaceFrame()` em `eglSwapBuffers` + `GuestPresent.nativePresent`,
     `--ei targetFps` + `GuestScreen.targetFps`, `EGL14.eglChooseConfig`/`eglSwapInterval` em
     `GuestPresent` e bypass do FBO 1x de sharpening/SMAA quando `Msaa() > 1`.
   - `tessella_aot.cpp` registra `precompiled_addrs` em `MachineState` para que `ForEachCachedBlock`
     nunca grave blocos pré-compilados em `.hot`, dispensa threads auxiliares/áudio
     (`fmod`, `audio`, `sound`, `worker`, `preload`, `watchdog`, etc.), limita `StaticFull` a 1
     thread primária via `static_claimed` com orçamento (`1500 ms` / `25000` blocos) e mantém
     `dynamic_jit` como padrão explícito. **Transparência sobre `static_recomp_full`**: executa
     pré-tradução em RAM guiada pelo índice estático a cada sessão (não grava binário ARM64 em disco).
   - **Thor**:
     - JVM `201` testes verdes (`0` falhas), `guest_probe_test` (`0 failure(s)` incl.
       `PaceFrame(30)` >= 140 ms e `ShouldRecordHotBlock`), `gles_compressed_test` `PASS (0 failures)`.
     - **Neon Shadow (`targetFps=30`, `dynamic_jit`)**: `fps: measured 30.0 fps (target=30, unlock=0, swaps=172 -> 323)`
       em janela de 5,03 s (`/data/local/tmp/neon-fps30.log`).
     - **Neon Shadow (`hybrid_auto`, cache antigo limpo)**: `FMODAudioDevice`, `FMOD stream thr`,
       `FMOD file threa` e `UnityWorker` dispensados (0 ms de stall); `recomp_stats.json` com
       `precompiledBlocks=0`, `.hot` limpo apenas com `UnityMain`/`__MONO__` (`libmain=64`,
       `libmono=50017`, `libunity=69496`).


