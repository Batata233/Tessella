package dev.tessella.runtime

import java.io.File
import java.util.concurrent.Executors

/**
 * Cheats de memória para jogos offline de um jogador: busca um valor que o
 * jogo mostra (dinheiro, vida, munição), refina até sobrarem poucos endereços
 * e então edita ou congela. A memória é a do jogo rodando neste processo; nada
 * é enviado a lugar nenhum.
 *
 * Os cheats guardados ficam em `Tessella/cheats/<pacote>.txt`, um por linha:
 *
 *     nome|lugar|largura|valor|congelado
 *
 * `lugar` é "lib.so+0xoffset" para dados estáticos de uma biblioteca do jogo,
 * que valem de uma abertura para a outra, ou um endereço absoluto "0x...",
 * que só vale na mesma sessão. Os congelados são reaplicados sozinhos quando a
 * biblioteca deles carrega.
 */
object GuestCheats {
    /** Largura do valor procurado. */
    enum class Width(val code: Int) { BYTE(1), SHORT(2), INT(4), FLOAT(8) }

    enum class Compare(val code: Int) { EQUAL(0), CHANGED(1), UNCHANGED(2), INCREASED(3), DECREASED(4), UNKNOWN(5) }

    data class Hit(val address: Long, val value: Long, val place: String)

    data class Saved(val name: String, val place: String, val width: Width, val value: Long, val frozen: Boolean) {
        fun line() = listOf(name.replace('|', '/'), place, width.code, value, if (frozen) 1 else 0).joinToString("|")

        companion object {
            fun parse(line: String): Saved? {
                val p = line.split('|')
                if (p.size < 5 || line.startsWith("#")) return null
                val width = Width.entries.firstOrNull { it.code == p[2].trim().toIntOrNull() } ?: return null
                val value = p[3].trim().toLongOrNull() ?: return null
                return Saved(p[0].trim(), p[1].trim(), width, value, p[4].trim() == "1")
            }
        }
    }

    /** Uma thread só: busca e refino varrem a memória e não podem cruzar. */
    val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "tessella-cheats").apply { isDaemon = true } }

    fun search(width: Width, compare: Compare, value: Long): Long = nativeSearch(width.code, compare.code, value)
    fun refine(compare: Compare, value: Long): Long = nativeRefine(compare.code, value)
    fun reset() = nativeReset()

    fun hits(max: Int): List<Hit> {
        val flat = nativeCandidates(max)
        return (flat.indices step 2).map { Hit(flat[it], flat[it + 1], nativeDescribe(flat[it])) }
    }

    fun write(address: Long, width: Width, value: Long): Boolean = nativeWrite(address, width.code, value)
    fun freeze(address: Long, width: Width, value: Long, on: Boolean) = nativeFreeze(address, width.code, value, on)
    fun unfreezeAll() = nativeUnfreezeAll()

    fun readAddresses(addresses: List<Long>, width: Width): List<Hit> {
        if (addresses.isEmpty()) return emptyList()
        val flat = nativeReadAddresses(addresses.toLongArray(), width.code)
        return (flat.indices step 2).map { Hit(flat[it], flat[it + 1], nativeDescribe(flat[it])) }
    }

    /** Endereço atual de um lugar guardado, ou null se a biblioteca ainda não carregou. */
    fun resolve(place: String): Long? = nativeResolve(place).takeIf { it >= 0 }

    fun file(packageName: String) = File(File(GuestStorage.root(), "cheats"), "$packageName.txt")

    fun load(packageName: String): List<Saved> =
        runCatching { file(packageName).readLines().mapNotNull(Saved::parse) }.getOrDefault(emptyList())

    fun store(packageName: String, list: List<Saved>) {
        runCatching {
            val f = file(packageName)
            f.parentFile?.mkdirs()
            f.writeText(
                "# Tessella cheats: nome|lugar|largura(1,2,4,8=float)|valor|congelado(0/1)\n" +
                    list.joinToString("\n") { it.line() } + "\n",
            )
        }
    }

    /**
     * Aplica os cheats congelados guardados para o jogo assim que cada um
     * resolve (a biblioteca dele carregou): tenta por dois minutos.
     */
    fun applySaved(packageName: String) {
        val pending = load(packageName).filter { it.frozen }.toMutableList()
        if (pending.isEmpty()) return
        worker.execute {
            val deadline = System.currentTimeMillis() + 120_000
            while (pending.isNotEmpty() && System.currentTimeMillis() < deadline) {
                val it = pending.iterator()
                while (it.hasNext()) {
                    val cheat = it.next()
                    val address = resolve(cheat.place) ?: continue
                    freeze(address, cheat.width, cheat.value, true)
                    TessellaLog.i("Tessella", "cheat aplicado: ${cheat.name} ${cheat.place}=${cheat.value}")
                    it.remove()
                }
                if (pending.isNotEmpty()) Thread.sleep(2000)
            }
        }
    }

    @JvmStatic private external fun nativeSearch(width: Int, compare: Int, value: Long): Long
    @JvmStatic private external fun nativeRefine(compare: Int, value: Long): Long
    @JvmStatic private external fun nativeReset()
    @JvmStatic private external fun nativeCandidates(max: Int): LongArray
    @JvmStatic private external fun nativeWrite(address: Long, width: Int, value: Long): Boolean
    @JvmStatic private external fun nativeFreeze(address: Long, width: Int, value: Long, on: Boolean)
    @JvmStatic private external fun nativeUnfreezeAll()
    @JvmStatic private external fun nativeReadAddresses(addresses: LongArray, width: Int): LongArray
    @JvmStatic private external fun nativeDescribe(address: Long): String
    @JvmStatic private external fun nativeResolve(place: String): Long
}
