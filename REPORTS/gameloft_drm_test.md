# Relatório — DRM Gameloft, `offlineLicenseCompat` e validação no TASM2

Data: 2026-12-11. Aparelho: AYN Thor (`adb -s 192.168.1.198:5555`, Android 13,
root KernelSU). Container: `dev.dfd.tessella.debug` (Tessella).

Comando de validação:

```
am start -n dev.dfd.tessella.debug/dev.armbat.MainActivity \
  --es launch com.gameloft.android.ANMP.GloftASHM --es license on --es mode dynamic_jit
```

## 1. RE da DRM Gameloft (LVL do Google Play)

Os dois jogos examinados (Gangstar Rio `GloftG4HM` 1.2.2b repack e The Amazing
Spider-Man 2 `GloftASHM` 1.2.8d) embutem a biblioteca LVL do Google Play
(`com.google.android.vending.licensing.*`), parcialmente ofuscada:

- **Fluxo (TASM2, confirmado em dexdump):** `GameInstaller` cria
  `APKExpansionPolicy` + `LicenseChecker.<init>(Context, Policy, String key)`,
  instância o callback (`installer.g`) e chama a entrada de verificação —
  ofuscada para `LicenseChecker.a(Lcom/google/android/vending/licensing/d;)V`
  (call sites 0x394046, 0x3940ca, 0x39abde). O `checkAccess` literal não
  existe neste build.
- **Corpo de `checkAccess`:** se `policy.isResponseValid()` → loga "Using
  cached license response" e dispara o callback de sucesso; senão faz
  `bindService(Intent(Base64("com.android.vending.licensing.ILicensingService"))
  .setPackage("com.android.vending"))`. No Thor não há `com.android.vending`,
  o bind devolve false → `Log.e("LicenseChecker", "Could not bind to service.")`
  → callback de falha.
- **Interface de callback (`d;`, o `LicenseCheckerCallback` ofuscado)** tem três
  métodos, com a semântica confirmada pelos call sites da própria biblioteca:
  `a()V` = **sucesso** (caminho cacheado e resposta válida), `a(I)V` = falha com
  código (291 = bind impossível; 561 = erro interno), `b()V` = exceção de bind
  (SecurityException). É exatamente o par "no-arg que compartilha nome com o
  método codificado" que o helper do runtime usa para achar o sucesso.
- **Overloads perigosos:** `LicenseChecker` também tem `a(e;)V` (private, só
  invoke-direct) e `a()V` (zero parâmetros); o match do redirect exige opcode
  virtual/interface/super + 1 parâmetro, o que deixa ambos fora.
- **Hosts Gameloft nos dex** (serviços mortos há anos): `201205igp.gameloft.com`
  e `3201205igp.gameloft.com` (IGP/redir), `gllive.gameloft.com`,
  `gllive-beta.gameloft.com`, `livewebapp.gameloft.com`, `secure.gameloft.com`,
  `dl.gameloft.com`, `eve.gameloft.com`, `wapshop.gameloft.com`.
  `www.gameloft.com` segue vivo (aviso de privacidade) e não é bloqueado.
- **G4HM:** a própria classe `LicenseChecker` está ofuscada (não existe o
  descritor no dex) e a original de 64 bits exige o motor `amr64` (ver §2).

## 2. Veredito técnico do repack do Gangstar Rio (Caminho A)

Injeção smali de `GL2JNILib.setupPaths()` antes dos dois `init()V` mapeados:
o guest passou por `PREPARE → DEX → NATIVE → READY` e mostrou a atividade
`GloftG4HM` com surface 1920x1080 — mais longe que qualquer corrida anterior —
mas caiu em SIGSEGV: `strcpy` com dst lixo em `glf::Strcpy_s` ←
`glf::AndroidSetPaths` ← `GL2JNILib_setPaths` (singleton `glf::Fs` nunca
inicializado) e, aninhado, escrita em ponteiro nulo em `init+0x88`.
`Java_org_amr64_probe_GameRuntime_prepareRioResources` existe **somente** no
`libamr64game.so` de 64 bits; o repack 32-bit traz apenas `libgl2jni.so` +
`libgenerator.so`, e a corrida nativa de 32 bits (dlopen real, sem o Tessella)
cai na mesma falha. **Conclusão: o repack 32-bit está sem o componente que
inicializa os globals do motor — defeito nativo, não corrigível por smali.**
Detalhes em `build/lab/g4hm/INJECTION_REPORT.md` (gitignored) e no patch de
diagnóstico `DeliverGuestFault` (`runtime/src/kernel/guest_signal.cpp`).

## 3. Implementação do `offlineLicenseCompat`

- **`GuestLicense.kt`** (novo): prefs `armbat.license`, chave `offline.<pkg>`
  (padrão `GuestNetwork`, com `bind()` no launch); helpers estáticos
  `@JvmStatic checkAccess(checker, callback)` e `@JvmStatic a(checker, listener)`
  (estáticos porque o rewrite transforma a chamada virtual em estática — a
  primeira corrida falhou com `IncompatibleClassChangeError` sem isso).
  `fireValid()` escolhe o callback de sucesso em cascata, com log:
  `allow(I)V` → `allow(256)` (`Policy.LICENSED`) → nome contendo "valid"
  (sem "inval") → no-arg que compartilha nome com um método codificado → menor
  no-arg.
- **`GuestDex.licenseCompat()`**: casa (1) `LicenseChecker.checkAccess` literal
  e (2) `LicenseChecker.a(<tipo do pacote vending>)` ofuscado →
  `GuestLicense.checkAccess(Object,Object)V`; (3) `licensing.d.a(listener)`
  defensivo → `GuestLicense.a(Object,Object)V`. Opcode virtual/interface/super
  vira estático com o receiver como primeiro argumento; só com a chave ligada
  para o pacote. Descritores entram no gate `GuestDexScan.containsAny`;
  `CACHE_VERSION` 40→41 e a chave entra no `cacheKey` (ligar/desligar rebuilda
  o cache; atualizar o container mantém o dex do arquivo).
- **UI/extra:** toggle "Compatibilidade de licença" em
  `GameSettingsScreen`/`ShellRoutes` (strings em `values`, `values-pt`,
  `values-pt-rBR`, `values-es`, zero hardcoded) e `--es license on|off`
  (depuração, padrão `applyNetworkExtra`, nos dois caminhos de intent).
- **Resolver:** `kDeadLicenseHosts` em `guest_kernel.cpp` (nove hosts acima,
  `www` fora) seguindo o precedente `kAdHosts`: `-EHOSTUNREACH` e log limitado,
  para a verificação de licença falhar rápido e a resposta offline assumir.

## 4. Validação empírica no TASM2 (AYN Thor)

TASM2 estagiado como `com.gameloft.android.ANMP.GloftASHM-1.2.8d.apk`
(691 MB, cópia de `base.apk`). Log da corrida de validação
(`build/lab/tasm2/license-test-full.log`, gitignored):

```
Tessella: offlineLicenseCompat de com.gameloft.android.ANMP.GloftASHM definida por intent: on
Armbat  : dex cache: built 4 files in 7637 ms        (CACHE_VERSION 41)
Armbat  : offlineLicenseCompat: active for com.gameloft.android.ANMP.GloftASHM
Armbat  : guest activity shown: com.gameloft.android.ANMP.GloftASHM.installer.GameInstaller
Armbat  : offlineLicenseCompat: LVL success fired (com.gameloft.android.ANMP.GloftASHM.installer.g.a())
Armbat  : offlineLicenseCompat: LVL success fired (com.gameloft.android.ANMP.GloftASHM.installer.ao.a())
```

- O jogo **passa do portão de licença** (antes: "Could not bind to service" e
  círculo infinito) e chega à tela "Verificando arquivos necessários..."
  (screenshot `build/lab/tasm2/tasm2-ingame.png`).
- A estratégia de nome compartilhado escolheu exatamente o callback de sucesso
  (`a()` junto de `a(I)V`), como a RE previu; o segundo disparo (`installer.ao`)
  é uma segunda verificação do próprio jogo, também respondida.
- **0 faults / 0 FATAL** no log da corrida; cache dex reutilizado na segunda
  corrida (`hit ... in 1 ms`), sem regressão.
- O processo encerra em `exit(0)` pelo código nativo do jogo
  (`libtasm2.so`, `GameInstaller.nativeStart`) **depois** da licença — fluxo
  próprio do instalador (verificação de arquivos/OBB), fora do escopo desta
  tarefa; o TASM2 não tem OBB estagiado no Thor.
- Primeira corrida expôs o bug do helper não estático (corrigido com
  `@JvmStatic`); a segunda foi limpa e reproduzível.

## 5. Limitações e próximos passos

- `licensing.d.a(listener)` (LVL própria da Gameloft) não tem amostra local; a
  implementação é defensiva (nome "valid" → heurística genérica, com log).
- Jogar o TASM2 até o menu exige estagiar o OBB do jogo (próxima tarefa).
- `www.gameloft.com` permanece alcançável de propósito.
