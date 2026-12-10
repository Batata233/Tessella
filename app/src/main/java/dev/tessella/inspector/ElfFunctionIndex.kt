package dev.tessella.inspector

import java.util.BitSet

/**
 * Índice de pontos de entrada de código guest (ARM/Thumb) de uma `.so` de 32 bits, para
 * alimentar o tradutor AOT nativo.
 *
 * Cada entrada é um endereço virtual no espaço do próprio ELF (o mesmo de `st_value`), com o
 * bit 0 = 1 quando o código é Thumb. A saída vem ordenada como inteiros **sem sinal** de 32 bits
 * e sem duplicatas.
 *
 * ## De onde vêm as entradas
 * 1. Símbolos FUNC definidos de `.dynsym` e `.symtab` (o bit 0 de `st_value` dá o modo).
 * 2. `DT_INIT`/`DT_FINI`/`DT_INIT_ARRAY`/`DT_FINI_ARRAY` (ponteiros já trazem o bit Thumb).
 * 3. Inícios de função de `.ARM.exidx` (funciona em lib sem símbolos). O modo é resolvido, em
 *    ordem: bit 0 do próprio prel31; endereço ≡ 2 (mod 4) ⇒ Thumb; símbolo FUNC que cobre o
 *    endereço; símbolos de mapeamento `$a`/`$t` da `.symtab`; um `BL`/`BLX`/`B` decodificado
 *    que aponta exatamente para lá (o tipo da instrução fixa o modo do alvo); por fim, a
 *    heurística de prólogo (abaixo). O que sobra vai para [Index.unknownMode] e **não** entra em
 *    [Index.entries].
 * 4. Com `includeBranchTargets`, uma varredura linear decodifica desvios **diretos** em cada
 *    região de função, no modo da sua entrada: ARM `B`/`BL` (imm24, qualquer condição) e
 *    `BLX imm` (alvo Thumb); Thumb-16 `B`, `B<cond>`, `CBZ`/`CBNZ`; Thumb-2 `B.W`, `B<cond>.W`,
 *    `BL` e `BLX imm` (alvo ARM, `Align(PC,4)`). Alvos de chamada (e desvios que saem da região)
 *    viram novas regiões a decodificar, em rodadas, até [Options.maxRounds].
 *
 * Só ficam alvos dentro de faixas executáveis (PT_LOAD com PF_X); alvos ARM precisam estar
 * alinhados em 4.
 *
 * ## Limites conhecidos das heurísticas
 * - Região = do início da função até a próxima fronteira conhecida (outro início, fim de
 *   símbolo com tamanho, fim do segmento) ou [Options.maxRegionBytes]. Código sem nenhuma
 *   entrada conhecida apontando para ele não é varrido.
 * - Pools literais são pulados quando referenciados por `LDR`/`LDRD`/`VLDR` (literal) **antes**
 *   na mesma região; dados não referenciados assim (tabelas de ponteiros, dados após `BX LR`)
 *   são decodificados como instruções e podem gerar alvos falsos — mas sempre dentro de faixa
 *   executável e com o modo da região. Em libs com `.symtab`, símbolos `$d` marcam dados com
 *   precisão.
 * - `TBB`/`TBH`: o tamanho da tabela vem de um `CMP Rm,#imm` até 4 instruções antes; sem ele a
 *   varredura da região para ali (evita decodificar a tabela como código).
 * - Desvios indiretos (`BX Rm`, `LDR PC`, `MOV PC`, tabelas de ponteiro, vtables) não são
 *   seguidos.
 * - Heurística de prólogo (só para entradas de exidx sem modo e alinhadas em 4): `PUSH`/`STMDB
 *   SP!`, `SUB SP`, `STR LR,[SP,#-4]!`, `MOV IP,SP`, `BX LR`, `LDR Rx,[PC]`, `MOV Rx,#imm` em
 *   ARM; `PUSH`, `PUSH.W`, `SUB SP`, `BX LR` em Thumb. Se as duas leituras casarem, fica
 *   desconhecido.
 * - Um mesmo endereço pode aparecer como ARM e como Thumb (contado em [Index.modeConflicts]);
 *   ambos são mantidos, cabe ao tradutor validar.
 */
object ElfFunctionIndex {
    const val DEFAULT_MAX_ENTRIES = 2_000_000

    data class Options(
        val includeBranchTargets: Boolean = true,
        val maxEntries: Int = DEFAULT_MAX_ENTRIES,
        val prologueHeuristic: Boolean = true,
        val maxRounds: Int = 8,
        val maxRegionBytes: Long = 4L shl 20,
        val maxDecodedBytes: Long = 1L shl 30,
    )

    class Index(
        /** Entradas com modo conhecido; bit 0 = Thumb; ordem sem sinal. */
        val entries: IntArray,
        /** Inícios de função (exidx) cujo modo não foi determinado; bit 0 sempre 0. */
        val unknownMode: IntArray,
        val capped: Boolean,
        val armCount: Int,
        val thumbCount: Int,
        val fromSymbols: Int,
        val fromInit: Int,
        val fromExidx: Int,
        val branchTargets: Int,
        val exidxResolvedByBranch: Int,
        val exidxResolvedByHeuristic: Int,
        val modeConflicts: Int,
        val regionsDecoded: Int,
        val decodedBytes: Long,
        val warnings: List<String>,
    )

    /** Entradas ordenadas (sem sinal), sem duplicatas, bit 0 = Thumb. */
    fun entries(elf: Elf32File, includeBranchTargets: Boolean = true): IntArray =
        build(elf, Options(includeBranchTargets = includeBranchTargets)).entries

    fun build(elf: Elf32File, options: Options = Options()): Index = Builder(elf, options).run()

    // ------------------------------------------------------------------ decodificadores puros

    /** Alvo de um `B`/`BL`/`BLX imm` ARM em [pc] (endereço da instrução), ou null. Bit 0 = Thumb. */
    fun decodeArmBranch(pc: Long, w: Int): Long? {
        if ((w and 0x0E000000) != 0x0A000000) return null
        val imm = ((w shl 8) shr 6).toLong()
        return if ((w ushr 28) != 0xF) {
            (pc + 8 + imm) and MASK32
        } else {
            val h = ((w ushr 24) and 1).toLong()
            ((pc + 8 + imm + (h shl 1)) and MASK32) or 1L
        }
    }

    /** Alvo de um desvio Thumb de 16 bits (`B`, `B<cond>`, `CBZ/CBNZ`), ou null. Bit 0 = 1. */
    fun decodeThumb16Branch(pc: Long, hw: Int): Long? {
        val off: Int = when {
            (hw and 0xF000) == 0xD000 -> {
                val cond = (hw ushr 8) and 0xF
                if (cond >= 0xE) return null
                (hw shl 24) shr 23
            }
            (hw and 0xF800) == 0xE000 -> (hw shl 21) shr 20
            (hw and 0xF500) == 0xB100 -> (((hw ushr 9) and 1) shl 6) or (((hw ushr 3) and 0x1F) shl 1)
            else -> return null
        }
        return ((pc + 4 + off) and MASK32) or 1L
    }

    /**
     * Alvo de um desvio Thumb-2 (`B.W`, `B<cond>.W`, `BL`, `BLX imm`), ou null. Bit 0 = 1 para
     * Thumb; `BLX` devolve alvo ARM (bit 0 = 0, alinhado em 4).
     */
    fun decodeThumb32Branch(pc: Long, hw1: Int, hw2: Int): Long? {
        if ((hw1 and 0xF800) != 0xF000 || (hw2 and 0x8000) == 0) return null
        val s = (hw1 ushr 10) and 1
        val j1 = (hw2 ushr 13) and 1
        val j2 = (hw2 ushr 11) and 1
        return when (hw2 and 0x5000) {
            0x0000 -> {
                val cond = (hw1 ushr 6) and 0xF
                if (cond >= 0xE) return null
                val imm = (s shl 20) or (j2 shl 19) or (j1 shl 18) or ((hw1 and 0x3F) shl 12) or ((hw2 and 0x7FF) shl 1)
                ((pc + 4 + ((imm shl 11) shr 11)) and MASK32) or 1L
            }
            0x1000, 0x5000 -> ((pc + 4 + t4Imm(s, j1, j2, hw1, hw2)) and MASK32) or 1L
            else -> { // 0x4000: BLX imm
                if (hw2 and 1 != 0) return null
                (((pc + 4) and 3L.inv()) + t4Imm(s, j1, j2, hw1, hw2)) and MASK32
            }
        }
    }

    private fun t4Imm(s: Int, j1: Int, j2: Int, hw1: Int, hw2: Int): Long {
        val i1 = 1 xor (j1 xor s)
        val i2 = 1 xor (j2 xor s)
        val imm = (s shl 24) or (i1 shl 23) or (i2 shl 22) or ((hw1 and 0x3FF) shl 12) or ((hw2 and 0x7FF) shl 1)
        return ((imm shl 7) shr 7).toLong()
    }

    /** True se o desvio Thumb-2 é uma chamada (`BL`/`BLX`). */
    fun isThumb32Call(hw2: Int): Boolean = (hw2 and 0x4000) != 0

    /**
     * Heurística de prólogo para um endereço alinhado em 4: devolve true (Thumb), false (ARM) ou
     * null quando nenhuma ou as duas leituras casam.
     */
    fun prologueMode(word: Int): Boolean? {
        val lo = word and 0xFFFF
        val arm = (word and 0xFFFF0000.toInt()) == 0xE92D0000.toInt() ||
            (word and 0xFFFFF000.toInt()) == 0xE24DD000.toInt() ||
            word == 0xE52DE004.toInt() || word == 0xE1A0C00D.toInt() || word == 0xE12FFF1E.toInt() ||
            (word and 0xFFFF0000.toInt()) == 0xE59F0000.toInt() ||
            (word and 0xFFF00000.toInt()) == 0xE3A00000.toInt()
        val thumb = (lo and 0xFE00) == 0xB400 || lo == 0xE92D || (lo and 0xFF80) == 0xB080 || lo == 0x4770
        return when {
            arm && !thumb -> false
            thumb && !arm -> true
            else -> null
        }
    }

    private const val MASK32 = 0xFFFFFFFFL

    // ------------------------------------------------------------------ construção

    private class Builder(val elf: Elf32File, val opt: Options) {
        val warnings = ArrayList<String>()
        val ranges = elf.codeRanges

        // símbolos de mapeamento ($a=0, $t=1, $d=2), ordenados
        var mapAddr = LongArray(0)
        var mapKind = ByteArray(0)

        // símbolos FUNC definidos, ordenados por endereço
        var fnAddr = LongArray(0)
        var fnSize = LongArray(0)
        var fnThumb = BooleanArray(0)

        val seedList = IntList()
        val seedSet = IntHashSet(1024)
        val boundaries = IntList()
        var boundaryArr = IntArray(0)
        var unknown = IntList()

        val targets = IntList(1024)
        val newCalls = IntList()
        var targetsOverflow = false
        val decoded = IntHashSet(1024)
        val data = BitSet()

        var fromSymbols = 0
        var fromInit = 0
        var fromExidx = 0
        var resolvedByBranch = 0
        var resolvedByHeuristic = 0
        var regions = 0
        var decodedBytes = 0L
        var budgetHit = false
        var tbbUnknown = 0
        var misaligned = 0
        var outsideCode = 0

        fun run(): Index {
            if (ranges.isEmpty()) warnings.add("nenhuma faixa executável; índice vazio")
            collectMapping()
            collectFunctions()
            for (p in elf.initFunctions) {
                if (addSeed(p and 1L.inv(), (p and 1L) != 0L)) fromInit++
            }
            collectExidx()

            var round = 0
            var pendingFrom = 0
            var heuristicDone = false
            while (true) {
                if (opt.includeBranchTargets && pendingFrom < seedList.size && !budgetHit && !targetsOverflow) {
                    if (round >= opt.maxRounds) {
                        warnings.add("limite de ${opt.maxRounds} rodadas de varredura atingido; ${seedList.size - pendingFrom} regiões não varridas")
                        break
                    }
                    round++
                    rebuildBoundaries()
                    val end = seedList.size
                    for (i in pendingFrom until end) {
                        val k = seedList[i]
                        if (decoded.add(k)) decodeRegion(k)
                        if (budgetHit || targetsOverflow) break
                    }
                    pendingFrom = end
                    for (i in 0 until newCalls.size) {
                        val tagged = AddrKey.addr(newCalls[i])
                        addSeed(tagged and 1L.inv(), (tagged and 1L) != 0L)
                    }
                    newCalls.clear()
                    resolveUnknownByTargets()
                    continue
                }
                if (!heuristicDone) {
                    heuristicDone = true
                    if (opt.prologueHeuristic && applyHeuristic() > 0) continue
                }
                break
            }
            if (budgetHit) warnings.add("orçamento de ${opt.maxDecodedBytes} bytes decodificados esgotado")
            if (tbbUnknown > 0) warnings.add("$tbbUnknown TBB/TBH sem CMP de limite; varredura dessas regiões interrompida")
            if (misaligned > 0) warnings.add("$misaligned entradas ARM desalinhadas descartadas")
            if (outsideCode > 0) warnings.add("$outsideCode símbolos/entradas fora de faixa executável ignorados")
            return assemble()
        }

        // ---- coleta

        fun collectMapping() {
            val list = ArrayList<Pair<Long, Byte>>()
            for (s in elf.staticSymbols) {
                if (!s.isDefined || s.name.length < 2 || s.name[0] != '$') continue
                val n = s.name
                if (n.length > 2 && n[2] != '.') continue
                val kind: Byte = when (n[1]) {
                    'a' -> 0
                    't' -> 1
                    'd' -> 2
                    else -> continue
                }
                list.add(Pair(s.value and 1L.inv(), kind))
            }
            list.sortBy { it.first }
            mapAddr = LongArray(list.size) { list[it].first }
            mapKind = ByteArray(list.size) { list[it].second }
        }

        fun collectFunctions() {
            val fns = ArrayList<Elf32File.Symbol>()
            for (s in elf.allSymbols) if (s.isDefined && s.type == Elf32File.STT_FUNC) fns.add(s)
            fns.sortBy { it.address }
            fnAddr = LongArray(fns.size) { fns[it].address }
            fnSize = LongArray(fns.size) { fns[it].size }
            fnThumb = BooleanArray(fns.size) { fns[it].isThumb }
            for (s in fns) {
                if (addSeed(s.address, s.isThumb)) fromSymbols++
                if (s.size > 0 && inCode(s.address)) boundaries.add(AddrKey.of(s.address + s.size))
            }
        }

        fun collectExidx() {
            for (e in elf.exidx) {
                val a = e.functionAddress
                if (!inCode(a)) {
                    outsideCode++
                    continue
                }
                val mode: Boolean? = when {
                    e.thumbHint -> true
                    (a and 2L) != 0L -> true
                    else -> symbolMode(a) ?: mappingMode(a)
                }
                if (mode == null) {
                    val k = AddrKey.of(a)
                    if (k !in seedSet && AddrKey.of(a or 1L) !in seedSet) {
                        unknown.add(k)
                        boundaries.add(k)
                    }
                } else if (addSeed(a, mode)) {
                    fromExidx++
                }
            }
            unknown.sortUnique()
        }

        fun symbolMode(a: Long): Boolean? {
            var lo = 0
            var hi = fnAddr.size - 1
            var idx = -1
            while (lo <= hi) {
                val m = (lo + hi) ushr 1
                if (fnAddr[m] <= a) {
                    idx = m
                    lo = m + 1
                } else hi = m - 1
            }
            var i = idx
            var guard = 0
            while (i >= 0 && guard++ < 8) {
                if (fnAddr[i] == a || (a < fnAddr[i] + fnSize[i])) return fnThumb[i]
                i--
            }
            return null
        }

        fun mappingMode(a: Long): Boolean? {
            var lo = 0
            var hi = mapAddr.size - 1
            var idx = -1
            while (lo <= hi) {
                val m = (lo + hi) ushr 1
                if (mapAddr[m] <= a) {
                    idx = m
                    lo = m + 1
                } else hi = m - 1
            }
            if (idx < 0) return null
            return when (mapKind[idx].toInt()) {
                0 -> false
                1 -> true
                else -> null
            }
        }

        fun inCode(a: Long): Boolean {
            for (r in ranges) if (a >= r.start && a < r.end) return true
            return false
        }

        fun rangeOf(a: Long): Elf32File.AddressRange? {
            for (r in ranges) if (a >= r.start && a < r.end) return r
            return null
        }

        /** Registra um início de função de modo conhecido; true se é novo. */
        fun addSeed(addr: Long, thumb: Boolean): Boolean {
            if (!inCode(addr)) {
                outsideCode++
                return false
            }
            if (!thumb && (addr and 3L) != 0L) {
                misaligned++
                return false
            }
            val k = AddrKey.of(addr or (if (thumb) 1L else 0L))
            if (!seedSet.add(k)) return false
            seedList.add(k)
            boundaries.add(AddrKey.of(addr))
            return true
        }

        fun rebuildBoundaries() {
            for (r in ranges) boundaries.add(AddrKey.of(r.end))
            boundaries.sortUnique()
            boundaryArr = boundaries.toArray()
        }

        fun nextBoundary(a: Long): Long {
            val k = AddrKey.of(a)
            var lo = 0
            var hi = boundaryArr.size - 1
            var ans = -1
            while (lo <= hi) {
                val m = (lo + hi) ushr 1
                if (boundaryArr[m] > k) {
                    ans = m
                    hi = m - 1
                } else lo = m + 1
            }
            return if (ans < 0) Elf32File.ADDR_LIMIT else AddrKey.addr(boundaryArr[ans])
        }

        // ---- resolução de modo

        fun resolveUnknownByTargets() {
            if (unknown.size == 0) return
            targets.sortUnique()
            val keep = IntList(unknown.size)
            for (i in 0 until unknown.size) {
                val a = AddrKey.addr(unknown[i])
                val arm = containsSorted(targets, AddrKey.of(a))
                val thumb = containsSorted(targets, AddrKey.of(a or 1L))
                if (arm != thumb) {
                    if (addSeed(a, thumb)) {
                        fromExidx++
                        resolvedByBranch++
                    }
                } else keep.add(unknown[i])
            }
            unknown = keep
        }

        fun applyHeuristic(): Int {
            var n = 0
            val keep = IntList(unknown.size)
            for (i in 0 until unknown.size) {
                val a = AddrKey.addr(unknown[i])
                val off = elf.vaddrToOffset(a)
                val mode = if (off >= 0 && elf.inBounds(off, 4)) prologueMode(elf.i32(off)) else null
                if (mode != null && addSeed(a, mode)) {
                    fromExidx++
                    resolvedByHeuristic++
                    n++
                } else if (mode == null) keep.add(unknown[i])
            }
            unknown = keep
            return n
        }

        fun containsSorted(list: IntList, k: Int): Boolean =
            java.util.Arrays.binarySearch(list.data, 0, list.size, k) >= 0

        // ---- varredura

        fun addTarget(tagged: Long, isCall: Boolean, regionStart: Long, regionEnd: Long) {
            if (targetsOverflow) return
            val thumb = (tagged and 1L) != 0L
            val a = tagged and 1L.inv()
            if (!inCode(a)) return
            if (!thumb && (a and 3L) != 0L) return
            val k = AddrKey.of(tagged)
            targets.add(k)
            if (isCall || a < regionStart || a >= regionEnd) newCalls.add(k)
            if (targets.size >= 2 * opt.maxEntries.coerceAtLeast(1024)) {
                targets.sortUnique()
                if (targets.size.toLong() * 2 > 3L * opt.maxEntries) {
                    targetsOverflow = true
                    warnings.add("alvos de desvio acima do teto; varredura interrompida")
                }
            }
        }

        fun decodeRegion(key: Int) {
            val tagged = AddrKey.addr(key)
            val thumb = (tagged and 1L) != 0L
            val start = tagged and 1L.inv()
            val r = rangeOf(start) ?: return
            val end = minOf(nextBoundary(start), r.end, start + opt.maxRegionBytes)
            if (end <= start) return
            if (decodedBytes + (end - start) > opt.maxDecodedBytes) {
                budgetHit = true
                return
            }
            decodedBytes += end - start
            regions++
            data.clear()
            markMappedData(start, end, thumb)
            val off = r.fileOffset + (start - r.start)
            if (thumb) decodeThumb(start, end, off) else decodeArm(start, end, off)
        }

        /** Marca como dado o que os símbolos de mapeamento dizem não ser código deste modo. */
        fun markMappedData(start: Long, end: Long, thumb: Boolean) {
            if (mapAddr.isEmpty()) return
            var i = java.util.Arrays.binarySearch(mapAddr, start)
            if (i < 0) i = -i - 2
            if (i < 0) i = 0
            val want: Byte = if (thumb) 1 else 0
            while (i < mapAddr.size && mapAddr[i] < end) {
                val s = maxOf(mapAddr[i], start)
                val e = minOf(if (i + 1 < mapAddr.size) mapAddr[i + 1] else end, end)
                if (mapKind[i] != want && e > s && mapAddr[i] <= e) markData(start, end, s, e - s)
                i++
            }
        }

        fun markData(start: Long, end: Long, at: Long, len: Long) {
            val s = maxOf(at, start)
            val e = minOf(at + len, end)
            if (e <= s) return
            data.set(((s - start) / 2).toInt(), ((e - start + 1) / 2).toInt())
        }

        fun decodeArm(start: Long, end: Long, off: Long) {
            var a = start
            while (a + 4 <= end) {
                if (data.get(((a - start) / 2).toInt())) {
                    a += 4
                    continue
                }
                val w = elf.i32(off + (a - start))
                val t = decodeArmBranch(a, w)
                if (t != null) {
                    val isCall = (w ushr 28) == 0xF || (w and 0x01000000) != 0
                    addTarget(t, isCall, start, end)
                } else if ((w ushr 28) != 0xF) {
                    val up = (w and 0x00800000) != 0
                    when {
                        (w and 0x0F7F0000) == 0x051F0000 -> { // LDR (literal)
                            val imm = (w and 0xFFF).toLong()
                            markData(start, end, if (up) a + 8 + imm else a + 8 - imm, 4)
                        }
                        (w and 0x0F7F00F0) == 0x014F00D0 -> { // LDRD (literal)
                            val imm = (((w ushr 4) and 0xF0) or (w and 0xF)).toLong()
                            markData(start, end, if (up) a + 8 + imm else a + 8 - imm, 8)
                        }
                        (w and 0x0F3F0E00) == 0x0D1F0A00 -> { // VLDR (literal)
                            val imm = ((w and 0xFF) * 4).toLong()
                            val b = (a + 8) and 3L.inv()
                            markData(start, end, if (up) b + imm else b - imm, if (w and 0x100 != 0) 8 else 4)
                        }
                    }
                }
                a += 4
            }
        }

        fun decodeThumb(start: Long, end: Long, off: Long) {
            var a = start
            var cmpRn = -1
            var cmpImm = -1
            var cmpAge = 99
            while (a + 2 <= end) {
                if (data.get(((a - start) / 2).toInt())) {
                    a += 2
                    continue
                }
                val hw1 = elf.u16(off + (a - start))
                if (hw1 < 0) return
                cmpAge++
                if ((hw1 ushr 11) >= 0x1D) {
                    if (a + 4 > end) return
                    val hw2 = elf.u16(off + (a - start) + 2)
                    if (hw2 < 0) return
                    val t = decodeThumb32Branch(a, hw1, hw2)
                    if (t != null) {
                        addTarget(t, isThumb32Call(hw2), start, end)
                    } else {
                        val base = (a + 4) and 3L.inv()
                        val up = (hw1 and 0x80) != 0
                        when {
                            (hw1 and 0xFF7F) == 0xF85F -> { // LDR.W (literal)
                                val imm = (hw2 and 0xFFF).toLong()
                                markData(start, end, if (up) base + imm else base - imm, 4)
                            }
                            (hw1 and 0xFF5F) == 0xE95F -> { // LDRD (literal)
                                val imm = ((hw2 and 0xFF) * 4).toLong()
                                markData(start, end, if (up) base + imm else base - imm, 8)
                            }
                            (hw1 and 0xFF3F) == 0xED1F && (hw2 and 0x0E00) == 0x0A00 -> { // VLDR (literal)
                                val imm = ((hw2 and 0xFF) * 4).toLong()
                                markData(start, end, if (up) base + imm else base - imm, if (hw2 and 0x100 != 0) 8 else 4)
                            }
                            hw1 == 0xE8DF && (hw2 and 0xFFE0) == 0xF000 -> { // TBB/TBH [PC, Rm]
                                val rm = hw2 and 0xF
                                val half = (hw2 and 0x10) != 0
                                val table = a + 4
                                if (cmpAge <= 4 && cmpRn == rm && cmpImm >= 0) {
                                    val n = cmpImm + 1
                                    val tOff = off + (table - start)
                                    for (i in 0 until n) {
                                        val e = if (half) elf.u16(tOff + 2L * i) else elf.u8(tOff + i.toLong())
                                        if (e < 0) break
                                        addTarget((table + 2L * e) or 1L, false, start, end)
                                    }
                                    val bytes = n.toLong() * (if (half) 2 else 1)
                                    markData(start, end, table, (bytes + 1) and 1L.inv())
                                } else {
                                    tbbUnknown++
                                    return
                                }
                            }
                            (hw1 and 0xFBF0) == 0xF1B0 && (hw2 and 0x8F00) == 0x0F00 -> { // CMP.W Rn,#imm
                                if ((hw1 and 0x400) == 0 && (hw2 and 0x7000) == 0) {
                                    cmpRn = hw1 and 0xF
                                    cmpImm = hw2 and 0xFF
                                    cmpAge = 0
                                }
                            }
                        }
                    }
                    a += 4
                } else {
                    val t = decodeThumb16Branch(a, hw1)
                    if (t != null) {
                        addTarget(t, false, start, end)
                    } else if ((hw1 and 0xF800) == 0x4800) { // LDR (literal) T1
                        markData(start, end, ((a + 4) and 3L.inv()) + (hw1 and 0xFF) * 4L, 4)
                    } else if ((hw1 and 0xF800) == 0x2800) { // CMP Rn,#imm8
                        cmpRn = (hw1 ushr 8) and 7
                        cmpImm = hw1 and 0xFF
                        cmpAge = 0
                    }
                    a += 2
                }
            }
        }

        // ---- montagem

        fun assemble(): Index {
            val seeds = seedList.toArray()
            java.util.Arrays.sort(seeds)
            targets.sortUnique()
            val tArr = targets.toArray()
            var capped = targetsOverflow
            val max = opt.maxEntries.coerceAtLeast(0)
            val out: IntArray
            if (seeds.size >= max) {
                capped = capped || seeds.size > max ||
                    tArr.any { java.util.Arrays.binarySearch(seeds, it) < 0 }
                out = seeds.copyOf(max)
            } else {
                // une sementes (prioritárias) com alvos, em ordem, até o teto
                val merged = IntList(seeds.size + minOf(tArr.size, max))
                var i = 0
                var j = 0
                var extra = 0
                val room = max - seeds.size
                while (i < seeds.size || j < tArr.size) {
                    if (j >= tArr.size || (i < seeds.size && seeds[i] <= tArr[j])) {
                        if (j < tArr.size && seeds[i] == tArr[j]) j++
                        merged.add(seeds[i++])
                    } else {
                        if (extra < room) {
                            merged.add(tArr[j])
                            extra++
                        } else capped = true
                        j++
                    }
                }
                out = merged.toArray()
            }
            var arm = 0
            var thumb = 0
            var conflicts = 0
            for (idx in out.indices) {
                val a = AddrKey.addr(out[idx])
                if ((a and 1L) != 0L) thumb++ else arm++
                if ((a and 1L) == 0L && idx + 1 < out.size && AddrKey.addr(out[idx + 1]) == (a or 1L)) conflicts++
            }
            val entries = IntArray(out.size) { AddrKey.addr(out[it]).toInt() }
            unknown.sortUnique()
            val unk = IntArray(unknown.size) { AddrKey.addr(unknown[it]).toInt() }
            if (capped) warnings.add("índice limitado a $max entradas")
            return Index(
                entries = entries, unknownMode = unk, capped = capped, armCount = arm, thumbCount = thumb,
                fromSymbols = fromSymbols, fromInit = fromInit, fromExidx = fromExidx, branchTargets = tArr.size,
                exidxResolvedByBranch = resolvedByBranch, exidxResolvedByHeuristic = resolvedByHeuristic,
                modeConflicts = conflicts, regionsDecoded = regions, decodedBytes = decodedBytes, warnings = warnings,
            )
        }
    }
}
