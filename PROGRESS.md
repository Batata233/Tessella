# PROGRESS

## 2026-12-12 — 9mm HD: causa raiz do crash NVThread resolvida (`JNI_OnLoad` no bulk load)

- **Causa raiz (hipótese `R_ARM_RELATIVE` falsificada):** B=`JavaVM*`@0xAFCFBC e a key
  K@0xAFCFC0 (lidos por `NVThreadGetCurrentJNIEnv`) estão em `.bss` (sem relocation); B só é
  escrito pelo `JNI_OnLoad` do libCopStory. O Java do guest só chama `loadLibrary("StormGLOFT")`
  (dex sem "CopStory") → a entry pendente do libCopStory nunca é consumida → B=0 → `could not
  find JVM` → env NULL → SIGSEGV.
- **Fix (genérico):** ao final do bulk load roda as entries `JNI_OnLoad` pendentes via
  `CallOnLoad` (`guest_container.cpp` +20); as que precisam de estado Java recusam e re-enfileiram.
- **v12:** `JNI_OnLoad libCopStory.so=0x00010004`; erro NVThread e crash `nativeGetVersion`
  acabaram; o jogo chega a `GLGame`.
- **Obstáculo novo (documentado):** SIGSEGV em `GLGame_nativeInit+0x864` (bloco `GOOGLE_DRM
  checkoint 1`: `*(*(r8[0x2c80]))=1`, interno NULL, guard `*(r8[idx])!=0`); libCopStory exporta a
  família de licença do NOVA3; seed `isCheckLicence=1` não basta. Próximo: watchpoint da arena.
- **Regressão NOVA3 v4:** 0 faults, gameplay renderizando. Gate: `BUILD SUCCESSFUL`, 174 testes 0
  falhas. Mantidos: NOVA3 (`SeedLicenseCompatWord`), stubs webkit/billing, `InertProgressDialog`,
  TASM2 (sem OBB). Relatório §7-9.