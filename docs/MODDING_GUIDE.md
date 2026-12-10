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
    └── patches/<nome>.ips    patches IPS citados no mod.json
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

## 7. Limitações atuais (honestas)

- **Hooks de função por plugin `.so` ARM64** ainda não existem; hoje um mod troca
  bytes (incluindo instruções ARM/Thumb, ex.: um `BX LR` para desligar uma função).
- A sobreposição de **assets** usa `ResourcesLoader` do Android 11+ no `Resources`
  do jogo; ela cobre quem lê assets pelo `AssetManager`. Jogos que abrem o próprio
  APK como zip (caso do Unity, que lê `assets/bin/Data` direto do arquivo) não veem
  essa camada — para eles use patches ou `files/obb`/`files/data`.
- Patches só valem para bibliotecas carregadas pelo carregador do guest (as `.so`
  32-bit do jogo).
