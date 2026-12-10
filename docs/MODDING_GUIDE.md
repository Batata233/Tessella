# Guia de modding do Tessella

O Tessella carrega mods por jogo sem tocar no APK original. Tudo fica em
`/sdcard/Tessella/mods/<pacote-do-jogo>/<pasta-do-mod>/`, e cada mod é descrito por um
`mod.json`. A ordem de carga e o liga/desliga ficam salvos no app.

## 1. Estrutura de um mod

```
/sdcard/Tessella/mods/com.exemplo.jogo/
└── meu-mod/
    ├── mod.json              obrigatório
    ├── assets/...            substitui assets do APK (mesmo caminho relativo)
    ├── files/obb/...         substitui arquivos de /sdcard/Tessella/android/obb/<pacote>/
    ├── files/data/...        substitui arquivos de /sdcard/Tessella/android/data/<pacote>/
    ├── patches/<nome>.ips    patches IPS citados no mod.json
    └── plugins/<nome>.so     plugins nativos ARM64 com hooks de função (seção 7)
```

## 2. `mod.json`

```json
{
  "id": "log-signature",
  "name": "Assinatura no log",
  "version": "1.0",
  "author": "Você",
  "description": "O que o mod faz.",
  "patches": [
    {
      "library": "libunity.so",
      "fileOffset": "0x823fad",
      "find": "46 69 6c 65 6e 61 6d 65",
      "replace": "54 65 73 73 65 6c 6c 61"
    }
  ],
  "ips": [
    { "library": "libunity.so", "file": "patches/error-line.ips" }
  ]
}
```

| Campo | Significado |
|---|---|
| `id` | Identificador; sem ele, vale o nome da pasta. |
| `patches[].library` | Nome do arquivo da `.so` do jogo (ex.: `libunity.so`). |
| `patches[].fileOffset` | Offset **no arquivo** da `.so` (hex `0x...` ou decimal). |
| `patches[].vaddr` | Alternativa: endereço virtual ELF (o que `readelf`/Ghidra mostram com base 0). |
| `patches[].find` | Opcional. Bytes esperados no local; se não conferirem, o patch **não** é aplicado (protege contra versão errada do jogo). |
| `patches[].replace` | Bytes novos (hex com ou sem espaços). |
| `ips[]` | Patch IPS clássico (com RLE); offsets do IPS são offsets do arquivo da `.so`. |

Um erro em um patch não derruba o mod: ele aparece no relatório.

## 3. Quando os patches entram

Os patches binários são aplicados na memória do jogo **depois** do carregador
dinâmico do guest mapear e relocar a biblioteca e **antes** do `JNI_OnLoad` rodar.
Nenhum arquivo do jogo é alterado. Se a biblioteca já tinha sido traduzida pelo JIT,
a faixa alterada é invalidada no cache do Dynarmic.

Resultado de cada patch: `/sdcard/Tessella/cache/<pacote>/mods_report.json`
(esquema `tessella-mods-report/1`), com status `aplicado`, `bytes originais não
conferem`, `fora dos segmentos carregados` etc.

## 4. Achando o que mudar: `tessella_map.json`

No modo **Recompilação estática** (ou pelo botão *Mapear jogo*) o Tessella grava
`/sdcard/Tessella/cache/<pacote>/tessella_map.json` (esquema `tessella-map/1`), com:

- `assets`: arquivos do APK, dos OBBs e libs nativas, classificados por tipo
  (textura, shader, áudio, modelo, script...);
- `engine`: motor provável (`unity`, `unreal`, `cocos2d`, `libgdx`, `godot`,
  `marmalade` ou `unknown`) com as evidências;
- por biblioteca (`libraries[]`): `functions` (nome, `vaddr`, tamanho, modo ARM/Thumb,
  vindos de `.dynsym`/`.symtab`), `strings` (caminhos, shaders, resoluções),
  `graphics` (EGL/GLES/Vulkan, configuração, ponto provável de forçar resolução,
  leitura do tamanho da superfície), `input` (AInputQueue, eventos de toque/tecla,
  suporte a gamepad), `audio`, `jni` e o `codeIndex` usado pela recompilação estática.

Os endereços de `functions` são `vaddr` e podem ir direto no campo `vaddr` de um patch.

## 5. Ordem de carga

Mods são aplicados na ordem da lista (de cima para baixo). Para arquivos e assets,
**o último mod ligado vence**. Para patches binários, todos são aplicados na ordem;
se dois mods mexem no mesmo byte, vale o último.

## 6. Exemplo funcional

`docs/examples/log-signature/` é um mod real validado no Ravensword: Shadowlands
(Unity 3.x, armeabi-v7a). Ele troca a palavra `Filename` por `Tessella` nas mensagens
de log do Unity com dois patches JSON e um IPS. Copie a pasta para
`/sdcard/Tessella/mods/com.crescentmoongames.ravensword2/log-signature/` e rode o jogo:
o logcat passa a mostrar `(Tessella: ./Runtime/... Line: 54)`.

## 7. Hooks de função (plugins nativos ARM64)

Um plugin é uma `.so` **arm64-v8a** em `plugins/` dentro da pasta do mod. O Tessella
copia o arquivo para a área privada do app (o `/sdcard` não permite executar código),
faz `dlopen` no processo do jogo e chama `tessella_plugin_init()` antes de o jogo
carregar as próprias bibliotecas. A API está em
[`runtime/include/tessella/tessella_plugin.h`](../runtime/include/tessella/tessella_plugin.h).

```c
#include "tessella/tessella_plugin.h"

static const TessellaPluginApi* api;

static void on_enter(TessellaHookContext* ctx, void* user) {
    uint32_t arg0 = api->reg(ctx, 0);          /* r0-r3 = argumentos */
    /* api->set_reg(ctx, 1, ...)  muda um argumento e deixa a original rodar   */
    /* api->skip(ctx, 0, 0)       não roda a original e devolve 0              */
}

static void on_leave(TessellaHookContext* ctx, void* user) {
    uint32_t ret = api->reg(ctx, 0);           /* retorno da original */
}

int tessella_plugin_init(const TessellaPluginApi* a) {
    api = a;
    return a->hook_symbol("libmono.so", "mono_runtime_invoke", on_enter, on_leave, NULL) >= 0 ? 0 : -1;
}
```

Como funciona: o início da função do guest vira `SVC #id ; BX R12` (com uma ponte
`BX PC` para funções Thumb). O SVC chama o `on_enter` no host; depois o `BX R12`
segue para um trampolim com as duas instruções originais (a função roda normalmente),
ou volta direto a quem chamou (`skip`). Com `on_leave`, o endereço de retorno passa
por um stub que chama o callback com o valor de retorno. Nenhuma execução aninhada é
usada, então exceções do Mono, `longjmp` e sinais atravessam o hook.

Regras:
- A original só é preservada em funções **ARM** cujas duas primeiras instruções não
  usam o PC (o caso comum: `push {...}`, `sub sp, ...`). Em Thumb, ou com prólogo que
  lê o PC, o hook é de **substituição**: `has_original()` devolve 0 e a função retorna
  o `r0` deixado pelo `on_enter`.
- A função precisa ter ao menos 8 bytes (ARM) ou 12–14 bytes (Thumb).
- `call_guest` chama outras funções do jogo numa execução aninhada; não use com código
  que lança exceções do Mono ou faz `longjmp` para fora.
- Resultado de cada hook (instalado, original preservada, número de chamadas):
  `/sdcard/Tessella/cache/<pacote>/hooks_report.json` (esquema `tessella-hooks/1`).

Exemplo completo e validado: `docs/examples/invoke-counter/` (compile com `build.sh`,
que usa o NDK). No Ravensword ele interceptou 147.210 chamadas de `mono_runtime_invoke`
numa sessão, com a original rodando e o jogo renderizando normalmente.

## 7b. Cheats de memória (jogos offline de um jogador)

Durante o jogo, segure **SELECT+R1 por 1 s** para abrir o painel de cheats.
O painel funciona inteiro pelo controle; B fecha.

1. Escolha a largura do valor: 1 byte, 2 bytes, 4 bytes ou float.
2. Digite o valor que o jogo mostra (por exemplo, o dinheiro) e use
   **Nova busca (exato)**. Se o valor não aparece na tela, use **Nova busca
   (desconhecido)** e depois refine por **Mudou**, **Não mudou**, **Aumentou**
   ou **Diminuiu**.
3. Mude o valor no jogo, digite o novo valor e use **Igual a**. Repita até
   restarem poucos endereços. A lista aparece com 40 ou menos, e os valores
   são atualizados a cada 0,7 s.
4. Em cada endereço:
   - **Escrever** grava o valor do campo;
   - **Congelar** regrava o valor a cada 30 ms;
   - **Guardar** salva o cheat em `Tessella/cheats/<pacote>.txt`.

O arquivo de cheats guardados tem uma linha por cheat:

```
nome|lugar|largura(1,2,4,8=float)|valor|congelado(0/1)
Dinheiro|libgame.so+0x1a2b40|4|999999|1
```

O `lugar` pode ser de dois tipos:

| Formato | Onde está o endereço | Validade |
|---|---|---|
| `lib.so+0xoffset` | dados estáticos de uma biblioteca do jogo | vale entre aberturas |
| `0x...` (absoluto) | heap | só na mesma sessão |

Os cheats marcados como congelados são reaplicados sozinhos quando a
biblioteca deles carrega, por até dois minutos depois da abertura. A busca
varre só páginas graváveis da memória do guest e para em 8 milhões de
candidatos.

Não use cheats em jogos online: o Tessella não tenta esconder a edição de
anticheat nenhum.

## 7c. Ajustes gráficos por jogo

Ficam em **Ajustes do jogo → Tela** e valem na próxima abertura.

- **Proporção da tela**:
  - *Original*: a da época do jogo;
  - *Do painel*: widescreen;
  - *Ultrawide 21:9* e *Super ultrawide 32:9*.

  O lado curto mantém a resolução escolhida. Num painel 16:9, as proporções
  ultrawide aparecem com faixas em cima e embaixo, e ocupam a tela inteira num
  monitor ultrawide na saída de vídeo.
- **Destravar FPS**: um `eglSwapInterval(n>1)` do jogo vira 1. Um limite que o
  jogo faz com os próprios temporizadores não muda.
- **Antisserrilhado (MSAA)** 2x/4x: as amostras entram na configuração EGL que
  o jogo pede. Se o driver não tiver uma configuração com elas, o jogo segue
  com a original e o log registra a troca.
- **Filtro anisotrópico** 4x/8x/16x: aplicado às texturas com mipmap quando o
  jogo define o filtro de minificação, limitado pelo máximo do driver.

## 8. Limitações atuais (honestas)

- A sobreposição de **assets** usa `ResourcesLoader` do Android 11+ no `Resources`
  do jogo; ela cobre quem lê assets pelo `AssetManager` Java e o `AAssetManager`
  nativo (que no Tessella é o mesmo objeto da plataforma). Jogos que abrem o próprio
  APK como zip (caso do Unity, que lê `assets/bin/Data` direto do arquivo) não veem
  essa camada — para eles use patches, plugins ou `files/obb`/`files/data`.
- O overlay de **arquivos** (`files/obb`, `files/data`) troca caminhos exatos na
  camada de syscalls do guest; ainda não foi exercitado por um jogo de teste real.
- Patches e hooks só valem para bibliotecas carregadas pelo carregador do guest (as
  `.so` 32-bit do jogo).
