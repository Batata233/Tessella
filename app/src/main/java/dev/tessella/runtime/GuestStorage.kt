package dev.tessella.runtime

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import java.io.File

/**
 * The shared tree the container keeps its guests in.
 *
 * Everything a guest owns lives under one folder on the shared storage instead
 * of the container's private directory: the archives themselves, a game's
 * internal data and its expansion files. The user can then put an APK or a
 * downloaded obb there with a file manager or adb, and back a save up by
 * copying it out. The layout mirrors what an installed application has, one
 * level below the container's own folder:
 *
 *     tessella/<name>.apk
 *     tessella/android/data/<package>/{files,cache,databases,shared_prefs}
 *     tessella/android/obb/<package>
 *
 * On Android 11+ (API 30–37) shared storage needs "all files access". On
 * Android 10 (API 29) it uses legacy external storage with runtime READ/WRITE
 * permissions plus `requestLegacyExternalStorage="true"` in the manifest.
 */
object GuestStorage {

    /** The folder under the shared storage root. */
    private const val FOLDER = "Tessella"

    const val LEGACY_STORAGE_REQUEST_CODE = 0x5453

    val LEGACY_STORAGE_PERMISSIONS = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    )

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun requiresLegacyRuntimePermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt < Build.VERSION_CODES.R

    /** Shared storage root, preferring the shorter /sdcard symlink to avoid guest PATH buffer overflows. */
    @Suppress("DEPRECATION")
    fun root(): File {
        val shortRoot = File("/sdcard")
        val base = if (shortRoot.isDirectory && shortRoot.canRead()) {
            shortRoot
        } else {
            Environment.getExternalStorageDirectory()
        }
        return File(base, FOLDER)
    }

    fun isAvailable(): Boolean = isAvailable(appContext)

    fun isAvailable(context: Context?): Boolean = isAvailableForSdk(
        sdkInt = Build.VERSION.SDK_INT,
        isExternalStorageManager = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                false
            }
        },
        hasLegacyRead = {
            val ctx = context ?: appContext ?: return@isAvailableForSdk false
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        },
        hasLegacyWrite = {
            val ctx = context ?: appContext ?: return@isAvailableForSdk false
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        },
    )

    internal fun isAvailableForSdk(
        sdkInt: Int,
        isExternalStorageManager: () -> Boolean,
        hasLegacyRead: () -> Boolean,
        hasLegacyWrite: () -> Boolean,
    ): Boolean = if (sdkInt >= Build.VERSION_CODES.R) {
        isExternalStorageManager()
    } else {
        hasLegacyRead() && hasLegacyWrite()
    }

    /** The guest's external tree, the stand-in for Android/data on the shared storage. */
    fun dataDir(packageName: String): File = File(root(), "android/data/$packageName")

    /**
     * The external files directory of a guest. It is deliberately not the same
     * directory as the internal one (see GuestLauncher.getExternalFilesDir):
     * the platform separates them because an application may wipe the external
     * tree, and a guest that does so must not lose its private files.
     */
    fun externalFilesDir(packageName: String): File = File(externalDir(packageName), "files")

    fun externalCacheDir(packageName: String): File = File(externalDir(packageName), "cache")

    private const val UNPACKED_ASSET_THRESHOLD_BYTES = 1L * 1024L * 1024L
    private val INTERNAL_RUNTIME_DIRS = setOf("decrawsolib", "lib", "cache", "temp", "shader_info_cache")

    /**
     * Resolves the directory returned by `Context.getExternalFilesDir(null)`.
     * Keeps `external/files` separate from internal `files` by default, but
     * falls back to `files` when `external/files` is empty and `files` already
     * holds unpacked shared-storage game assets (e.g. from an `Android/data/<pkg>/files`
     * archive).
     */
    fun resolveExternalFilesDir(packageName: String): File {
        val legacyExternal = externalFilesDir(packageName)
        if (hasVisibleEntries(legacyExternal)) return legacyExternal
        val internal = File(dataDir(packageName), "files")
        if (hasUnpackedGameData(internal)) return internal
        val shortExt = File(dataDir(packageName), "ext")
        shortExt.mkdirs()
        return shortExt
    }

    internal fun resolveExternalFilesDir(external: File, internal: File): File {
        if (hasVisibleEntries(external)) return external
        if (hasUnpackedGameData(internal)) return internal
        return external
    }

    private fun hasVisibleEntries(dir: File): Boolean =
        dir.listFiles()?.any { !it.name.equals(".nomedia", ignoreCase = true) } == true

    private fun hasUnpackedGameData(dir: File): Boolean {
        val entries = dir.listFiles() ?: return false
        return entries.any { entry ->
            if (entry.name.equals(".nomedia", ignoreCase = true)) {
                false
            } else if (entry.isDirectory) {
                entry.name.lowercase() !in INTERNAL_RUNTIME_DIRS && hasVisibleEntries(entry)
            } else {
                entry.length() >= UNPACKED_ASSET_THRESHOLD_BYTES
            }
        }
    }

    private fun externalDir(packageName: String): File = File(dataDir(packageName), "external")

    /** The guest's expansion files, the stand-in for Android/obb. */
    fun obbDir(packageName: String): File = File(root(), "android/obb/$packageName")

    private val DATA_FOLDERS = listOf("files", "cache", "databases", "shared_prefs")

    /**
     * Creates the directories an application expects to exist before it writes
     * into them, so a user can drop an obb or a save in place before the game
     * has ever been started.
     */
    fun ensure(packageName: String) {
        if (packageName.isEmpty()) {
            return
        }
        val data = dataDir(packageName)
        for (name in DATA_FOLDERS) {
            File(data, name).mkdirs()
        }
        externalFilesDir(packageName).mkdirs()
        externalCacheDir(packageName).mkdirs()
        obbDir(packageName).mkdirs()
    }

    /**
     * Grants shared storage access:
     * - Android 11+ (API 30–37): opens the per-app "all files access" settings screen.
     * - Android 10 (API 29): requests runtime READ/WRITE_EXTERNAL_STORAGE permissions
     *   directly on [context] when it is an [Activity] (falling back to app details).
     */
    fun request(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val perApp = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                "package:${context.packageName}".toUri(),
            )
            runCatching { context.startActivity(perApp) }.onFailure {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
            return
        }
        if (context is Activity) {
            ActivityCompat.requestPermissions(
                context,
                LEGACY_STORAGE_PERMISSIONS,
                LEGACY_STORAGE_REQUEST_CODE,
            )
            return
        }
        val details = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:${context.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(details) }
    }
}
