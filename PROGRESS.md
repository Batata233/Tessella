# PROGRESS

## 2026-12-12 — Gameloft gameplay unblock (webkit + InertProgressDialog + nativeStart)

- Stubs `android.webkit` (`platform/src/android/webkit/`) + delegação
  child-first em `GuestClassLoader`/`GuestDexClassLoader` (validado no 9mm e
  no TASM2) + stubs de billing/IAB (`drmBillingInit/SendData/Active`,
  GDRMPolicy) sob `drmGate`.
- 9mm HD: `InertProgressDialog` (dismiss + troca do campo `v`) elimina o roubo
  de foco; vídeo toca e `GLGame_nativeInit OK!` chega nativo. Restante:
  SIGSEGV na render thread (`NVThreadGetCurrentJNIEnv` caminho 0x283db4,
  global de VM NULL — estado do engine; próximo passo: watchpoint no guest).
- NOVA3: `PatchNativeStartGateAt` (WriteWord via mprotect + invalidação de
  cache) com wiring no bulk load de `guest_container.cpp`: gate patchado 2x +
  `patched nativeStart ran the allocation`. Restante: `GL2JNILib_init+0x8ac`
  (`isCheckLicence`==0 → deref NULL de `lockPointer3` — estado de licença do
  engine, ambos símbolos `.bss` identificados).
- TASM2: `GameLauncherActivity` shown; processos mortos por SIGKILL do
  sistema (sem fault do guest); OBB ausente (pasta obb inexistente, nada em
  `~/Downloads/`).
- Gate: `BUILD SUCCESSFUL`, 174 testes 0 falhas, 0 warnings novos. Relatório:
  `REPORTS/gameloft_gameplay_unblock.md`.