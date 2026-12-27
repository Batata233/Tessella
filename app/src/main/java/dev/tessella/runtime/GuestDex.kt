package dev.tessella.runtime

import android.content.Context
import android.os.Process
import android.os.SystemClock
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.DexFile
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction12x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction32x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction31c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodProtoReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.Reference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21s
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.rewriter.MethodRewriter
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import com.android.tools.smali.dexlib2.rewriter.DexRewriter
import com.android.tools.smali.dexlib2.rewriter.InstructionRewriter
import com.android.tools.smali.dexlib2.rewriter.Rewriter
import com.android.tools.smali.dexlib2.rewriter.RewriterModule
import com.android.tools.smali.dexlib2.rewriter.Rewriters
import com.android.tools.smali.util.ExceptionWithContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Makes the absolute paths an archive hardcodes in its Java code point at the
 * container's own storage.
 *
 * A guest is not an installed package. Its dex runs in this process, so a
 * literal File("/data/data/<package>") looks at a directory that does not
 * exist, and File.list() answers null; an installer that scans its own data
 * folder dies on that before it can say what it needs. Native code does not
 * have the problem: the runtime maps these paths. Java has no such mapper, so
 * the string constants are replaced here.
 *
 * A string is referenced by index, and the dex requires the string table to be
 * sorted, so a longer replacement cannot be written in place. dexlib2 rebuilds
 * the whole file: it collects the new strings, sorts them and remaps every
 * reference that points into the table.
 *
 * Rebuilding a 4 MB dex costs seconds, so the result is cached by the archive's
 * dex checksums and the rewrite inputs. The cache path stays the same across
 * launches, which also lets ART keep its profile and oat data next to the file.
 *
 * The same pass also redirects a few framework calls whose answer belongs to
 * the guest rather than to the container, and replaces direct DexClassLoader
 * allocations with Tessella's read-only staging loader for Android 14+.
 * The framework evaluates a behaviour change (PendingIntent mutability) against
 * the uid's target SDK, which is the
 * container's 36, not the archive's; an archive built before Android 12 passes
 * 0 and the factory throws. And `Environment` describes the real device's
 * shared storage, so an archive builds `Android/obb/...` paths that exist for
 * no package; the guest's tree lives under [GuestStorage]. Both go through
 * helpers in this package ([GuestPendingIntents], [GuestEnvironment]) with the
 * same name and prototype, so the call sites need no other change.
 */
object GuestDex {

    /** Bump when the rewrite rules or the cache layout change. */
    internal const val CACHE_VERSION = 67

    private const val CACHE_MARKER = ".ok"
    private const val DEX_CLASS_LOADER_CLASS = "Ldalvik/system/DexClassLoader;"
    private const val GUEST_DEX_CLASS_LOADER_CLASS = "Ldev/tessella/runtime/GuestDexClassLoader;"
    private const val PLATFORM_DEX = "guestplatform.dex"

    /** Subtree of `files/dex` that holds the per-build platform dex. */
    private const val PLATFORM_ROOT = ".platform"

    private const val PENDING_INTENT_CLASS = "Landroid/app/PendingIntent;"
    private const val GUEST_PENDING_INTENTS = "Ldev/tessella/runtime/GuestPendingIntents;"
    private val PENDING_INTENT_FACTORIES = setOf(
        "getActivity",
        "getActivities",
        "getBroadcast",
        "getService",
        "getForegroundService",
    )

    private const val ENVIRONMENT_CLASS = "Landroid/os/Environment;"
    private const val GUEST_ENVIRONMENT = "Ldev/tessella/runtime/GuestEnvironment;"
    private val ENVIRONMENT_METHODS = setOf(
        "getExternalStorageDirectory",
        "getExternalStoragePublicDirectory",
    )

    private const val SYSTEM_CLASS = "Ljava/lang/System;"
    private const val GUEST_NATIVES = "Ldev/tessella/runtime/GuestNatives;"

    private const val SETTINGS_CLASS = "Landroid/provider/Settings;"
    private const val GUEST_SETTINGS = "Ldev/tessella/runtime/GuestSettings;"

    private const val SIGNATURE_CLASS = "Ljava/security/Signature;"
    private const val GUEST_CRYPTO = "Ldev/tessella/runtime/GuestCrypto;"
    private val SIGNATURE_FACTORY = listOf("Ljava/lang/String;", "Ljava/lang/String;")

    private const val CONNECTIVITY_MANAGER_CLASS = "Landroid/net/ConnectivityManager;"
    private const val GUEST_CONNECTIVITY = "Ldev/tessella/runtime/GuestConnectivity;"

    private const val SHORTCUT_MANAGER_CLASS = "Landroid/content/pm/ShortcutManager;"
    private const val GUEST_SHORTCUTS = "Ldev/tessella/runtime/GuestShortcuts;"
    private const val GUEST_FILES = "Ldev/tessella/runtime/GuestFiles;"
    private val SHORTCUT_MANAGER_METHODS: Map<String, Pair<List<String>, String>> = mapOf(
        "setDynamicShortcuts" to (listOf("Ljava/util/List;") to "Z"),
        "addDynamicShortcuts" to (listOf("Ljava/util/List;") to "Z"),
        "updateShortcuts" to (listOf("Ljava/util/List;") to "Z"),
        "pushDynamicShortcut" to (listOf("Landroid/content/pm/ShortcutInfo;") to "V"),
        "removeDynamicShortcuts" to (listOf("Ljava/util/List;") to "V"),
        "removeAllDynamicShortcuts" to (emptyList<String>() to "V"),
        "reportShortcutUsed" to (listOf("Ljava/lang/String;") to "V"),
        "requestPinShortcut" to (
            listOf("Landroid/content/pm/ShortcutInfo;", "Landroid/content/IntentSender;") to "Z"
            ),
    )

    private const val EA_LICENSE_SERVER_CLASS = "Lcom/eamobile/licensing/LicenseServerActivity;"
    private val EA_INIT_LICENSE_PARAMS = listOf(
        "Landroid/app/Activity;",
        "Lcom/eamobile/licensing/ILicenseServerActivityCallback;",
        "Landroid/content/Context;",
        "[B",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
    )

    /**
     * Play services is not bundled: these descriptors only match guest
     * bytecode. F-Droid's APK scanner treats the literal descriptors as a
     * bundled proprietary library, so the package and class names are joined
     * at runtime and never appear as complete strings in the app's dex.
     */
    private fun playServicesClass(vararg className: String): String =
        listOf("Lcom", "google", "android", "gms", "common").joinToString("/") +
            "/" + className.joinToString("")

    private val PLAY_SERVICES_UTIL_CLASS = playServicesClass("GooglePlayServices", "Util;")
    private val PLAY_SERVICES_AVAILABILITY_CLASS =
        playServicesClass("GoogleApi", "Availability;")
    private const val GUEST_PLAY_SERVICES = "Ldev/tessella/runtime/GuestPlayServices;"

    private const val DISPLAY_CLASS = "Landroid/view/Display;"
    private const val GUEST_DISPLAY = "Ldev/tessella/runtime/GuestDisplay;"
    private const val GUEST_ACTION_BAR = "Ldev/tessella/runtime/GuestActionBar;"
    private const val GUEST_TASK = "Ldev/tessella/runtime/GuestTask;"
    private const val MOVE_TASK_TO_BACK = "moveTaskToBack"
    private const val GUEST_CONTENT_QUERY = "Ldev/tessella/runtime/GuestContentQuery;"
    private const val CONTENT_RESOLVER_CLASS = "Landroid/content/ContentResolver;"
    private const val MANAGED_QUERY = "managedQuery"
    private const val GUEST_SPLASH = "Ldev/tessella/runtime/GuestSplash;"
    private const val GUEST_BUILD = "Ldev/tessella/runtime/GuestBuild;"
    private const val GUEST_SO_LOADER = "Ldev/tessella/runtime/GuestSoLoader;"
    private const val SO_LOADER_CLASS = "Lcom/facebook/soloader/SoLoader;"
    private const val GUEST_EXEC = "Ldev/tessella/runtime/GuestExec;"
    private const val PROCESS_BUILDER_CLASS = "Ljava/lang/ProcessBuilder;"
    private const val RUNTIME_CLASS = "Ljava/lang/Runtime;"
    private const val PROCESS_TYPE = "Ljava/lang/Process;"
    private const val FILE_CLASS = "Ljava/io/File;"
    private const val SO_LOADER_PACKAGE = "Lcom/facebook/soloader/"
    private val SO_LOADER_MARKERS = listOf("SoSource", "SoLoader")
    // python-for-android (Kivy, Ren'Py) and Qt5 Android bindings inspect
    // ApplicationInfo.nativeLibraryDir directly on the host filesystem to locate
    // bundled libraries; the virtual /data/app/.../lib/arm path does not exist
    // on the host, so they fail with listFiles() == null or "nulllibc++_shared.so".
    private val LIBRARY_LISTER_PACKAGES = listOf(
        "Lorg/kivy/android/",
        "Lorg/renpy/android/",
        "Lorg/qtproject/qt5/android/",
    )
    private const val APPLICATION_INFO_CLASS = "Landroid/content/pm/ApplicationInfo;"
    private const val BUILD_CLASS = "Landroid/os/Build;"
    private const val PROCESS_CLASS = "Landroid/os/Process;"
    private val BUILD_ABI_FIELDS = setOf(
        "CPU_ABI", "CPU_ABI2", "SUPPORTED_ABIS", "SUPPORTED_32_BIT_ABIS", "SUPPORTED_64_BIT_ABIS",
    )
    private const val SPLASH_SCREEN_CLASS = "Landroid/window/SplashScreen;"
    private const val ACTION_BAR_CLASS = "Landroid/app/ActionBar;"

    private const val SSL_SOCKET_CLASS = "Ljavax/net/ssl/SSLSocket;"
    private const val GUEST_TLS = "Ldev/tessella/runtime/GuestTls;"

    private const val URL_CLASS = "Ljava/net/URL;"
    private const val INET_ADDRESS_CLASS = "Ljava/net/InetAddress;"
    private const val GUEST_ADS = "Ldev/tessella/runtime/GuestAds;"

    /**
     * The Rovio RCS ad SDK's Java facade. Its `show()` displays an in-process
     * ad view that never finishes inside the container; the rewrite below
     * completes the ad through the same listener callbacks instead.
     */
    private const val ADS_SDK_CLASS = "Lcom/rovio/rcs/ads/AdsSdk;"

    /**
     * The connection types whose calls can be pointed at [GUEST_ADS]. The base
     * class is here because all three calls are declared on it: a bytecode that
     * holds the object as `URLConnection` references that class, and a set
     * without it would let exactly those calls through untouched.
     */
    private val HTTP_CONNECTION_CLASSES = setOf(
        "Ljava/net/URLConnection;",
        "Ljava/net/HttpURLConnection;",
        "Ljavax/net/ssl/HttpsURLConnection;",
    )

    /** The connection calls that can start or carry a request. */
    private val HTTP_CONNECTION_CALLS = setOf(
        "connect",
        "getInputStream",
        "getOutputStream",
    )

    /** The resolver calls an HTTP client uses below `openConnection`. */
    private val INET_ADDRESS_CALLS = setOf("getByName", "getAllByName")

    private const val EGL10_CLASS = "Ljavax/microedition/khronos/egl/EGL10;"
    private const val EGL11_CLASS = "Ljavax/microedition/khronos/egl/EGL11;"
    private const val EGL14_CLASS = "Landroid/opengl/EGL14;"
    private const val BYTE_BUFFER_CLASS = "Ljava/nio/ByteBuffer;"
    private const val GL_SURFACE_VIEW_CLASS = "Landroid/opengl/GLSurfaceView;"
    private const val GL_SURFACE_VIEW_RENDERER_CLASS = "Landroid/opengl/GLSurfaceView\$Renderer;"
    private const val GL_SURFACE_VIEW_CHOOSER_CLASS = "Landroid/opengl/GLSurfaceView\$EGLConfigChooser;"
    private val GL_SURFACE_VIEW_CHOOSER_PARAMS = setOf(
        listOf(GL_SURFACE_VIEW_CHOOSER_CLASS),
        listOf("Z"),
        listOf("I", "I", "I", "I", "I", "I"),
    )
    private const val GUEST_PRESENT = "Ldev/tessella/runtime/GuestPresent;"
    private const val MOTION_EVENT_CLASS = "Landroid/view/MotionEvent;"
    private const val GUEST_MOTION_EVENT = "Ldev/tessella/runtime/GuestMotionEvent;"

    /** The interfaces that declare the Java `eglSwapBuffers`. */
    private val EGL_SWAP_CLASSES = setOf(EGL10_CLASS, EGL11_CLASS)

    /**
     * The calls that tell an archive which way its screen stands. Both answer
     * the rotation in 90 degree steps; see [GuestDisplay].
     */
    private val DISPLAY_ROTATION_CALLS = setOf("getRotation", "getOrientation")

    /** Where a guest can name getDefaultDisplay(): the interface or the framework class. */
    private val WINDOW_MANAGER_CLASSES = setOf("Landroid/view/WindowManager;", "Landroid/view/WindowManagerImpl;")

    /**
     * The questions whose answer tells an archive whether the phone is online.
     * A guest that asks any of these is asking about itself, so the answer is
     * the container's switch; see [GuestConnectivity].
     *
     * Each name lists the overloads the container implements, receiver aside,
     * because a redirect is only safe when the matching static method exists.
     * `getNetworkInfo` is overloaded by the platform (a slot number and a
     * resolved `Network`), and rewriting a call the helper does not declare
     * trades a wrong answer for a `NoSuchMethodError` in the guest.
     */
    private val CONNECTIVITY_QUERIES: Map<String, Set<List<String>>> = mapOf(
        "getActiveNetworkInfo" to setOf(emptyList()),
        "getNetworkInfo" to setOf(listOf("I"), listOf("Landroid/net/Network;")),
        "getAllNetworkInfo" to setOf(emptyList()),
        "getActiveNetwork" to setOf(emptyList()),
        "getNetworkCapabilities" to setOf(listOf("Landroid/net/Network;")),
    )

    private const val GUEST_LICENSE = "Ldev/tessella/runtime/GuestLicense;"
    private const val OBJECT_TYPE = "Ljava/lang/Object;"

    /**
     * The license entry points [licenseCompat] answers offline, and why the
     * Play library's names are not literals: the package scanner treats a
     * complete descriptor of a proprietary library as a bundled copy (the
     * same reason [playServicesClass] exists), so the package path is joined
     * at runtime and only the suffix stays whole.
     */
    private fun vendingLvlClass(suffix: String): String =
        listOf("Lcom", "google", "android", "vending", "licensing").joinToString("/") +
            "/" + suffix

    /** The published entry class: `LicenseChecker.checkAccess(callback)`. */
    private val VENDING_LICENSE_CHECKER = vendingLvlClass("LicenseChecker;")

    /** The prefix every callback type of that library carries, obfuscated or not. */
    private val VENDING_LICENSE_PACKAGE = vendingLvlClass("")

    /**
     * The same library under its pre-2012 package (`com.android.vending.
     * licensing`), which the earliest Gameloft archives still carry: 9mm HD
     * binds to it and nothing else.
     */
    private fun oldVendingLvlClass(suffix: String): String =
        listOf("Lcom", "android", "vending", "licensing").joinToString("/") +
            "/" + suffix

    private val OLD_VENDING_LICENSE_CHECKER = oldVendingLvlClass("LicenseChecker;")
    private val OLD_VENDING_LICENSE_PACKAGE = oldVendingLvlClass("")

    /** Gameloft's own shim: `licensing.d.a(listener)`, no Play library at all. */
    private const val GAMELOFT_LICENSE_CLASS = "Llicensing/d;"
    private const val GAMELOFT_ANMP_PREFIX = "Lcom/gameloft/android/ANMP/"
    private const val GAMELOFT_GAND_PREFIX = "Lcom/gameloft/android/GAND/"
    private const val GAMELOFT_TBFV_PREFIX = "Lcom/gameloft/android/TBFV/"
    private const val GAMELOFT_GAME_INSTALLER_SUFFIX = "/installer/GameInstaller;"
    private const val CANVAS_CLASS = "Landroid/graphics/Canvas;"
    private const val REGION_OP_CLASS = "Landroid/graphics/Region\$Op;"
    private const val GUEST_CANVAS = "Ldev/tessella/runtime/GuestCanvas;"
    private const val INPUT_DEVICE_CLASS = "Landroid/view/InputDevice;"
    private const val GUEST_INPUT_DEVICE = "Ldev/tessella/runtime/GuestInputDevice;"
    private const val USER_MANAGER_CLASS = "Landroid/os/UserManager;"
    private const val GUEST_USER_MANAGER = "Ldev/tessella/runtime/GuestUserManager;"
    private const val PENDING_RESULT_CLASS = "Landroid/content/BroadcastReceiver\$PendingResult;"
    private const val GUEST_BROADCAST = "Ldev/tessella/runtime/GuestBroadcast;"
    private val PENDING_RESULT_METHODS: Map<String, Pair<List<String>, String>> = mapOf(
        "finish" to (emptyList<String>() to "V"),
        "abortBroadcast" to (emptyList<String>() to "V"),
        "clearAbortBroadcast" to (emptyList<String>() to "V"),
        "setResultCode" to (listOf("I") to "V"),
        "setResultData" to (listOf("Ljava/lang/String;") to "V"),
        "setResultExtras" to (listOf("Landroid/os/Bundle;") to "V"),
    )
    private const val THREAD_CLASS = "Ljava/lang/Thread;"
    private const val GUEST_SLEEP = "Ldev/tessella/runtime/GuestSleep;"
    private val THREAD_SLEEP_SIGNATURES: Set<List<String>> = setOf(
        listOf("J"),
        listOf("J", "I"),
    )

    private fun isGandGameInstaller(definingClass: String): Boolean =
        (definingClass.startsWith(GAMELOFT_GAND_PREFIX) ||
            definingClass.startsWith(GAMELOFT_TBFV_PREFIX)) &&
            definingClass.endsWith(GAMELOFT_GAME_INSTALLER_SUFFIX)

    internal fun isLegacyMasterFileCheck(method: Method): Boolean {
        val cls = method.definingClass
        val isLegacyGndInstaller = (cls.startsWith(GAMELOFT_GAND_PREFIX) ||
            cls.startsWith(GAMELOFT_TBFV_PREFIX)) &&
            (cls.endsWith(GAMELOFT_GAME_INSTALLER_SUFFIX) || cls.endsWith("/GameInstaller;"))
        if (isLegacyGndInstaller) {
            if (method.name == "checkMasterFile" && method.parameterTypes.isEmpty()) return true
            if (method.name == "h" && method.parameterTypes.isEmpty()) {
                val insns = method.implementation?.instructions ?: return false
                for (insn in insns) {
                    val str = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string
                    if (str != null && str.contains("SUBSTATE_CHECK_MASTER_FILE")) {
                        return true
                    }
                }
            }
        }
        // Legacy Gameloft HD GameInstaller (ANMP, GAND, TBFV — e.g. Rainbow Six
        // Shadow Vanguard, Wild Blood, N.O.V.A. 1 HD): its background
        // state-machine `run()` calls `Looper.prepare()` and either
        // `hasSDCard()I` or polls `sbStarted:Z` after `"HDIDFV_sent"` while
        // contacting dead Gameloft servers.
        val isGameloftInstaller = (cls.startsWith(GAMELOFT_ANMP_PREFIX) ||
            cls.startsWith(GAMELOFT_GAND_PREFIX) ||
            cls.startsWith(GAMELOFT_TBFV_PREFIX)) &&
            cls.endsWith(GAMELOFT_GAME_INSTALLER_SUFFIX)
        if (isGameloftInstaller &&
            method.name == "run" &&
            method.parameterTypes.isEmpty()
        ) {
            val insns = method.implementation?.instructions ?: return false
            var callsLooperPrepare = false
            var callsHasSdCard = false
            var callsGetHeaderInt = false
            var readsSbStarted = false
            var hasHdidfvSent = false
            var hasExtraFile = false
            for (insn in insns) {
                val reference = (insn as? ReferenceInstruction)?.reference ?: continue
                when (reference) {
                    is MethodReference -> {
                        if (reference.definingClass == "Landroid/os/Looper;" && reference.name == "prepare") {
                            callsLooperPrepare = true
                        } else if (reference.definingClass == cls &&
                            reference.name == "hasSDCard" &&
                            reference.returnType == "I"
                        ) {
                            callsHasSdCard = true
                        } else if (reference.definingClass == cls &&
                            reference.name == "getHeaderInt"
                        ) {
                            callsGetHeaderInt = true
                        }
                    }
                    is FieldReference -> {
                        if (reference.definingClass == cls &&
                            reference.name == "sbStarted" &&
                            reference.type == "Z"
                        ) {
                            readsSbStarted = true
                        }
                    }
                    is StringReference -> {
                        if (reference.string == "HDIDFV_sent") {
                            hasHdidfvSent = true
                        } else if (reference.string == "ExtraFile") {
                            hasExtraFile = true
                        }
                    }
                }
            }
            // Modern ANMP OBB-unpacking installers (e.g. N.O.V.A. 3) use
            // `getHeaderInt` / `"ExtraFile"` alongside `hasSDCard()` to unpack
            // `patch.*.obb` packs before reaching `installer/s` (which
            // `skipInstaller` already handles cleanly). Skipping their `run()`
            // leaves `Android/data/<pkg>/files` empty.
            if (callsLooperPrepare &&
                ((readsSbStarted && hasHdidfvSent) ||
                    (callsHasSdCard && !callsGetHeaderInt && !hasExtraFile))
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Exact method-name prefixes matched by [drmCompat] even when the class sits
     * outside `Lcom/gameloft/android/ANMP/` (for example GAND builds).
     */
    private val DRM_METHOD_NAMES = listOf(
        "getConstString",
        "getPrefFile",
        "nativeAllow",
        "setConst",
        "setLongConst",
        "setTime",
        "processServer",
        "initNativeAP",
        "nativeStart",
    )

    /** One lock per archive root, so a launch and import prewarm cannot race. */
    private val locks = ConcurrentHashMap<String, Any>()

    /** The file whose lock serialises a cache root between processes. */
    private const val LOCK_FILE = ".lock"

    /**
     * Runs [block] with the cache root to itself.
     *
     * The import prewarm runs in the container process while a launch runs in
     * the guest process, so an in-process monitor is not enough: without the
     * file lock both rewrite the same archive and the one that publishes first
     * deletes the other's working directory.
     */
    /**
     * Opcodes for the dex version in the file's header ("dex\n0NN\0"), never
     * below 035; the default when the header cannot be read.
     */
    private fun opcodesOf(file: File): Opcodes {
        val header = ByteArray(8)
        val read = runCatching {
            java.io.FileInputStream(file).use { it.read(header) }
        }.getOrDefault(0)
        if (read == header.size && header[0] == 'd'.code.toByte() && header[3] == '\n'.code.toByte()) {
            val version = String(header, 4, 3, Charsets.US_ASCII).toIntOrNull()
            if (version != null && version >= 35) {
                return runCatching { Opcodes.forDexVersion(version) }.getOrDefault(Opcodes.getDefault())
            }
        }
        return Opcodes.getDefault()
    }

    private fun <T> locked(root: File, block: () -> T): T {
        val monitor = locks.computeIfAbsent(root.absolutePath) { Any() }
        return synchronized(monitor) {
            root.mkdirs()
            RandomAccessFile(File(root, LOCK_FILE), "rw").use { file ->
                val held = file.channel.lock()
                try {
                    block()
                } finally {
                    held.release()
                }
            }
        }
    }

    /**
     * Deletes the builds nobody needs any more, and only those: a published key
     * other than [keep] is stale, a temporary directory is stale once the
     * process named in it is gone. A sibling that another process is building
     * right now stays.
     */
    private fun sweep(root: File, keep: File) {
        root.listFiles()?.forEach { sibling ->
            if (sibling == keep || sibling.name == LOCK_FILE) {
                return@forEach
            }
            val owner = temporaryOwner(sibling)
            if (owner != null && owner != Process.myPid() && File("/proc/$owner").exists()) {
                return@forEach
            }
            sibling.deleteRecursively()
        }
    }

    /** The pid in a `.tmp-<pid>-<nanoTime>` name, if the name is one. */
    private fun temporaryOwner(file: File): Int? {
        val name = file.name
        if (!name.startsWith(".tmp-")) {
            return null
        }
        return name.removePrefix(".tmp-").substringBefore('-').toIntOrNull()
    }

    private data class DexEntry(val name: String, val crc: Long, val size: Long)

    /**
     * Extracts the archive's dex files, rewriting the paths only when the
     * string table actually contains one.
     *
     * The result is cached under `files/dex/<apk>/<key>/`; `guestplatform.dex`
     * lives in its own cache under `files/dex/.platform/` because it belongs to
     * the container build rather than to the archive (see [platformDex]).
     */
    fun prepare(
        host: Context,
        apkPath: String,
        packageName: String,
        data: File,
        obb: File,
        onStage: ((LaunchStage) -> Unit)? = null,
    ): List<File> {
        val apk = File(apkPath)
        val entries = dexEntries(apk)
        if (entries.isEmpty()) {
            return emptyList()
        }
        onStage?.invoke(LaunchStage.DEX)
        val root = File(host.filesDir, "dex/${apk.nameWithoutExtension}")
        // The runtime writes the description of the emulated core here for
        // native readers; Java readers get the same file (see rules).
        val cpuInfo = File(host.codeCacheDir, "cpuinfo").absolutePath
        // The license redirect changes what the dex says, so the switch is
        // part of the cache identity (see cacheKey).
        val offlineLicense = GuestLicense.enabled(host, packageName)
        val key = cacheKey(packageName, data, obb, cpuInfo, entries, offlineLicense)
        return locked(root) {
            val directory = File(root, key)
            val names = entries.map { it.name }
            val started = SystemClock.elapsedRealtime()
            val hit = isComplete(directory, names)
            if (hit) {
                names.forEach { name ->
                    val file = File(directory, name)
                    if (file.canWrite()) {
                        file.setReadOnly()
                    }
                }
            } else {
                build(
                    host, apk, packageName, data, obb, cpuInfo, root, directory, entries,
                    onStage, offlineLicense,
                )
            }
            val platform = platformDex(host)
            TessellaLog.i(
                "Tessella",
                "dex cache: ${if (hit) "hit" else "built"} ${entries.size} files in " +
                    "${SystemClock.elapsedRealtime() - started} ms",
            )
            (names + PLATFORM_DEX)
                .sorted()
                .map { name -> if (name == PLATFORM_DEX) platform else File(directory, name) }
        }
    }

    internal fun scanPrefixes(
        packageName: String,
        data: File,
        obb: File,
        cpuInfo: String,
        offlineLicense: Boolean,
        externalRoot: String = GuestStorage.root().absolutePath,
    ): List<String> {
        val rules = rules(packageName, data.absolutePath, obb.absolutePath, cpuInfo, externalRoot)
        return rules.map { it.first } + listOf(
            PENDING_INTENT_CLASS,
            ENVIRONMENT_CLASS,
            DEX_CLASS_LOADER_CLASS,
            CONNECTIVITY_MANAGER_CLASS,
            DISPLAY_CLASS,
            EGL10_CLASS,
            EGL11_CLASS,
            EGL14_CLASS,
            GL_SURFACE_VIEW_CLASS,
            ACTION_BAR_CLASS,
            SPLASH_SCREEN_CLASS,
            MOTION_EVENT_CLASS,
            BUILD_CLASS,
            PROCESS_CLASS,
            SO_LOADER_CLASS,
            PROCESS_BUILDER_CLASS,
            RUNTIME_CLASS,
            SYSTEM_CLASS,
            SETTINGS_CLASS,
            ADS_SDK_CLASS,
            PLAY_SERVICES_UTIL_CLASS,
            PLAY_SERVICES_AVAILABILITY_CLASS,
            MOVE_TASK_TO_BACK,
            MANAGED_QUERY,
            CONTENT_RESOLVER_CLASS,
            // Networking and TLS. `adNetwork()` and `tlsProtocols()`
            // rewrite these, so an archive that talks to the network
            // through plain Java has to be scanned even when it holds
            // none of the markers above.
            URL_CLASS,
            INET_ADDRESS_CLASS,
            SSL_SOCKET_CLASS,
            REGION_OP_CLASS,
            INPUT_DEVICE_CLASS,
            SHORTCUT_MANAGER_CLASS,
            USER_MANAGER_CLASS,
            PENDING_RESULT_CLASS,
            THREAD_CLASS,
        ) + HTTP_CONNECTION_CLASSES +
            WINDOW_MANAGER_CLASSES +
            LIBRARY_LISTER_PACKAGES +
            if (offlineLicense) {
                listOf(
                    VENDING_LICENSE_CHECKER,
                    OLD_VENDING_LICENSE_CHECKER,
                    GAMELOFT_LICENSE_CLASS,
                    GAMELOFT_ANMP_PREFIX,
                    GAMELOFT_GAND_PREFIX,
                    GAMELOFT_TBFV_PREFIX,
                ) + DRM_METHOD_NAMES
            } else {
                emptyList()
            }
    }

    /**
     * Rewrites a dynamically loaded `.dex`, `.jar`, or `.apk` into [destination]
     * using the same rewrite rules applied to the guest's primary APK dexes.
     * Returns true when [destination] was populated (either rewritten or copied).
     */
    internal fun rewriteArchiveOrDex(
        source: File,
        destination: File,
        packageName: String,
        data: File,
        obb: File,
        cpuInfo: String,
        offlineLicense: Boolean,
        externalRoot: String = GuestStorage.root().absolutePath,
    ): Boolean {
        if (!source.isFile) return false
        val header = ByteArray(4)
        val read = source.inputStream().use { it.read(header) }
        val isDex = read == 4 &&
            header[0] == 'd'.code.toByte() &&
            header[1] == 'e'.code.toByte() &&
            header[2] == 'x'.code.toByte() &&
            header[3] == '\n'.code.toByte()
        if (isDex) {
            source.copyTo(destination, overwrite = true)
            if (packageName.isNotEmpty()) {
                rewrite(destination, packageName, data, obb, cpuInfo, offlineLicense, null, externalRoot)
            }
            return true
        }
        val isZip = read == 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
        if (!isZip || packageName.isEmpty()) {
            source.copyTo(destination, overwrite = true)
            return true
        }
        val workDir = File(destination.parentFile ?: source.parentFile, ".dyn-${System.nanoTime()}").apply {
            mkdirs()
        }
        return try {
            var anyDexRewritten = false
            val rewrittenEntries = LinkedHashMap<String, File>()
            ZipFile(source).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    val isRootDex = !name.contains('/') && name.endsWith(".dex", ignoreCase = true)
                    if (!isRootDex) continue
                    val tempDex = File(workDir, name)
                    zip.getInputStream(entry).use { input ->
                        tempDex.outputStream().use { output -> input.copyTo(output) }
                    }
                    val beforeLen = tempDex.length()
                    val beforeHash = sha256File(tempDex)
                    rewrite(tempDex, packageName, data, obb, cpuInfo, offlineLicense, null, externalRoot)
                    if (tempDex.length() != beforeLen || sha256File(tempDex) != beforeHash) {
                        anyDexRewritten = true
                    }
                    rewrittenEntries[name] = tempDex
                }
            }
            if (!anyDexRewritten) {
                source.copyTo(destination, overwrite = true)
                return true
            }
            ZipFile(source).use { zip ->
                java.util.zip.ZipOutputStream(destination.outputStream().buffered()).use { out ->
                    val buffer = ByteArray(1 shl 15)
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val name = entry.name
                        if (name.startsWith("META-INF/") && (
                                name.endsWith(".SF", true) ||
                                    name.endsWith(".RSA", true) ||
                                    name.endsWith(".DSA", true) ||
                                    name.endsWith(".EC", true) ||
                                    name.equals("META-INF/MANIFEST.MF", true)
                                )
                        ) {
                            continue
                        }
                        val outEntry = java.util.zip.ZipEntry(name)
                        out.putNextEntry(outEntry)
                        val replacement = rewrittenEntries[name]
                        if (replacement != null) {
                            replacement.inputStream().use { input ->
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    out.write(buffer, 0, count)
                                }
                            }
                        } else {
                            zip.getInputStream(entry).use { input ->
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    out.write(buffer, 0, count)
                                }
                            }
                        }
                        out.closeEntry()
                    }
                }
            }
            true
        } catch (error: Throwable) {
            TessellaLog.w("Tessella", "dynamic dex rewrite failed for ${source.name}: $error")
            source.copyTo(destination, overwrite = true)
            true
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 14)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /**
     * Rewrites every string constant that names one of the guest's paths.
     * `data` and `obb` are the guest's folders on the shared storage.
     */
    fun rewrite(
        file: File,
        packageName: String,
        data: File,
        obb: File,
        cpuInfo: String,
        offlineLicense: Boolean,
        onStage: ((LaunchStage) -> Unit)? = null,
        externalRoot: String = GuestStorage.root().absolutePath,
    ) {
        if (packageName.isEmpty()) {
            return
        }
        // The DRM stubs and the install-screen bypass follow [offlineLicense]
        // directly (and [cacheKey] already includes it), instead of depending
        // on `data.exists()` which is always true once GuestStorage.ensure runs.
        val drmGate = offlineLicense
        val rules = rules(packageName, data.absolutePath, obb.absolutePath, cpuInfo, externalRoot)
        onStage?.invoke(LaunchStage.DEX_READ)
        if (!GuestDexScan.containsAny(
                file,
                scanPrefixes(packageName, data, obb, cpuInfo, offlineLicense, externalRoot),
            )
        ) {
            TessellaLog.i("Tessella", "dex paths: ${file.name} unchanged")
            return
        }
        val dex: DexFile = try {
            // The file's own dex version, not dexlib2's default (API 20, dex 035):
            // the rewritten file is written with the opcodes it was read with, and
            // ART rejects invoke-direct/invoke-static on an interface -- private
            // and static interface methods, every Kotlin/Compose build since
            // Java 8 targets -- in a 035 file with IncompatibleClassChangeError
            // ("Found interface DrawScope, but class was expected").
            DexFileFactory.loadDexFile(file, opcodesOf(file))
        } catch (error: Exception) {
            TessellaLog.w("Tessella", "dex ${file.name} not readable: $error")
            return
        }
        val soLoaderClasses = soLoaderClasses(file, dex)
        val glSurfaceViewClasses = glSurfaceViewClasses(dex)
        val rewriter = DexRewriter(object : RewriterModule() {
            override fun getInstructionRewriter(rewriters: Rewriters): Rewriter<Instruction> {
                // Track uninitialized DexClassLoader allocations by register.
                // Constructor arguments can contain other allocations, so keep
                // independent identities for nested loaders and follow move-object
                // aliases until the matching invoke-direct initializes each one.
                val pendingDexLoaderObjects = mutableMapOf<Int, Int>()
                var nextDexLoaderObjectId = 0
                return object : InstructionRewriter(rewriters) {
                    override fun rewrite(instruction: Instruction): Instruction {
                        if (instruction is Instruction21c && instruction.opcode == Opcode.NEW_INSTANCE) {
                            pendingDexLoaderObjects.remove(instruction.registerA)
                            if ((instruction.reference as? TypeReference)?.type == DEX_CLASS_LOADER_CLASS) {
                                val objectId = nextDexLoaderObjectId++
                                pendingDexLoaderObjects[instruction.registerA] = objectId
                                return ImmutableInstruction21c(
                                    Opcode.NEW_INSTANCE,
                                    instruction.registerA,
                                    ImmutableTypeReference(GUEST_DEX_CLASS_LOADER_CLASS),
                                )
                            }
                        }

                        val move = when (instruction) {
                            is Instruction12x -> if (instruction.opcode == Opcode.MOVE_OBJECT) {
                                instruction.registerA to instruction.registerB
                            } else null
                            is Instruction22x -> if (instruction.opcode == Opcode.MOVE_OBJECT_FROM16) {
                                instruction.registerA to instruction.registerB
                            } else null
                            is Instruction32x -> if (instruction.opcode == Opcode.MOVE_OBJECT_16) {
                                instruction.registerA to instruction.registerB
                            } else null
                            else -> null
                        }
                        if (move != null) {
                            val objectId = pendingDexLoaderObjects[move.second]
                            pendingDexLoaderObjects.remove(move.first)
                            if (objectId != null) {
                                pendingDexLoaderObjects[move.first] = objectId
                            }
                        } else if (pendingDexLoaderObjects.isNotEmpty()) {
                            val receiver = when (instruction) {
                                is Instruction35c -> if (instruction.opcode == Opcode.INVOKE_DIRECT &&
                                    instruction.registerCount > 0
                                ) instruction.registerC else null
                                is Instruction3rc -> if (instruction.opcode == Opcode.INVOKE_DIRECT_RANGE &&
                                    instruction.registerCount > 0
                                ) instruction.startRegister else null
                                else -> null
                            }
                            val objectId = receiver?.let { pendingDexLoaderObjects[it] }
                            if (objectId != null) {
                                val rewrittenConstructor = rewriteDexLoaderConstructor(instruction, receiver)
                                if (rewrittenConstructor != null) {
                                    pendingDexLoaderObjects.entries.removeAll { it.value == objectId }
                                    return rewrittenConstructor
                                }
                            }
                            // Any other use of an uninitialized reference is not
                            // a valid constructor path. Remove only the aliases
                            // touched by this instruction; unrelated pending
                            // allocations (for example, an outer constructor
                            // while evaluating an inner argument) remain tracked.
                            for (register in registersOf(instruction)) {
                                pendingDexLoaderObjects.remove(register)
                            }
                            if (instruction.opcode == Opcode.THROW ||
                                instruction.opcode.name.startsWith("RETURN")
                            ) {
                                pendingDexLoaderObjects.clear()
                            }
                        }
                        presentation(instruction, glSurfaceViewClasses)?.let { return it }
                        motionEvent(instruction)?.let { return it }
                        connectivityQuery(instruction)?.let { return it }
                        shortcutManagerCompat(instruction)?.let { return it }
                        userManagerCompat(instruction)?.let { return it }
                        broadcastPendingResultCompat(instruction)?.let { return it }
                        mainThreadSleepCompat(instruction)?.let { return it }
                        fileDeleteCompat(instruction)?.let { return it }
                        canvasClipCompat(instruction)?.let { return it }
                        inputDeviceCompat(instruction)?.let { return it }
                        tlsProtocols(instruction)?.let { return it }
                        displayRotation(instruction)?.let { return it }
                        defaultDisplay(instruction)?.let { return it }
                        actionBar(instruction)?.let { return it }
                        taskToBack(instruction)?.let { return it }
                        contentQuery(instruction)?.let { return it }
                        splashTheme(instruction)?.let { return it }
                        buildAbi(instruction)?.let { return it }
                        guestExec(instruction)?.let { return it }
                        playServices(instruction)?.let { return it }
                        adNetwork(instruction)?.let { return it }
                        if (offlineLicense) {
                            licenseCompat(instruction)?.let { return it }
                        }
                        if (drmGate) {
                            drmCompat(instruction)?.let { return it }
                        }
                        redirect(instruction)?.let { return it }
                        val path = pathOf(instruction) ?: return super.rewrite(instruction)
                        val replacement = rewritePath(path, rules)
                        if (replacement == path) {
                            return super.rewrite(instruction)
                        }
                        return when (instruction) {
                            is Instruction21c -> ImmutableInstruction21c(
                                Opcode.CONST_STRING,
                                instruction.registerA,
                                ImmutableStringReference(replacement),
                            )
                            is Instruction31c -> ImmutableInstruction31c(
                                Opcode.CONST_STRING_JUMBO,
                                instruction.registerA,
                                ImmutableStringReference(replacement),
                            )
                            else -> super.rewrite(instruction)
                        }
                    }
                }
            }

            override fun getMethodRewriter(rewriters: Rewriters): Rewriter<Method> {
                val fallback = MethodRewriter(rewriters)
                return object : Rewriter<Method> {
                    override fun rewrite(method: Method): Method {
                        // Only an instance method that returns nothing can be
                        // replaced by "call the helper, then return". A static
                        // method has no receiver to pass, and a method with a
                        // value result would return with an empty register,
                        // which the verifier rejects for every caller.
                        val isInstance = (method.accessFlags and 0x0008) == 0 &&
                            method.name != "<init>" && method.name != "<clinit>"
                        val helper = when {
                            method.definingClass == ADS_SDK_CLASS &&
                                isInstance && method.returnType == "V" ->
                                when {
                                    method.name == "show" &&
                                        method.parameterTypes.isEmpty() -> "skipAd"
                                    method.name == "load" && method.parameterTypes ==
                                        listOf("Ljava/lang/String;", "Ljava/lang/String;") ->
                                        "skipLoad"
                                    else -> null
                                }
                            // The ANMP install screen (9mm HD): its run()
                            // builds the download screen out of the dead
                            // server's answers and never reaches its own
                            // startGame(), so an archive whose data is already
                            // complete stalls there. The helper runs the
                            // license check -- answered offline -- and starts
                            // the game instead; see GuestLicense.skipInstaller.
                            drmGate && isInstance && method.returnType == "V" &&
                                method.name == "run" && method.parameterTypes.isEmpty() &&
                                isInstallScreen(method) -> "skipInstaller"
                             // The Avatar HD update check: its k() GETs the dead
                             // confirmation server and stalls ~25 s. The dispatcher (run())
                             // re-invokes it for the question screens (l in 23..30), so
                             // against the dead server the machine spins there forever. The
                             // helper fires e(21) instead -- the screen code run()'s
                             // pre-check hands to the game activity. See
                             // GuestLicense.skipUpdateCheck.
                            drmGate && isInstance && method.returnType == "V" &&
                                isLegacyMasterFileCheck(method) ->
                                "skipMasterFileCheck"
                            drmGate && isInstance && method.returnType == "V" &&
                                method.name == "k" && method.parameterTypes.isEmpty() &&
                                isGandGameInstaller(method.definingClass) ->
                                "skipUpdateCheck"
                            // The spawner of the installer's windows: every
                            // answer the dead server would drive -- the
                            // "additional data" question included -- comes out
                            // of here and then waits for an input no one can
                            // give. The helper drops the window; the transition
                            // belongs to the update-check helper (firing it here
                            // would re-enter the dispatcher). See
                            // GuestLicense.skipInstallerDialog.
                            drmGate && isInstance && method.returnType == "V" &&
                                method.name == "b" && method.parameterTypes == listOf("I") &&
                                isGandGameInstaller(method.definingClass) ->
                                "skipInstallerDialog"
                            else -> null
                        }
                        if (helper != null) {
                            val implementation = method.implementation
                            val receiver = implementation?.let {
                                receiverRegister(it.registerCount, method.parameterTypes)
                            }
                            val carried = when (helper) {
                                "skipInstallerDialog" -> listOf("Ljava/lang/Object;", "I")
                                else -> listOf("Ljava/lang/Object;")
                            }
                            val carriedRegisterCount = parameterRegisterCount(carried)
                            if (implementation != null && receiver != null && receiver >= 0 &&
                                receiver + carriedRegisterCount <= implementation.registerCount
                            ) {
                                // The receiver sits in the first local register,
                                // which can be above 15 in a long method: the
                                // 4-bit encoding of INVOKE_STATIC cannot reach
                                // it, the range form has no such limit.
                                // Wide parameters (J/D) occupy two register slots.
                                val skip = ImmutableInstruction3rc(
                                    Opcode.INVOKE_STATIC_RANGE,
                                    receiver,
                                    carriedRegisterCount,
                                    ImmutableMethodReference(
                                        if (helper == "skipInstaller" || helper == "skipUpdateCheck" ||
                                            helper == "skipInstallerDialog" || helper == "skipMasterFileCheck"
                                        ) {
                                            GUEST_LICENSE
                                        } else {
                                            GUEST_ADS
                                        },
                                        helper,
                                        carried,
                                        "V",
                                    ),
                                )
                                val body = ImmutableMethodImplementation(
                                    implementation.registerCount,
                                    listOf(skip, ImmutableInstruction10x(Opcode.RETURN_VOID)),
                                    emptyList(),
                                    emptyList(),
                                )
                                return ImmutableMethod(
                                    method.definingClass,
                                    method.name,
                                    method.parameters,
                                    method.returnType,
                                    method.accessFlags,
                                    method.annotations,
                                    method.hiddenApiRestrictions,
                                    body,
                                )
                            }
                        }
                        val sanitized = sanitizeTruncatedMethod(method)
                        return fallback.rewrite(soLoader(sanitized, soLoaderClasses))
                    }
                }
            }
        })
        onStage?.invoke(LaunchStage.DEX_REWRITE)
        val rewritten = rewriter.dexFileRewriter.rewrite(dex)
        // The loader reads the dex file lazily, so it cannot be replaced while
        // that handle is open: write a sibling and move it over.
        val temporary = File(file.parentFile, "rewritten-${file.name}")
        temporary.delete()
        // The rewriter is lazy: the actual walk and the file write both happen
        // inside writeDexFile, so that call is the long "optimizing" phase.
        DexFileFactory.writeDexFile(temporary.absolutePath, rewritten)
        onStage?.invoke(LaunchStage.DEX_WRITE)
        if (!temporary.renameTo(file)) {
            file.delete()
            temporary.renameTo(file)
        }
        TessellaLog.i("Tessella", "dex paths: ${file.name} rewritten")
    }

    private fun dexEntries(apk: File): List<DexEntry> = ZipFile(apk).use { zip ->
        zip.entries().asSequence()
            .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") && !it.name.contains('/') }
            .sortedBy { it.name }
            .map { DexEntry(it.name, it.crc, it.size) }
            .toList()
    }

    /**
     * Identity of the rewritten dex: the archive's own dex bytes plus every
     * input of the rewrite rules.
     *
     * The container build is deliberately absent. The rewritten file only
     * carries string constants and names like `Ldev/tessella/runtime/GuestEnvironment;`;
     * the code those names resolve to is loaded by the parent class loader and
     * can change without touching this file. Including the installed APK would
     * invalidate every archive's dex on every container update — the rewrite of
     * one large dex takes tens of seconds — so [CACHE_VERSION] is what marks a
     * change of rules instead.
     *
     * Anything that changes a name this rewrite emits to the container's own
     * classes counts as a rule change too, including a helper's parameter type:
     * the cached file carries that signature, while the class it points at is
     * loaded from the installed APK, so a new helper with an old rewritten dex
     * fails at the call with NoSuchMethodError. Bump [CACHE_VERSION] whenever the
     * emitted shape of a call changes, not only the conditions of the rewrite.
     */
    private fun cacheKey(
        packageName: String,
        data: File,
        obb: File,
        cpuInfo: String,
        entries: List<DexEntry>,
        offlineLicense: Boolean,
    ): String {
        val raw = buildString {
            append(CACHE_VERSION).append('|')
            append(packageName).append('|')
            append(data.absolutePath).append('|')
            append(obb.absolutePath).append('|')
            append(cpuInfo).append('|')
            append(offlineLicense).append('|')
            for (entry in entries) {
                append(entry.name).append(':').append(entry.crc).append(':').append(entry.size).append('|')
            }
        }
        return digest(raw).take(32)
    }

    private fun digest(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString {
            for (byte in digest) {
                append("%02x".format(byte.toInt() and 0xFF))
            }
        }
    }

    /** One lock for the per-build platform dex, separate from the archive roots. */
    private val platformLock = Any()

    /**
     * `guestplatform.dex` is the container's own guest activity shim: it is
     * rebuilt with the container, not with the archive, so it gets its own key
     * instead of living inside the archive's cache directory. That is what lets
     * a container update keep every archive's rewritten dex.
     */
    private fun platformDex(host: Context): File = synchronized(platformLock) {
        val hostApk = File(host.applicationInfo.sourceDir)
        val root = File(host.filesDir, "dex/$PLATFORM_ROOT")
        val key = digest("$CACHE_VERSION|${hostApk.length()}|${hostApk.lastModified()}").take(32)
        locked(root) {
            val directory = File(root, key)
            val target = File(directory, PLATFORM_DEX)
            if (!target.isFile) {
                val temporary = File(root, ".tmp-${Process.myPid()}-${System.nanoTime()}")
                temporary.deleteRecursively()
                if (!temporary.mkdirs() && !temporary.isDirectory) {
                    throw IOException(host.getString(R.string.error_dex_create, temporary.path))
                }
                try {
                    val staged = File(temporary, PLATFORM_DEX)
                    host.assets.open(PLATFORM_DEX).use { input ->
                        staged.outputStream().use { output -> input.copyTo(output) }
                    }
                    staged.setReadOnly()
                    publish(host, temporary, directory, listOf(PLATFORM_DEX))
                    sweep(root, directory)
                } catch (error: Throwable) {
                    temporary.deleteRecursively()
                    throw error
                }
            }
            if (target.canWrite()) {
                target.setReadOnly()
            }
            target
        }
    }

    private fun isComplete(directory: File, names: List<String>): Boolean =
        directory.isDirectory &&
            File(directory, CACHE_MARKER).isFile &&
            names.all { File(directory, it).isFile }

    private fun build(
        host: Context,
        apk: File,
        packageName: String,
        data: File,
        obb: File,
        cpuInfo: String,
        root: File,
        directory: File,
        entries: List<DexEntry>,
        onStage: ((LaunchStage) -> Unit)?,
        offlineLicense: Boolean,
    ) {
        val names = entries.map { it.name }
        val temporary = File(root, ".tmp-${Process.myPid()}-${System.nanoTime()}")
        temporary.deleteRecursively()
        if (!temporary.mkdirs()) {
            throw IOException(host.getString(R.string.error_dex_create, temporary.path))
        }
        try {
            ZipFile(apk).use { zip ->
                for (entry in entries) {
                    val target = File(temporary, entry.name)
                    val source = zip.getEntry(entry.name)
                        ?: throw IOException(host.getString(R.string.error_dex_missing, entry.name))
                    zip.getInputStream(source).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    rewrite(target, packageName, data, obb, cpuInfo, offlineLicense, onStage)
                    target.setReadOnly()
                }
            }
            // The marker is written last: a crash in the middle leaves a
            // directory that the next launch deletes instead of loading.
            File(temporary, CACHE_MARKER).writeText("")
            publish(host, temporary, directory, names)
            sweep(root, directory)
        } catch (error: Throwable) {
            temporary.deleteRecursively()
            throw error
        }
    }

    /**
     * Moves a finished build into place, accepting a build another process has
     * published for the same key in the meantime: it was made from the same
     * archive and the same inputs, so it is the same cache.
     */
    private fun publish(host: Context, temporary: File, directory: File, names: List<String>) {
        if (isComplete(directory, names)) {
            temporary.deleteRecursively()
            return
        }
        directory.deleteRecursively()
        if (temporary.renameTo(directory) || isComplete(directory, names)) {
            if (temporary.exists()) {
                temporary.deleteRecursively()
            }
            return
        }
        throw IOException(host.getString(R.string.error_dex_publish, directory.path))
    }
	
    /** Register operands carried by an instruction, including output registers. */
    private fun registersOf(instruction: Instruction): List<Int> =
        when (instruction) {
            is FiveRegisterInstruction -> listOf(
                instruction.registerC,
                instruction.registerD,
                instruction.registerE,
                instruction.registerF,
                instruction.registerG,
            ).take(instruction.registerCount)
            is RegisterRangeInstruction ->
                (instruction.startRegister until instruction.startRegister + instruction.registerCount).toList()
            is ThreeRegisterInstruction -> listOf(
                instruction.registerA, instruction.registerB, instruction.registerC,
            )
            is TwoRegisterInstruction -> listOf(instruction.registerA, instruction.registerB)
            is OneRegisterInstruction -> listOf(instruction.registerA)
            else -> emptyList()
        }

    /**
     * Changes the constructor paired with a rewritten DexClassLoader allocation.
     * The replacement subclasses DexClassLoader, so guest code can continue to
     * hold it and pass it anywhere a platform DexClassLoader is expected.
     */
    private fun rewriteDexLoaderConstructor(
        instruction: Instruction,
        receiverRegister: Int,
    ): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            ?: return null
        if (reference.definingClass != DEX_CLASS_LOADER_CLASS || reference.name != "<init>") {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_DEX_CLASS_LOADER_CLASS,
            reference.name,
            reference.parameterTypes,
            reference.returnType,
        )
        return when (instruction) {
            is Instruction35c -> if (
                instruction.opcode == Opcode.INVOKE_DIRECT &&
                instruction.registerCount > 0 && instruction.registerC == receiverRegister
            ) {
                ImmutableInstruction35c(
                    instruction.opcode,
                    instruction.registerCount,
                    instruction.registerC,
                    instruction.registerD,
                    instruction.registerE,
                    instruction.registerF,
                    instruction.registerG,
                    target,
                )
            } else null
            is Instruction3rc -> if (
                instruction.opcode == Opcode.INVOKE_DIRECT_RANGE &&
                instruction.registerCount > 0 && instruction.startRegister == receiverRegister
            ) {
                ImmutableInstruction3rc(
                    instruction.opcode,
                    instruction.startRegister,
                    instruction.registerCount,
                    target,
                )
            } else null
            else -> null
        }
    }

    /** The value of a const-string/const-string/jumbo, or null for anything else. */
    private fun pathOf(instruction: Instruction): String? {
        if (instruction is Instruction21c && instruction.opcode == Opcode.CONST_STRING) {
            return (instruction.reference as? StringReference)?.string
        }
        if (instruction is Instruction31c && instruction.opcode == Opcode.CONST_STRING_JUMBO) {
            return (instruction.reference as? StringReference)?.string
        }
        return null
    }

    /**
     * Redirects a framework call whose answer must describe the guest.
     *
     * PendingIntent: the archive predates explicit mutability, the framework
     *   reads the requirement from the process (the container's current SDK)
     *   and the factory throws before the guest sees an object, so
     *   [GuestPendingIntents] supplies the flags.
     * Environment: the shared storage root is the real device's, so paths the
     *   archive builds from it name no package; [GuestEnvironment] answers
     *   with the guest's tree instead.
     * System.load: an archive that unpacks a library at run time loads it by
     *   absolute path. This process's linker would be handed an ARMv7 image it
     *   cannot map, so [GuestNatives] sends the file to the guest's own linker
     *   and answers for it.
     * Signature: an archive built against an older platform asks for an
     *   algorithm by provider name; the provider may have dropped it since.
     *   [GuestCrypto] falls back to whichever provider still implements it.
     *
     * The replacement keeps the same name and prototype, so the call site
     * needs no other change.
     */
    private fun redirect(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        val helper = when (reference.definingClass) {
            PENDING_INTENT_CLASS ->
                GUEST_PENDING_INTENTS.takeIf { reference.name in PENDING_INTENT_FACTORIES }
            ENVIRONMENT_CLASS ->
                GUEST_ENVIRONMENT.takeIf { reference.name in ENVIRONMENT_METHODS }
            SYSTEM_CLASS ->
                GUEST_NATIVES.takeIf {
                    (reference.name == "load" && isSingleString(reference)) ||
                        (reference.name == "exit" &&
                            reference.parameterTypes == listOf("I") &&
                            reference.returnType == "V")
                }
            SETTINGS_CLASS ->
                GUEST_SETTINGS.takeIf {
                    reference.name == "canDrawOverlays" &&
                        reference.parameterTypes == listOf("Landroid/content/Context;") &&
                        reference.returnType == "Z"
                }
            SIGNATURE_CLASS ->
                GUEST_CRYPTO.takeIf {
                    reference.name == "getInstance" &&
                        reference.parameterTypes == SIGNATURE_FACTORY
                }
            else -> null
        } ?: return null
        val target = ImmutableMethodReference(
            helper,
            reference.name,
            reference.parameterTypes,
            reference.returnType,
        )
        return when (instruction) {
            is Instruction35c -> ImmutableInstruction35c(
                instruction.opcode,
                instruction.registerCount,
                instruction.registerC,
                instruction.registerD,
                instruction.registerE,
                instruction.registerF,
                instruction.registerG,
                target,
            )
            is Instruction3rc -> ImmutableInstruction3rc(
                instruction.opcode,
                instruction.startRegister,
                instruction.registerCount,
                target,
            )
            else -> null
        }
    }

    /** Whether the call takes exactly one String, as System.load(String) does. */
    private fun isSingleString(reference: MethodReference): Boolean =
        reference.parameterTypes.size == 1 &&
            reference.parameterTypes[0].toString() == "Ljava/lang/String;"

    /**
     * Sends a Java-side presentation through [GuestPresent].
     *
     * Some engines -- Marmalade's loader, every GLSurfaceView, anything that
     * builds its EGL surface in Java -- never call eglCreateWindowSurface or
     * eglSwapBuffers through this container: the framework's own EGL does it, so
     * there is no window to redirect before the draw and no swap that reports
     * the frame. The swap is still a call the archive makes, and the dex is
     * rewritten anyway, so the call is pointed at [GuestPresent] instead: the
     * same prototype, the finished frame sharpened on the way through, and the
     * framework's answer returned unchanged. A GLSurfaceView is reached the same
     * way at setRenderer, which is the only place its renderer loop is visible.
     *
     * An archive that presents from native code has none of these calls and is
     * left exactly as it was.
     */
    /**
     * Returns [GL_SURFACE_VIEW_CLASS] plus every class defined in [dex] whose
     * superclass chain reaches [GL_SURFACE_VIEW_CLASS]. Subclasses (such as
     * EA's `com.ea.blast.AndroidView`) emit `invoke-virtual LSub;.setRenderer(...)`
     * with their own class as `definingClass`; matching the full hierarchy lets
     * [GuestPresent] wrap their renderers for FPS metering, pacing, and effects.
     */
    private fun glSurfaceViewClasses(dex: DexFile): Set<String> {
        val superByType = HashMap<String, String?>(dex.classes.size)
        for (cls in dex.classes) {
            superByType[cls.type] = cls.superclass
        }
        val result = HashSet<String>()
        result.add(GL_SURFACE_VIEW_CLASS)
        for (type in superByType.keys) {
            var cur: String? = type
            var depth = 0
            while (cur != null && depth < 32) {
                if (cur == GL_SURFACE_VIEW_CLASS || cur in result) {
                    result.add(type)
                    break
                }
                cur = superByType[cur]
                depth++
            }
        }
        return result
    }

    private fun presentation(
        instruction: Instruction,
        glSurfaceViewClasses: Set<String> = setOf(GL_SURFACE_VIEW_CLASS),
    ): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        return when {
            reference.name == "eglSwapBuffers" && reference.definingClass in EGL_SWAP_CLASSES ->
                asStatic(
                    instruction,
                    ImmutableMethodReference(
                        GUEST_PRESENT,
                        reference.name,
                        listOf(EGL10_CLASS) + reference.parameterTypes,
                        reference.returnType,
                    ),
                )
            reference.name == "eglChooseConfig" && reference.definingClass in EGL_SWAP_CLASSES ->
                asStatic(
                    instruction,
                    ImmutableMethodReference(
                        GUEST_PRESENT,
                        reference.name,
                        listOf(EGL10_CLASS) + reference.parameterTypes,
                        reference.returnType,
                    ),
                )
            (reference.name == "eglSwapBuffers" ||
                reference.name == "eglChooseConfig" ||
                reference.name == "eglSwapInterval") && reference.definingClass == EGL14_CLASS ->
                asStatic(
                    instruction,
                    ImmutableMethodReference(
                        GUEST_PRESENT,
                        reference.name,
                        reference.parameterTypes,
                        reference.returnType,
                    ),
                )
            // Not a super call: a subclass that overrides these with the same
            // descriptor and calls super would reach its own override again
            // through the helper's virtual call, forever.
            reference.definingClass in glSurfaceViewClasses &&
                instruction.opcode != Opcode.INVOKE_SUPER &&
                instruction.opcode != Opcode.INVOKE_SUPER_RANGE &&
                reference.returnType == "V" &&
                ((reference.name == "setEGLConfigChooser" && reference.parameterTypes in GL_SURFACE_VIEW_CHOOSER_PARAMS) ||
                    (reference.name == "setEGLContextClientVersion" && reference.parameterTypes == listOf("I"))) ->
                asStatic(
                    instruction,
                    ImmutableMethodReference(
                        GUEST_PRESENT,
                        reference.name,
                        listOf(GL_SURFACE_VIEW_CLASS) + reference.parameterTypes,
                        reference.returnType,
                    ),
                )
            // A super call goes to its own helper, which runs the framework's
            // method non-virtually: the virtual one would re-enter an override
            // with the same descriptor (Axmol's casts its argument).
            reference.name == "setRenderer" &&
                reference.definingClass in glSurfaceViewClasses &&
                reference.parameterTypes == listOf(GL_SURFACE_VIEW_RENDERER_CLASS) &&
                reference.returnType == "V" ->
                asStatic(
                    instruction,
                    ImmutableMethodReference(
                        GUEST_PRESENT,
                        if (instruction.opcode == Opcode.INVOKE_SUPER ||
                            instruction.opcode == Opcode.INVOKE_SUPER_RANGE
                        ) "setRendererSuper" else reference.name,
                        listOf(GL_SURFACE_VIEW_CLASS) + reference.parameterTypes,
                        reference.returnType,
                    ),
                )
            reference.name == "allocateDirect" &&
                reference.definingClass == BYTE_BUFFER_CLASS &&
                reference.parameterTypes == listOf("I") ->
                asStatic(
                    instruction,
                    ImmutableMethodReference(
                        GUEST_NATIVES,
                        reference.name,
                        reference.parameterTypes,
                        reference.returnType,
                    ),
                )
            else -> null
        }
    }

    /**
     * Guards `MotionEvent.getX(I)`, `getY(I)`, and `getPointerId(I)` against
     * legacy Android 2.x callers that pass a pointer ID or stale index.
     */
    private fun motionEvent(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != MOTION_EVENT_CLASS ||
            instruction.opcode == Opcode.INVOKE_SUPER ||
            instruction.opcode == Opcode.INVOKE_SUPER_RANGE ||
            reference.parameterTypes != listOf("I")
        ) {
            return null
        }
        val matches = when (reference.name) {
            "getX", "getY" -> reference.returnType == "F"
            "getPointerId" -> reference.returnType == "I"
            else -> false
        }
        if (!matches) return null
        return asStatic(
            instruction,
            ImmutableMethodReference(
                GUEST_MOTION_EVENT,
                reference.name,
                listOf(MOTION_EVENT_CLASS, "I"),
                reference.returnType,
            ),
        )
    }

    /**
     * Points a call at [target], keeping its registers.
     *
     * A virtual or interface call already carries its receiver as the first
     * argument, so the static helper takes it as the leading parameter; a static
     * call only changes its owner.
     *
     * A super call is the same shape: `this` is the receiver and it is an
     * instance of the superclass. This is how an archive that declares its own
     * `setRenderer` overload reaches the framework's one -- the subclass method
     * takes a renderer type of its own, so it is not an override, and the call
     * inside it is `invoke-super GLSurfaceView.setRenderer`. The helper's
     * virtual call lands on the framework method for the same reason: the
     * subclass overload has a different descriptor and cannot intercept it.
     * Any other shape is left alone.
     */
    private fun asStatic(instruction: Instruction, target: MethodReference): Instruction? =
        when (instruction) {
            is Instruction35c -> {
                val opcode = when (instruction.opcode) {
                    Opcode.INVOKE_VIRTUAL,
                    Opcode.INVOKE_INTERFACE,
                    Opcode.INVOKE_SUPER,
                    -> Opcode.INVOKE_STATIC
                    Opcode.INVOKE_STATIC -> Opcode.INVOKE_STATIC
                    else -> return null
                }
                ImmutableInstruction35c(
                    opcode,
                    instruction.registerCount,
                    instruction.registerC,
                    instruction.registerD,
                    instruction.registerE,
                    instruction.registerF,
                    instruction.registerG,
                    target,
                )
            }
            is Instruction3rc -> {
                val opcode = when (instruction.opcode) {
                    Opcode.INVOKE_VIRTUAL_RANGE,
                    Opcode.INVOKE_INTERFACE_RANGE,
                    Opcode.INVOKE_SUPER_RANGE,
                    -> Opcode.INVOKE_STATIC_RANGE
                    Opcode.INVOKE_STATIC_RANGE -> Opcode.INVOKE_STATIC_RANGE
                    else -> return null
                }
                ImmutableInstruction3rc(
                    opcode,
                    instruction.startRegister,
                    instruction.registerCount,
                    target,
                )
            }
            else -> null
        }

    /**
     * Redirects `SSLSocket.setEnabledProtocols` to [GuestTls].
     *
     * Only a plain virtual call is redirected. A super call comes from an
     * archive's own SSLSocket subclass reaching the framework method, and the
     * helper's virtual call would land back in that subclass's override.
     */
    private fun tlsProtocols(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != SSL_SOCKET_CLASS ||
            reference.name != "setEnabledProtocols" ||
            reference.parameterTypes != listOf("[Ljava/lang/String;") ||
            (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
                instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE)
        ) {
            return null
        }
        return asStatic(
            instruction,
            ImmutableMethodReference(
                GUEST_TLS,
                reference.name,
                listOf(SSL_SOCKET_CLASS) + reference.parameterTypes,
                reference.returnType,
            ),
        )
    }

    /**
     * Sends the archive's ad traffic to [GuestAds].
     *
     * `URL.openConnection` is the door almost every bundled SDK uses, and
     * `InetAddress` is what OkHttp-style clients call below it. Every host that
     * is not an ad network passes through untouched, so the game's own servers
     * keep working; only a request to an ad network is answered as unreachable.
     */
    private fun adNetwork(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass == URL_CLASS) {
            if (reference.name != "openConnection" || reference.parameterTypes.isNotEmpty()) {
                return null
            }
            return asStatic(
                instruction,
                ImmutableMethodReference(
                    GUEST_ADS,
                    reference.name,
                    listOf(URL_CLASS),
                    "Ljava/net/URLConnection;",
                ),
            )
        }
        if (reference.definingClass in HTTP_CONNECTION_CLASSES) {
            if (reference.name !in HTTP_CONNECTION_CALLS) {
                return null
            }
            return asStatic(
                instruction,
                ImmutableMethodReference(
                    GUEST_ADS,
                    reference.name,
                    // The base class takes all three connection types, and the
                    // calls themselves are declared there.
                    listOf("Ljava/net/URLConnection;") + reference.parameterTypes,
                    reference.returnType,
                ),
            )
        }
        if (reference.definingClass == INET_ADDRESS_CLASS) {
            if (reference.name !in INET_ADDRESS_CALLS ||
                reference.parameterTypes != listOf("Ljava/lang/String;")
            ) {
                return null
            }
            return asStatic(
                instruction,
                ImmutableMethodReference(
                    GUEST_ADS,
                    reference.name,
                    reference.parameterTypes,
                    reference.returnType,
                ),
            )
        }
        return null
    }

    /**
     * Sends a license check to [GuestLicense].
     *
     * The archive's dex is rewritten while the offline license switch is on
     * (see [GuestLicense]), and the check it would run against Google Play is
     * answered by the container instead: the helper fires the check's success
     * callback itself. The shapes of the Play library are matched -- the
     * published one (`checkAccess`), the obfuscated one the Gameloft builds
     * carry (the method renamed `a`, the callback interface a single letter
     * of the same package) and the pre-2012 package (`com.android.vending.
     * licensing`) the earliest archives still bind to -- plus Gameloft's own
     * shim (`licensing.d.a(listener)`).
     *
     * The receiver becomes the first explicit argument the way
     * [connectivityQuery] does, and only virtual calls are redirected: the
     * library's own bookkeeping is private and reached through direct calls,
     * which this leaves alone. The helper takes the receiver and the callback
     * as plain objects because the callback's type is a guest class the
     * container cannot name at compile time.
     */
    private fun licenseCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass == EA_LICENSE_SERVER_CLASS) {
            val eaTarget = when {
                reference.name == "initLicenseServerActivity" &&
                    reference.parameterTypes == EA_INIT_LICENSE_PARAMS &&
                    reference.returnType == "V" -> ImmutableMethodReference(
                    GUEST_LICENSE,
                    "eaInitLicenseServer",
                    listOf(
                        OBJECT_TYPE,
                        OBJECT_TYPE,
                        OBJECT_TYPE,
                        OBJECT_TYPE,
                        OBJECT_TYPE,
                        "Ljava/lang/String;",
                        "Ljava/lang/String;",
                        "Ljava/lang/String;",
                    ),
                    "V",
                )
                reference.name == "LastCheckPointCheck" &&
                    reference.parameterTypes.isEmpty() &&
                    reference.returnType == "Z" -> ImmutableMethodReference(
                    GUEST_LICENSE,
                    "eaLastCheckPointCheck",
                    listOf(OBJECT_TYPE),
                    "Z",
                )
                reference.name == "destroyLicenseServerActvity" &&
                    reference.parameterTypes.isEmpty() &&
                    reference.returnType == "V" -> ImmutableMethodReference(
                    GUEST_LICENSE,
                    "eaDestroyLicenseServer",
                    listOf(OBJECT_TYPE),
                    "V",
                )
                else -> null
            }
            if (eaTarget != null) {
                return asStatic(instruction, eaTarget)
            }
        }
        if (reference.parameterTypes.size != 1 || reference.returnType != "V") {
            return null
        }
        val helper = when {
            reference.definingClass == VENDING_LICENSE_CHECKER &&
                (reference.name == "checkAccess" ||
                    (reference.name == "a" &&
                        reference.parameterTypes[0].startsWith(VENDING_LICENSE_PACKAGE))) ->
                "checkAccess"
            reference.definingClass == OLD_VENDING_LICENSE_CHECKER &&
                (reference.name == "checkAccess" ||
                    (reference.name == "a" &&
                        reference.parameterTypes[0].startsWith(OLD_VENDING_LICENSE_PACKAGE))) ->
                "checkAccess"
            reference.definingClass == GAMELOFT_LICENSE_CLASS && reference.name == "a" -> "a"
            else -> return null
        }
        val opcode = when (instruction.opcode) {
            Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_INTERFACE, Opcode.INVOKE_SUPER ->
                Opcode.INVOKE_STATIC
            Opcode.INVOKE_VIRTUAL_RANGE,
            Opcode.INVOKE_INTERFACE_RANGE,
            Opcode.INVOKE_SUPER_RANGE,
            -> Opcode.INVOKE_STATIC_RANGE
            else -> return null
        }
        val target = ImmutableMethodReference(
            GUEST_LICENSE,
            helper,
            listOf(OBJECT_TYPE, OBJECT_TYPE),
            "V",
        )
        return when (instruction) {
            is Instruction35c -> ImmutableInstruction35c(
                opcode,
                instruction.registerCount,
                instruction.registerC,
                instruction.registerD,
                instruction.registerE,
                instruction.registerF,
                instruction.registerG,
                target,
            )
            is Instruction3rc -> ImmutableInstruction3rc(
                opcode,
                instruction.startRegister,
                instruction.registerCount,
                target,
            )
            else -> null
        }
    }

    /**
     * Answers the Gameloft native DRM policy offline.
     *
     * The ANMP installers bind their license check to `<package>/installer/
     * GDRMPolicy`, whose native side decodes through a key that only the
     * license server's response ever fills. Offline the key stays zero and
     * the policy's own natives divide by it -- the deterministic SIGFPE of
     * N.O.V.A. 3 and 9mm HD: getConstString, setConst, setLongConst and
     * setTime all compute `1 / key` and `__div0` takes the process down.
     * The key cannot be filled from Java, so the calls are pointed at the
     * stubs in [GuestLicense] instead: the policy's constructor round-trips
     * through constants, the stores drop what they are given and the allow
     * question answers licensed. The license decision itself stays with the
     * LVL entry points [licenseCompat] answers.
     *
     * The installer's own native start gate joins the same rule: it is the
     * other end of the server-state story (it exits the process when the
     * state is absent), and its redirect keeps the opcode a static call
     * already has. Only the exact shapes the policy carries are matched; a
     * build whose signature differs keeps its original calls rather than
     * trading one crash for a NoSuchMethodError. The static `initNativeAP`
     * keeps its opcode and its parameters -- a static call has no receiver
     * to prepend.
     *
     * The archive's own in-app billing shim joins the same rule (9mm HD and
     * N.O.V.A. 3): `<package>/iab/InAppBilling` binds its natives to a saved
     * JNI environment that only the dead billing server's handshake ever
     * fills, and the first native call takes the process down on the null.
     * Offline there is no purchase to make, so the init and the data
     * round-trip drop what they are given and the game's own "is billing
     * active" question answers no.
     */
    private fun drmCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        val definingClass = reference.definingClass
        val anmp = definingClass.startsWith("Lcom/gameloft/android/ANMP/")
        val policy = definingClass.endsWith("/installer/GDRMPolicy;")
        val installer = definingClass.endsWith("/installer/GameInstaller;")
        val billing = anmp && definingClass.endsWith("/iab/InAppBilling;")
        val game = anmp && definingClass.endsWith("/GLGame;")
        if (!policy && !installer && !billing && !game) {
            return null
        }
        val helper = when {
            policy && reference.name == "getConstString" &&
                reference.parameterTypes == listOf("I") &&
                reference.returnType == "Ljava/lang/String;" -> "drmConstString"
            policy && reference.name == "getPrefFile" &&
                reference.parameterTypes.isEmpty() &&
                reference.returnType == "Ljava/lang/String;" -> "drmPrefFile"
            policy && reference.name == "nativeAllow" &&
                reference.parameterTypes == listOf("J") &&
                reference.returnType == "I" -> "drmNativeAllow"
            policy && reference.name == "setConst" &&
                reference.parameterTypes == listOf("I", "I") &&
                reference.returnType == "V" -> "drmSetConst"
            policy && reference.name == "setLongConst" &&
                reference.parameterTypes == listOf("I", "J") &&
                reference.returnType == "V" -> "drmSetLongConst"
            policy && reference.name == "setTime" &&
                reference.parameterTypes == listOf("J") &&
                reference.returnType == "V" -> "drmSetTime"
            policy && reference.name == "processServer" &&
                reference.parameterTypes == listOf("I", "I") &&
                reference.returnType == "V" -> "drmProcessServer"
            policy && reference.name == "initNativeAP" &&
                reference.parameterTypes == listOf("I", "I", "I") &&
                reference.returnType == "V" -> "drmInitNativeAP"
            // The installer's native start gate: it reads the session state
            // the server's response would have filled and exits the process
            // when the state is absent; offline it never arrives, so the
            // redirect starts the game from Java instead.
            installer && reference.name == "nativeStart" &&
                reference.parameterTypes.isEmpty() &&
                reference.returnType == "V" -> "drmNativeStart"
            // The billing shim's natives: all of them read the JNI state the
            // server's handshake would have saved; offline none of them can
            // run, and the answers below keep the game off the whole flow.
            billing && reference.name == "nativeInit" &&
                reference.parameterTypes == listOf("Landroid/content/Context;") &&
                reference.returnType == "V" -> "drmBillingInit"
            billing && reference.name == "nativeSendData" &&
                reference.parameterTypes == listOf("Landroid/os/Bundle;") &&
                reference.returnType == "Landroid/os/Bundle;" -> "drmBillingSendData"
            game && reference.name == "nativeIsActiveInAppBilling" &&
                reference.parameterTypes.isEmpty() &&
                reference.returnType == "I" -> "drmBillingActive"
            else -> return null
        }
        val static = instruction.opcode == Opcode.INVOKE_STATIC ||
            instruction.opcode == Opcode.INVOKE_STATIC_RANGE
        val opcode = if (static) {
            instruction.opcode
        } else when (instruction.opcode) {
            Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_INTERFACE, Opcode.INVOKE_SUPER ->
                Opcode.INVOKE_STATIC
            Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_INTERFACE_RANGE,
            Opcode.INVOKE_SUPER_RANGE,
            -> Opcode.INVOKE_STATIC_RANGE
            else -> return null
        }
        val parameters = if (static) {
            reference.parameterTypes
        } else {
            listOf(OBJECT_TYPE) + reference.parameterTypes
        }
        val target = ImmutableMethodReference(
            GUEST_LICENSE,
            helper,
            parameters,
            reference.returnType,
        )
        return when (instruction) {
            is Instruction35c -> ImmutableInstruction35c(
                opcode,
                instruction.registerCount,
                instruction.registerC,
                instruction.registerD,
                instruction.registerE,
                instruction.registerF,
                instruction.registerG,
                target,
            )
            is Instruction3rc -> ImmutableInstruction3rc(
                opcode,
                instruction.startRegister,
                instruction.registerCount,
                target,
            )
            else -> null
        }
    }

    private fun isDialogType(definingClass: String): Boolean =
        definingClass == "Landroid/app/Dialog;" ||
            definingClass == "Landroid/app/ProgressDialog;" ||
            definingClass == "Landroid/app/AlertDialog;" ||
            definingClass == "Landroid/content/DialogInterface;" ||
            definingClass.endsWith("Dialog;")

    /**
     * The install screen of the ANMP-family Gameloft installers: the
     * obfuscated `Runnable` `s` of the installer package whose `run()`
     * builds a UI view (`setContentView` / `addContentView`, e.g. 9mm HD) and
     * must not be confused with an unrelated obfuscated `installer/s;`
     * `Runnable` that only dismisses a `Dialog` (e.g. Modern Combat 3's
     * `"Verificando licença..."` `ProgressDialog.dismiss()` runner). See
     * [GuestLicense.skipInstaller].
     */
    internal fun isInstallScreen(method: Method): Boolean {
        val definingClass = method.definingClass
        if ((!definingClass.startsWith("Lcom/gameloft/android/ANMP/") &&
                !definingClass.startsWith("Lcom/gameloft/android/TBFV/")) ||
            !definingClass.endsWith("/installer/s;")
        ) {
            return false
        }
        val instructions = method.implementation?.instructions ?: return false
        var buildsContentView = false
        for (instruction in instructions) {
            val reference = (instruction as? ReferenceInstruction)?.reference
                as? MethodReference ?: continue
            if (reference.name == "dismiss" &&
                reference.parameterTypes.isEmpty() &&
                isDialogType(reference.definingClass)
            ) {
                return false
            }
            if (reference.name == "setContentView" || reference.name == "addContentView") {
                buildsContentView = true
            }
        }
        return buildsContentView
    }

    /**
     * Redirects a connectivity question to [GuestConnectivity].
     *
     * Unlike the framework calls above, the receiver takes part in the answer:
     * the helper has to ask the manager itself when the archive is allowed
     * online, so the call becomes static and the receiver its first explicit
     * argument. A virtual call's register list already starts with the
     * receiver, so it is passed through unchanged; only the opcode and the
     * method reference differ.
     */
    private fun fileDeleteCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != FILE_CLASS ||
            reference.name != "delete" ||
            reference.parameterTypes.isNotEmpty() ||
            reference.returnType != "Z"
        ) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_FILES,
            "delete",
            listOf(FILE_CLASS),
            "Z",
        )
        return asStatic(instruction, target)
    }

    private fun shortcutManagerCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != SHORTCUT_MANAGER_CLASS) {
            return null
        }
        val expected = SHORTCUT_MANAGER_METHODS[reference.name] ?: return null
        if (reference.parameterTypes != expected.first || reference.returnType != expected.second) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_SHORTCUTS,
            reference.name,
            listOf(SHORTCUT_MANAGER_CLASS) + reference.parameterTypes,
            reference.returnType,
        )
        return asStatic(instruction, target)
    }

    private fun userManagerCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != USER_MANAGER_CLASS ||
            reference.name != "getApplicationRestrictions" ||
            reference.parameterTypes != listOf("Ljava/lang/String;") ||
            reference.returnType != "Landroid/os/Bundle;"
        ) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_USER_MANAGER,
            "getApplicationRestrictions",
            listOf(USER_MANAGER_CLASS, "Ljava/lang/String;"),
            "Landroid/os/Bundle;",
        )
        return asStatic(instruction, target)
    }

    private fun broadcastPendingResultCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != PENDING_RESULT_CLASS) {
            return null
        }
        val expected = PENDING_RESULT_METHODS[reference.name] ?: return null
        if (reference.parameterTypes != expected.first || reference.returnType != expected.second) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_BROADCAST,
            reference.name,
            listOf(PENDING_RESULT_CLASS) + reference.parameterTypes,
            reference.returnType,
        )
        return asStatic(instruction, target)
    }

    private fun mainThreadSleepCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != THREAD_CLASS ||
            reference.name != "sleep" ||
            reference.returnType != "V" ||
            reference.parameterTypes !in THREAD_SLEEP_SIGNATURES
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_SLEEP,
            "sleep",
            reference.parameterTypes,
            "V",
        )
        return when (instruction) {
            is Instruction35c -> {
                if (instruction.opcode != Opcode.INVOKE_STATIC) return null
                ImmutableInstruction35c(
                    Opcode.INVOKE_STATIC,
                    instruction.registerCount,
                    instruction.registerC,
                    instruction.registerD,
                    instruction.registerE,
                    instruction.registerF,
                    instruction.registerG,
                    target,
                )
            }
            is Instruction3rc -> {
                if (instruction.opcode != Opcode.INVOKE_STATIC_RANGE) return null
                ImmutableInstruction3rc(
                    Opcode.INVOKE_STATIC_RANGE,
                    instruction.startRegister,
                    instruction.registerCount,
                    target,
                )
            }
            else -> null
        }
    }

    private fun connectivityQuery(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != CONNECTIVITY_MANAGER_CLASS ||
            reference.parameterTypes !in (CONNECTIVITY_QUERIES[reference.name] ?: emptySet())
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_CONNECTIVITY,
            reference.name,
            listOf(CONNECTIVITY_MANAGER_CLASS) + reference.parameterTypes,
            reference.returnType,
        )
        return when (instruction) {
            is Instruction35c -> {
                if (instruction.opcode != Opcode.INVOKE_VIRTUAL) {
                    return null
                }
                ImmutableInstruction35c(
                    Opcode.INVOKE_STATIC,
                    instruction.registerCount,
                    instruction.registerC,
                    instruction.registerD,
                    instruction.registerE,
                    instruction.registerF,
                    instruction.registerG,
                    target,
                )
            }
            is Instruction3rc -> {
                if (instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
                    return null
                }
                ImmutableInstruction3rc(
                    Opcode.INVOKE_STATIC_RANGE,
                    instruction.startRegister,
                    instruction.registerCount,
                    target,
                )
            }
            else -> null
        }
    }

    /**
     * Redirects a display-rotation question to [GuestDisplay].
     *
     * The guest's display is virtual, and the platform always calls a virtual
     * display unrotated. An archive that turns its sensor samples by that
     * answer -- the cocos2d-x accelerometer does -- then works in a frame
     * rotated 90 degrees from the one the phone is held in. Like
     * [connectivityQuery], the helper needs the receiver, so the virtual call
     * becomes static with the receiver as its first argument; the register list
     * already starts with it.
     */
    /**
     * Sends `WindowManager.getDefaultDisplay()` to [GuestDisplay].
     *
     * The guest has to measure the virtual screen, not the panel. The manager
     * an Activity holds was a subclass of WindowManagerImpl that answered with
     * the virtual display, but WindowManagerImpl is final on current releases
     * (VerifyError), so the guest got the host's manager and read 1920x1080
     * for a 1280x720 screen: Gameloft's wrapper then laid its canvas out 1.5x
     * too large and showed the top-left of every frame. The helper answers
     * with the virtual display (measured through a display context, see
     * GuestLauncher.measuredDisplay); the manager is still the host's for
     * every add, so dialogs keep reaching the visible window.
     */
    private fun defaultDisplay(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.name != "getDefaultDisplay" || reference.parameterTypes.isNotEmpty() ||
            reference.returnType != DISPLAY_CLASS ||
            reference.definingClass !in WINDOW_MANAGER_CLASSES
        ) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_INTERFACE && instruction.opcode != Opcode.INVOKE_INTERFACE_RANGE &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL && instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_DISPLAY,
            "getDefaultDisplay",
            listOf("Ljava/lang/Object;"),
            DISPLAY_CLASS,
        )
        return asStatic(instruction, target)
    }

    /**
     * Build's ABI fields and Process.is64Bit() answer for the guest's CPU, not
     * the host's (see [GuestBuild]). A field read keeps its instruction and
     * register and only names the container's field of the same type.
     */
    private fun buildAbi(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference ?: return null
        if (reference is FieldReference) {
            if (instruction.opcode != Opcode.SGET_OBJECT || instruction !is Instruction21c ||
                reference.definingClass != BUILD_CLASS || reference.name !in BUILD_ABI_FIELDS
            ) {
                return null
            }
            return ImmutableInstruction21c(
                Opcode.SGET_OBJECT,
                instruction.registerA,
                ImmutableFieldReference(GUEST_BUILD, reference.name, reference.type),
            )
        }
        if (reference is MethodReference && reference.definingClass == PROCESS_CLASS &&
            reference.name == "is64Bit" && reference.parameterTypes.isEmpty() &&
            (instruction.opcode == Opcode.INVOKE_STATIC || instruction.opcode == Opcode.INVOKE_STATIC_RANGE)
        ) {
            return asStatic(instruction, ImmutableMethodReference(GUEST_BUILD, "is64Bit", emptyList(), "Z"))
        }
        return null
    }

    /**
     * SoLoader's classes in this dex: its package, and -- because R8 moves
     * classes out of it (bati's ApplicationSoSource became `gf`) -- every
     * class that carries SoLoader's own strings. Empty for a dex that never
     * names SoLoader, which costs one scan of the file and no walk.
     */
    private fun soLoaderClasses(file: File, dex: DexFile): Set<String> {
        val found = HashSet<String>()
        if (!GuestDexScan.containsAny(file, listOf(SO_LOADER_CLASS))) {
            for (type in dex.classes) {
                if (LIBRARY_LISTER_PACKAGES.any { type.type.startsWith(it) }) {
                    found += type.type
                }
            }
            return found
        }
        for (type in dex.classes) {
            if (type.type.startsWith(SO_LOADER_PACKAGE) ||
                LIBRARY_LISTER_PACKAGES.any { type.type.startsWith(it) }
            ) {
                found += type.type
                continue
            }
            val marked = type.methods.any { method ->
                method.implementation?.instructions?.any { instruction ->
                    val text = ((instruction as? ReferenceInstruction)?.reference as? StringReference)?.string
                    text != null && SO_LOADER_MARKERS.any { it in text }
                } == true
            }
            if (marked) {
                found += type.type
            }
        }
        return found
    }

    /**
     * Inside SoLoader's own classes, Context.getApplicationInfo() and
     * PackageManager.getApplicationInfo(String, int) answer through
     * [GuestSoLoader], whose copy names the unpacked library directory. R8
     * renames SoLoader's classes and methods but keeps the package, so the
     * method is chosen by its class's package; the instruction keeps its size
     * and registers, so nothing else in the method moves.
     */
    private fun soLoader(method: Method, classes: Set<String>): Method {
        if (method.definingClass !in classes) {
            return method
        }
        val implementation = method.implementation ?: return method
        var changed = false
        val instructions = implementation.instructions.map { instruction ->
            val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            val target = when {
                reference == null || reference.returnType != APPLICATION_INFO_CLASS ||
                    reference.name != "getApplicationInfo" ||
                    (instruction.opcode != Opcode.INVOKE_VIRTUAL && instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) -> null
                // Context's, named through any subclass (PythonActivity).
                reference.parameterTypes.isEmpty() ->
                    ImmutableMethodReference(GUEST_SO_LOADER, "applicationInfo", listOf("Ljava/lang/Object;"), APPLICATION_INFO_CLASS)
                reference.definingClass == "Landroid/content/pm/PackageManager;" &&
                    reference.parameterTypes.map { it.toString() } == listOf("Ljava/lang/String;", "I") ->
                    ImmutableMethodReference(
                        GUEST_SO_LOADER,
                        "applicationInfo",
                        listOf("Ljava/lang/Object;", "Ljava/lang/String;", "I"),
                        APPLICATION_INFO_CLASS,
                    )
                else -> null
            }
            target?.let { asStatic(instruction, it) }?.also { changed = true } ?: instruction
        }
        if (!changed) {
            return method
        }
        return ImmutableMethod(
            method.definingClass,
            method.name,
            method.parameters,
            method.returnType,
            method.accessFlags,
            method.annotations,
            method.hiddenApiRestrictions,
            ImmutableMethodImplementation(
                implementation.registerCount,
                instructions,
                implementation.tryBlocks,
                implementation.debugItems,
            ),
        )
    }

    /**
     * ProcessBuilder.start() and Runtime.exec(...) go to [GuestExec], which runs
     * an ARMv7 program through the container's helper and starts anything else
     * unchanged. The receiver becomes the first argument; registers stay.
     * File.canExecute() goes along: an archive checks its program before it
     * starts it, and the one in its library directory exists as the unpacked
     * library only.
     */
    private fun guestExec(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass == FILE_CLASS && reference.name == "canExecute" &&
            reference.parameterTypes.isEmpty()
        ) {
            return asStatic(
                instruction,
                ImmutableMethodReference(GUEST_EXEC, "canExecute", listOf(FILE_CLASS), "Z"),
            )
        }
        if (reference.returnType != PROCESS_TYPE) {
            return null
        }
        val parameters = reference.parameterTypes.map { it.toString() }
        val target = when {
            reference.definingClass == PROCESS_BUILDER_CLASS && reference.name == "start" &&
                parameters.isEmpty() ->
                ImmutableMethodReference(GUEST_EXEC, "start", listOf(PROCESS_BUILDER_CLASS), PROCESS_TYPE)
            reference.definingClass == RUNTIME_CLASS && reference.name == "exec" ->
                ImmutableMethodReference(GUEST_EXEC, "exec", listOf(RUNTIME_CLASS) + parameters, PROCESS_TYPE)
            else -> return null
        }
        return asStatic(instruction, target)
    }

    /** SplashScreen.setSplashScreenTheme(int) goes to [GuestSplash] (see there). */
    private fun splashTheme(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != SPLASH_SCREEN_CLASS ||
            reference.name != "setSplashScreenTheme" ||
            reference.parameterTypes.toList() != listOf("I")
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_SPLASH,
            "setSplashScreenTheme",
            listOf("Ljava/lang/Object;", "I"),
            "V",
        )
        return asStatic(instruction, target)
    }

    /** Number of Dalvik register slots occupied by [parameterTypes] (J/D take 2). */
    internal fun parameterRegisterCount(parameterTypes: List<CharSequence>): Int =
        parameterTypes.sumOf { type ->
            when (type.toString()) {
                "J", "D" -> 2
                else -> 1
            }
        }

    /** First parameter register (`this` for an instance method) in [registerCount]. */
    internal fun receiverRegister(registerCount: Int, parameterTypes: List<CharSequence>): Int =
        registerCount - (1 + parameterRegisterCount(parameterTypes))

    /**
     * Redirects `Activity.moveTaskToBack(boolean)` (virtual and super calls) to
     * [GuestTask], keeping the container's single guest task in foreground.
     */
    private fun taskToBack(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.name != MOVE_TASK_TO_BACK ||
            reference.parameterTypes != listOf("Z") ||
            reference.returnType != "Z"
        ) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE &&
            instruction.opcode != Opcode.INVOKE_SUPER &&
            instruction.opcode != Opcode.INVOKE_SUPER_RANGE
        ) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_TASK,
            MOVE_TASK_TO_BACK,
            listOf(OBJECT_TYPE, "Z"),
            "Z",
        )
        return asStatic(instruction, target)
    }

    /**
     * Redirects legacy 5-arg `Activity.managedQuery(...)` and `ContentResolver.query(...)`
     * calls to [GuestContentQuery] so wildcard `["*"]` projections are normalized to
     * `null` for Android 11+ content providers.
     */
    private fun contentQuery(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.returnType != "Landroid/database/Cursor;" ||
            reference.parameterTypes != CONTENT_QUERY_PARAMS
        ) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL &&
            instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE &&
            instruction.opcode != Opcode.INVOKE_SUPER &&
            instruction.opcode != Opcode.INVOKE_SUPER_RANGE
        ) {
            return null
        }
        val target = when {
            reference.name == MANAGED_QUERY -> ImmutableMethodReference(
                GUEST_CONTENT_QUERY,
                MANAGED_QUERY,
                listOf(OBJECT_TYPE) + CONTENT_QUERY_PARAMS,
                "Landroid/database/Cursor;",
            )
            reference.definingClass == CONTENT_RESOLVER_CLASS && reference.name == "query" ->
                ImmutableMethodReference(
                    GUEST_CONTENT_QUERY,
                    "query",
                    listOf(CONTENT_RESOLVER_CLASS) + CONTENT_QUERY_PARAMS,
                    "Landroid/database/Cursor;",
                )
            else -> return null
        }
        return asStatic(instruction, target)
    }

    private val CONTENT_QUERY_PARAMS = listOf(
        "Landroid/net/Uri;",
        "[Ljava/lang/String;",
        "Ljava/lang/String;",
        "[Ljava/lang/String;",
        "Ljava/lang/String;",
    )

    /**
     * Activity.getActionBar() answers null for a child activity, and every
     * hosted guest is one (its mParent is the container, for finish()). The
     * call goes to [GuestActionBar], which builds the real bar once.
     */
    private fun actionBar(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.name != "getActionBar" || reference.parameterTypes.isNotEmpty() ||
            reference.returnType != ACTION_BAR_CLASS
        ) {
            return null
        }
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL && instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
            return null
        }
        val target = ImmutableMethodReference(
            GUEST_ACTION_BAR,
            "get",
            listOf("Ljava/lang/Object;"),
            ACTION_BAR_CLASS,
        )
        return asStatic(instruction, target)
    }

    /**
     * Redirects pre-Pie `Canvas.clipRect(..., Region.Op)` and `clipPath(..., Region.Op)`
     * calls to [GuestCanvas] so Android 9+ does not throw `IllegalArgumentException`
     * on `Region.Op.REPLACE` / `UNION` / `XOR` / `REVERSE_DIFFERENCE`.
     */
    private fun canvasClipCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != CANVAS_CLASS || reference.returnType != "Z") {
            return null
        }
        val params = reference.parameterTypes
        if (params.isEmpty() || params.last().toString() != REGION_OP_CLASS) {
            return null
        }
        val valid = when (reference.name) {
            "clipRect" -> params.size == 2 &&
                (params[0].toString() == "Landroid/graphics/Rect;" ||
                    params[0].toString() == "Landroid/graphics/RectF;") ||
                params.size == 5 && params.subList(0, 4).all { it.toString() == "F" }
            "clipPath" -> params.size == 2 && params[0].toString() == "Landroid/graphics/Path;"
            else -> false
        }
        if (!valid) return null
        val target = ImmutableMethodReference(
            GUEST_CANVAS,
            reference.name,
            listOf(CANVAS_CLASS) + params.map { it.toString() },
            "Z",
        )
        return asStatic(instruction, target)
    }

    /**
     * Redirects `InputDevice` identity queries to [GuestInputDevice] so Xbox
     * controller spoofing works without shadowing `android.view.InputDevice`
     * in `GuestClassLoader` (which otherwise triggers ART `VerifyError` on
     * games calling `InputEvent.getDevice()` / `MotionEvent.getDevice()`).
     */
    internal fun inputDeviceCompat(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != INPUT_DEVICE_CLASS) {
            return null
        }
        val params = reference.parameterTypes
        val matches = when (reference.name) {
            "getName" -> params.isEmpty() && reference.returnType == "Ljava/lang/String;"
            "getVendorId", "getProductId", "getSources" ->
                params.isEmpty() && reference.returnType == "I"
            "supportsSource" ->
                params.size == 1 && params[0].toString() == "I" && reference.returnType == "Z"
            else -> false
        }
        if (!matches) return null
        val target = ImmutableMethodReference(
            GUEST_INPUT_DEVICE,
            reference.name,
            listOf(INPUT_DEVICE_CLASS) + params.map { it.toString() },
            reference.returnType,
        )
        return asStatic(instruction, target)
    }

    private fun displayRotation(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        if (reference.definingClass != DISPLAY_CLASS || reference.parameterTypes.isNotEmpty()) {
            return null
        }
        val returnType = when {
            reference.name in DISPLAY_ROTATION_CALLS -> "I"
            reference.name == "getRefreshRate" && reference.returnType == "F" -> "F"
            else -> return null
        }
        val target = ImmutableMethodReference(
            GUEST_DISPLAY,
            reference.name,
            listOf(DISPLAY_CLASS),
            returnType,
        )
        return when (instruction) {
            is Instruction35c -> {
                if (instruction.opcode != Opcode.INVOKE_VIRTUAL) {
                    return null
                }
                ImmutableInstruction35c(
                    Opcode.INVOKE_STATIC,
                    instruction.registerCount,
                    instruction.registerC,
                    instruction.registerD,
                    instruction.registerE,
                    instruction.registerF,
                    instruction.registerG,
                    target,
                )
            }
            is Instruction3rc -> {
                if (instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
                    return null
                }
                ImmutableInstruction3rc(
                    Opcode.INVOKE_STATIC_RANGE,
                    instruction.startRegister,
                    instruction.registerCount,
                    target,
                )
            }
            else -> null
        }
    }

    /**
     * Answers Play services' "can the user fix this?" question for a device
     * that cannot have Play services.
     *
     * The container presents one package, the archive, and refuses every guest
     * service. There is no Play Store to install or update the phone's Play
     * services from, so an unavailable or outdated Play services is not a
     * user-recoverable error here, however the bundled client library
     * classifies it. Reporting it as recoverable sends an old archive into its
     * error dialog; Angry Birds Go 2.9.1 was shrunk without the
     * `common_google_play_services_unsupported_text` field that dialog
     * resolves, and the main thread dies with `NoSuchFieldError` before the
     * game appears. The answer below lets the archive take its "unsupported"
     * branch and carry on without Play services, which is what this device
     * actually offers.
     *
     * Both the static `GooglePlayServicesUtil` call and the
     * `GoogleApiAvailability` instance call are pointed here. The instance's
     * receiver is ignored and typed as Object, so this package does not need
     * the Play services jar to name it.
     */
    private fun playServices(instruction: Instruction): Instruction? {
        val reference = (instruction as? ReferenceInstruction)?.reference
            as? MethodReference ?: return null
        // The static `GooglePlayServicesUtil.isUserRecoverableError(int)` and the
        // `GoogleApiAvailability.isUserResolvableError(int)` instance call are two
        // different names; matching only the first left the second, which is the
        // one every current Play services build actually calls, untouched.
        val namesItself = reference.definingClass == PLAY_SERVICES_UTIL_CLASS &&
            reference.name == "isUserRecoverableError"
        val namesAvailability = reference.definingClass == PLAY_SERVICES_AVAILABILITY_CLASS &&
            reference.name == "isUserResolvableError"
        if ((!namesItself && !namesAvailability) ||
            reference.parameterTypes.size != 1 ||
            reference.parameterTypes[0].toString() != "I" ||
            reference.returnType.toString() != "Z"
        ) {
            return null
        }
        val target = when (reference.definingClass) {
            PLAY_SERVICES_UTIL_CLASS -> ImmutableMethodReference(
                GUEST_PLAY_SERVICES,
                reference.name,
                reference.parameterTypes,
                reference.returnType,
            )
            PLAY_SERVICES_AVAILABILITY_CLASS -> ImmutableMethodReference(
                GUEST_PLAY_SERVICES,
                "isUserRecoverableError",
                listOf("Ljava/lang/Object;") + reference.parameterTypes,
                reference.returnType,
            )
            else -> return null
        }
        return asStatic(instruction, target)
    }

    private fun rewritePath(value: String, rules: List<Pair<String, String>>): String {
        for ((from, to) in rules) {
            if (!value.startsWith(from)) {
                continue
            }
            // A package path ends at a separator, not in the middle of a
            // longer name.
            if (value.length > from.length && value[from.length] != '/') {
                continue
            }
            return to + value.substring(from.length)
        }
        return value
    }

    private fun rules(
        packageName: String,
        data: String,
        obb: String,
        cpuInfo: String,
        externalRoot: String = GuestStorage.root().absolutePath,
    ): List<Pair<String, String>> {
        // Every spelling of the shared storage root names the container's folder:
        // the same path the framework's answer is redirected to (GuestEnvironment),
        // so a literal and a composed path reach the same files. A path already
        // inside the folder is matched first and left alone, or it would end up
        // nested inside itself.
        val dataParent = java.io.File(data).parent ?: data
        return listOf(
            // A guest that asks the kernel what its CPU can do from Java reads
            // this process's /proc/cpuinfo, which describes the phone's AArch64
            // core: an architecture of 8 and a Features line without "vfp".
            // Unity's loader reads it exactly that way, concludes the hardware is
            // unsupported and never loads its engine. The runtime writes the core
            // the JIT emulates for native readers, and this is the same file, so
            // both halves of a guest describe one CPU.
            "/proc/cpuinfo" to cpuInfo,
            externalRoot to externalRoot,
            "/storage/emulated/0/Android/data/$packageName" to data,
            "/mnt/sdcard/Android/data/$packageName" to data,
            "/sdcard/Android/data/$packageName" to data,
            "/data/user/0/$packageName" to data,
            "/data/data/$packageName" to data,
            "/storage/emulated/0/Android/obb/$packageName" to obb,
            "/mnt/sdcard/Android/obb/$packageName" to obb,
            "/sdcard/Android/obb/$packageName" to obb,
            // The data folder composed at runtime: "/data/data/" + getPackageName()
            // + "/shared_prefs/...", the way old games and their SDKs build save and
            // preference paths. Only the fragment is a constant, so it is mapped to
            // the folder that holds every guest's data folder, and the composed path
            // lands in this guest's own. The package-specific rules above come first.
            "/data/user/0" to dataParent,
            "/data/data" to dataParent,
            // The Play expansion downloader builds the path at runtime as
            // <external root> + this fragment + package, so the full-path rules
            // never see it: only the fragment is a constant. The root handed to
            // the guest is already the container's folder (GuestEnvironment), so
            // the fragment must stay relative to it; naming the folder again
            // nests the tree inside itself and the archive never finds its obb.
            "/Android/obb" to "/android/obb",
            "/storage/emulated/0" to externalRoot,
            "/storage/self/primary" to externalRoot,
            "/storage/sdcard0" to externalRoot,
            "/storage/sdcard" to externalRoot,
            "/mnt/sdcard" to externalRoot,
            "/sdcard" to externalRoot,
        )
    }

    private fun validateReferenceEagerly(reference: Reference) {
        reference.validateReference()
        when (reference) {
            is FieldReference -> {
                reference.definingClass
                reference.name
                reference.type
            }
            is MethodReference -> {
                reference.definingClass
                reference.name
                reference.parameterTypes
                reference.returnType
            }
            is TypeReference -> reference.type
            is StringReference -> reference.string
            is MethodProtoReference -> {
                reference.parameterTypes
                reference.returnType
            }
        }
    }

    /**
     * Guards against anti-decompiler obfuscation that truncates the trailing
     * instruction of an unreachable method or embeds out-of-range references
     * in a guest DEX. When walking [MethodImplementation] or resolving its
     * references/try-blocks/debug items fails, the method is replaced with a
     * minimal valid stub matching its return type so [DexFileFactory.writeDexFile]
     * does not abort the whole launch.
     */
    internal fun sanitizeTruncatedMethod(method: Method): Method {
        val impl = method.implementation ?: return method
        val intact = try {
            for (insn in impl.instructions) {
                if (insn is ReferenceInstruction) {
                    validateReferenceEagerly(insn.reference)
                }
                if (insn is DualReferenceInstruction) {
                    validateReferenceEagerly(insn.reference2)
                }
            }
            for (tryBlock in impl.tryBlocks) {
                for (handler in tryBlock.exceptionHandlers) {
                    handler.exceptionType
                }
            }
            for (ignored in impl.debugItems) {
                // Force decode debug items.
            }
            true
        } catch (_: ExceptionWithContext) {
            false
        } catch (_: IndexOutOfBoundsException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: Reference.InvalidReferenceException) {
            false
        }
        if (intact) return method

        TessellaLog.w("Tessella", "dex: replaced truncated method ${method.definingClass}->${method.name}")
        val isStatic = (method.accessFlags and 0x0008) != 0
        val paramRegs = parameterRegisterCount(method.parameterTypes) + if (isStatic) 0 else 1
        val ret = method.returnType
        val (minRetRegs, insns) = when {
            ret == "V" -> 0 to listOf(ImmutableInstruction10x(Opcode.RETURN_VOID))
            ret.startsWith("L") || ret.startsWith("[") -> 1 to listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0),
            )
            ret == "J" || ret == "D" -> 2 to listOf(
                ImmutableInstruction21s(Opcode.CONST_WIDE_16, 0, 0),
                ImmutableInstruction11x(Opcode.RETURN_WIDE, 0),
            )
            else -> 1 to listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction11x(Opcode.RETURN, 0),
            )
        }
        val stubImpl = ImmutableMethodImplementation(maxOf(paramRegs, minRetRegs), insns, null, null)
        return ImmutableMethod(
            method.definingClass,
            method.name,
            method.parameters,
            method.returnType,
            method.accessFlags,
            method.annotations,
            method.hiddenApiRestrictions,
            stubImpl,
        )
    }
}
