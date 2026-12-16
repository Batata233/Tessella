# Estudo Técnico de Viabilidade: Cache Persistente de Código ARM64 do Dynarmic em Disco

## 1. Estado Atual no Tessella

No Tessella atual (`runtime/src/cpu/tessella_aot.cpp`), os modos `STATIC_RECOMP_FULL` e `HYBRID_AUTO` persistem apenas **metadados de análise** por biblioteca (`static_index.bin` e `<lib>-<fnv64>.hot` v2 segregado por papel de thread). Na abertura seguinte do jogo, cada instância `Dynarmic::A32::Jit` ainda retraduz os blocos ARM32/Thumb em ARM64 na memória via `A32::Jit::Precompile(...)` (patch versionado `third_party/patches/dynarmic-tessella-aot.patch`).

Persistir o **código de máquina ARM64 já emitido** entre sessões eliminaria o tempo de recompilação de cold-start (frequentemente 0,5–3 s em jogos Unity/Unreal) e reduziria drasticamente o uso de RAM quando múltiplas threads executam o mesmo `.so`. Contudo, isso exige alterações estruturais dentro de `third_party/dynarmic` — que permanecem fora de escopo neste ciclo e são documentadas aqui para um ciclo dedicado.

---

## 2. Barreiras Arquiteturais em `third_party/dynarmic`

### 2.1. Ponteiros Absolutos do Host Embutidos no Código Emitido (Relocação / PIC)
Em `src/dynarmic/backend/arm64/address_space.h`, `emit_arm64_a32.cpp` e `a32_address_space.cpp`, o emissor `oaknut::CodeGenerator` grava endereços absolutos de 64 bits diretamente no fluxo de instruções ARM64 (`MOVZ`/`MOVK` e literal pools):
- **Base da arena fastmem (`fastmem_pointer`)**: endereço virtual de 64 bits retornado por `mmap` para a arena de 4 GiB, que muda a cada processo por ASLR.
- **Ponteiros de runtime por instância**: `A32::UserCallbacks*`, `ExclusiveMonitor*`, `A32JitState*`, `coprocessors[]` e ponteiros de funções C++ (`CallHostFunction`) que dependem da base ASLR de `libarmbat_jni.so`.
- **Alvos de block-linking (`BlockRelocation`)**: saltos diretos `B`/`BL` entre blocos usam deslocamentos relativos dentro do `oaknut::CodeBlock`, mas os metadados (`block_entries`, `reverse_block_entries`, `block_infos`, `block_references`) e a `PreludeInfo` (dispatcher, `return_from_run_code`) usam `CodePtr` absolutos.
- **Tabela de fastmem (`FastmemManager` + `ExceptionHandler`)**: cada instrução de load/store fastmem registra o `host_pc` exato que dispara `SIGSEGV` para recompilação com fallback de callback.

**Mudanças necessárias em `dynarmic`:**
1. **Tabela de indireção por instância (GOT / Context Table em registrador dedicado, ex. `X27`/`X28`)**: mover `fastmem_pointer`, tabela de callbacks C++ (por índice fixo), `ExclusiveMonitor*`, `A32JitState*` e endereços de `PreludeInfo` para uma estrutura `RuntimeDispatchTable` apontada por registrador reservado na entrada do `RunCode`, eliminando literais absolutos de 64 bits no código dos blocos.
2. **Tabela de relocações emitida junto com cada bloco**: para qualquer referência que não passe pelo registrador de contexto (como saltos entre blocos ou entradas de `FastmemManager`), armazenar offsets relativos ao início do bloco (`u32 block_offset`) em vez de `CodePtr` absolutos, aplicando relocação linear `base_ptr + offset` ao mapear o arquivo do cache.

### 2.2. Compartilhamento de Código Entre Múltiplas Instâncias `A32::Jit`
Em `src/dynarmic/backend/arm64/a32_interface.cpp`, cada `Jit::Impl` instancia um `A32AddressSpace current_address_space(conf)` exclusivo, contendo seu próprio `oaknut::CodeBlock mem` (por padrão 64–128 MiB por thread). Consequências:
- Duas threads guest (`UnityMain` e uma worker thread) traduzem e duplicam os mesmos blocos ARM64 em caches separados.
- `EmitConfig` embute `processor_id` (usado pelo `ExclusiveMonitor` em `LDREX`/`STREX`) diretamente no código emitido de cada `A32::Jit`.

**Mudanças necessárias em `dynarmic`:**
1. **Ler `processor_id` de `A32JitState` (já em registrador `X28`)** em vez de codificá-lo como constante imediata no código ARM64 — pré-requisito obrigatório para que qualquer thread execute o mesmo bloco compilado.
2. **Separar `SharedCodeCache` (proprietário do `oaknut::CodeBlock`, `block_entries` e `FastmemManager`, sincronizado por `std::shared_mutex`) de `A32::Jit::Impl` (estado de registradores `A32JitState` + `halt_reason`)**: leitura/execução lock-free, emissão/invalidação sob escrita com Epoch/RCU ou *stop-the-world* leve em `ClearCache()`.

### 2.3. Serialização em Disco, Validação e Segurança Android (W^X / SELinux)
Para carregar um arquivo `jit_cache_<lib>-<hash>.bin` com segurança no Android 12–16 (incluindo páginas de 16 KiB):
1. **Cabeçalho e chave de compatibilidade estrita**:
   - Magic + versão do formato;
   - Hash do binário `libarmbat_jni.so` (build-id ou versão do Dynarmic + tabela de índices de callbacks);
   - Hash do `.so` guest (SHA-256 ou FNV-1a + tamanho) e base virtual relativa (`vaddr` relativo ao `min_vaddr`, independente do ASLR do `linker` guest!);
   - Assinatura de `UserConfig` (fastmem, `enable_vfp`, `cycle_counting`, `block_linking`, flags de otimização);
   - Capacidades da CPU host (`AT_HWCAP` / `AT_HWCAP2`, suporte a CRC32/Atomics/LSE/FRINTTS) e `sysconf(_SC_PAGESIZE)` (4 KiB vs 16 KiB).
2. **Mapeamento executável sob SELinux / Android W^X**:
   - Em Android 10+, `mmap(..., PROT_READ | PROT_EXEC)` sobre arquivos graváveis no `/sdcard` é bloqueado por `noexec` e SELinux (`execute_no_trans` / `execmod`).
   - O arquivo de cache deve ser lido (`read()`) para dentro de um `oaknut::CodeBlock` anônimo (`MAP_PRIVATE | MAP_ANONYMOUS`) previamente alocado com `PROT_READ | PROT_WRITE`, relocado em memória, validado (checksum SHA-256/CRC32), limpo de cache de instrução (`__builtin___clear_cache`), e então alternado para `PROT_READ | PROT_EXEC` (W^X estrito).
3. **Código auto-modificável (SMC) e páginas de 16 KiB**:
   - Registrar os intervalos de `LocationDescriptor` restaurados no `interval_set` de invalidação de `A32::Jit` para que `cacheflush` / `mprotect` / `munmap` invalidem corretamente blocos restaurados do disco.
   - Alinhar a seção de código no arquivo a 16 KiB (`0x4000`) para compatibilidade nativa com dispositivos de página 16 KB.

---

## 3. Estimativa de Esforço e Risco para Ciclo Futuro

| Etapa | Escopo em `third_party/dynarmic` | Risco | Ganho Esperado |
| :--- | :--- | :--- | :--- |
| 1. `processor_id` via `JitState` + `SharedCodeCache` | `a32_interface.cpp`, `emit_arm64_a32.cpp`, `address_space.*` | Médio (concorrência em invalidação) | −50–70% RAM em jogos multi-thread |
| 2. PIC via `RuntimeDispatchTable` + relocação relativa | `emit_arm64*.cpp`, `fastmem.*`, `prelude` | Alto (auditar todos os `MOV` de ponteiros) | Pré-requisito para persistência |
| 3. Serialização/carga W^X com validação de ABI/HWCAP | Novo módulo `code_cache_io.cpp` + integração `tessella_aot.cpp` | Médio | Cold-start AOT < 150 ms na 2ª sessão |

**Conclusão:** A persistência real de código ARM64 é tecnicamente viável sem violar W^X/SELinux do Android (via carregamento para `CodeBlock` anônimo + relocação em memória), desde que executada em um ciclo dedicado de refatoração do backend ARM64 do `dynarmic` começando pela remoção de imediatos de ponteiro absoluto e desacoplamento de `processor_id`.
