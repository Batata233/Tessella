# PROGRESS

- **HEAD ativo (`master`):** Atualização em 5 fases concluída e validada no **POCO X6 Pro 5G (Arm Mali-G615 MC6, Android 16)** com não-regressão comprovada em **Adreno 650 (Retroid Pocket 5)** e **Adreno 830 (Odin 3)**.
- **Commits desta entrega (Fases 1–5):**
  - `489d5ca` — **Fase 1 (Zero `armbat`):** remoção total de referências legadas em runtime, JNI, DEX rewriter, notificações, UI, CMake/Gradle e docs (`0` hits em `rg -i armbat`).
  - `398b7e5` — **Fase 2 (Carrossel Infinito + Settings Retrato):** modo Carrossel de Ícones em Profundidade com upscale + desfoque + navegação por toque/D-pad/gamepad (`REPORTS/screenshots/carousel_*.png`) e correção do back-stack ao trocar idioma em retrato.
  - `1a07dee` — **Fase 4A (GLES/Mali dinâmico):** reescrita retry-only de `gl_FragDepth` (ES 1.00) e decodificador software dinâmico de texturas ATC (`0x8C92`/`0x8C93`/`0x87EE`) condicionado a `!HostDriverSupportsAtc()` (Adreno segue 100% em hardware).
  - `8560a1a` — **Fase 4B (Runtime/Container genérico):** redirecionamento `System.exit(int)` com adiamento em trampolins (`Carros: CDC 1.5.2`), preservação de extração OBB ANMP (`N.O.V.A. 3`), gate compacto `nativeStart` + `EnsureAndroidOsInitialized()` (`Gangstar Rio`, `The Amazing Spider-Man HD`).
  - `e536e91` — **Fase 4C (Manifesto):** `android:largeHeap="true"` eliminando `OutOfMemoryError` de 256 MB em sessões pesadas (`N.O.V.A. 3`).
- **Gate Final e Catálogo Completo (50 itens — `REPORTS/POCO_X6_PRO_FULL_CATALOG_5MIN.md`):**
  - **Build & Testes:** `:app:testDebugUnitTest` (**287/287 PASS**), `:app:lintDebug`, `:app:lintVitalRelease`, `:app:assembleRelease -PtessellaWerror=true` — **BUILD SUCCESSFUL**; **12/12 suítes nativas C++ PASS** no POCO X6 Pro (Mali-G615).
  - **Burn-in ≥ 5 min no POCO X6 Pro:** **33 jogos PASS ≥ 300s** com visual limpo e 0 erros GL (**9 comprovados em gameplay 3D/2.5D in-world ≥ 300s**: *Real Racing 2*, *N.O.V.A. 3*, *Dead Space*, *The Dark Knight Rises*, *Gangstar: Miami Vindication*, *FIFA 15 UT*, *Cars: Fast as Lightning*, *Prince of Persia Classic*, *Suicide Squad: Special Ops*; mais **24 em menus 3D/UI ≥ 300s**, incluindo **`Carros: CDC 1.5.2`** em 308,3s), **2 estáveis ≥ 300s com problema visual Mali** (*Shadow Guardian HD*, *FIFA 16 UT*), **5 falhas de runtime/assets** e **10 bloqueadores externos** documentados honestamente.
  - **Não-regressão Adreno:** Adreno 650 (RP5) com *Real Racing 2* em 3D (`sw_atc=False`, 0 erros GL), *POP: Shadow and Flame*, *Carros: CDC 1.5.2* e 3/3 suítes nativas PASS; Adreno 830 (Odin 3) com 3/3 suítes nativas PASS.
  - **APK Final Release R8:** `APK/versao-jogavel/tessella-release-1.0.0.apk` (`SHA-256: 3de74bbc8da0085481d8d691292418a9588c851b5c3e75a2ae06bc4b497c6a4a`), instalado no POCO X6 Pro com dispositivo encerrado limpo.

---

## Histórico Anterior (Blocos 1–5 — AYN Thor / Adreno 740)

- **Entrega anterior:** Evolução arquitetural Blocos 1–5 concluída e validada no **AYN Thor (Adreno 740)** com APK Release R8.
- **Commits dos 5 blocos:**
  - `9f4ccec` — **Bloco 1 (Runtime/Services/GLES):** port cirúrgico Apache 2.0 do `tessella` (`Dlopen`/`Dlsym` na thread chamadora, queries UBO ES 3.0, `LiveGuestThreads`), resolução segura de intents implícitos de `Service` pré-Lollipop e entrega a `BroadcastReceiver` estáticos (`signal_sleep_test` + `GuestServiceResolutionTest`).
  - `c05b49c` — **Bloco 2 (Importador `.obb`/`.zip`):** extração atômica em staging com rollback completo em erro/cancelamento, auto-renomeação por `versionCode`, validação de espaço livre e entrada direta em `GamePageScreen` (`GuestDataTest`).
  - `08af94e` — **Bloco 3 (Last Run Report):** registrador `:guest` async-signal-safe (`last_run_report.json` em saída limpa, exceção Java e sinais fatais com PC/módulo/offset, threads e contadores GLES/SW) + seção **Última execução** com Ver/Copiar/Exportar JSON (`LastRunReportTest` + `last_run_report_test`).
  - `a432595` — **Bloco 4 (Scanner de Memória In-Game):** motor `GuestArena` blindado com guarda `sigsetjmp` em leituras/escritas, `ReadAddresses`, freeze 120 ms limpo ao encerrar + painel compacto **Memória / Cheats** no `InGameDrawer` (`memory_scanner_test`).
  - `e10ce8b` — **Bloco 5 (Silence JSON + `.hot` por thread + Estudo JIT):** silenciador declarativo JSON `tessella-silence/1` com precedência (`SilenceRulesTest`), segregação `.hot` por papel de thread com 0 overhead em áudio (`aot_hot_segregation_test`) e `REPORTS/jit_cache_feasibility.md`.
- **Gate Final (Thor `192.168.1.198:5555`):**
  - `:app:assembleDebug :app:assembleRelease :app:testDebugUnitTest --no-daemon`: **BUILD SUCCESSFUL** (0 erros, 0 falhas, 0 warnings novos/R8); APKs salvos em `APK/debug/tessella-debug.apk` e `APK/release/tessella-release.apk`.
  - **11/11 suítes nativas no Thor:** 100% PASS (`guest_probe_test`, `gles_compressed_test`, `native_start_gate_test`, `legacy_font_compat_test`, `read_window_test`, `native_lookup_test`, `gles_precision_test`, `signal_sleep_test`, `last_run_report_test`, `memory_scanner_test`, `aot_hot_segregation_test`).
  - **APK Release + Screenshots (`build/lab/evolution/`):** importador `.obb`/`.zip`, **Última execução** preenchida, scanner in-game ao vivo sobre Neon Shadow (306 MB, 90→86 hits, 0 crashes) e **0 regressões** em Neon Shadow, Dead Space, MC3, MC Sandstorm HD e Eisenhorn: XENOS.
