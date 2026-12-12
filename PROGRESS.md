# PROGRESS

## 2026-12-12 — N.O.V.A. 3 em gameplay + blindagens do license compat

- NOVA3 chega a **gameplay** no Thor: `SeedLicenseCompatWord` semeia o símbolo
  exportado `isCheckLicence` com 1 (só enquanto lê 0, sob
  `LicenseCompatEnabled()`, via `Dlsym` do guest + `WriteWord` com mprotect),
  pulando os dois caminhos de zero que dereferenciam `lockPointer3/4` NULL em
  `GL2JNILib_init+0x8ac/+0xb8`. Run v3: seed nas 2 libs + gate patchado 2x +
  engine renderizando (267k `glDrawElements`); screenshot
  `build/lab/nova3/gameplay.png`.
- Blindagens de revisão: `WriteWord` com `::sysconf(_SC_PAGESIZE)` (fallback
  4096) e `FindNativeStartEpilogue` com guarda `IsMapped` antes de cada word.
- RE da família de licença (`libNOVA3_neon.so`): `LicenseCheck`,
  `isCheckLicence`, `lockPointer1..4` (GLOBAL OBJECT em `.bss`);
  `lockPointerN` só é preenchido em `GDRMPolicy_nativeAllow` (stubada offline);
  `isCheckLicence` só é lido em `GL2JNILib_init`.
- Ciclos anteriores do dia mantidos: stubs `android.webkit` + child-first,
  billing/IAB stubs, `InertProgressDialog` (9mm até `GLGame_nativeInit OK!`,
  restante: render thread `NVThreadGetCurrentJNIEnv` 0x283db4), TASM2 com OBB
  ausente (SIGKILL do sistema, sem fault do guest).
- Gate: `BUILD SUCCESSFUL`, 174 testes 0 falhas, 0 warnings novos. Relatório:
  `REPORTS/gameloft_gameplay_unblock.md`.