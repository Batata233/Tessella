# Relatório de validação — Tessella 1.0.0

Data: 2026-12-10. Tudo marcado como **validado** foi executado de verdade no aparelho
abaixo. O que não foi exercitado aparece em "Pendências e limitações", sem enfeite.

## Ambiente

- Host: CachyOS, JDK 17, AGP 9.0.1, NDK 29.0.14206865, CMake 3.30.3. Detalhes em
  [ENVIRONMENT.md](ENVIRONMENT.md).
- **Aparelho único: AYN Odin 2 Mini** (Snapdragon 8 Gen 2, Android 13, 1920×1080 em
  paisagem), via ADB Wi‑Fi `192.168.1.68:5555`. Nenhum outro aparelho foi tocado e o
  servidor adb nunca foi reiniciado.
- Jogo de teste: **Ravensword: Shadowlands 1.26** (`com.crescentmoongames.ravensword2`,
  só `armeabi-v7a`, Unity 3 + Mono, 554 MB).

## Build e testes (estado final do `master`)

| Etapa | Resultado |
|---|---|
| `assembleDebug` do armbat 0.2.1 sem mudanças (baseline) | BUILD SUCCESSFUL |
| `testDebugUnitTest` | BUILD SUCCESSFUL — **166 testes, 0 falhas** |
| `lintDebug` | BUILD SUCCESSFUL — **0 erros** (exceções intencionais em `app/lint.xml`) |
| `assembleRelease` (R8 ligado) | BUILD SUCCESSFUL |

**APK de release:** `build/lab/tessella-1.0.0-100-release.apk` (ignorado pelo git).

- Tamanho: **20.746.231 bytes (19,8 MiB)**.
- SHA-256: `3cce5b37572cb33da89169d5e2261f5bb956c4d921d9a3ef8af188f51c9de6c0`.
- Assinado com uma **chave de teste local** (`build/lab/keys/test.jks`, fora do git),
  não com uma chave de publicação.

## Resultados no Odin 2 Mini

### Motor e modos de execução

| Teste | Resultado | Evidência |
|---|---|---|
| Baseline JIT (armbat sem mudanças) | Jogo renderiza | `screenshots/baseline_ravensword_jit_landscape.jpg` |
| HYBRID_AUTO | Jogo renderiza; o perfil quente é pré-traduzido na sessão seguinte | `screenshots/ingame_ravensword_hybrid_landscape.jpg` |
| STATIC_RECOMP_FULL (debug) | 993.170 blocos pré-traduzidos (24,96 s de CPU somada), 64.100 no JIT, 135 recusados como inseguros, 0 crashes | `screenshots/ingame_ravensword_static_landscape.jpg`, `data/ravensword_recomp_stats_static.json` |
| STATIC_RECOMP_FULL (**release R8**) | 995.265 blocos, 61.955 no JIT, 131 recusados, 28,3 s de CPU, 0 crashes | `screenshots/release_r8_ravensword_static_landscape.jpg` |
| DYNAMIC_JIT (**release R8 final**) | Jogo renderiza com o overlay de controles; `logcat -b crash` vazio, sem ANR | `screenshots/release_r8_ravensword_jit_landscape.jpg` |
| Game Inspector | 5 libs, 173.947 entradas de código, 4.157 assets, engine `unity`; `tessella_map.json` de 1,17 MB | `data/ravensword_tessella_map.json` |

A tradução estática abortava o processo em ops de coprocessador. Agora o patch do
Dynarmic (`third_party/patches/dynarmic-tessella-aot.patch`) recusa no nível do IR os
blocos que o emissor não suporta, e esses blocos ficam para o JIT.

### Mods

| Teste | Resultado | Evidência |
|---|---|---|
| Patch binário (JSON por `fileOffset` + IPS) | 3/3 patches aplicados em `libunity.so`; a mensagem alterada aparece no log do jogo | `screenshots/ingame_ravensword_mod_patch_landscape.jpg` |
| Overlay de assets | Autoverificação OK: um asset que não existe no APK foi servido pelo AssetManager do jogo | log `mods: overlay de assets OK` |
| Hook por plugin ARM64 (`docs/examples/invoke-counter`) | `mono_runtime_invoke` em `libmono.so`, original preservado, 147.210 chamadas, entradas e saídas balanceadas, jogo renderiza | `screenshots/ingame_ravensword_plugin_hook_landscape.jpg`, `data/ravensword_hooks_report.json` |
| Ordem de carga e liga/desliga | Mostrados e operáveis na página do jogo | `screenshots/ui_game_page_mods_landscape.jpg` |

### Controles

| Teste | Resultado | Evidência |
|---|---|---|
| Overlay de toque sobre o jogo | Renderiza e o toque real continua chegando ao jogo | `screenshots/controls_overlay_ingame_landscape.jpg` |
| Gamepad → toque | O botão A gera um toque sintético em (400,240) no guest de 800×480 | log `controles: primeiro toque entregue` |
| Editor visual (SELECT+START) | Abre sobre o jogo em PT-BR; arrastar e salvar grava (0,679, 0,395); depois de reabrir, o A toca em (543,189) | `screenshots/controls_editor_ingame_landscape.jpg` |
| Tela de controles do jogo | Abre pela página do jogo, na cor do tema; o B volta | `screenshots/ui_controls_game_landscape.jpg` |
| Teste do controle (assistente) | O botão A acende; START sai | `screenshots/ui_onboarding_controller_test_landscape.jpg` |

### Interface (navegação feita pelo controle sempre que possível)

| Tela | Paisagem 1920×1080 | Retrato (celular 360×640 dp simulado) |
|---|---|---|
| Assistente (6 passos) | `ui_onboarding_language_landscape.jpg`, `ui_onboarding_theme_synthwave_landscape.jpg`, `ui_onboarding_mode_landscape.jpg`, `ui_onboarding_controller_test_landscape.jpg` | — |
| Biblioteca | `ui_library_landscape.jpg`, `ui_library_en_landscape.jpg`, `ui_library_es_landscape.jpg` | `ui_library_portrait.jpg`; paisagem de celular: `ui_library_phone_landscape.jpg` |
| Página do jogo | `ui_game_page_landscape.jpg`, `ui_game_page_mods_landscape.jpg`, `ui_game_page_session_landscape.jpg` | `ui_game_page_portrait.jpg` |
| Configurações | `ui_settings_appearance_landscape.jpg`, `ui_settings_engine_landscape.jpg`, `ui_settings_language_en_landscape.jpg` | `ui_settings_portrait.jpg` |
| Atualização | `ui_update_card_library_landscape.jpg`, `ui_update_sheet_en_tab_landscape.jpg`, `ui_update_sheet_downloading_landscape.jpg` | — |

(Todas as imagens estão em `REPORTS/screenshots/`.)

- **Tema:** Liquid Glass para Synthwave muda o app inteiro na hora, inclusive o overlay
  dentro do jogo.
- **Idioma:** PT-BR, inglês e espanhol trocam na hora; "Padrão do sistema" volta para
  PT-BR.
- **D-pad/A/B/X/Y/L1/R1:** validados em toda a interface:
  - foco visível em todos os itens;
  - X abre a página do jogo;
  - B volta;
  - R1 troca a seção nas Configurações e a aba do changelog;
  - foco restaurado ao voltar para a biblioteca.
- **Bugs achados no aparelho e corrigidos nesta sessão** (cada um com commit próprio,
  revalidado no Odin):
  1. Foco inicial não chegava ao cartão quando o app era aberto por toque.
  2. L1/R1/X/Y não chegavam às telas depois de um toque.
  3. O X virava DPAD_CENTER, pela tecla reserva do `Generic.kcm`, e abria o seletor
     de APK.
  4. O fundo dos diálogos recebia foco: o A fechava o painel de atualização como
     "Depois".
  5. O card "Última sessão" não era alcançável pelo D-pad.
  6. O modo aparecia cru ("STATIC_RECOMP_FULL").
  7. A tela de controles e o overlay não usavam a cor do tema.
  8. No celular em retrato, a grade de 3 colunas quebrava o nome no meio e a marca
     era cortada.
  9. No celular em paisagem, o botão de Configurações saía da tela.

### Atualizador

Testado com uma API simulada no formato do GitHub, servida pelo PC e acessada pelo
`adb reverse`, porque o firewall do PC bloqueia a LAN:

- A checagem ao abrir mostra a notificação "Tessella 1.0.1 disponível" e o cartão na
  biblioteca.
- O painel mostra o changelog no idioma ativo, com abas PT/EN/ES.
- O download mostra o progresso ao vivo ("Baixando… 39%") e confere o SHA-256.
- Depois vem o instalador do sistema, sem seletor de apps.
- Instalação real: `lastUpdateTime` mudou de 15:06:14 para 15:07:55 (fluxo antigo).
- Um download já verificado é reaproveitado sem baixar de novo.
- Evidências: `updater_dialog_landscape.jpg`, `updater_system_installer_landscape.jpg`,
  `updater_installed_landscape.jpg` e os três `ui_update_*`.
- O override de API só existe no build de depuração. Ele foi limpo no fim
  (`--es updates_api default`).

### Jogos extras do desenvolvedor (repacotes "64-bit")

Os quatro APKs são jogos 32-bit reembalados por terceiros para rodar em aparelhos
só-64-bit. O código ARM 32-bit original fica nos assets, e o APK declara stubs ou um
tradutor próprio em arm64.

| Jogo | Formato | Resultado no Tessella |
|---|---|---|
| NFS Most Wanted 1.3.128 | `libapp.so` arm64 com ponte ARM32 própria (Dynarmic) que carrega `assets/guest_libs/` | **Roda dentro do jogo**, já em corrida (`screenshots/ingame_nfs_most_wanted_repack_landscape.jpg`), sem crash. Antes falhava no Tessella (`mResources` da atividade do jogo escondia o campo do Android). Corrigido no `GuestLauncher.field()`. A tradução é feita pela ponte do repacote, não pelo motor do Tessella: modos e mods não se aplicam. |
| Spider-Man 2 1.2.8d | amr64, com libs `armeabi-v7a` | O **motor do Tessella** carrega e executa o código 32-bit (`JNI_OnLoad`, threads, GL). O jogo para no `GameInstaller` da Gameloft, num círculo de carregamento: a licença da Play não conecta (`LicenseChecker: Could not bind`). Mesmo com os OBBs na pasta padrão, não avançou. |
| Gangstar Rio 1.2.2b | amr64 só arm64 (tradutor próprio + `assets/guest/`) | A atividade do jogo abre. O tradutor do amr64 cai em `GL2JNILib.step` ("Guest memory read fault at 48"). Rodar com o motor do Tessella exigiria imitar as funções nativas do runtime amr64 (`prepare`, `prepareRioResources`, `verifyRuntime`). |
| FIFA 14 1.3.6 | Empacotador ofuscado que decifra o dex real dos assets em memória | `ClassNotFoundException: Fifa14Activity`. Não suportado: o empacotador troca o class loader do processo. |

### Jogos livres (F-Droid): JIT e recompilação estática

O mesmo APK foi rodado nos dois motores (`gamebench.sh`: inicia, espera, faz a captura,
confere crash e se o processo segue vivo).

| Jogo | `dynamic_jit` | `static_recomp_full` |
|---|---|---|
| Ravensword (Unity) | renderiza | renderiza |
| Mindustry | menu | menu |
| SuperTuxKart | tela de escolha do controle | tela de escolha do controle |
| Wesnoth | "Tap to Start" | "Tap to Start" |
| HyperRogue | menu | menu |
| Luanti | menu com texto (após `7e74468`) | menu com texto |
| DCSS | menu do jogo (após `d34565a`/`e89264a`) | lançador; sem falha |
| OpenTTD | menu principal em PT-BR | menu principal (após `180e051`) |
| Freedoom (GZDoom) | lançador com abas e tela título | lançador com abas |

O modo estático só chegou a esses resultados depois de duas correções no Dynarmic
(`cc78b57`): um desvio longo em `EmitA32CheckMemoryAbort` (blocos grandes) e LDC/STC
com PC tratados como UNPREDICTABLE.

### Jogos Gameloft enviados pelo desenvolvedor (JIT)

| Jogo | Resultado |
|---|---|
| Os Vingadores 1.1.4 | Menu principal inteiro. Antes da `bedfad9` o canvas saía 1,5x maior e cortado à direita. |
| Homem de Ferro 3 1.1.1 | Tela de título. |
| Modern Combat 4 2.0.0 | **"Toque a tela para continuar"**, tela inteira. Antes ficava no splash com zoom de 1,5x. Os dados baixados (~1 GB, servidor desativado) não estão no pacote. |
| Batman TDKR 1.1.6 (repacote "Rs gaming") | Os dados vão em `android/data/<pkg>/external/files`; em `files` o jogo cai num ponteiro nulo. Na pasta certa ele roda e troca quadros a 60 fps, mas o quadro sai todo preto: o motor fica numa cena sem textura nova. O APK traz um SDK de terceiros injetado (`sdk.byfen.com`). Ficou parado. |
| Spider-Man 2 / Gangstar Vegas | Bloqueados pela licença da Play (LVL) e pela exigência de conta Google. **Não foram contornados**: o Tessella não remove licença, DRM nem trava de conta. |

### Recursos novos de jogo (validados no Odin)

| Recurso | Resultado |
|---|---|
| Proporção 21:9 / 32:9 | Ravensword em 21:9: tela virtual de 1120x480, jogo inteiro em widescreen com faixas no painel 16:9. |
| MSAA forçado | Caminho nativo: STK ("4 amostras forçadas"). Caminho Java (`bedfad9`/`cb56698`): Mindustry e HyperRogue. O Ravensword (Unity 4) escolhe a configuração por outro caminho e fica sem MSAA. Jogos canvas 2D (Vingadores) não usam GL. |
| Anisotrópico | STK 16x (driver até 16), via `glSamplerParameter*`. |
| Destravar FPS | Só age quando o jogo pede `eglSwapInterval` acima de 1; nenhum dos jogos de teste pede. |
| Cheats de memória | Painel abre sobre o Mindustry. "Desconhecido" cobre 507 MB graváveis (132,9 M posições) e "Mudou" refina a 37.953, sem crash. |
| Aparelho informado ao jogo | `Build.*` e `ro.product.*` trocados (log `GT-I9300`). Opcional, sem padrão. |

Extras de depuração para repetir esses testes (só no build debug, junto de
`--es launch <pkg>`): `--es aspect era|panel|21:9|32:9|default`, `--es fps on|off`,
`--ei msaa 0|2|4`, `--ei aniso 0|4|8|16`, `--es network on|off`, `--ez cheats true`.

### Correções do container que valem para muitos jogos (esta rodada)

- `bedfad9`: `WindowManager.getDefaultDisplay()` é reescrito no dex para devolver a
  tela virtual, e `getRealSize` também devolve o tamanho virtual. A subclasse de
  `WindowManagerImpl` usada antes dá `VerifyError` (a classe é final nas versões
  atuais), então todo jogo media o painel.
- `8256205`: `glDrawRangeElements` e `glGetUniformBlockIndex` faltavam e eram no-op;
  uploads BGRA têm tamanho correto e são convertidos para RGBA, porque o Adreno 740
  rejeita BGRA em ES3.
- `5f68259`: `ANativeWindow_getFormat`. Agora nenhum dos 15 jogos de teste importa uma
  função sem implementação.
- `eb9b331`: recursos do classpath (Mindustry), notificações com ícone do jogo e
  broadcasts endereçados ao pacote do jogo (Luanti saía do "Carregando…").

### Correções da rodada de 2026-12-11 (todas no Odin 2 Mini, `dynamic_jit`)

- `7b59af0`: a `libapplication` das portas SDL 1.2 só carrega no `System.loadLibrary`
  do jogo; arrays críticos do JNI ficam válidos até o método nativo voltar (OpenTTD:
  "LZMA error 9").
- `b7011cb`: instrução indefinida vira SIGILL entregue ao handler do jogo, e handlers
  que saem por `siglongjmp` funcionam (sonda de CPU do OpenSSL travava o `dlopen`).
- `81579b7`: `glDrawTex*OES` no ES1 (SDL 1.2 do OpenTTD ficava preto).
- `b94114a`: `getActionBar()` real para activities hospedadas; `settle()` não refaz
  `setContentView` (deadlock do GLSurfaceView).
- `63839db`: `timer_create`/`timer_settime`/... e `rt_sigtimedwait`; sinal bloqueado no
  alvo fica pendente; thread nova herda a máscara (GZDoom fechava no limitador de FPS).
- `d34565a`: blocos A32 limitados a 256 instruções. Funções lineares gigantes com o
  GetSetElimination davam código errado no backend arm64 (DCSS perdia o sp). A causa
  exata no alocador de registradores não foi achada; o limite tira o gatilho.
- `e89264a`: `createConfigurationContext` devolve os recursos do jogo. Activities com
  AppCompat recebiam o AssetManager do container (DCSS não achava seus dados).

- `7e74468`: limite de índices lido do trecho usado pelo desenho (element buffer
  compartilhado do Irrlicht descartava os lotes de texto do Luanti).

Gameloft enviados em pacote de terceiros: o GGHM agora mostra conteúdo. O Batman
(KRAS) desenha o logo e depois só preto, por decisão do próprio jogo: o pacote traz
uma classe injetada (`android.support.v4.os.UnityPlayerup`) que busca JSON na rede e
recebe HTML. Não é falha de renderização do container, e esse código injetado não foi
alterado. O ASHM fica com as threads esperando, sem falha.

- `9c01b66`: `ApplicationInfo.dataDir` é a pasta de dados do jogo, não a pasta
  privada do container; o fragmento `/data/data` montado em tempo de execução também
  é mapeado. Saves gravados antes pelo `dataDir` antigo não são migrados.
- `ec92bad`: removida a subclasse de `WindowManagerImpl` que nunca carregava
  (o `VerifyError` em todo lançamento).
- `180e051`: a pré-compilação do modo estático recusa blocos com terminal `Interpret` e
  trata MRRC Thumb com PC como UNPREDICTABLE (OpenTTD abortava no modo estático).
- FIFA 14, NFS13 e Gangstar Rio (G4HM) são pacotes só 64-bit: o aviso aparece e eles
  ficam fora do escopo. ASHM é um pacote de terceiros com uma camada de autenticação
  (`com.byfen.authentication`) e não foi alterado.

- `59bd002`: o carregador do jogo consulta a plataforma, depois a dex do jogo, e
  o container só por último (androidx/Kotlin do container substituíam os do jogo).
  Arx Libertatis (VerifyError) e Unciv (lateinit) passaram a abrir.
- `63b806c`: GLES 3.0 núcleo completo (34 funções sem handler); `eglGetProcAddress`
  nulo aparece no log.
- `8132f74`: fontes com callback no looper da thread principal vão para o Looper
  real do Android. Flutter (Zoysii) passou a desenhar.
- `ad0a3ac`: AAsset_seek64 com o par de registradores certo (SDL3): Principia chega ao menu.
- Novos jogos do F-Droid na bancada (2026-12-11): Shattered Pixel Dungeon, Unciv,
  Pixel Wheels, Pocket Broomball (Godot), TheXTech, EasyRPG (pede os jogos),
  FLARE (só o motor, sem dados: o erro de mod é o mesmo de um aparelho), Arx
  Libertatis (lançador; pede os dados do jogo), Zoysii (Flutter), Principia e
  Endless Sky. Todos abrem no JIT.

Regressão depois dessas mudanças: STK, Mindustry, Wesnoth, HyperRogue, Ravensword,
Avengers, Iron Man 3, MC4, OpenTTD, Freedoom e Luanti abrem como antes.

- `0fbd0e0`: `LDC` A32 com escrita de volta em PC vira UNPREDICTABLE (Pocket Broomball
  abortava no modo estático).
- `a8a9a5a`: `GetFieldID` devolve o mesmo slot para o mesmo campo. A tabela de campos
  do bridge enchia (4096) com pedidos repetidos e daí em diante toda leitura de campo
  dava 0. O SDL 2.0 pede `FileDescriptor.descriptor` a cada asset: Rocks'n'Diamonds
  lia o fd 0 e parava em "Can't seek in this data source". Agora chega ao menu.
- `153ce8f`: os callbacks `onActivityPre*/Post*` (API 29+) são enviados em volta de cada
  etapa do ciclo de vida. O Lifecycle do AndroidX depende deles; sem isso ficava em
  INITIALIZED e o Compose não desenhava (lançador do DOOM & Wolfenstein RPG em branco).
  Os dispatchers são API oculta; `GuestNatives.platformMethod` os procura numa thread
  nativa sem frame Java, que o ART trata como confiável.
- Lote 2 do F-Droid (JIT, todos abrem): TowerJumper, Cow's Revenge, 2 Player Battle,
  Tux Rider, Pekka Kana 2, Open Surge, Brogue CE, Infra Arcana, Liquid Wars OS,
  Anarch, Rocks'n'Diamonds e DOOM & Wolfenstein RPG (lançador; os jogos pedem o IPA
  original do usuário).

Regressão JIT de 35 jogos depois de `a8a9a5a` e de `153ce8f`: sem mudança. O lote 2
inteiro (12 jogos) também abre no modo estático; Pekka Kana 2 chega ao menu.

- `fbbee51`: o context class loader da thread principal passa a ser o do jogo antes
  de criar a Application (o LibGDX/ServiceLoader procurava as classes no container).
  Destination Sol e Feudal Tactics passaram a abrir.
- `01d9f79`: o sysroot do convidado ganhou shims de `libmediandk`, `libcamera2ndk` e
  `libvulkan`. Antes o linker carregava as bibliotecas reais de 32 bits do aparelho:
  a `libmediandk` puxava a `libandroidicu` e a `libvulkan` travava. Chamadas de mídia
  e de câmera respondem com erro, e o Vulkan responde `VK_ERROR_INCOMPATIBLE_DRIVER`.
  As features `android.hardware.vulkan.*` ficam escondidas quando os gráficos são
  emulados. Com isso DuckRun (Godot 4.5) escolhe GLES e chega ao menu.
- `f12177a`: `super.setRenderer` de subclasses de `GLSurfaceView` chama o método da
  plataforma; antes a reescrita entrava em laço e dava ClassCastException (Bim!, axmol).
- `97f4e9d`: apps em Go (gomobile) agora funcionam. Três correções:
  - `/proc/self/auxv` devolve o auxv do convidado;
  - `sigaltstack` tem semântica do Linux, e handlers com `SA_ONSTACK` rodam na pilha
    alternativa;
  - `Java_go_Universe__1init` (`__1` é escape, não assinatura) passou a ser registrado.

  Boxcars chega à tela de login/"Play Offline".
- `da56a45`: Duas correções de ciclo de vida e de dados:
  - `stopSelf` de serviços hospedados funciona: o serviço recebe um
    `IActivityManager` do container e o `onDestroy` roda, o que vale para todo
    `IntentService`. O freeminer avisa o fim da extração no `onDestroy` e ficava em
    "Carregando…"; agora chega ao menu.
  - Cada jogo tem as próprias `SharedPreferences` em `android/data/<pacote>/shared_prefs`.
    Antes todos gravavam na pasta do container e nomes iguais se misturavam: o
    freeminer lia o `versionCode` salvo pelo Luanti. Arquivos antigos da pasta do
    container são copiados no primeiro acesso.
- Lote 3 do F-Droid (JIT): Meritous (pede a pasta de dados, como no aparelho), Li-Ri,
  Open Golf, Warsmash, Burger Party, Apple Flinger, Natural Revenge, Xeonjia,
  Ball2Box, Crawl MB, Sanmill, Retro Wars e DroidFish abrem. Destination Sol e Feudal
  Tactics abrem depois de `fbbee51`.
- Lote 4 do F-Droid (JIT): Vector Pinball, Fire Strike Retro, Critical Velocity, Beat
  Feet, BlastOff, Cat a shooter, Falling Blocks, I Keep Having This Dream, Couch &
  Cookies, Freebloks, Dima Defense, Quinb e Chess (jwtc) abrem. Bim!, DuckRun, Boxcars
  e freeminer abrem depois das correções acima.

- `fe19784`: correções que destravaram o lote 5:
  - o dex regravado mantém a versão original (antes ia sempre como 035 e quebrava
    chamadas de método de interface do Compose): Tile Match e Bubble Night;
  - `Build.SUPPORTED_ABIS`/`CPU_ABI` e `Process.is64Bit` vistos pelo jogo dizem
    `armeabi-v7a`, e o SoLoader recebe o diretório real das libs extraídas:
    React Native/Hermes (bati) chega à tela inicial;
  - o processo do jogo tem o nome do pacote (DataStore não aceita `:`): Quiet Grid;
  - content providers do jogo instalados antes de `Application.onCreate`
    (WorkManager/App Startup) e sobrecargas API 33 do PackageManager: Phone Golf;
  - `<fragment>` em layout (Flang), título da activity (CrossWords),
    `setSplashScreenTheme` (cube.run), `PendingIntent` nulo com `FLAG_NO_CREATE`.
- Lote 5 do F-Droid (JIT, 22 jogos): Matewave, FaFa Runner, Square Chess, Cards With
  Cats, Doors of Doom, Turns of War, Brick Blast, Idle Fantasy, Mahjong, edge.roll,
  Golden Ticket e Stack Tower 3D abrem de cara; Tile Match, Bubble Night, Quiet Grid,
  Phone Golf, Braincup, CrossWords, cube.run, Flang e bati abrem depois de `fe19784`.
  Só o GoDroid falha (roda gnugo/pachi como processo ARM32, ver limitações).

Regressão JIT de 89 jogos (lotes 1–5) depois de `fe19784`: nenhuma regressão.

- `003ec97`: executor de programas ARMv7. Um jogo que roda um binário ARM32 como
  processo próprio (motor de Go ou xadrez, gerador de puzzles) passa a rodá-lo pelo
  `libtessella_exec.so`, um executável arm64 do container que emula o programa com os
  mesmos pipes, argumentos e ambiente. O Odin não tem AArch32 e o Android não deixa um
  app executar arquivos da pasta de dados; o helper fica na pasta de libs extraídas.
  Simon Tatham's Puzzles gera e mostra puzzles; o GoDroid joga contra o GNU Go.
  O mesmo commit corrige:
  - referências JNI apagadas dentro de uma chamada nativa que nunca retorna (o `main`
    do python-for-android) ficavam presas até estourar a tabela global do ART;
  - python-for-android (Kivy, Ren'Py) recebe o diretório real das libs: FreeCell abre;
  - componentes desabilitados no manifesto (CameraX), `getInstallSourceInfo`
    (`package_info_plus` do Flutter) e outros métodos do PackageManager;
  - `unbindService` depois de um `bindService` recusado ou ainda não entregue;
  - `startActivities` (TaskStackBuilder) e `navigateUpTo` ficam dentro do container.
- Lote 6 do F-Droid (JIT, 22 jogos): lidraughts, Tensy, Alex vs Bus, Flutter McSweepy,
  rttt, Box Smasher, Colorful, Retro Stack, glxy, Klooni, OpenMW (configuração), p9,
  Poland can into Space, La Boussole, Rocket Guardian, Virus Attack, mTUO e Caramelos
  abrem de cara; FreeCell (Kivy), Live Gal Game (CameraX) e Everest (Flutter) abrem
  depois de `003ec97`. O formfun pede o OpenCV Manager, como num aparelho sem ele.

Regressão de 17 motores (Unity, Gameloft, SDL, libGDX, Godot, axmol, Go, RN, Compose)
depois de `003ec97`: nenhuma regressão.

Regressão JIT de 68 jogos (lotes 1–4) depois de `97f4e9d`: nenhuma regressão. Flicky
Bee fica preto (ver limitações).

## Commits (a partir de `794257a`, armbat 0.2.1)

Lista completa: `git log --oneline 794257a..HEAD`.

- **Base e identidade:**
  - `1f96cdd` baseline
  - `312fad6` appId `dev.dfd.tessella` e pasta `/sdcard/Tessella`
  - `257bffd`, `e901d08` ícone adaptativo
- **Motor:**
  - `6f0c931` modos de execução
  - `5b6b280` Inspector + modo estático + recusa segura
  - `9f6c439`, `c6a883d`, `9af4b2e`, `c6996e2` Game Inspector
- **Mods:**
  - `e400bfd` identidade de lib e patch em página só-leitura
  - `1171663` autoverificação do overlay
  - `5bf0dde` hooks por plugins ARM64
  - `09a03bb` guia de modding, mod de exemplo e R8
- **Tema e UI:**
  - `a924897`, `341fd70`, `efdb870`, `31e34c9`, `659ca34`, `884f5f9`, `f92eacd` tema,
    vidro e papéis de parede
  - `9a3639d`, `8d8fa66`, `0d5149a`, `0664da6`, `51071eb`, `ba72505` telas novas e merge
- **Controles:** `91db9c1`, `635e23f`, `c50d227`, `02b6dc3`, `ec41c76`
- **Atualizador e i18n:**
  - `79b1431` atualizador
  - `781fdee` API local no debug e instalador explícito
  - `3159fef` PT-BR/ES
- **Qualidade e docs:** `c6d5ce3` lint; `069c80e` README e ARCHITECTURE
- **Correções no aparelho:** `ce7313a`, `bac830f`, `1cff6d8`, `2d6b525`, `34e70a7`
- **Rodada de 2026-12-11** (resumo em [`SESSAO_2026-12-11.md`](SESSAO_2026-12-11.md)):
  - UI e recursos: `e85dca6`, `701f11a`, `12c6ba4`, `806f062`, `bedfad9`, `cb56698`,
    `0d56814`
  - GLES: `8256205`, `81579b7`, `7e74468`, `63b806c`
  - CPU, kernel e AOT: `cc78b57`, `b7011cb`, `63839db`, `d34565a`, `180e051`,
    `0fbd0e0`, `97f4e9d`
  - JNI e loader: `7b59af0`, `a8a9a5a`, `59bd002`, `fbbee51`, `ad0a3ac`, `5f68259`
  - Framework no container: `4da48fb`, `eb9b331`, `b94114a`, `e89264a`, `9c01b66`,
    `ec92bad`, `8132f74`, `153ce8f`, `01d9f79`, `f12177a`, `da56a45`, `fe19784`
  - Executor ARM32 e lote 6: `003ec97`

Nada foi enviado ao GitHub (`git push` não foi executado).

## Pendências e limitações (honestas)

1. **Nenhuma release real foi publicada no GitHub.** O atualizador foi validado contra
   uma API simulada.
2. **APK assinado só com chave de teste local.** A release pública precisa da chave
   definitiva.
3. **Overlay de arquivos (syscalls) não foi exercitado por um jogo real.** O Ravensword
   lê os dados de dentro do APK. Só o overlay de assets foi provado no aparelho.
4. **Sem medição de tempo de carga ou FPS entre os modos.** Os marcadores de log não
   indicam "jogo pronto" de forma confiável, então nenhum ganho de desempenho é
   afirmado.
5. **Hooks em funções Thumb** só funcionam como substituição: não há chamada ao
   original. Em ARM o original é preservado.
6. **Retrato no Odin:** o firmware da AYN força a rotação em paisagem. O retrato foi
   validado simulando um celular com `wm size`/`wm density` (restaurados em seguida),
   não com o aparelho girado.
7. **Telas sem captura em retrato:** assistente e painel de atualização.
8. **Tela de lançamento do jogo** (`LaunchScreen`) ainda tem o visual Holo do armbat.
9. **Navegação no diálogo de atualização:** depois de um toque, o foco inicial vai para
   a aba "Português", não para "Atualizar".
10. **Botão B na raiz da biblioteca** sai do app (é o "voltar" do Android).
11. **Celular em paisagem (640 dp):** o nome do jogo na página do jogo quebra no meio da
    palavra.
12. **"Mapear jogo"** em andamento é descartado se você sair da página do jogo.
13. **Jogo de teste:** o Ravensword registra `NullReferenceException` da GUI em todos os
    modos. É comportamento do armbat baseline, não regressão.
14. **Rotação do Odin:** o "lock 1" exibido pelo `cmd window user-rotation` não pôde ser
    reposto junto com `accelerometer_rotation=1`, porque um anula o outro. Ficaram os
    valores de `settings` originais (`accelerometer_rotation=1`, `user_rotation=1`) e a
    tela segue em paisagem.

15. **Luanti** (texto do menu), **DCSS** (`main` caía em endereço inválido) e o
    **`GuestWindowManager`** (`VerifyError`): resolvidos em `7e74468`, `d34565a` e
    `ec92bad`.
16. **Batman TDKR (repacote):** quadro preto. Ver a tabela da Gameloft acima.
17. **Programas ARM32 como processo** (Simon Tatham's Puzzles, GoDroid): resolvido em
    `003ec97` pelo executor `libtessella_exec.so`. **DCSS** cai no `main` do
    `libmain.so` em cerca de metade das partidas (SIGSEGV num endereço baixo); a outra
    metade chega ao menu. Já acontecia antes desta rodada.
18. **Flicky Bee** (Godot 4.0.3, renderer "mobile"): exige Vulkan, e o Godot 4.0 não
    tem fallback para GLES. Seria preciso uma ponte Vulkan 32→64 bits completa. Jogos
    Godot 4.x com o renderer de compatibilidade abrem (DuckRun).
19. **GNU Go (gobandroid)** é um plugin sem activity, não um jogo. **Meritous** pede a
    pasta de dados pelo seletor do sistema, como no aparelho.

## Limpeza feita

- Servidores de teste parados e `adb reverse` das portas 8765/8766 removidos.
- Perfil de controles de teste apagado de `/sdcard/Tessella/controls/`.
- `build/lab` reduzido ao sysroot (`sdk/`), à chave de teste e ao APK de release.
- Rodada de 2026-12-11: capturas avulsas e o executor de teste em `/data/local/tmp`
  apagados. As listas, os scripts e as folhas de contato da bancada foram copiados para
  `REPORTS/data/bench/` e `REPORTS/screenshots/bench_*.jpg`. Os logs por jogo ficaram em
  `build/lab/games/`, fora do git, e os APKs do F-Droid em `build/lab/fdroid/apks`.
- Ficaram no aparelho, de propósito:
  - o mod de exemplo `log-signature` em
    `/sdcard/Tessella/mods/com.crescentmoongames.ravensword2/`, documentado no guia;
  - os dois builds instalados, `dev.dfd.tessella` (release) e
    `dev.dfd.tessella.debug`.
