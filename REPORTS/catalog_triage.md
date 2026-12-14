# Triagem Completa do Catálogo — Tessella (`HEAD 66f1364`)

- **Data:** 2026-12-13
- **Build avaliado:** `dev.dfd.tessella.debug` (`master` @ `66f1364`, zero alterações de código)
- **Dispositivo:** AYN Thor (`192.168.1.198:5555`) — `/storage/emulated/0` com `25 GB` livres antes da triagem e `19 GB` livres após limpeza dos mods temporários
- **Acervo analisado:** 22 APKs + 14 ZIPs de cache em `/home/dfdx047/Downloads/Jogos Android` + 1 APK adicional já presente no aparelho (`com.madfingergames.deadzone-2.10.0.apk`, cujo ZIP `2035` está em Downloads) = **23 APKs avaliados** (**21 jogos únicos**, pois *Asphalt 8* e *NFS Most Wanted* têm variante 32-bit limpa e variante 64-bit mod).

---

## 1. Resumo Executivo

| Classificação | Quantidade (APKs) | Jogos / Variantes |
| :--- | :---: | :--- |
| **`PASS (GAMEPLAY)`** | **8** | Modern Combat 3, Neon Shadow, Avatar HD, Real Racing 2, N.O.V.A. 3, Dead Space, Shadowgun, NFS Most Wanted (32-bit) |
| **`VISUAL BUG`** *(gameplay 3D funcional)* | **2** | Modern Combat: Sandstorm HD, Eisenhorn: XENOS |
| **`MENU ONLY`** | **0** | — |
| **`BOOT/DRM FAIL`** *(inclui 1 com `MISSING DATA` e 1 online-only encerrado)* | **13** | 9mm HD, GT Racing 2, BackStab HD, Spider-Man HD (+`MISSING DATA`), MC2 Black Pegasus HD, Asphalt 8 (32-bit), Asphalt 8 (64-bit mod), Shadowgun: DeadZone (online-only), TASM 2 (mod `amr64`), Gangstar Vegas (mod `amr64`), MC4 (mod AOT), FIFA 14 (mod packer), NFS Most Wanted (64-bit mod) |
| **Total** | **23** | **10 títulos já jogáveis em 3D** (`8 PASS + 2 VISUAL BUG`) |

### Observações de Inventário e Colisões
- **Colisões de `packageName`:** *Asphalt 8* (`com.gameloft.android.ANMP.GloftA8HM`) e *NFS Most Wanted* (`com.ea.games.nfs13_row`) possuem dois APKs com o mesmo pacote (original 32-bit vs mod 64-bit). Cada variante foi testada isoladamente; no Thor permaneceu o *NFS Most Wanted (32-bit)* validado em gameplay e os mods `native-host` falhos (`>600 MB` cada) foram removidos após evidência.
- **Detecção `<activity-alias>` validada:** Em `NFS-Most-Wanted-v1-3-128.apk`, `MAIN/LAUNCHER` é um `<activity-alias>` (`com.ea.ironmonkey.GameActivity` → `PermissionsActivity`), resolvido corretamente pelo Tessella até corrida 3D.

---

## 2. Matriz Completa do Catálogo (23 APKs)

| # | Jogo / Variante | Pacote (`versionName`) | ABI / Engine | Status Real | Até onde chegou | Erro exato / Evidência |
| :---: | :--- | :--- | :--- | :--- | :--- | :--- |
| 1 | **Modern Combat 3: Fallen Nation** | `com.gameloft.android.ANMP.GloftM3HM` (`1.1.7g`) | `armeabi`, `armeabi-v7a`, `x86` / GLES 2.0 | **`PASS (GAMEPLAY)`** | Missão 1 3D interativa (`119 FPS`) | Build `66f1364` (Fases 2/3): 0 faults. |
| 2 | **Neon Shadow** | `com.crescentmoongames.neonshadow` (`1.40`) | `armeabi-v7a`, `x86` / GLES 2.0 (Unity) | **`PASS (GAMEPLAY)`** | Gameplay FPS 3D (`30.0 FPS` cap live) | Build `66f1364` (Fases 2/3): 0 faults. |
| 3 | **Avatar HD** | `com.gameloft.android.GAND.GloftAVHP` (`1.0.2`) | `armeabi-v7a` / GLES 1.1 (S3TC SW) | **`PASS (GAMEPLAY)`** | Cena 3D texturizada pós-intro | Validado no build `7db7e53` / `66f1364`: 0 faults. |
| 4 | **Real Racing 2** | `com.ea.game.realracing2_OTD_row` (`000851`) | `armeabi` / GLES 1.1/2.0 | **`PASS (GAMEPLAY)`** | Corrida 3D real na pista | `batch4`: 0 faults. |
| 5 | **N.O.V.A. 3** | `com.gameloft.android.ANMP.GloftN3HM` (`1.0.7`) | `armeabi-v7a`, `x86` / GLES 2.0 | **`PASS (GAMEPLAY)`** | Gameplay 3D primeira fase | Smoke test pós-hardening (`0a438bc`+): 0 faults. |
| 6 | **Dead Space** | `com.eamobile.deadspace_full_azn` (`1.2.0`) | `arm64-v8a` (`native-host`) / GLES 2.0 | **`PASS (GAMEPLAY)`** | Gameplay 3D completo | `batch4` (`66f1364` com `cacheDir` privado): 0 faults. |
| 7 | **Shadowgun: Anniversary Edition** | `com.madfingergames.shadowgun` (`1.7.0`) | `armeabi-v7a`, `x86` / GLES 2.0 (Unity) | **`PASS (GAMEPLAY)`** | Nível 1 3D completo com normal maps e legenda (`GAME LOADED`) | `glDrawElements=64491`, `eglSwapBuffers=3450`, `glCompressedTexImage2D=714`, 0 faults. [gameplay.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/shadowgun/gameplay.png) |
| 8 | **Need for Speed: Most Wanted (32-bit)** | `com.ea.games.nfs13_row` (`1.3.128`) | `armeabi-v7a`, `x86` / GLES 2.0 | **`PASS (GAMEPLAY)`** | Corrida 3D em Fairhaven (reflexos, sombras, tráfego) | Passa EULA + splash, `glDrawElements=93659`, `glCompressedTexImage2D=424`, 0 faults. [gameplay.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/nfsmw-32/gameplay.png) |
| 9 | **Modern Combat: Sandstorm HD** | `com.gameloft.android.GAND.GloftMCHP` (`3.4.2`) | `armeabi` / GLES 1.1 | **`VISUAL BUG`** | Missão 1 3D jogável (controles ao vivo testados) | `glDrawElements=59916`, 0 faults; **artefato visual:** listras pretas em billboards distantes (palmeiras) e faixa do HUD. |
| 10 | **Eisenhorn: XENOS** | `com.pixelherogames.xenos` (`1.0`) | `armeabi-v7a` / GLES 2.0 (UE3) | **`VISUAL BUG`** | Corredor 3D interativo (movimento + áudio OpenSL ES) | Compila 364 shaders, 4805 texturas, `glDrawElements=758168`, 0 faults; **artefato visual:** banding/posterização esverdeada escura nas paredes e fundo do menu. [gameplay4.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/eisenhorn/gameplay4.png) |
| 11 | **9mm HD** | `com.gameloft.android.ANMP.Gloft9MHM` (`1.0.1`) | `armeabi-v7a` / GLES 2.0 | **`BOOT/DRM FAIL`** | `MyVideoView` → transição para `GLGame` | Crash nativo null-deref: `sig=11 addr=0x00000000 pc=libCopStory.so+0x280354 (GLGame_nativeInit+0x864)`. |
| 12 | **GT Racing 2** | `com.gameloft.android.ANMP.GloftRAHM` (`1.6.1b`) | `arm64-v8a`, `armeabi-v7a` (roda arm32) | **`BOOT/DRM FAIL`** | Passa `GameInstaller`, mostra splash `GAMELOFT`, alcança `first glGetError` | `FATAL EXCEPTION: Thread-32`: `RuntimeException: Stub! at org.apache.http.impl.client.DefaultHttpClient.<init>(SourceFile:8)`. [state1.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/gtracing2/state1.png) |
| 13 | **BackStab HD** | `com.gameloft.android.ANMP.GloftSDHM` (`1.2.8d`) | `armeabi-v7a` | **`BOOT/DRM FAIL`** | `Game` → `GameInstaller` → `LVL success fired (ab.a())` | Após `destroy: destroyed GameInstaller`, guest PID `26312` envia `SIG: 9` para si próprio (`Process.killProcess(myPid)`). |
| 14 | **Spider-Man HD** | `com.gameloft.android.ANMP.GloftAMHM` (`1.2.3e`) | `armeabi-v7a` | **`BOOT/DRM FAIL`** *(+`MISSING DATA`)* | Splash Gameloft → `GameInstaller` → `LVL success fired (ag.a())` | Sem ZIP de cache em Downloads; além disso, após destruir `GameInstaller`, `moveTaskToBack(true) absorbed` e guest PID `27129` envia `SIG: 9` para si próprio. [state1.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/spiderman-tm/state1.png) |
| 15 | **Modern Combat 2: Black Pegasus HD** | `com.gameloft.android.GAND.GloftBPHP.ML` (`1.0.5`) | `armeabi-v7a` | **`BOOT/DRM FAIL`** | `SplashActivity` → tela do `GameInstaller` | Pede download `"Dados adicionais (221 MB)"`; `FileNotFoundException` em `CheckPoint.bin` e `pack.info` apesar do cache `GloftBPHP` presente. [state2.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/mc2/state2.png) |
| 16 | **Asphalt 8: Airborne (32-bit)** | `com.gameloft.android.ANMP.GloftA8HM` (`7.3.1a`) | `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64` | **`BOOT/DRM FAIL`** | Tela de erro Java no boot (`MainActivity.onCreate`) | `NoSuchMethodError: No static method getDefaultUserAgent(Context)Ljava/lang/String; in class Landroid/webkit/WebSettings` (em `guestplatform.dex`, chamado por `MobileAds.initialize`). [state4.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/asphalt8-32/state4.png) |
| 17 | **Asphalt 8: Airborne (64-bit Mod 5592)** | `com.gameloft.android.ANMP.GloftA8HM` (`7.3.1a`) | `arm64-v8a` (`native-host`) | **`BOOT/DRM FAIL`** | Tela de erro Java após carregar `libAsphalt8.so` | Mesmo erro exato da versão 32-bit: `NoSuchMethodError: WebSettings.getDefaultUserAgent(Context)` em `MobileAds.initialize`. [state2.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/asphalt8-mod/state2.png) |
| 18 | **Shadowgun: DeadZone** | `com.madfingergames.deadzone` (`2.10.0`) | `armeabi-v7a` / GLES 2.0 (Unity) | **`BOOT/DRM FAIL`** | Tela `"LOADING PLEASE WAIT..."` (`glDrawElements=6`) | Falha em `rename .../il2cpp/etc/mono/...: No such file or directory`; título **exclusivamente online** com servidores desligados. [state1.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/deadzone/state1.png) |
| 19 | **The Amazing Spider-Man 2 (Mod `amr64`)** | `com.gameloft.android.ANMP.GloftASHM` (`1.2.8d`) | `arm64-v8a`, `armeabi-v7a` (`org.amr64.probe`) | **`BOOT/DRM FAIL`** | `GameLauncherActivity` + overlay `"APKAWARD.COM — Não foi possível preparar os arquivos"` | Wrapper `amr64-cache` falha na preparação mesmo com os OBBs `1.2 GB` extraídos em `android/obb/...`. [state3.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/tasm2/state3.png) |
| 20 | **Gangstar Vegas (Mod `amr64`)** | `com.gameloft.android.ANMP.GloftG4HM` (`1.2.2b`) | `arm64-v8a` (`native-host` + emulador `RioLoader`) | **`BOOT/DRM FAIL`** | `BootstrapActivity` extrai OBB `2.1 GB` e abre `GloftG4HM` | Emulador ARM32 embutido do mod falha em `GLThread 88`: `UnsatisfiedLinkError: GL2JNILib_step: Guest memory read fault at 48 library=libgl2jni.so`. [state1.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/gangstar4/state1.png) |
| 21 | **Modern Combat 4: Zero Hour (Mod AOT)** | `com.gameloft.android.ANMP.GloftM4HM` (`1.2.3f`) | `arm64-v8a` (`native-host` + tradutor AOT embutido) | **`BOOT/DRM FAIL`** | `SetupActivity` extrai `1.1 GB`, roda `MyVideoView` e abre `MC4` | `SIGABRT` na `GLThread` em `libModernCombat4.so`: `InAppBilling::getItemList` → `GlWebToolsCore::Update` → `AndroidBilling::RequestConfirmProductV1::Update`. [state1.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/mc4/state1.png) |
| 22 | **FIFA 14 (Mod `apkaward`)** | `com.ea.game.fifa14_row` (`1.3.6`) | `arm64-v8a` (`native-host` + stub packer) | **`BOOT/DRM FAIL`** | Falha imediata no boot antes de abrir Activity | `classes.dex` foi substituído por stub packer de `15.104` bytes; `ClassNotFoundException: com.ea.game.fifa14.Fifa14Activity`. [state2.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/fifa14/state2.png) |
| 23 | **NFS Most Wanted (64-bit Mod APK_Award)** | `com.ea.games.nfs13_row` (`1.3.128`) | `arm64-v8a` (`native-host` port mod) | **`BOOT/DRM FAIL`** | Falha em `GameActivityMain.onCreate` | `UnsatisfiedLinkError: couldn't find "libfmodex.so"` em `NfsNative.loadGameLibraries` (APK contém apenas `lib/arm64-v8a/libapp.so` e depende de carga customizada do port). [state2.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/nfsmw-mod/state2.png) |

---

## 3. Agrupamento por Causa Raiz Genérica

### A. Correções genéricas no runtime/container do Tessella

| Causa Raiz Genérica | Jogos destravados / corrigidos | Detalhe técnico observado |
| :--- | :---: | :--- |
| **1. Stand-in `android.webkit.WebSettings.getDefaultUserAgent(Context)`** | **2** (*Asphalt 8 32-bit*, *Asphalt 8 64-bit mod*) | Ambos quebram antes do jogo no `MobileAds.initialize` porque `guestplatform.dex` substituiu `android.webkit.WebSettings` sem expor o método estático `getDefaultUserAgent(Context)`. Implementar/delegar no stand-in (ou restringir stand-in por política) desbloqueia o boot completo de apps com AdMob SDK moderno. |
| **2. Ciclo `GameInstaller` → `Game` com `Process.killProcess(myPid)` (`SIG: 9`)** | **2** (*BackStab HD*, *Spider-Man HD* — este após adicionar cache) | Em ambos, `Game` inicia `GameInstaller`, `offlineLicenseCompat` dispara `LVL success fired` + `finishing installer` e absorve `moveTaskToBack(true)`, mas o guest encerra o próprio processo (`SIG: 9`) ao destruir `GameInstaller` ou receber resultado inesperado. |
| **3. Fornecer / mapear `org.apache.http.legacy` real para o guest** | **1** (*GT Racing 2* — e qualquer legado API <28 usando `DefaultHttpClient`) | Embora o manifest do host declare `<uses-library android:name="org.apache.http.legacy"/>`, o `GuestClassLoader` ou o runtime expõe a classe stub do framework Android (`RuntimeException: Stub! at DefaultHttpClient.<init>`). Expor `org.apache.http.legacy` no classpath do guest destrava *GT Racing 2*. |
| **4. Bypass / mapeamento de `pack.info` e `CheckPoint.bin` em `GameInstaller` legado** | **1** (*MC2: Black Pegasus HD*) | Mesmo com os 411 MB de `gameloft/games/GloftBPHP` presentes, o `GameInstaller` de `GloftBPHP.ML` busca `pack.info` e `CheckPoint.bin` e bloqueia em prompt de download `221 MB`. |
| **5. Investigação de null-deref em `GLGame_nativeInit`** | **1** (*9mm HD*) | `libCopStory.so+0x280354` (`addr=0x0`) morre na transição `MyVideoView → GLGame`; provavelmente propriedade de dispositivo, path ou callback Java esperado por `nativeInit` retornando nulo/vazio. |
| **6. Correções visuais genéricas GLES 1.1 / GLES 2.0** | **2** (*MC Sandstorm HD*, *Eisenhorn: XENOS*) | Ambos já entram em gameplay 3D sem faults: Sandstorm precisa correção no pipeline GLES 1.1 (`alpha test` / `texcoord` / formato de textura do HUD e billboards distantes); Eisenhorn precisa investigar config EGL (`RGB565` vs `RGBA8888`) / precisão de shader UE3 em áreas escuras. |

### B. Limitações externas ao emulador Tessella

| Categoria | Quantidade | Detalhe |
| :--- | :---: | :--- |
| **Mods 64-bit com emulador/translator/packer interno (`APKAWARD`, `org.amr64.probe`, `apkvision`)** | **5** (*TASM 2*, *Gangstar Vegas*, *MC4*, *FIFA 14*, *NFS MW 64-bit mod*) | Não são builds ARM64 nativos puros: carregam tradutores/emuladores ARM32 próprios (`libamr64game.so`, `RioLoader`, `libModernCombat4aot.so`), stubs packer (`classes.dex` 15 KB) ou carregamento proprietário (`libapp.so` → `libfmodex.so`). Como já demonstrado pelo **NFS Most Wanted (32-bit)** passando direto em gameplay 3D, o caminho sustentável no Tessella é usar os **APKs 32-bit originais** para esses títulos. |
| **Dados faltantes / Servidores encerrados** | **2** (*Spider-Man HD* sem ZIP de cache; *Shadowgun: DeadZone* online-only encerrado) | *Spider-Man HD* precisa do cache correspondente além do fix de ciclo de vida; *DeadZone* não possui modo offline. |

---

## 4. Ordem Recomendada de Correção (Maior Impacto Primeiro)

1. **P1 — Adicionar `WebSettings.getDefaultUserAgent(Context)` no stand-in `guestplatform.dex`** *(esforço baixo, destrava imediatamente **2 builds** do Asphalt 8 e qualquer jogo com GMS/AdMob SDK).*
2. **P2 — Corrigir transição `GameInstaller → Game` (`Process.killProcess` / `onActivityResult` / `drmNativeStart`)** *(esforço médio, destrava **BackStab HD** e **Spider-Man HD** — ao obter o cache — de forma genérica em Gameloft HD).*
3. **P3 — Corrigir `org.apache.http.legacy` (`DefaultHttpClient Stub!`) no ClassLoader do guest** *(esforço baixo/médio, destrava **GT Racing 2** e protege outros títulos pré-API 28).*
4. **P4 — Corrigir artefatos visuais em títulos já jogáveis (`VISUAL BUG`)** *(ganho imediato de qualidade):*
   - **MC Sandstorm HD:** eliminar listras pretas em palmeiras distantes e faixa do HUD no GLES 1.1 (`glCompressedTexImage2D` / `alpha` / estado fixo).
   - **Eisenhorn: XENOS (UE3):** verificar seleção de `EGLConfig` (`8888` vs `565`) / DXT/ETC1 gamma para remover banding esverdeado escuro.
5. **P5 — Corrigir `9mm HD` (`libCopStory.so` `GLGame_nativeInit` null deref) e `MC2 Black Pegasus HD` (`GameInstaller` / `CheckPoint.bin`)** *(destravam os 2 últimos clássicos Gameloft 32-bit limpos do acervo).*
6. **Recomendação operacional de catálogo:** Substituir os mods empacotados `AMR64`/`APKAWARD` (*TASM 2*, *Gangstar Vegas*, *MC4*, *FIFA 14*) por seus **APKs 32-bit originais + OBB/cache limpo** para execução direta via Dynarmic, exatamente como feito no *NFS Most Wanted (32-bit)*.

---

## 5. Resultados Pós-Correções (Ciclo P1–P5, `HEAD fa64f25`)

Todas as correções genéricas planejadas em P1–P5 foram implementadas em `master`, testadas em JVM e no dispositivo físico **AYN Thor (`192.168.1.198:5555`)** e validadas com regressão completa.

### Comparativo Antes vs. Depois (`66f1364` → `fa64f25`)

| Classificação | Antes (`66f1364`) | Depois (`fa64f25`) | Variação |
| :--- | :---: | :---: | :---: |
| **`PASS (GAMEPLAY)`** | **8** | **12** | **+4** (*MC Sandstorm HD*, *Eisenhorn: XENOS*, *BackStab HD*, *9mm HD*) |
| **`VISUAL BUG`** | **2** | **0** | **-2** (ambos promovidos a `PASS (GAMEPLAY)`) |
| **`BOOT/DRM FAIL` / externos** | **13** | **11** | **-2** (além de desbloqueios parciais em *Asphalt 8*, *GT Racing 2*, *Spider-Man HD* e *MC2*) |
| **Total avaliado** | **23** | **23** | **12 títulos em gameplay 3D limpo** |

### Entregas por Bloco (P1–P5)

| Prioridade | Commit | Correção genérica aplicada | Resultado observado no AYN Thor |
| :---: | :---: | :--- | :--- |
| **P1** | `81f252f` | `WebSettings.getDefaultUserAgent(Context)` + paridade WebKit/AdMob em `platform/src/android/webkit/` | *Asphalt 8 (32-bit)* eliminou `NoSuchMethodError` em `MobileAds.initialize` (avança até falha posterior de contexto `HpkApplication` / ausência de Play Store). |
| **P3** | `573bb0c` | Delegação parent-first de `org.apache.http.` no `GuestClassLoader` (`GuestLauncher.kt`) | *GT Racing 2* eliminou `DefaultHttpClient Stub!`; compila 133 shaders e desenha (`glDrawElements=8863`) até recusa do servidor offline `eve.gameloft.com`. |
| **P2** | `c0b3667` | `INSTALLER_RESULT_SUCCESS` (`setResult(1)`) em `GuestLicense.kt` + seed do ponteiro nativo `LicenseCheck` no gate `nativeStart` (`dynamic_loader.cpp`) | ***BackStab HD* → `PASS (GAMEPLAY)`** (0 `SIG: 9`, 0 faults, `glDrawElements=95483+`, [gameplay.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/backstab/gameplay.png)). *Spider-Man HD* eliminou o auto-kill `SIG: 9` após `GameInstaller`, encerrando depois por `MISSING DATA` (sem cache). |
| **P4** | `bc33713` | Decodificador PVRTC1 em software (2bpp/4bpp RGB/RGBA + mipmaps pequenos) e anúncio driver-gated de extensões HDR/sRGB/depth em `guest_gles.cpp` | ***MC Sandstorm HD* → `PASS (GAMEPLAY)`** (`GL_IMG_texture_compression_pvrtc`, PVRTC SW `0x8c02`, `glDrawElements=110133`, 0 `GL_INVALID`, 0 faults, [gameplay-fixed.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/sandstorm/gameplay-fixed.png)). ***Eisenhorn: XENOS* → `PASS (GAMEPLAY)`** (`GL_EXT_color_buffer_half_float`/`float`, `GL_EXT_sRGB`, 0 `GL_INVALID`, `glDrawElements=295758`, 0 faults, sem banding, [gameplay-fixed.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/eisenhorn/gameplay-fixed.png)). |
| **P5** | `fa64f25` | Gate `nativeStart` pre-NOP'd (`push {r4,r5,r6,lr}`, `libCopStory.so`) + execução em `skipInstaller()`, bypass genérico de `GAND/.../installer/GameInstaller` (`l = 9..30 -> 21`) e sanitização genérica de projeção `["*"]` → `null` (`GuestContentQuery.kt`) | ***9mm HD* → `PASS (GAMEPLAY)`** (`patched nativeStart ran the allocation`, `glDrawElements=153649` no Nível 1 em 3ª pessoa, 0 faults, [gameplay.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/9mm/gameplay.png)). *MC2: Black Pegasus HD* (após restaurar os 414 MB completos de `GloftBPHP`) superou `GameInstaller` e `Invalid column *`, abriu `Game`, `MyVideoView` e `GameRenderer_nativeInit` (11 shaders + 7 texturas) até um bloqueio distinto em `libsandstorm2.so` (`gameswf::font::get_units_per_em()+0x5a`, `addr=0x44`, FreeType 2010 vs. fontes variáveis do Android 13). |

### Gate Final de Regressão (`HEAD fa64f25`)
- **APK final:** [tessella-debug.apk](file:///home/dfdx047/AndroidStudioProjects/Tessella/APK/debug/tessella-debug.apk)
- **Suíte JVM (`./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon`):** `BUILD SUCCESSFUL`, **231 testes**, **0 falhas**, **0 pulados**.
- **Testes nativos no AYN Thor (`arm64-v8a`):** `guest_probe_test` (**0 falhas**), `gles_compressed_test` (**0 falhas**, Adreno 740 / GLES 1.1) e `native_start_gate_test` (**0 falhas**).
- **Smoke test dos 5 jogos de referência no Thor (0 faults):** *N.O.V.A. 3* (`glDrawElements=808`), *Neon Shadow* (`glDrawElements=373`), *Avatar HD* (`glDrawArrays=1003` + `glDrawElements`), *Modern Combat 3* (`glDrawElements=30111`) e *Dead Space* (`DeadSpaceActivity` + `DeadSpaceGLES3`, OpenGL ES 3.2).

---

## 6. Compatibilidade de Fontes Legadas & Gate de Build Release (`R8`)

### A. Compatibilidade genérica de `/system/fonts/` e fontes legadas (`f93cd11`)
- **Correção genérica no VFS (`legacy_font_compat.cpp` + `GuestKernel::MapPath` / `open` / `openat`):**
  - Detecção SFNT sem depender de nome de pacote: lê cabeçalho `fvar` / tabelas OpenType variáveis (`Roboto-Regular.ttf`, `RobotoFlex*.ttf`, aliases `DroidSans*`/`Roboto*`) em `/system/fonts/` e redireciona para a TTF estática `/system/fonts/RobotoStatic-Regular.ttf` quando compatível com FreeType legado.
  - Fallback genérico para arquivos `.ttf`/`.otf`/`.ttc` ausentes abertos em modo somente leitura (ex.: fontes embutidas ausentes em caches/dispositivos), preservando comportamento normal fora do escopo de fontes.
- **Resultado no *Modern Combat 2: Black Pegasus HD* (`com.gameloft.android.GAND.GloftBPHP.ML`):**
  - **Promovido de `BOOT/DRM FAIL` → `MENU ONLY`:** redirecionamentos reais no Thor (`CODE2000.ttf` e `wqyzenhei.ttf` → `/system/fonts/RobotoStatic-Regular.ttf`), 0 falhas em `gameswf::font::get_units_per_em`, entrada limpa no **Menu Principal 3D** (`glCreateProgram=242`, `glDrawElements=44686`, `glCompressedTexImage2D=1187`, [menu_3d.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/catalog/mc2/menu_3d.png)) e seleção de Campanha/Dificuldade.
  - **Bloqueio remanescente na Missão 1 (dado externo):** `LoadingState::LoadingProcess()` / `Hud::Hud()` interrompe por arquivos ausentes no cache local `Modern-Combat-2-HD-v1-0-5-adreno.zip` (comparado ao próprio `pack.info` do título no Thor, faltam `data/menus/HUDList.array`, `HUDList_ipad.array`, 12 `data/menus/HUDs/HUD*.array` e 8 `data/menus/flash/HUD*.swf`). Nenhuma simulação por jogo foi adicionada.

### Placar Atualizado do Catálogo (23 APKs)

| Classificação | Quantidade | Variação vs. P1–P5 (`fa64f25`) |
| :--- | :---: | :--- |
| **`PASS (GAMEPLAY)`** | **12** | Estável (*MC3*, *Neon Shadow*, *Avatar HD*, *Real Racing 2*, *N.O.V.A. 3*, *Dead Space*, *Shadowgun*, *NFS MW 32-bit*, *MC Sandstorm HD*, *Eisenhorn*, *BackStab HD*, *9mm HD*) |
| **`MENU ONLY`** | **1** | **+1** (*MC2: Black Pegasus HD* desbloqueado até Menu 3D / Campanha; Missão 1 aguarda cache completo) |
| **`VISUAL BUG`** | **0** | Estável |
| **`BOOT/DRM FAIL` / externos** | **10** | **-1** (promoção do *MC2*) |
| **Total avaliado** | **23** | **13 títulos funcionais em 3D (`12 gameplay + 1 menu 3D`)** |

### B. Gate Completo de Build Release (`R8`)
- **Blindagem em `app/proguard-rules.pro`:** regras explícitas preservando `dev.armbat.**` (`GuestNatives` incl. `swapCount`/`setTargetFps`/`setFpsUnlocked`, `GuestTask`, `GuestMotionEvent`, `GuestContentQuery`, `GuestLicense`, `GuestPresent`, `GuestController`, `GuestDex`), `com.nvidia.nvsi.**`, ponte `dev.tessella.engine.*`, `dev.tessella.inspector.**`, modelos/serializers JSON e enums (`ProfileJson`, `ProfileEdits`, `ControlProfile`, `ControlSetup`, `Preset`, `TouchTarget`, `TouchBinding`, `OverlayElement`, `OverlayLayout`, `AxisSettings`, `BindingSource`, `OverlayEmit`, `GamepadCodes`, `HardwareMonitorConfig`, `HardwareMetrics`, `HardwareTelemetrySampler`, `RestartOverridesDraft`, `InGameMenuSnapshot`, `InGameMenuStore`, `BinaryPatch`, `ModInfo`, `ModParser`, `IpsParser`, `MiniJson`, `enum dev.tessella.**`).
- **Build & Tamanhos (`:app:assembleRelease` com R8, 0 warnings, `mapping.txt` verificado):**
  - `APK/debug/tessella-debug.apk`: **`28,937,843 bytes` (`27.60 MiB`)**
  - [tessella-release.apk](file:///home/dfdx047/AndroidStudioProjects/Tessella/APK/release/tessella-release.apk) *(assinatura debug local apenas para teste no Thor)*: **`15,425,614 bytes` (`14.71 MiB`)** → redução de **`-13,512,229 bytes` (`-46.69%`)**.
- **Testes nativos no AYN Thor (`arm64-v8a`):**
  - `guest_probe_test`: **PASS (0 falhas)**
  - `gles_compressed_test`: **PASS (0 falhas)**
  - `native_start_gate_test`: **PASS (0 falhas)**
  - `legacy_font_compat_test`: **PASS (0 falhas)**
- **Validação funcional no APK Release (`dev.dfd.tessella`) no Thor (`0` erros de ofuscação/JNI/JSON nos logcats):**
  - **UI Host & Inspetor AOT:** Biblioteca com 17 jogos e página do jogo funcionando; **Mapa AOT** em *Eisenhorn: XENOS* (`60.370 funções · 192.865 blocos`, [aot_map_done.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/aot_map_done.png)).
  - **Menu Lateral In-Game, Trava FPS ao vivo, Monitor HW & Editor de Controles** sobre *Neon Shadow* (`glDrawElements=319910`, `60 FPS`): abertura do `Menu Rápido` ([drawer_open.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/drawer_open.png)), troca ao vivo para `30 FPS` / `33,5 ms` confirmada no `eglSwapBuffers` (`19500` → `19560` em 2s) e retorno a `60 FPS` ([fps_cap.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/fps_cap.png)), `Monitor de hardware` arrastado topo-esquerda → baixo-esquerda ([hw_monitor.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/hw_monitor.png)) e `Editar Controles` ao vivo ([control_editor.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/control_editor.png)).
  - **Gameplay 3D em Release (nota: compatibilidade de licença ativada na UI Global já que `--es license` é restrito a `debug`):**
    1. *Neon Shadow*: gameplay 3D FPS estável a `60 FPS`, 0 faults ([neon_shadow_release.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/neon_shadow_release.png)).
    2. *MC Sandstorm HD*: cena 3D Missão 1 limpa com decodificação SW PVRTC (`glDrawElements=18358`, `glCompressedTexImage2D=347`, 0 faults, [mc_sandstorm_release.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/mc_sandstorm_release.png)).
    3. *Modern Combat 3: Fallen Nation*: combate FPS Missão 1 em 3D (`glCreateProgram=114`, `glDrawElements=340457`, `glCompressedTexImage2D=1816`, 0 faults, [mc3_release.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/mc3_release.png)).
    4. *MC2: Black Pegasus HD*: fallback genérico de fonte aplicado (`CODE2000.ttf`/`wqyzenhei.ttf` → `RobotoStatic-Regular.ttf`), Menu Principal 3D renderizado (`glDrawElements=13427`, 0 faults, [mc2_release.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/release/mc2_release.png)).

---

## 7. Instalador Universal & Expansão de Catálogo (`c89216e` → `ced34e2`)

### A. Commits entregues
- **`c89216e`**: Instalador Universal (`PackageInstaller.kt`, `GuestData.kt`, `Library.kt`, `MainActivity.kt`, `Dialogs.kt`) com detecção por magic bytes para APKs, installers empacotados, `.zip`/XAPK, splits e dados.
- **`eb7840c`**: Batch A genérico — `CHANGE_WIFI_STATE` no manifesto, despacho de `Activity` ativa em `GuestContext.wrapReceiver`, validação eager de referências/try-blocks/debug-items em `GuestDex.sanitizeTruncatedMethod`, `<uses-library android:name="android.test.base" android:required="false" />`, setters `WebSettings.setAppCachePath`/`setAppCacheMaxSize` (`platform/`) e normalização de `<pkg>/<files|cache>/` e `GloftXXXX/` em `GuestData.shared`.
- **`ced34e2`**: Batch B genérico — detecção automática de `Lcom/google/android/gcm/GCMRegistrar;` para expor `com.google.android.gsf` no `GuestLauncher`, e fallback genérico `GuestStorage.resolveExternalFilesDir` para caches extraídos em `android/data/<pkg>/files/`.

### B. Triagem dos 14 Novos Títulos Únicos no AYN Thor (`192.168.1.198:5555`)

| Título | Pacote / Versão | Classificação | Evidência observada no Thor |
| :--- | :--- | :---: | :--- |
| **Raging Thunder 2** | `com.polarbit.rthunder2lite` (`1.0.16`) | **`PASS (GAMEPLAY)`** | Corrida 3D ativa a `156 KM/H` ([rt2_race.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/rt2_race.png), `glDrawElements=18871`, `glBindTexture=21920`). |
| **Cars: Fast as Lightning** | `com.gameloft.android.ANMP.GloftCAHM` (`1.3.4d`) | **`PASS (GAMEPLAY)`** | Gameplay 3D estável (`glCreateProgram=164`, `glDrawElements=28780`, `glCompressedTexImage2D=1908`). |
| **Asphalt 7: Heat** | `com.gameloft.android.ANMP.GloftA7HM` (`1.1.2h`) | **`PASS (ENGINE / TELA INICIAL)`** | Superou `WifiException`, `junit.framework.Assert` e `GCMRegistrar`; `glCreateProgram=59`, `glDrawElements=8176` ([a7_menu.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/a7_menu.png)). |
| **FIFA 14** | `com.ea.game.fifa14_row` (`1.3.6`) | **`PASS (EULA / TÍTULO / IDADE)`** | Superou `WebSettings.setAppCachePath`, passou pelo EULA e tela `"TOQUE PARA CONTINUAR"` até seleção de idade ([fifa14_menu2.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/fifa14_menu2.png), `glDrawArrays=19503`). |
| **Asphalt 8 (v1.9.0f)** | `com.gameloft.android.GAND.GloftA8SS` (`1.9.0f`) | **`PASS (IDADE / PRIVACIDADE)`** | Com `main.sa2.Asphalt8.obb` + `d_o_w_n_l_o_a_d_e_d.txt` em `external/files`, renderiza em 1080p sem pedir download ([a8ss_menu.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/a8ss_menu.png), `glDrawElements=9622`). |
| **The Amazing Spider-Man HD** | `com.gameloft.android.ANMP.GloftAMHM` (`1.2.3e`) | **`PASS (CUTSCENE / TÍTULO)`** | Vídeo e menu inicial ativos ([tasm1_gameplay.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/tasm1_gameplay.png), `glDrawElements=62132` no boot). |
| **N.O.V.A. 2 HD** | `com.gameloft.android.GAND.GloftN2HP` (`1.0.5`) | **`PASS (MENU 3D)`** | Menu 3D da Terra renderizando após vídeo ([nova2_3d_mission.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/nova2_3d_mission.png), `glCreateProgram=34`, `glDrawElements=62848`). |
| **The Dark Knight Rises** | `com.gameloft.android.AMAZ.GloftKRAS` (`1.1.6`) | **`SPLASH 3D / KIWI`** | Reescrita DEX limpa + `resolveExternalFilesDir` eliminaram `SIGSEGV`; para em `SplashScreenActivity` após `Kiwi: COMMAND_SERVICE_NOT_INSTALLED` (`glCreateProgram=103`, `glDrawElements=1068`). |
| **N.O.V.A. Legacy** | `com.gameloft.android.ANMP.GloftNOHM` (`5.8.3c`) | **`CRASH (NATIVE)`** | `__stack_chk_fail` em `libNOVA.so+0x1349a90` (`sub sp, #180`) ao montar caminhos longos de shader em `external/files`. |
| **Asphalt Nitro** | `com.gameloft.android.ANMP.GloftAGHM` (`1.7.6a`) | **`CRASH (NATIVE)`** | `SIGSEGV` em `libc.so memset+0x74` (`addr=0x18`) após chamadas JNI `GetArrayLength` / `GetByteArrayRegion`. |
| **The Amazing Spider-Man 2** | `com.gameloft.android.ANMP.GloftASHM` (`1.2.8d` mod) | **`CRASH (NATIVE)`** | `SIGSEGV` em `libtasm2.so+0x3fd4f4` (ponteiro GOT global `0x133a8b4` nulo durante `GL2JNILib.step`). |
| **The Sims 3** | `com.eamobile.sims3_row_qwf` (`1.6.11`) | **`DRM / DEVICE CHECK`** | Supera LVL compat (`offlineLicenseCompat: active`) e bloqueia na checagem interna EA (`"not authorized"`). |
| **Brothers in Arms 3** | `com.gameloft.android.ANMP.GloftA3HM` (`1.5.4a`) | **`MISSING DATA`** | Sem cache/OBB nos Downloads (para na tela oficial pedindo 413 MB). |
| **Asphalt 8 v7.5.0i / Xtreme / MK v7.3.0 / RR3** | 64-bit / Modernos | **`FORA DO ESCOPO`** | `arm64-v8a` / `targetSdk 33..36` ou servidor encerrado (*Xtreme*); duplicata SHA-256 em *Asphalt 8 v7.5.0i (1)*. |

### C. Gate Final (`ced34e2`)
- **JVM (`./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon`):** **35 suítes, 244 testes, 0 falhas, 0 pulados**.
- **Release (`./gradlew :app:assembleRelease` com R8):**
  - `APK/debug/tessella-debug.apk`: **`29,007,451 bytes` (`27.66 MiB`)**
  - [tessella-release.apk](file:///home/dfdx047/AndroidStudioProjects/Tessella/APK/release/tessella-release.apk): **`15,495,246 bytes` (`14.78 MiB`)** (**`-46.58%`**).
- **Smoke test Release (`dev.dfd.tessella`) no AYN Thor (`0` erros de ofuscação R8/JNI):**
  - *Raging Thunder 2*: `glDrawElements=560`, 0 erros ([rel_rt2.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/rel_rt2.png)).
  - *Asphalt 7: Heat*: `glDrawElements=668`, 0 erros ([rel_a7.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/rel_a7.png)).
  - *FIFA 14*: `glCreateProgram=5`, `glDrawArrays=1096`, 0 erros ([rel_fifa14.png](file:///home/dfdx047/AndroidStudioProjects/Tessella/build/lab/new_batch2/rel_fifa14.png)).
