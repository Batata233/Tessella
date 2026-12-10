package dev.tessella.engine

import android.content.Context
import dev.armbat.ArmbatLog
import dev.armbat.GuestStorage
import dev.tessella.mods.ModManager
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Preparação de uma sessão de jogo do lado Tessella. Roda na thread de preparo do
 * launcher, antes de o linker guest mapear as bibliotecas do jogo:
 *
 * 1. escolhe o modo de execução (global ou do jogo) e configura o motor nativo;
 * 2. nos modos estático/híbrido, identifica cada biblioteca 32-bit por hash (chave do
 *    cache persistente) e, no modo estático, roda o Game Inspector para obter as
 *    entradas de código e gravar o tessella_map.json;
 * 3. monta o overlay de arquivos e os patches binários dos mods ligados.
 */
object TessellaSession {
    private const val TAG = "Tessella"

    /** Resultado da análise estática de uma biblioteca: entradas (vaddr | Thumb). */
    fun interface StaticAnalyzer {
        fun analyze(context: Context, apk: File, packageName: String, mode: ExecutionMode, cacheDir: File): Map<String, IntArray>
    }

    /** Preenchido pelo Game Inspector; nulo = sem análise estática (só perfil quente). */
    @Volatile
    var analyzer: StaticAnalyzer? = null

    @Volatile
    var lastMode: ExecutionMode = ExecutionMode.DYNAMIC_JIT
        private set

    fun cacheDir(packageName: String): File = File(GuestStorage.root(), "cache/$packageName")

    fun prepare(context: Context, apkPath: String, packageName: String) {
        val started = System.nanoTime()
        val mode = EngineSettings.modeFor(context, packageName)
        lastMode = mode
        val cache = cacheDir(packageName).apply { mkdirs() }
        TessellaNative.configure(mode.id, cache.absolutePath)
        ArmbatLog.i(TAG, "sessão: $packageName modo=${mode.key}")

        if (mode != ExecutionMode.DYNAMIC_JIT) {
            val apk = File(apkPath)
            val keys = libraryKeys(apk)
            val entries = if (mode == ExecutionMode.STATIC_RECOMP_FULL) {
                runCatching { analyzer?.analyze(context, apk, packageName, mode, cache) }
                    .onFailure { ArmbatLog.e(TAG, "inspector falhou", it) }
                    .getOrNull().orEmpty()
            } else {
                emptyMap()
            }
            for ((file, key) in keys) {
                TessellaNative.setStaticEntries(file, key, entries[file] ?: IntArray(0))
            }
        }

        val overlay = ModManager.fileOverlay(context, packageName)
        TessellaNative.setFileOverlay(overlay.keys.toTypedArray(), overlay.values.toTypedArray())
        val (patches, problems) = ModManager.patches(context, packageName)
        problems.forEach { ArmbatLog.w(TAG, "mods: $it") }
        TessellaNative.setPatches(
            patches.map { it.mod }.toTypedArray(),
            patches.map { it.library }.toTypedArray(),
            patches.map { it.fileOffset }.toBooleanArray(),
            patches.map { it.address.toInt() }.toIntArray(),
            patches.map { it.find }.toTypedArray(),
            patches.map { it.replace }.toTypedArray(),
        )
        ArmbatLog.i(
            TAG,
            "sessão pronta em ${(System.nanoTime() - started) / 1_000_000} ms " +
                "(overlay=${overlay.size} patches=${patches.size})",
        )
    }

    /** Grava perfil quente, estatísticas do motor e relatório de mods no cache do jogo. */
    fun flush(packageName: String?) {
        runCatching {
            TessellaNative.flush()
            if (!packageName.isNullOrEmpty()) {
                File(cacheDir(packageName), "mods_report.json").writeText(TessellaNative.modsReportJson())
            }
        }.onFailure { ArmbatLog.w(TAG, "flush falhou: $it") }
    }

    /** Nome do arquivo -> "nome-sha256[0..16]" para cada .so 32-bit que o container vai usar. */
    fun libraryKeys(apk: File): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        runCatching {
            ZipFile(apk).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                val abi = listOf("lib/armeabi-v7a/", "lib/armeabi/").firstOrNull { prefix ->
                    names.any { it.startsWith(prefix) && it.endsWith(".so") }
                } ?: return@use
                for (name in names.filter { it.startsWith(abi) && it.endsWith(".so") && it.count { c -> c == '/' } == 2 }) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    zip.getInputStream(zip.getEntry(name)).use { input ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                        }
                    }
                    val hex = digest.digest().joinToString("") { "%02x".format(it) }
                    val file = name.substringAfterLast('/')
                    out[file] = "$file-${hex.take(16)}"
                }
            }
        }.onFailure { ArmbatLog.w(TAG, "hash das bibliotecas falhou: $it") }
        return out
    }
}
