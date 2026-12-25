# PROGRESS

- **HEAD ativo (`master`):** Evolução arquitetural Blocos 1–5 concluída e validada no **AYN Thor (Adreno 740)** com APK Release R8.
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
