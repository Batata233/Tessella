# Relatório — N.O.V.A. 3 e 9mm HD no container: SIGFPE da GDRMPolicy e portão `{SIZE}`

Data: 2026-12-12. Aparelho: AYN Thor (`adb -s 192.168.1.198:5555`, Android 13,
root KernelSU). Container: `dev.dfd.tessella.debug` (Tessella).

Comando de validação (ambos os jogos):

```
am start -n dev.dfd.tessella.debug/dev.armbat.MainActivity \
  --es launch <pacote> --es license on --es controller xbox --es mode dynamic_jit
```

- N.O.V.A. 3: `com.gameloft.android.ANMP.GloftN3HM` (APK 1.0.7 + OBB 1.98 GB +
  patch 339 MB, dados já extraídos no container).
- 9mm HD: `com.gameloft.android.ANMP.Gloft9MHM` (APK 1.0.1 + 1.75 GB de dados
  completos em `Tessella/gameloft/games/Gloft9MHM/`).

## 1. RE nativa da `GDRMPolicy` — a causa do SIGFPE do N.O.V.A. 3

Os dois jogos embutem a mesma política de DRM da Gameloft,
`<pacote>/installer/GDRMPolicy` (N.O.V.A. 3: `libNOVA3_neon.so` dentro do
próprio APK, 18.6 MB, 55 natives via `JNI_OnLoad`; 9mm: mesmo padrão de
`init()`/`getConstString`/`setConst` no dex único).

Fluxo Java (`GDRMPolicy.smali`, mapeado por completo):

- `<init>(Context, licensing.f)` chama `init()` → nativo
  `initNativeAP(LicenseResponse.a/b/c.hashCode())` e, na linha seguinte,
  `getConstString(0)` — o frame do crash;
- o construtor então round-tripa as prefs 1–8: `getConstString(i)` →
  `licensing.g.b(chave, default)` → `setConst`/`setLongConst`;
- `a()Z` (licensed?) → `nativeAllow(agora/1000) == 1`;
- `a(LicenseResponse, ResponseData)` → `setTime` + `processServer(0..2, hash)`
  — o caminho da resposta do servidor, inalcançável offline.

Evidência do crash (logcat do aparelho, execução de 2026-12-12):
`Fatal signal 8 (SIGFPE)` ~0.85 s após
`offlineLicenseCompat: LVL success fired (…installer.s.a())`, com frames
`__div0+0xc` ← `__divsi3+0xd4` ← `GDRMPolicy_getConstString+0x5c`, além de
`setConst+0x40` e `setLongConst+0x3c` repetidos. Os offsets batem exatamente
com os símbolos JNI (`getConstString` = 0xd52fc; 0xd52fc+0x5c = 0xd5358).

Desmontagem (`llvm-objdump`, `libNOVA3_neon.so`):

- `setConst` (0xd5248), `setLongConst` (0xd52c0), `getConstString` (0xd5354) e
  `setTime` (0xd5bb4) todas computam `1 / *(struct+4)` via `__divsi3`;
- `initNativeAP` (0xd5e90) apenas faz `memset(struct, 0, 72)` e grava os três
  hashes de `LicenseResponse` em globais separados — **nunca** escreve o campo
  divisor;
- o divisor só é preenchido pelo caminho da resposta do servidor
  (`processServer`), que offline nunca roda. Não há chamada Java possível que
  preencha a chave antes do primeiro `getConstString(0)` do construtor.

Conclusão: o SIGFPE é determinístico e não tem inicialização Java correta
possível — a correção viável é desviar as natives do policy para stubs
seguros, sem tocar na fatalidade do sinal (regra do experimento).

## 2. Correção — `drmCompat` (GuestDex) + stubs (GuestLicense)

Sob `offlineLicenseCompat` **e** com a pasta de dados do jogo já existente no
container (`data.exists()` em `GuestDex.rewrite`), a regra `drmCompat` faz
match em qualquer classe terminada em `installer/GDRMPolicy;` e redireciona os
oito métodos nativos, casados só nas assinaturas exatas que o policy carrega
(uma build divergente mantém as chamadas originais em vez de trocar um crash
por `NoSuchMethodError`):

| Método nativo | Stub em `GuestLicense` | Resposta |
|---|---|---|
| `getConstString(I)Ljava/lang/String;` | `drmConstString(Any?, Int)` | constante `"gdrm"` (nome de prefs/chaves) |
| `getPrefFile()Ljava/lang/String;` | `drmPrefFile(Any?)` | constante `"gdrm"` |
| `nativeAllow(J)I` | `drmNativeAllow(Any?, Long)` | `1` (o próprio código de "licensed" de `a()Z`) |
| `setConst(II)V` | `drmSetConst(Any?, Int, Int)` | no-op |
| `setLongConst(IJ)V` | `drmSetLongConst(Any?, Int, Long)` | no-op |
| `setTime(J)V` | `drmSetTime(Any?, Long)` | no-op |
| `processServer(II)V` | `drmProcessServer(Any?, Int, Int)` | no-op |
| `initNativeAP(III)V` (static) | `drmInitNativeAP(Int, Int, Int)` | no-op, `invoke-static` e parâmetros inalterados |

Chamadas de instância viram `invoke-static` com o receiver como primeiro
argumento (mesmo padrão de `licenseCompat`; o layout de registradores já
começa pelo receiver, então só opcode e referência mudam). O construtor do
policy completa sem divisão; a decisão de licença continua sendo dos pontos
de entrada LVL que o `licenseCompat` já responde. `CACHE_VERSION` 42 → 43.

## 3. RE do portão `{SIZE}` do 9mm HD

- `GLGame.onCreate` lê o estático `GameInstaller.sbStarted`: falso →
  `setClassName(pkg, pkg+".installer.GameInstaller")` + `startActivity` +
  `finish`; verdadeiro → inicializa o jogo.
- `GameInstaller.startGame()` (03a750) é o único caminho que põe
  `sbStarted=true` e relança a `GLGame` — e **não tem call site nenhum** no
  dex único: offline o installer nunca o chama.
- `onCreate` (03af34): `e()` verdadeiro (pasta `Q` existe e
  `gl_res_ver != "102"`) → apaga `pack.info` → `v()` (03a844) relê o arquivo
  recém-apagado via `utils.j.a()` → `FileNotFoundException` (catch →
  printStackTrace) → busca no servidor morto
  (`ingameads.gameloft.com/0.0.0.0:80`, `ConnectException` em
  `installer.utils.a.run`).
- A tela de instalação é construída por `installer.s.run()V` (header 03d71c;
  código em 03da26–03e046): `findViewById`/`Button`/`TextView` +
  `m_iRealRequiredSize>>20+1` MB formatado pelo helper `{SIZE}`
  (`GameInstaller.a(I,String,String)` = `getString(I).replace("{SIZE}", …)`,
  5 call sites). É onde o jogo trava.
- A checagem LVL antiga (`LicenseChecker.a(LicenseCheckerCallback)` @03aace,
  dentro de `b()` @03aa20 — que cria `AESObfuscator(SALT, pkg, …)` +
  `GDRMPolicy` + `LicenseChecker`) fica **atrás** desse portão: o hook
  `licenseCompat` (pacote pré-2012 `com.android.vending.licensing`) só dispara
  se `b()` rodar.

## 4. Correção — bypass da tela de instalação (9mm)

Mesmo portão (`offlineLicenseCompat` + `data.exists()`). O `MethodRewriter`
esvazia `run()V` da classe de tela `Lcom/gameloft/android/ANMP/*/installer/s;`
(mesmo mecanismo já usado por `skipAd`/`skipLoad`) e o aponta para
`GuestLicense.skipInstaller(receiver)`, que:

1. acha o installer pelo receiver ou varrendo os campos da tela (no 9mm,
   `installer.s.c`);
2. honra o `sbStarted` do próprio jogo (uma segunda passada de tela não
   reinicia o jogo) e garante o estático `m_sInstance` quando a tela roda
   antes de o installer terminar de se criar;
3. chama `b()` via reflection — a checagem LVL antiga, cujo
   `LicenseChecker.a(callback)` o `licenseCompat` já desvia para
   `GuestLicense.checkAccess`, que dispara o sucesso
   (`LVL success fired`);
4. chama `startGame()` via reflection — `sbStarted=true`, relança a `GLGame`
   e dá `finish()` no installer.

Cada passo tem log `offlineLicenseCompat:` e `runCatching` próprio: uma falha
da checagem não impede o start. O flag estático `installerBypassFired`
garante um disparo por processo.

## 5. Validação empírica no Thor (2026-12-12)

Logs capturados no aparelho (nunca despejados no stdout):
`/data/local/tmp/nova3-crash.log` (pré-correção), `nova3-v3.log` e
`mm9-v.log` (pós-correção). Comando de lançamento idêntico ao do cabeçalho.

### 5.1 N.O.V.A. 3 — pré-correção

`nova3-crash.log`: `Fatal signal 8 (SIGFPE)` ~0.85 s após
`LVL success fired (installer.s.a())`, frames `raise+0xe` ← `__div0+0xc` ←
`__divsi3+0xd4` ← `GDRMPolicy_getConstString+0x5c`, mais `setConst+0x40` e
`setLongConst+0x3c` repetidos; guest sai com code 0 após o segundo
`LVL success fired (installer.z.a())`. Tela anterior (seção de screenshots da
sessão): `build/lab/nova3/ok-screen.png` ("O jogo foi baixado com sucesso.
Toque OK").

### 5.2 N.O.V.A. 3 — pós-correção (`nova3-v3.log`)

- `offlineLicenseCompat: active` + `dex cache: built 1 files` +
  `GDRMPolicy natives stubbed`: o `drmCompat` atua no jogo.
- **0 SIGFPE/faults da DRM**: o crash determinístico sumiu — o objetivo
  primário do `drmCompat` está validado.
- `LVL success fired (installer.s.a())` e depois
  `native start gate bypassed offline` +
  `native start relaunched com.gameloft.android.ANMP.GloftN3HM.GL2JNIActivity`
  + `LVL success fired (installer.z.a())`: o `drmNativeStart` pula o portão
  `exit(0)` do `nativeStart` e relança o jogo com `sbStarted=true`.
- O `GL2JNIActivity` relançado executa `onCreate` com o engine
  (`natives: 53 registered, 2 skipped`, `samurai Load Library`) e então
  **SIGSEGV em `Java_..._GL2JNILib_init+0xa4`**: desmontagem mostra
  `str r2, [r3]` com `r3 = [[base+0x13dc]]` nulo (base `0xD76ABC`, a mesma do
  `nativeStart`). Esse array é exatamente o que o caminho de sucesso do
  `nativeStart` aloca (`malloc` + `str` em `[base+0x13dc]`) — e esse caminho
  só roda quando o estado de sessão do servidor está presente. Offline ele
  nunca chega: o engine não inicializa.
- **Conclusão**: os blockers de runtime corrigíveis sem patch de APK
  (SIGFPE + portão `exit(0)`) estão corrigidos e validados; o SIGSEGV
  remanescente é estado nativo do próprio engine dependente do servidor —
  fronteira fora do escopo (regra: nenhum patch de APK).

### 5.3 9mm HD — pós-correção (`mm9-v.log`)

- `GDRMPolicy natives stubbed`: a mesma regra genérica cobre o 9mm.
- O portão `{SIZE}` não bloqueia mais: `installer.s.run()` vazia aponta para
  `skipInstaller`, que acha o installer, registra
  `install bypass license check failed` com `NullPointerException` em
  `Base64.decode` dentro de `LicenseChecker.<init>` (a chave pública do
  servidor não existe offline) — falha isolada por `runCatching`, como
  projetado — e `install bypass fired startGame()`.
- `GLGame` é relançado (`guest activity requested: ...GLGame`) e o processo
  morre em **SIGSEGV em `libCopStory.so InAppBilling::init+0x64`** (`r0=0`):
  o init nativo de IAB do próprio jogo derefencia a classe de billing, que não
  existe no aparelho. Fronteira nativa do jogo, mesma classe de problema da
  5.2: dependência de servidor/IAB impossível offline sem patch de APK.
- Screenshots: `build/lab/mm9/mm9-101-now.png` etc. (tela `{SIZE}` pré-
  correção); `mm9-final-state.png` (estado do host após o processo encerrar).
  O instante de gameplay não pôde ser capturado porque o native crash encerra
  o guest antes do primeiro frame.

### 5.4 Síntese

| Bloco original | Correção | Resultado na validação |
|---|---|---|
| SIGFPE `GDRMPolicy` (NOVA3/9mm) | `drmCompat` + stubs | 0 SIGFPE nos dois jogos |
| `exit(0)` do `nativeStart` (NOVA3) | redirect `drmNativeStart` | portão pulado, jogo relançado com `sbStarted=true` |
| Portão `{SIZE}` (9mm) | `skipInstaller` | tela pulada, `startGame()` disparado, `GLGame` relançado |
| Estado nativo do engine (NOVA3) / IAB (9mm) | — (sem patch de APK) | SIGSEGV nativo remanescente, documentado |

## 6. Estado final

- `GuestDex.kt`: `drmCompat` (8 natives da `GDRMPolicy` + redirect
  `nativeStart` da `GameInstaller`) + `isInstallScreen` + gate `drmGate` +
  `CACHE_VERSION` 45; `MethodRewriter` com o caso `skipInstaller`.
- `GuestLicense.kt`: 8 stubs da DRM + `drmNativeStart`/`installerActivity` +
  `skipInstaller`/`findInstaller` + stash `lastLicenseCallback` em
  `fireValid`.
- `app/build.gradle.kts`: `testOptions.unitTests.isReturnDefaultValues`
  (testes JVM exercitam caminhos que logam).
- `app/src/test/java/dev/armbat/GuestLicenseDrmTest.kt`: stubs, bypass e o
  portão `drmNativeStart` sem callback (3 testes, 0 falhas).
- SIGFPE não tornado não-fatal: o sinal continua fatal; as chamadas que o
  causam é que deixam de existir.
