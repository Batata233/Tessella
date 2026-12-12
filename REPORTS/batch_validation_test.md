# Relatório — Lote de validação: 9mm HD, N.O.V.A. 3 e Shadowgun DeadZone

Data: 2026-12-11/12. Aparelho: AYN Thor (`adb -s 192.168.1.198:5555`, Android 13,
root KernelSU, kalama). Container: `dev.dfd.tessella.debug` (Tessella).
Host em 98% de disco: **toda extração de cache/OBB foi feita no aparelho**, nunca no host.

Comando de lançamento (com licença quando aplicável):

```
am start -n dev.dfd.tessella.debug/dev.armbat.MainActivity \
  --es launch <pacote> [--es license on] --es mode dynamic_jit
```

## Tabela de resultados

| Jogo | Pacote | ABI | LVL/DRM | Status no Thor | Comportamento observado |
|---|---|---|---|---|---|
| 9mm HD 1.0.1 | `com.gameloft.android.ANMP.Gloft9MHM` | armeabi-v7a | LVL **antiga** `com.android.vending.licensing` (ofuscada) | **Pausado** (portão do instalador) | Libs nativas OK; `GLGame.onCreate` → `GameInstaller`; diálogo `{SIZE}` |
| N.O.V.A. 3 1.0.7 | `com.gameloft.android.ANMP.GloftN3HM` | armeabi-v7a (+x86) | LVL Google `com.google.android.vending` | **Passou** instalador | `LVL success fired`; OBB extraído; "baixado com sucesso, toque OK" |
| Shadowgun DeadZone 2.10.0 | `com.madfingergames.deadzone` | armeabi-v7a (+x86) | **sem LVL** | **Rodou** até o menu | Unity/IL2CPP; menu principal renderizado; 0 faults |

## 1. N.O.V.A. 3 (`GloftN3HM`) — sucesso

- APK estagiado; OBBs extraídos no aparelho em
  `/sdcard/Tessella/android/obb/com.gameloft.android.ANMP.GloftN3HM/`
  (`main.1050...obb` 1,98 GB + `patch.1070...obb` 339 MB), posse `u0_a109:media_rw`.
- Log: `offlineLicenseCompat: active` → `GameInstaller.jpp setSDFolder() obbPath=.../android/obb/...`
  → **`offlineLicenseCompat: LVL success fired (installer.s.a())`** (caminho LVL Google,
  já coberto desde a Tarefa 2) → `isExhaustiveDataFiles` → `GI_STATE_EXTRACT_FILES`
  (extração do OBB) → `libNOVA3_neon.so` JNI_OnLoad (55 natives).
- Screenshot: instalador concluído com "O jogo foi baixado com sucesso. Toque OK para
  iniciar o jogo!" (`build/lab/nova3/nova3-1.png`). O portão de licença/OBB está
  validado; o toque no OK e o render do menu são do motor do jogo (fora do escopo da DRM).
- Sem `DeliverGuestFault`, sem crash.

## 2. Shadowgun DeadZone (`com.madfingergames.deadzone`) — sucesso

- Sem LVL (teste de compatibilidade pura). APK estagiado; OBB extraído
  (`main.210020037...obb` 214 MB) na pasta de OBB do container.
- Log: `guest activity shown: MFUnityPlayerActivity` → `GetStringUTFChars .../main.210020037...obb`
  (o jogo lê o OBB) → renderer inicializa (`gfx: first eglGetError/bindTexture/...`) →
  Unity `Loading main menu...` → `OnLevelWasLoaded ... MainMenu`.
- Screenshot: menu de login SHADOWGUN DEADZONE totalmente renderizado
  (`build/lab/deadzone/dz-1.png`). 0 faults / 0 FATAL.
- Único ruído: avisos inofensivos de `rename ..._tmp` (il2cpp/mono) e de layout de GUI.

## 3. 9mm HD (`Gloft9MHM`) — pausado (pendente de `pack.info` / instalador online)

RE completa do portão (dexdump `build/lab/mm9/mm9-dexdump.txt`, gitignored):

- `GLGame.onCreate` lê o static `GameInstaller.sbStarted`; se false lança `GameInstaller`.
  `startGame()` é o único caminho que liga `sbStarted=true` e relança o GLGame.
- O método `e()` do GameInstaller = "precisa instalar": retorna `false` só quando
  `new File(Q).exists()` **e** `gl_res_ver == "102"`. `Q` = caminho interno
  (`/sdcard/gameloft/games/Gloft9MHM/`); `IsUseExternalCard()` só é true no GT-i9003.
- O instalador lê o `pack.info` **binário** (`[readUTF][readInt contagem]` + por entrada
  `[int][int][readLong][readUTF caminho][int][readUTF]`, parser
  `installer/utils/j.a(DataInputStream):Vector`) para saber quais arquivos estão instalados.
- Feito no aparelho: pasta de dados extraída (32 arquivos, 1,75 GB) em
  `/sdcard/Tessella/gameloft/games/Gloft9MHM` (mapeamento do container confirmado:
  `/sdcard/...` → `GuestStorage.root()/...` = `/storage/emulated/0/Tessella/...`), e
  `prefs/gl_res_ver`=`102` + `prefs/gl_cur_ver`=`102` em
  `/sdcard/Tessella/android/data/com.gameloft.android.ANMP.Gloft9MHM/prefs/`.
- **Bloqueio remanescente:** mesmo com dados + versões, o diálogo `{SIZE}` aparece — o
  instalador exige o `pack.info` (e/ou rede viva). Forjá-lo é viável mas de alto esforço;
  padrão pausado para retomada. Artefatos preservados (APK estagiado, dados extraídos,
  dexdump). Este padrão de instalador antigo vale para outros jogos clássicos da era.

## 4. Mudança de código neste lote

- `GuestDex.kt`: extensão `oldVendingLvlClass` — o redirect `licenseCompat()` agora também
  casa a LVL pré-2012 (`com.android.vending.licensing.LicenseChecker`, sem `google/`),
  usada pelos archives Gameloft mais antigos (9mm HD). Gate de scan atualizado e
  `CACHE_VERSION` 41→42. (A amostra do 9mm não chegou a disparar o redirect porque o
  portão do instalador interrompe antes da verificação de licença; a extensão está
  validada por construção/RE e preparada para a retomada.)

## 5. Limpeza

- Removidos do aparelho: `/data/local/tmp/{mm9,nova3,deadzone}-cache.zip`.
- 9mm preservado para retomada (APK, dados, dexdump).