# PROGRESS

- **HEAD ativo:** branch `master` após `ced34e2` (documentação + R8 gate fechados).
- **Marcos recentes:**
  - `f93cd11`: compatibilidade genérica de `/system/fonts/` para FreeType legado (desbloqueou *MC2* até Menu 3D).
  - `7892523`: blindagem R8 em `app/proguard-rules.pro` e gate de build Release.
  - `c89216e`: instalador universal (APK, ZIP/XAPK, splits, bundles e dados).
  - `eb7840c`: correções genéricas Batch A (`CHANGE_WIFI_STATE`, `Activity` em `wrapReceiver`, validação eager em `GuestDex`, `android.test.base`, `WebSettings.setAppCache*`, `GuestData.shared`).
  - `ced34e2`: correções genéricas Batch B (auto-GSF para `GCMRegistrar` legado e fallback `GuestStorage.resolveExternalFilesDir`).
- **Novos títulos validados no Thor (Downloads):**
  - *Raging Thunder 2* (`PASS (GAMEPLAY)`, corrida 3D 156 KM/H, `glDrawElements=18871`).
  - *Cars: Fast as Lightning* (`PASS (GAMEPLAY)`, `glDrawElements=28780`).
  - *Asphalt 7: Heat*, *FIFA 14*, *Asphalt 8 v1.9.0f*, *TASM 1 HD* e *N.O.V.A. 2 HD* desbloqueados e renderizando em OpenGL ES; *TDKR* livre de crash em `SPLASH 3D / KIWI`.
  - Pendentes em investigações futuras: *N.O.V.A. Legacy* (`__stack_chk_fail`), *Asphalt Nitro* (`memset(0x18)`), *TASM 2* (`mod_installer`), *Sims 3* (`EA DRM`), *BiA 3* (sem dados).
- **Gate técnico:**
  - JVM (`:app:testDebugUnitTest`): **35 suítes, 244 testes, 0 falhas, 0 pulados**.
  - Release (`R8`): `15,495,246 bytes` (`-46,58%` vs Debug `29,007,451 bytes`); smoke em Release OK com 0 erros de ofuscação (*Raging Thunder 2*, *Asphalt 7*, *FIFA 14*).
- **Detalhes completos:** [REPORTS/catalog_triage.md](file:///home/dfdx047/AndroidStudioProjects/Tessella/REPORTS/catalog_triage.md).
