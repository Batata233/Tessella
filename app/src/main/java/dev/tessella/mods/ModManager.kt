package dev.tessella.mods

import android.content.Context
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import dev.tessella.runtime.TessellaLog
import dev.tessella.runtime.GuestStorage
import java.io.File

/**
 * Gerenciador de mods por jogo.
 *
 * Layout em /sdcard/Tessella/mods/<pacote>/<pasta-do-mod>/:
 *
 *     mod.json           metadados, patches binários (vaddr/fileOffset), lista de IPS
 *     assets/...         sobrepõe assets do APK (AssetManager Java e AAssetManager nativo)
 *     files/obb/...      sobrepõe /sdcard/Tessella/android/obb/<pacote>/...
 *     files/data/...     sobrepõe /sdcard/Tessella/android/data/<pacote>/...
 *     patches/<nome>.ips patches IPS (offsets de arquivo da biblioteca indicada)
 *
 * Ordem de carga: o primeiro da lista tem a menor prioridade; o último vence
 * quando dois mods trocam o mesmo arquivo. Nada do APK original é alterado.
 */
object ModManager {
    private const val PREFS = "tessella_mods"
    private const val TAG = "Tessella"

    data class Entry(val folder: File, val info: ModInfo, val enabled: Boolean)

    fun modsRoot(packageName: String): File = File(GuestStorage.root(), "mods/$packageName")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Mods instalados, na ordem de carga, com o estado liga/desliga. */
    fun list(context: Context, packageName: String): List<Entry> {
        val root = modsRoot(packageName)
        val folders = root.listFiles { file -> file.isDirectory && File(file, "mod.json").isFile }
            ?.sortedBy { it.name }.orEmpty()
        val infos = folders.associateWith { folder ->
            val text = runCatching { File(folder, "mod.json").readText() }.getOrDefault("")
            ModParser.parse(folder.name, text)
        }
        val stored = prefs(context).getString("order.$packageName", "").orEmpty()
            .split('\n').filter { it.isNotBlank() }
        val disabled = prefs(context).getStringSet("disabled.$packageName", emptySet()).orEmpty()
        val byName = folders.associateBy { it.name }
        val ordered = stored.mapNotNull { byName[it] } + folders.filter { it.name !in stored }
        return ordered.map { Entry(it, infos.getValue(it), it.name !in disabled) }
    }

    fun setEnabled(context: Context, packageName: String, folderName: String, enabled: Boolean) {
        val key = "disabled.$packageName"
        val current = prefs(context).getStringSet(key, emptySet()).orEmpty().toMutableSet()
        if (enabled) current.remove(folderName) else current.add(folderName)
        prefs(context).edit().putStringSet(key, current).commit()
    }

    fun setOrder(context: Context, packageName: String, folderNames: List<String>) {
        prefs(context).edit().putString("order.$packageName", folderNames.joinToString("\n")).commit()
    }

    fun move(context: Context, packageName: String, folderName: String, delta: Int) {
        val names = list(context, packageName).map { it.folder.name }.toMutableList()
        val index = names.indexOf(folderName)
        if (index < 0) return
        val target = (index + delta).coerceIn(0, names.size - 1)
        names.removeAt(index)
        names.add(target, folderName)
        setOrder(context, packageName, names)
    }

    /**
     * Plugins nativos ARM64 dos mods ligados (`plugins/<nome>.so`), na ordem de carga.
     * O armazenamento compartilhado é montado sem permissão de execução, então cada
     * plugin é copiado para a área privada do app antes do dlopen.
     */
    fun plugins(context: Context, packageName: String): List<File> {
        val target = File(context.codeCacheDir, "tessella_plugins/$packageName").apply {
            deleteRecursively()
            mkdirs()
        }
        val out = mutableListOf<File>()
        for (entry in list(context, packageName).filter { it.enabled }) {
            val files = File(entry.folder, "plugins").listFiles { file -> file.isFile && file.name.endsWith(".so") }
                ?.sortedBy { it.name }.orEmpty()
            for (file in files) {
                runCatching {
                    val copy = File(target, "${entry.info.id}__${file.name}")
                    file.copyTo(copy, overwrite = true)
                    copy.setReadOnly()
                    out += copy
                }.onFailure { TessellaLog.w(TAG, "mods: plugin ${file.name} de ${entry.info.id} não copiado: $it") }
            }
        }
        return out
    }

    /** Tabela de overlay de arquivos (caminho original -> arquivo do mod), último mod vence. */
    fun fileOverlay(context: Context, packageName: String): Map<String, String> {
        val mapping = LinkedHashMap<String, String>()
        val targets = listOf(
            "files/obb" to GuestStorage.obbDir(packageName),
            "files/data" to GuestStorage.dataDir(packageName),
        )
        for (entry in list(context, packageName).filter { it.enabled }) {
            for ((relative, destination) in targets) {
                val source = File(entry.folder, relative)
                if (!source.isDirectory) continue
                source.walkTopDown().filter { it.isFile }.take(20_000).forEach { file ->
                    val inner = file.relativeTo(source).path
                    mapping[File(destination, inner).absolutePath] = file.absolutePath
                }
            }
        }
        return mapping
    }

    /** Patches binários de todos os mods ligados (JSON + IPS), na ordem de carga. */
    fun patches(context: Context, packageName: String): Pair<List<BinaryPatch>, List<String>> {
        val out = mutableListOf<BinaryPatch>()
        val problems = mutableListOf<String>()
        for (entry in list(context, packageName).filter { it.enabled }) {
            out += entry.info.patches
            problems += entry.info.errors.map { "${entry.info.id}: $it" }
            for ((library, path) in entry.info.ipsFiles) {
                val file = File(entry.folder, path)
                runCatching { IpsParser.parse(file.readBytes()) }
                    .onSuccess { records ->
                        records.forEach { out += BinaryPatch(entry.info.id, library, true, it.offset, null, it.data) }
                    }
                    .onFailure { problems += "${entry.info.id}: ${file.name}: ${it.message}" }
            }
        }
        return out to problems
    }

    /**
     * Sobrepõe os assets dos mods ligados ao AssetManager do jogo. Loaders adicionados
     * depois têm precedência sobre o APK, e o AAssetManager nativo enxerga o mesmo
     * conjunto (é o mesmo AssetManager por baixo).
     */
    fun attachAssets(context: Context, resources: Resources, packageName: String): Int {
        var attached = 0
        for (entry in list(context, packageName).filter { it.enabled }) {
            if (!File(entry.folder, "assets").isDirectory) continue
            runCatching {
                val loader = ResourcesLoader()
                loader.addProvider(ResourcesProvider.loadFromDirectory(entry.folder.absolutePath, null))
                resources.addLoaders(loader)
                attached++
            }.onFailure { TessellaLog.w(TAG, "mods: assets de ${entry.info.id} não anexados: $it") }
        }
        if (attached > 0) {
            TessellaLog.i(TAG, "mods: $attached overlay(s) de assets anexado(s)")
            verifyOverlay(context, resources, packageName)
        }
        return attached
    }

    /**
     * Confere a camada lendo de volta, pelo AssetManager do jogo, um arquivo do último
     * mod ligado (o que tem precedência) e comparando com o arquivo do mod.
     */
    private fun readUpTo(input: java.io.InputStream, limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var total = 0
        while (total < limit) {
            val count = input.read(buffer, total, limit - total)
            if (count < 0) break
            total += count
        }
        return buffer.copyOf(total)
    }

    private fun verifyOverlay(context: Context, resources: Resources, packageName: String) {
        val last = list(context, packageName).lastOrNull { it.enabled && File(it.folder, "assets").isDirectory } ?: return
        val root = File(last.folder, "assets")
        val sample = root.walkTopDown().firstOrNull { it.isFile } ?: return
        val relative = sample.relativeTo(root).invariantSeparatorsPath
        val expected = sample.inputStream().use { readUpTo(it, 256) }
        val seen = runCatching { resources.assets.open(relative).use { readUpTo(it, 256) } }
        val ok = seen.getOrNull()?.contentEquals(expected) == true
        TessellaLog.i(
            TAG,
            "mods: verificação do overlay ${last.info.id}:$relative -> " +
                if (ok) "OK (AssetManager do jogo devolve o arquivo do mod)" else "FALHOU (${seen.exceptionOrNull() ?: "conteúdo do APK"})",
        )
    }
}
