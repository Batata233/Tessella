# PROGRESS

## 2026-12-12 — N.O.V.A. 3 / 9mm HD offline (drmCompat + skipInstaller)

- `drmCompat` no `GuestDex` (gate `offlineLicense && data.exists()`): 8 natives
  de `.../installer/GDRMPolicy;` viram stubs em `GuestLicense` (elimina o SIGFPE
  determinístico dos dois jogos) + redirect de `GameInstaller.nativeStart`
  (portão `exit(0)` quando falta o estado do servidor).
- `MethodRewriter`: `skipInstaller` pula a tela `{SIZE}` do 9mm
  (`installer.s.run()` → `GuestLicense.skipInstaller` → `b()` + `startGame()`).
- Validação no Thor (logs em `/data/local/tmp/`): 0 SIGFPE; NOVA3 relança
  `GL2JNIActivity` com `sbStarted=true`; 9mm pula `{SIZE}` e relança `GLGame`.
- Fronteiras remanescentes (nativas, sem patch de APK): NOVA3 segfaulta em
  `GL2JNILib.init` (array de flag que só o sucesso do nativeStart aloca);
  9mm segfaulta em `InAppBilling::init` (classe de billing ausente offline).
- Build + 3 testes verdes (`GuestLicenseDrmTest`), só warning pré-existente;
  relatório em `REPORTS/nova3_9mm_validation.md`.