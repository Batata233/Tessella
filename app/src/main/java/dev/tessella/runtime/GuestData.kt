package dev.tessella.runtime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Expansion files and cache archives brought in through the system picker.
 *
 * A current platform leaves an application no way to read the shared storage
 * except through the picker, and the one folder a game looks its own files up
 * in -- `Android/obb` -- is not even listed there: the tree the guest writes
 * into is this application's, and no file manager can open it. So the two files
 * users actually have on hand, an `.obb` from a download and a `.zip` packed
 * from a game's cache, are taken in here and placed by the container itself.
 *
 * Nothing in this file knows about a particular game: an expansion file says
 * whose it is in its name, and an archive lands where its own paths say.
 */
object GuestData {

    /** What an expansion file name claims about its owner. */
    data class Expansion(val kind: String, val version: String, val packageName: String)

    /** What an extraction wrote, for the report the launcher shows. */
    data class Extract(val files: Int, val bytes: Long, val skipped: Int)

    /**
     * The folder a cache archive is unpacked into.
     *
     * A game's cache is shipped in one of four layouts, and the archive itself
     * only says which by where its paths start: a dump of `Android/obb` keeps
     * that prefix, a dump of the game's `files` does not. ROOT is the first
     * case and needs no package at all -- the prefix already names it.
     */
    enum class Target { ROOT, INTERNAL, EXTERNAL, DATA }

    /**
     * `main.<version>.<package>.obb` and `patch.<version>.<package>.obb`, the
     * only two names an expansion file can have.
     */
    private val EXPANSION_NAME = Regex(
        "^(main|patch)\\.(\\d+)\\.([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)\\.obb$",
        RegexOption.IGNORE_CASE,
    )

    /** Default free-space safety margin before copying or extracting game data. */
    const val DEFAULT_FREE_MARGIN = 64L * 1024 * 1024

    /** An archive that decompresses to more than this is not game data. */
    private const val MAX_BYTES = 8L * 1024 * 1024 * 1024

    /** Same reasoning: no game ships this many files. */
    private const val MAX_ENTRIES = 200_000

    /**
     * Validates available disk space against [requiredBytes] plus [marginBytes]
     * before staging or extracting an `.obb` or `.zip`.
     */
    fun hasEnoughFreeSpace(
        availableBytes: Long,
        requiredBytes: Long,
        marginBytes: Long = DEFAULT_FREE_MARGIN,
    ): Boolean {
        if (requiredBytes <= 0L) return true
        if (availableBytes <= 0L) return false
        val safeMargin = marginBytes.coerceAtLeast(0L)
        if (requiredBytes > Long.MAX_VALUE - safeMargin) return false
        return availableBytes >= requiredBytes + safeMargin
    }

    /**
     * Resolves an `.obb` file name into the canonical `main.<versionCode>.<pkg>.obb`
     * or `patch.<versionCode>.<pkg>.obb` target expected by the guest APK.
     *
     * When [targetPackage] and a positive [targetVersionCode] are known (e.g.
     * importing from a game's page), loose `.obb` files (such as `main.obb`,
     * `patch.obb`, or an expansion with an older version code) are automatically
     * normalized to the installed APK's package and `versionCode`.
     */
    fun resolveObbTarget(
        fileName: String,
        targetPackage: String? = null,
        targetVersionCode: Long? = null,
    ): Expansion? {
        val trimmed = fileName.trim()
        if (!trimmed.endsWith(".obb", ignoreCase = true)) {
            return null
        }
        val parsed = expansion(trimmed)
        if (parsed != null) {
            val useTargetVersion = targetVersionCode != null && targetVersionCode > 0L &&
                (targetPackage == null || targetPackage == parsed.packageName)
            val pkg = if (targetPackage != null && parsed.packageName != targetPackage) {
                targetPackage
            } else {
                parsed.packageName
            }
            val version = if (useTargetVersion || (targetPackage != null && targetVersionCode != null && targetVersionCode > 0L)) {
                targetVersionCode.toString()
            } else {
                parsed.version
            }
            return Expansion(kind = parsed.kind, version = version, packageName = pkg)
        }
        if (targetPackage.isNullOrBlank() || targetVersionCode == null || targetVersionCode <= 0L) {
            return null
        }
        val lower = trimmed.lowercase()
        val kind = if (lower.startsWith("patch")) "patch" else "main"
        return Expansion(
            kind = kind,
            version = targetVersionCode.toString(),
            packageName = targetPackage,
        )
    }

    /** Canonical OBB file name (`main.<version>.<package>.obb` or `patch.<version>.<package>.obb`). */
    fun Expansion.canonicalFileName(): String = "$kind.$version.$packageName.obb"

    /** Lists installed `.obb` files for [packageName], sorted by name. */
    fun listInstalledObbs(packageName: String): List<File> =
        GuestStorage.obbDir(packageName)
            .listFiles { f -> f.isFile && f.name.endsWith(".obb", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()

    /** A name the archive creator left behind, not something a game reads. */
    private fun isJunk(path: String): Boolean =
        path.startsWith("__MACOSX/") || path.endsWith("/.DS_Store") || path.endsWith("/Thumbs.db")

    /** The expansion file a name describes, or null when it describes none. */
    fun expansion(name: String): Expansion? {
        val match = EXPANSION_NAME.matchEntire(name.trim()) ?: return null
        return Expansion(
            kind = match.groupValues[1].lowercase(),
            version = match.groupValues[2],
            packageName = match.groupValues[3],
        )
    }

    /**
     * Where a zip entry may be written, relative to the extraction root, or null
     * when it must be skipped.
     *
     * An archive is an untrusted file: it can name `../../files/x` or an
     * absolute path, and a writer that joins names as they come is the classic
     * zip slip. Only plain relative names with no empty, `.` or `..` segment
     * survive. The caller still compares the canonical result with the root,
     * because a name is not the only thing that can be wrong with an archive.
     */
    fun safePath(name: String): String? {
        if (name.isEmpty() || name.startsWith("/") || name.contains('\\') || name.contains('\u0000')) {
            return null
        }
        val parts = name.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            return null
        }
        // A drive letter or a scheme-looking first segment is not a relative
        // path either, and a game never ships one.
        if (parts.first().contains(':')) {
            return null
        }
        return parts.joinToString("/")
    }

    /**
     * Where an entry of a shared-storage archive belongs inside the container's
     * tree, or [relative] itself when it names nothing the tree stands for.
     *
     * An archive is packed one level above the dump it holds: the files sit in
     * `Minecraft/Android/obb/<package>/...`, not at the root of the zip. The
     * guest only asks for `Android/obb/<package>` and `Android/data/<package>`,
     * so the wrapping folder is dropped and the prefix is spelled the way
     * [GuestStorage] creates it: the device's filesystem is case sensitive, and
     * `Android` is a different directory than `android`.
     *
     * An archive that carries the expansion files alone, with no `Android/obb`
     * around them, still names its owner -- `main.<n>.<package>.obb` is the only
     * name a game reads -- so they land in the package's obb folder.
     */
    fun shared(relative: String): String {
        val parts = relative.split('/')
        for (index in 0 until parts.size - 1) {
            if (parts[index].equals("android", ignoreCase = true)) {
                val kind = parts[index + 1].lowercase()
                if (kind == "obb" || kind == "data") {
                    val rest = parts.drop(index + 2)
                    // A dump of the obb folder itself has no package directory around
                    // the file; the file name still names its owner.
                    if (kind == "obb" && rest.size == 1) {
                        val file = expansion(rest[0])
                        if (file != null) {
                            return "android/obb/${file.packageName}/${rest[0]}"
                        }
                    }
                    return (listOf("android", kind) + rest).joinToString("/")
                }
            }
            if (parts[index].equals("gameloft", ignoreCase = true) &&
                parts[index + 1].equals("games", ignoreCase = true)
            ) {
                val rest = parts.drop(index + 2)
                if (rest.isNotEmpty()) {
                    return (listOf("gameloft", "games") + rest).joinToString("/")
                }
            }
            if (isPackageSegment(parts[index]) &&
                (parts[index + 1].equals("files", ignoreCase = true) ||
                    parts[index + 1].equals("cache", ignoreCase = true))
            ) {
                val sub = parts[index + 1].lowercase()
                val rest = parts.drop(index + 2)
                return (listOf("android", "data", parts[index], sub) + rest).joinToString("/")
            }
        }
        for (index in parts.indices) {
            if (GAMELOFT_FOLDER.matches(parts[index]) && index < parts.lastIndex) {
                val rest = parts.drop(index + 1)
                return (listOf("gameloft", "games", parts[index]) + rest).joinToString("/")
            }
        }
        val expansion = expansion(parts.last()) ?: return relative
        return "android/obb/${expansion.packageName}/${parts.last()}"
    }

    private val PACKAGE_SEGMENT = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+){2,}$")
    private val GAMELOFT_FOLDER = Regex("^Gloft[A-Za-z0-9]{4}$")

    private fun isPackageSegment(segment: String): Boolean = PACKAGE_SEGMENT.matches(segment)

    /**
     * True when [relative] already maps cleanly into the container's shared tree
     * (`android/obb/...`, `android/data/...`, or legacy `gameloft/games/...`).
     */
    fun hasSharedLayout(relative: String): Boolean {
        val mapped = shared(relative)
        return mapped.startsWith("android/obb/") ||
            mapped.startsWith("android/data/") ||
            mapped.startsWith("gameloft/games/")
    }

    /** The name the picker's provider reports for a document. */
    fun displayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            return uri.lastPathSegment
        }
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    /** The size the provider reports, or -1 when it does not report one. */
    fun size(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it).length() } ?: -1
        }
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1
                } ?: -1
        }.getOrDefault(-1)
    }

    /**
     * Copies [input] to [target] through a sibling `.part` file.
     *
     * A game reads its expansion file by opening it, and a half-written one is
     * worse than a missing one: the game either fails on a truncated archive or
     * caches the failure. The temporary name keeps the target invisible until it
     * is whole, and a cancellation leaves nothing behind.
     */
    fun copy(
        input: InputStream,
        target: File,
        expected: Long,
        cancelled: () -> Boolean = { false },
        progress: (Int) -> Unit = {},
    ): Boolean {
        val part = File(target.parentFile, target.name + ".part")
        part.delete()
        var written = 0L
        try {
            input.use { source ->
                part.outputStream().buffered(1 shl 16).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) {
                            part.delete()
                            return false
                        }
                        val read = source.read(buffer)
                        if (read < 0) {
                            break
                        }
                        output.write(buffer, 0, read)
                        written += read
                        if (expected > 0) {
                            progress(((written * 100) / expected).toInt().coerceIn(0, 99))
                        }
                    }
                }
            }
            target.delete()
            if (!part.renameTo(target)) {
                part.delete()
                return false
            }
            progress(100)
            return true
        } catch (error: IOException) {
            part.delete()
            return false
        }
    }

    /**
     * Atomically streams every regular file of [input] under [root].
     *
     * All entries are first extracted into an isolated staging directory under
     * [root] with strict zip-slip protection (`safePath` + `canonicalPath`
     * containment on both staging and destination roots). Only after the entire
     * archive finishes cleanly are staged files committed into [root]; any
     * cancellation or I/O failure rolls back every modified path and removes
     * the staging directory so zero partial files or `.part` leftovers remain.
     */
    fun extract(
        input: InputStream,
        root: File,
        expected: Long,
        cancelled: () -> Boolean = { false },
        place: (String) -> String = { it },
        progress: (Int) -> Unit = {},
    ): Extract {
        root.mkdirs()
        val source = Counting(input)
        val rootCanonical = root.canonicalFile
        val rootPath = rootCanonical.path + File.separator
        val stageRoot = File(rootCanonical, ".tessella-stage-${System.nanoTime()}")
        stageRoot.mkdirs()
        val stagePath = stageRoot.canonicalPath + File.separator

        var files = 0
        var written = 0L
        var skipped = 0
        val stagedEntries = ArrayList<Pair<File, File>>()
        val buffer = ByteArray(1 shl 16)

        try {
            ZipInputStream(source.buffered(1 shl 16)).use { entries ->
                while (true) {
                    if (cancelled()) {
                        return Extract(0, 0L, skipped)
                    }
                    val entry = entries.nextEntry ?: break
                    val relative = safePath(entry.name)?.let(place)
                    if (entry.isDirectory || relative == null || isJunk(relative)) {
                        skipped++
                        continue
                    }
                    val destTarget = File(rootCanonical, relative)
                    val stageTarget = File(stageRoot, relative)
                    if (!destTarget.canonicalPath.startsWith(rootPath) ||
                        !stageTarget.canonicalPath.startsWith(stagePath)
                    ) {
                        skipped++
                        continue
                    }
                    if (files >= MAX_ENTRIES) {
                        throw IOException("archive has too many entries")
                    }
                    stageTarget.parentFile?.mkdirs()
                    stageTarget.outputStream().buffered(1 shl 16).use { output ->
                        while (true) {
                            if (cancelled()) {
                                return Extract(0, 0L, skipped)
                            }
                            val read = entries.read(buffer)
                            if (read < 0) {
                                break
                            }
                            output.write(buffer, 0, read)
                            written += read
                            if (written > MAX_BYTES) {
                                throw IOException("archive unpacks past the limit")
                            }
                            if (expected > 0) {
                                progress(((source.read * 100) / expected).toInt().coerceIn(0, 99))
                            }
                        }
                    }
                    stagedEntries.add(stageTarget to destTarget)
                    files++
                }
            }
            if (cancelled()) {
                return Extract(0, 0L, skipped)
            }
            commitStaged(stagedEntries)
            if (expected > 0) {
                progress(100)
            }
            return Extract(files, written, skipped)
        } finally {
            stageRoot.deleteRecursively()
        }
    }

    private fun commitStaged(stagedEntries: List<Pair<File, File>>) {
        val committed = ArrayList<Pair<File, File?>>(stagedEntries.size)
        try {
            for ((staged, target) in stagedEntries) {
                target.parentFile?.mkdirs()
                val backup: File? = if (target.exists()) {
                    val bak = File(target.parentFile, "${target.name}.tessella-bak-${System.nanoTime()}")
                    if (!target.renameTo(bak)) {
                        throw IOException("could not back up ${target.name}")
                    }
                    bak
                } else {
                    null
                }
                if (!staged.renameTo(target)) {
                    backup?.renameTo(target)
                    throw IOException("could not place ${target.name}")
                }
                committed.add(target to backup)
            }
            for ((_, backup) in committed) {
                backup?.delete()
            }
        } catch (error: Throwable) {
            for ((target, backup) in committed.asReversed()) {
                target.delete()
                backup?.renameTo(target)
            }
            throw error
        }
    }

    /** Counts the bytes the zip reader consumed, for the progress percentage. */
    private class Counting(private val source: InputStream) : InputStream() {

        var read = 0L
            private set

        override fun read(): Int = source.read().also { if (it >= 0) read++ }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            source.read(buffer, offset, length).also { if (it > 0) read += it }

        override fun close() = source.close()
    }
}
