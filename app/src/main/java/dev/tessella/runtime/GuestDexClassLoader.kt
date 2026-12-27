package dev.tessella.runtime

import android.content.Context
import android.system.Os
import android.system.OsConstants
import dalvik.system.DexClassLoader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * A DexClassLoader used by guest code on current Android releases.
 *
 * Android 14 and later reject a DEX/JAR/APK that is writable when ART opens it.
 * Older SDKs commonly download a JAR into Context.getCacheDir() and immediately
 * hand that path to DexClassLoader without clearing its write bit. Guest cache
 * paths are intentionally on shared storage in Tessella, so ART rejects them.
 *
 * Stage regular-file dex-path entries into Tessella's private code cache, mark the
 * copies read-only, and leave the guest's original cache file untouched. This
 * both meets ART's requirement and lets the guest SDK continue updating or
 * deleting its original download later.
 */
class GuestDexClassLoader(
    dexPath: String,
    optimizedDirectory: String?,
    librarySearchPath: String?,
    parent: ClassLoader?,
) : DexClassLoader(
    GuestDexRuntime.stageDexPath(dexPath),
    optimizedDirectory,
    librarySearchPath,
    parent,
)

/** Host-side state and staging for [GuestDexClassLoader]. */
internal object GuestDexRuntime {
    internal data class GuestRewriteConfig(
        val packageName: String,
        val dataDir: File,
        val obbDir: File,
        val cpuInfo: String,
        val offlineLicense: Boolean,
        val externalRoot: String = GuestStorage.root().absolutePath,
    )

    @Volatile
    private var hostContext: Context? = null

    @Volatile
    private var guestConfig: GuestRewriteConfig? = null

    private val lock = Any()

    fun initialize(context: Context) {
        hostContext = context.applicationContext
    }

    fun configureGuest(
        packageName: String,
        dataDir: File,
        obbDir: File,
        cpuInfo: String,
        offlineLicense: Boolean,
        externalRoot: String = GuestStorage.root().absolutePath,
    ) {
        guestConfig = GuestRewriteConfig(
            packageName = packageName,
            dataDir = dataDir,
            obbDir = obbDir,
            cpuInfo = cpuInfo,
            offlineLicense = offlineLicense,
            externalRoot = externalRoot,
        )
    }

    fun clearGuest() {
        guestConfig = null
    }

    fun stageDexPath(dexPath: String): String {
        val context = hostContext
            ?: throw IllegalStateException("Tessella DEX runtime was not initialized")
        val entries = dexPath.split(File.pathSeparatorChar)
        val root = File(context.codeCacheDir, "guest-dex")
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Cannot create Tessella DEX cache: ${root.absolutePath}")
        }
        return synchronized(lock) {
            entries.joinToString(File.pathSeparator) { entry ->
                if (entry.isEmpty()) {
                    entry
                } else {
                    stageEntry(File(entry), root, guestConfig).absolutePath
                }
            }
        }
    }

    internal fun cacheDigest(sourceDigest: String, config: GuestRewriteConfig?): String {
        val raw = buildString {
            append("v").append(GuestDex.CACHE_VERSION).append('|')
            append(sourceDigest).append('|')
            if (config != null) {
                append(config.packageName).append('|')
                append(config.dataDir.absolutePath).append('|')
                append(config.obbDir.absolutePath).append('|')
                append(config.cpuInfo).append('|')
                append(config.offlineLicense).append('|')
                append(config.externalRoot)
            }
        }
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                append("%02x".format(byte.toInt() and 0xff))
            }
        }
    }

    internal fun stageEntry(
        source: File,
        root: File,
        config: GuestRewriteConfig? = guestConfig,
        enforceReadOnlyStat: Boolean = true,
    ): File {
        // Keep directories and missing entries as-is. DexClassLoader accepts
        // directories on its path, and preserving missing paths leaves ART to
        // produce its normal diagnostic rather than hiding the original error.
        if (!source.isFile) return source.absoluteFile
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Cannot create Tessella DEX cache: ${root.absolutePath}")
        }

        val sourceDigest = sha256(source)
        val cacheKey = cacheDigest(sourceDigest, config)
        val extension = source.extension
            .takeIf { it.isNotBlank() && it.length <= 10 }
            ?.let { ".$it" } ?: ".dex"
        val destination = File(root, "$cacheKey$extension")
        val marker = File(root, "$cacheKey.ok")

        if (destination.isFile && marker.isFile) {
            if (enforceReadOnlyStat) {
                requireReadOnly(destination)
            } else {
                destination.setReadOnly()
            }
            return destination
        }

        val rewrittenWork = File.createTempFile("rewrite-", extension, root)
        val temporary = File.createTempFile("stage-", ".tmp", root)
        try {
            if (config != null && config.packageName.isNotEmpty()) {
                GuestDex.rewriteArchiveOrDex(
                    source = source,
                    destination = rewrittenWork,
                    packageName = config.packageName,
                    data = config.dataDir,
                    obb = config.obbDir,
                    cpuInfo = config.cpuInfo,
                    offlineLicense = config.offlineLicense,
                    externalRoot = config.externalRoot,
                )
            } else {
                source.copyTo(rewrittenWork, overwrite = true)
            }

            rewrittenWork.inputStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    // Match Android's recommended DCL sequence: open the new
                    // file, remove its write bit, then write through the already
                    // open descriptor so no writable DEX ever exists on disk.
                    if (!temporary.setReadOnly()) {
                        throw IOException("Cannot make staged DEX read-only: ${temporary.absolutePath}")
                    }
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            if (destination.isFile && !destination.delete()) {
                throw IOException("Cannot replace stale staged DEX: ${destination.absolutePath}")
            }
            if (!temporary.renameTo(destination) && !destination.isFile) {
                throw IOException("Cannot publish staged DEX: ${destination.absolutePath}")
            }
            temporary.delete()

            if (enforceReadOnlyStat) {
                requireReadOnly(destination)
            } else {
                destination.setReadOnly()
            }
            marker.writeText(sourceDigest)
            TessellaLog.i(
                "Tessella",
                "staged+rewritten dynamic dex: ${source.absolutePath} -> ${destination.absolutePath}",
            )
            return destination
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        } finally {
            rewrittenWork.delete()
        }
    }

    private fun requireReadOnly(file: File) {
        if (!file.setReadOnly()) {
            throw IOException("Cannot make staged DEX read-only: ${file.absolutePath}")
        }
        // File.canWrite() is affected by superuser capabilities. ART's check
        // is about the file's actual mode bits, so inspect those directly.
        val writeMask = OsConstants.S_IWUSR or OsConstants.S_IWGRP or OsConstants.S_IWOTH
        if (Os.stat(file.absolutePath).st_mode and writeMask != 0) {
            throw SecurityException("Staged DEX is still writable: ${file.absolutePath}")
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        val bytes = digest.digest()
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                append("%02x".format(byte.toInt() and 0xff))
            }
        }
    }
}
