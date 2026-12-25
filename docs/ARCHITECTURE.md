# Arquitetura do Tessella

O Tessella (Apache-2.0) executa APKs Android ARM 32-bit (`armeabi-v7a`/`armeabi`)
sem modificação em aparelhos só-64-bit, combinando tradução A32→ARM64 (JIT dinâmico,
Híbrido automático e Recompilação estática), mapeador de jogos, camada de mods
(patches, overlays e hooks por plugin), controles físicos e por toque, interface
moderna em Compose e atualizador integrado.

```
┌──────────────────────────── app (Kotlin, processo principal) ───────────────────────────┐
│  dev.tessella.ui      tema (Liquid/Frosted Glass, Synthwave), wallpapers, telas, wizard │
│  dev.tessella.update  changelog multilíngue, notificação         dev.tessella.runtime.Updates     │
│  dev.tessella.input   gamepad, remapeamento, toque virtual, editor de overlay           │
│  dev.tessella.engine  ExecutionMode, EngineSettings, TessellaSession, InspectorAnalyzer │
│  dev.tessella.inspector  ELF32/APK → tessella_map.json                                  │
│  dev.tessella.mods    ModManager, mod.json, IPS, overlay de assets, plugins             │
└─────────────────────────────────────┬────────────────────────────────────────────────────┘
                                      │ intent / GuestLauncher.prepare
┌─────────────────────────── processo :guest (um jogo por vez) ───────────────────────────┐
│  dev.tessella.runtime.GuestLauncher  Activity/Resources/ClassLoader do jogo (Java roda no host)   │
│  TessellaSession.prepare → JNI (TessellaNative) → runtime nativo                        │
│                                                                                          │
│  libtessella_jni.so (C++)                                                                  │
│   ├─ GuestArena: 4 GiB planos de memória do guest                                       │
│   ├─ A32Machine: Dynarmic A32→ARM64, uma máquina/Jit por thread do guest                │
│   │    └─ tessella_aot: pré-tradução por fatia (perfis quentes / entradas estáticas)    │
│   ├─ linker/libc reais do Android 7 (sysroot) + HLE de JNI/EGL/GLES/OpenSL/AAsset       │
│   ├─ GuestKernel: syscalls do guest (SVC #0), MapPath → tessella_mods::Redirect         │
│   └─ guest_container: ao carregar cada .so do jogo → patches, hooks, plano de AOT       │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

## Modos de execução

`dev.tessella.engine.ExecutionMode`, global e por jogo (`EngineSettings`):

| Modo | O que faz |
|---|---|
| `DYNAMIC_JIT` | Comportamento do tessella: o Dynarmic traduz cada bloco na primeira execução. |
| `HYBRID_AUTO` | Grava um **perfil quente por papel de thread** (nome normalizado: `GLThread #`, `UnityMain`...). Nas sessões seguintes, threads pesadas ou dedicadas pré-traduzem esse perfil antes de rodar. |
| `STATIC_RECOMP_FULL` | Antes do jogo, o Game Inspector indexa todo o código das `.so` (símbolos, `.ARM.exidx`, alvos de desvio, init arrays) e o motor pré-traduz também essas entradas, além do perfil quente. |

O código nativo gerado **não é persistido**: o Dynarmic embute ponteiros do host em
cada bloco. O que fica em disco (`/sdcard/Tessella/cache/<pacote>/`) é a análise
(`tessella_map.json`, `static_index.bin`) e os perfis (`aot/*.hot`, formato `TSHP` v2).
A identidade de uma biblioteca é o FNV-1a64 do arquivo realmente carregado.

### Como a pré-tradução entra no Dynarmic

O patch `third_party/patches/dynarmic-tessella-aot.patch` (aplicado pelo CMake de
forma idempotente) adiciona `Jit::Precompile(pc, thumb, reserve)`: gera o IR do bloco,
**recusa** blocos com ops cujo emissor ARM64 só aborta (coprocessador ausente, ops
16-bit/saturados não implementados — típico de dados decodificados como código) e
emite o resto no cache normal do Jit. `A32Machine::RunJit` chama `tessella::OnSlice`
antes de cada fatia da máquina base: lá se decide, por thread, o que pré-traduzir,
sempre deixando uma reserva do cache de 128 MiB para a tradução sob demanda, e nunca
na thread de UI. Leituras de código durante a pré-tradução são silenciosas (um
endereço inválido não é um erro do guest).

Estatísticas: `recomp_stats.json` (esquema `tessella-aot-stats/2`). Medido no
Ravensword (Unity 3, Odin 2 Mini): híbrido 150.628 blocos em 2,7 s de CPU com
fallback −70% (214.768 → 63.998); estático 993.170 blocos, 135 recusados, 0 crashes.

## Game Inspector (`dev.tessella.inspector`)

Kotlin puro (testável na JVM). Lê APK + OBBs, classifica assets, detecta o motor, e
para cada ELF32 ARM: `.dynsym`/`.symtab`, `DT_NEEDED`, strings (caminhos, shaders,
resoluções), uso de EGL/GLES/Vulkan/AInputQueue/OpenSL/JNI e o índice de código com
modo ARM/Thumb por entrada. Saída: `tessella_map.json` (`tessella-map/1`).

## Mods (`dev.tessella.mods` + `runtime/src/runtime/tessella_{mods,hooks}.cpp`)

- **Patches binários** (JSON por `fileOffset`/`vaddr`, com `find` opcional, e IPS):
  aplicados na memória do guest logo depois do linker guest relocar a biblioteca e
  antes do `JNI_OnLoad`. As páginas de texto do host são abertas para escrita só
  durante a cópia e o cache do Jit é invalidado na faixa.
- **Overlay de arquivos**: `GuestKernel::MapPath` passa por `mods::Redirect` (tabela
  de caminhos exatos, último mod vence).
- **Overlay de assets**: `ResourcesLoader`/`ResourcesProvider.loadFromDirectory` no
  `Resources` do jogo; o `AAssetManager` nativo do guest é o da plataforma, então vê
  a mesma camada. Autoverificação no log a cada sessão.
- **Hooks de função**: plugins `.so` ARM64 com a API C de
  `runtime/include/tessella/tessella_plugin.h`. O início da função vira
  `SVC #id ; BX R12`; o SVC (`hooks::HandleSvc`, instalado na máquina principal antes
  de qualquer thread) roda o `on_enter` do plugin e escolhe o destino do `BX R12`
  (trampolim com as instruções originais, retorno direto, ou stub de `on_leave`).
  Nenhuma execução aninhada — exceções do Mono e `longjmp` atravessam o hook.

Detalhes de uso: [MODDING_GUIDE.md](MODDING_GUIDE.md).

## Controles (`dev.tessella.input`)

Perfis por jogo em `/sdcard/Tessella/controls/<pacote>.json`: remapeamento de
botões, zona morta/curva/inversão por eixo, e mapeamento gamepad→toque (toque,
segurar, deslizar, analógico virtual, arrastar câmera) que gera um fluxo multitoque
sintético em coordenadas do guest, convivendo com os dedos reais. O overlay de
controles na tela é editável por arrastar-e-soltar sobre o jogo em execução.

## UI (`dev.tessella.ui`)

Compose + Material 3 com tokens próprios (`LocalTessella`). O vidro é desfoque real:
`BackdropHost` grava o wallpaper numa `GraphicsLayer` e cada `GlassPanel` desenha
essa camada com `RenderEffect` (blur + saturação) recortada ao seu formato. Dez
wallpapers em Canvas (cinco animados, cinco estáticos), sem alocação por quadro nos
caminhos próprios. Navegação completa por D-pad/analógico + A/B.

Telas em `dev.tessella.ui.screens` (sem estado; o `Shell()` do `MainActivity`
guarda tela, seção e passo do assistente, que sobrevivem à recriação por troca
de idioma): biblioteca, página do jogo (modo, mapear, mods, última sessão),
ajustes do jogo, configurações, controles, assistente de primeira execução e o
painel de atualização.

Quatro detalhes de entrada que valem para qualquer tela nova:

- Itens clicáveis do Compose não aceitam foco em modo toque. Use
  `InitialFocus(requester, chave)`: ele repete o pedido por alguns quadros e o
  refaz quando a entrada vira controle/teclado.
- Aberta por toque, a janela fica em modo toque sem View focada, e só o D-pad
  sai disso sozinho. `MainActivity.dispatchKeyEvent` (e a janela de cada
  `TessellaDialog`) chamam `requestFocusFromTouch()` no primeiro botão do
  controle.
- O `Generic.kcm` do Android dá tecla reserva a botões não tratados (X/START →
  DPAD_CENTER, Y → BACK). Fora do jogo, botões do controle que a tela não usou
  (menos A e B) são consumidos, senão o X clicaria o item focado.
- Fundo de diálogo clicável ("toque fora fecha") precisa de
  `focusProperties { canFocus = false }`, ou vira o primeiro alvo do D-pad.

## Atualizador

`dev.tessella.runtime.Updates` consulta a API de releases do GitHub (`dfdx047/Tessella`),
compara versão/código do asset `tessella-<versão>-<código>.apk`, baixa com progresso,
confere tamanho e SHA-256 (`digest` da API) e entrega ao instalador do sistema via
`FileProvider` (alvo explícito, pois o próprio Tessella abre APKs). O changelog vem
do corpo da release, com seções por idioma (`## English`/`## Português`/`## Español`
ou `<!-- lang:xx -->`), mostrado no idioma ativo com fallback para inglês.

## Build

- AGP 9 / Kotlin / Compose BOM 2025.09; NDK 29.0.14206865; CMake 3.30.3; JDK 17.
- `runtime/sysroot/tools/fetch-sysroot.sh` extrai o sysroot bionic do Android 7.
- Release com R8 (`app/proguard-rules.pro`): o ClassLoader dos jogos tem o do app
  como pai, então `dev.tessella.runtime.**`, androidx (exceto Compose), kotlin, guava e dexlib2
  ficam intactos; só a UI é encolhida/ofuscada.
