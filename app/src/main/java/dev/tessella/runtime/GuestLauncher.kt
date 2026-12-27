package dev.tessella.runtime

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.Instrumentation
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Region
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.FrameLayout
import dalvik.system.DexClassLoader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URL
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.math.min

/**
 * Runs an APK's Java part inside this process.
 *
 * The dex is loaded with DexClassLoader; the launchable Activity is instantiated
 * and given the pieces Activity.attach() would normally give it: a base context
 * whose resources come from the archive, a PhoneWindow, the application, the
 * main thread, the host's window token. The guest's decor view is then placed
 * into the host Activity's own content, so both windows share one real
 * ViewRootImpl and the framework handles drawing and touch.
 *
 * Activity.attach itself is not used: it is hidden and its parameter list changes
 * between releases. Everything here is either public API or a field that a
 * container has to set anyway.
 *
 * The guest sees a virtual display sized after the application's own era (see
 * [virtualSize]) unless a size was chosen in Settings, not the physical one.
 * Old games read the display size to lay
 * out their interface and then compare raw touch coordinates against it, so both
 * have to agree, and the physical screen of a current phone is far too tall for
 * them. The guest's picture is scaled to fit and the leftover space is left
 * black; touches are translated back into the virtual space.
 *
 * The app must be debuggable: fields like Activity.mWindow and the PhoneWindow
 * class are non-SDK interfaces, and Android only lets a debuggable process reach
 * them.
 */
class GuestLauncher(private val host: Activity) {

    /**
     * DexClassLoader over the archive's dex files, plus the archive itself as a
     * source of class-path resources.
     *
     * Old games (Doodle Jump included) read their game data with
     * Class.getResourceAsStream("/assets/data/..."), which asks the defining
     * class loader, not the package's AssetManager. A plain DexClassLoader only
     * looks at its parent and at the extracted dex directory, so those lookups
     * have to be answered from the APK's zip.
     */
    private class GuestClassLoader(
        dexPath: String,
        optimizedDirectory: String,
        libraryPath: String?,
        parent: ClassLoader,
        private val apkPath: String,
        private val hostImage: Boolean,
    ) : DexClassLoader(dexPath, optimizedDirectory, libraryPath, parent) {
        private val archive: String = File(apkPath).toURI().toURL().toString()

        /**
         * An archive whose activity derives from NativeActivity expects the
         * platform class to own the native side. The platform class only knows
         * how to dlopen an arm64 library, which an armeabi-v7a archive does not
         * have, so the container ships its own: a dex next to the archive's that
         * defines android.app.NativeActivity. The runtime insists that the
         * loader resolves the name to the very class it is defining, so the
         * parent has to be skipped here and the class defined by this loader.
         */
        private fun loadStandInClass(
            name: String,
            resolve: Boolean,
            onDefined: (() -> Unit)? = null,
        ): Class<*>? {
            synchronized(this) {
                findLoadedClass(name)?.let { loaded ->
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
                val loaded = runCatching { findClass(name) }.getOrNull() ?: return null
                if (resolve) {
                    resolveClass(loaded)
                }
                onDefined?.invoke()
                return loaded
            }
        }

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            // Both names have to come from this dex rather than from the
            // platform: the platform's NativeActivity cannot host an arm32
            // library, and the platform's TelephonyManager refuses to answer a
            // process that targets a current SDK (see the class itself).
            if (name == NATIVE_ACTIVITY || name == TELEPHONY_MANAGER) {
                return loadStandInClass(name, resolve) ?: findClass(name)
            }
            // The container also carries a stand-in for the NVIDIA system class
            // a native library looks up by name. An emulated archive keeps its
            // own copy: its native methods belong to the library that runs in
            // the guest world. A 64-bit archive's library runs here instead,
            // and its copy is the wrong answer -- those methods wait for vendor
            // services this device does not have -- so the stand-in wins.
            if (name == NVSI_UTIL && !hostImage) {
                loadStandInClass(name, resolve)?.let { return it }
            }
            // Xbox controller spoofing is handled via DEX rewriting into
            // dev.tessella.runtime.GuestInputDevice so android.view.InputDevice always
            // resolves to the single boot-classloader type (avoiding ART
            // VerifyError when games call InputEvent.getDevice()).
            // The console-era archives build their shop, news and live screens
            // out of a WebView, and the installer reads the user agent off one
            // from whatever thread it runs on; the platform's WebView answers
            // that with an IllegalStateException that takes the process down.
            // The platform dex carries a stand-in that exists, accepts its
            // configuration and stays blank, which is what a device without
            // the game's servers shows anyway. A plain DexClassLoader delegates
            // parent-first, so the framework would always win the name; this
            // package is the exception the stand-ins need.
            if (name.startsWith(WEBKIT_PACKAGE)) {
                loadStandInClass(name, resolve) {
                    TessellaLog.i(TAG, "guest class $name: the platform dex stand-in")
                }?.let { return it }
            }
            if (name.startsWith(CONTAINER_PACKAGE)) {
                return super.loadClass(name, resolve)
            }
            // <uses-library android:name="org.apache.http.legacy"/> attaches
            // the real legacy Apache HTTP jar to `parent` (PathClassLoader),
            // not to BootClassLoader (`platformLoader`). APKs targeting API
            // 23+ often bundle compile-time `Stub!` copies of org.apache.http.*
            // that throw `RuntimeException("Stub!")` if loaded via `findClass`
            // first. Delegate `org.apache.http.*` to `parent` first and fall
            // back to `findClass` only when `parent` does not carry the class
            // (e.g. bundled add-ons like httpmime).
            if (shouldDelegateLegacyApacheFirst(name)) {
                return synchronized(this) {
                    loadParentFirstWithGuestFallback(
                        name,
                        findLoaded = ::findLoadedClass,
                        loadParent = { parent.loadClass(it) },
                        findGuest = ::findClass,
                    )
                }
            }
            // An installed application's loader has only the platform above
            // it. The container's loader, the parent here, also carries the
            // container's own androidx, Kotlin and Compose, and asking it first
            // handed the guest those copies in place of the ones in its dex:
            // R8 had made SoftwareKeyboardControllerCompat$Impl30 a subclass of
            // androidx.transition.Transition$1 in Arx Libertatis, the
            // container's copy is not, and the verifier rejected the guest's
            // class. The platform answers first, then the archive, and the
            // container last, for the classes the dex rewrite points the
            // guest at and for shared libraries it does not carry.
            findLoadedClass(name)?.let { return it }
            try {
                return platformLoader.loadClass(name)
            } catch (_: ClassNotFoundException) {
            }
            try {
                return findClass(name)
            } catch (_: ClassNotFoundException) {
            }
            return parent.loadClass(name)
        }

        /** The boot class loader: the last ancestor of the container's loader. */
        private val platformLoader: ClassLoader =
            generateSequence(parent) { it.parent }.last()

        /**
         * Every file entry of the archive, read once. Class-path resources are
         * not only under assets/: a Java engine packed as a jar (libGDX and
         * Arc, Mindustry's) keeps shaders and data at the archive's root, as
         * any jar does, and reads them through this loader.
         */
        private val entries: Set<String> by lazy {
            runCatching {
                ZipFile(apkPath).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory && !it.name.endsWith(".dex") }
                        .map { it.name }
                        .toHashSet()
                }
            }.getOrDefault(emptySet())
        }

        override fun findResource(name: String): URL? {
            val entry = name.removePrefix("/")
            if (entry in entries) {
                return URL("jar:$archive!/$entry")
            }
            return super.findResource(name)
        }

        override fun findResources(name: String): java.util.Enumeration<URL> {
            val own = findResource(name) ?: return super.findResources(name)
            val all = mutableListOf(own)
            super.findResources(name).asSequence().filterTo(all) { it != own }
            return java.util.Collections.enumeration(all)
        }

        /**
         * The platform runs a library's JNI_OnLoad when System.loadLibrary
         * loads it, after the archive's Java code has set up the state the
         * entry reads. The stand-ins here are empty files, so the archive's own
         * entry is run now, at that same point; a library without one passes
         * through untouched.
         */
        override fun findLibrary(name: String): String? {
            // The monitor libraryLoaded needs; Runtime.loadLibrary0 already holds it.
            synchronized(Runtime.getRuntime()) { GuestNatives.libraryLoaded(name) }
            return super.findLibrary(name)
        }
    }

    /** A configuration context of a guest: the guest context with other resources. */
    private class ConfiguredGuestContext(
        base: Context,
        private val configured: Resources,
    ) : ContextWrapper(base) {
        override fun getResources(): Resources = configured

        override fun getAssets(): android.content.res.AssetManager = configured.assets
    }

    private class GuestContext(
        base: Context,
        private val guestResources: Resources,
        private val guestLoader: ClassLoader,
        private val guestApkPath: String,
        private val guestArchive: android.content.pm.ApplicationInfo?,
        private val guestProviders: Array<android.content.pm.ProviderInfo>?,
        private val guestLibraryDir: String?,
        private val guestDisplay: Display,
        private val guestPackage: String,
        private val startGuest: (Intent) -> Boolean,
        private val nativeHost: Boolean = false,
        private val autoServicesFramework: Boolean = false,
    ) : ContextWrapper(base) {
        private var guestTheme: Resources.Theme? = null

        /**
         * The Application of this guest process, once it exists.
         *
         * On a device getApplicationContext() answers with the Application
         * itself, whatever context of the process it is asked on. The base
         * context has to exist before the Application is created, so this
         * stays unset until guestApplication below publishes it.
         */
        var guestApplication: Application? = null
        var activeActivityProvider: (() -> Activity?)? = null

        /** One line per call and target: a retry loop must not flood the log. */
        private val refusedServiceCalls: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()

        /**
         * Package queries from a guest describe the archive, not the container:
         * an SDK reads its own <meta-data> and its own version through this, and
         * the platform would answer both from the container's manifest.
         */
        private val guestPackageManager: GuestPackageManager by lazy {
            GuestPackageManager(
                baseContext.packageManager,
                guestArchive,
                guestApkPath,
                guestResources,
                guestLibraryDir,
                baseContext.packageName,
                GuestServicesFramework.shown(baseContext, guestPackage) || autoServicesFramework,
                GuestStorage.dataDir(guestPackage).absolutePath,
            )
        }

        override fun getPackageManager(): android.content.pm.PackageManager = guestPackageManager

        /**
         * The providers the archive declares in its own manifest, hosted in
         * this process (see GuestContentProviders).
         *
         * The platform never installs a guest archive, so its providers are not
         * in the system's registry and a resolver call for one of its own
         * authorities ends in `IllegalArgumentException: Unknown URL`. Piano
         * Tiles 2 queries its provider from the main thread while the engine
         * starts, and the exception ends the activity before the first frame.
         */
        private val guestContentProviders: GuestContentProviders by lazy {
            GuestContentProviders(this, guestLoader, guestPackage, guestProviders)
        }

        /** See GuestContentProviders.installAll. */
        fun installProviders(processName: String) = guestContentProviders.installAll(processName)

        /**
         * The services the archive declares, hosted in this process (see
         * GuestServices).
         *
         * The platform never installs a guest archive, so a bind or a start for
         * one of its own services cannot be routed anywhere and answers like a
         * call for a package that is absent. Resident Evil 4 asks its own
         * downloader service to fetch the expansion file and never starts the
         * download while that service does not exist.
         *
         * Created on first use and forgotten with the session: a service is
         * part of the guest world, not of the container.
         */
        private var guestServicesHosted: GuestServices? = null

        private val guestServices: GuestServices
            get() = guestServicesHosted ?: GuestServices(
                this,
                guestLoader,
                guestPackage,
                application = { guestApplication },
                resolveImplicit = { intent -> resolveImplicitGuestService(intent) },
            ).also { guestServicesHosted = it }

        /**
         * Resolves an implicit Service intent (common in pre-Lollipop APKs)
         * against the guest manifest without hitting Android's API 21+
         * IllegalArgumentException ("Service Intent must be explicit").
         */
        private fun resolveImplicitGuestService(intent: Intent): ComponentName? {
            if (intent.component != null) return null
            val targetPackage = intent.`package`
            if (targetPackage != null && targetPackage != guestPackage) return null
            if (intent.action.isNullOrBlank() && intent.data == null) return null
            val probe = Intent(intent).setPackage(guestPackage)
            val resolved = runCatching {
                guestPackageManager.queryIntentServices(probe, 0)
            }.getOrNull().orEmpty()
            val match = resolved.firstOrNull {
                val info = it.serviceInfo
                info != null && info.packageName == guestPackage && !info.name.isNullOrBlank()
            }?.serviceInfo ?: return null
            TessellaLog.i(
                TAG,
                "implicit service resolved: action=${intent.action} -> $guestPackage/${match.name}",
            )
            return ComponentName(guestPackage, match.name)
        }

        /** Ends the services the guest left running, before its world goes. */
        fun destroyGuestServices() {
            guestServicesHosted?.destroyAll()
        }

        /**
         * A resolver that answers the archive's own authorities from those
         * hosted providers and everything else from the system, as the guest
         * would get on a device with the package installed.
         */
        private val guestContentResolver: ContentResolver by lazy {
            GuestContentResolver(this, baseContext.contentResolver, guestContentProviders)
        }

        override fun getContentResolver(): ContentResolver = guestContentResolver

        /**
         * A package the device does not have answers the way the platform
         * answers for one that is not installed: with NameNotFoundException.
         *
         * The context may otherwise be built by the host, and the guest would
         * then read the phone's own copy of that package -- its resources, its
         * data, its code. An old game's bundled Google+ button asks Play
         * services for the context, resolves its own icon there, and calls
         * Resources.getDrawable(0) when only the modern package is present;
         * that exception is on the main thread and ends the process.
         */
        override fun createPackageContext(packageName: String, flags: Int): Context {
            if (guestPackageManager.isAbsentPackage(packageName)) {
                throw android.content.pm.PackageManager.NameNotFoundException(
                    "$packageName is not installed",
                )
            }
            return super.createPackageContext(packageName, flags)
        }

        /**
         * The storage permissions the platform stopped granting.
         *
         * An archive built for the Android 4 era checks READ and
         * WRITE_EXTERNAL_STORAGE before it starts its engine. Both are capped by
         * target SDK on a current release: the platform answers "denied" to
         * every application, whatever the user chose, and the archive stops at
         * its own permission screen. The container cannot run at all without
         * all files access, which is strictly more than those permissions ever
         * gave, so the guest is answered from that grant.
         *
         * The answer has to be the same in every form the archive can ask it
         * in. The context returns "denied" from the container's own uid for a
         * permission the container does not declare, so an archive that asks
         * `checkCallingOrSelfPermission` (Unity's player does, before it starts
         * its engine) is told "denied" for storage while `checkPermission`
         * says "granted", and it then walks a runtime-permission path that a
         * current platform no longer supports.
         */
        private fun grantedByAllFiles(permission: String): Boolean =
            GuestStorage.isAvailable() && permission in STORAGE_FROM_ALL_FILES

        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            if (grantedByAllFiles(permission)) {
                android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                super.checkPermission(permission, pid, uid)
            }

        override fun checkCallingPermission(permission: String): Int =
            if (grantedByAllFiles(permission)) {
                android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                super.checkCallingPermission(permission)
            }

        override fun checkCallingOrSelfPermission(permission: String): Int =
            if (grantedByAllFiles(permission)) {
                android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                super.checkCallingOrSelfPermission(permission)
            }

        override fun checkSelfPermission(permission: String): Int =
            if (grantedByAllFiles(permission)) {
                android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                super.checkSelfPermission(permission)
            }

        override fun enforcePermission(
            permission: String,
            pid: Int,
            uid: Int,
            message: String?,
        ) {
            if (!grantedByAllFiles(permission)) {
                super.enforcePermission(permission, pid, uid, message)
            }
        }

        override fun enforceCallingPermission(permission: String, message: String?) {
            if (!grantedByAllFiles(permission)) {
                super.enforceCallingPermission(permission, message)
            }
        }

        override fun enforceCallingOrSelfPermission(permission: String, message: String?) {
            if (!grantedByAllFiles(permission)) {
                super.enforceCallingOrSelfPermission(permission, message)
            }
        }

        /**
         * The application info the guest sees is the archive's, with the paths
         * the container answers for it. nativeLibraryDir matters most: a Unity
         * application hands it to its native loader, which dlopens libunity.so
         * from it, and the container's own directory holds 64-bit stand-ins
         * instead of the guest's libraries.
         *
         * The presentation fields are resource ids in the archive's table and
         * have to come from the archive as well. Left as the container's they
         * point into the container's table while the platform resolves them
         * against the archive's -- Corona asks for the application name to put
         * it into its own alert and printed a colour instead.
         */
        private val guestApplicationInfo: android.content.pm.ApplicationInfo by lazy {
            val info = android.content.pm.ApplicationInfo(baseContext.applicationInfo)
            val archive = guestArchive
            if (archive != null) {
                if (archive.metaData != null) {
                    info.metaData = android.os.Bundle(archive.metaData)
                }
                info.className = archive.className
                info.packageName = archive.packageName
                info.labelRes = archive.labelRes
                info.nonLocalizedLabel = archive.nonLocalizedLabel
                info.icon = archive.icon
                info.logo = archive.logo
                info.banner = archive.banner
                info.descriptionRes = archive.descriptionRes
                info.theme = archive.theme
            }
            info.sourceDir = guestApkPath
            info.publicSourceDir = guestApkPath
            // The guest's own data folder, the one getFilesDir() and the native
            // /data/data/<package> already answer with. The container's private
            // folder was here before: an engine that takes dataDir over JNI for its
            // saves wrote them there, shared by every guest and outside the
            // folder the library exports and clears.
            info.dataDir = GuestStorage.dataDir(guestPackage).absolutePath
            // The directory a device installs an application's libraries into,
            // not the container's own: the runtime answers that path from the
            // directory the archive's libraries were unpacked into.
            val presentedLibraryDir = guestPackageManager.presentedLibraryDir()
            if (presentedLibraryDir != null) {
                info.nativeLibraryDir = presentedLibraryDir
            }
            info
        }

        override fun getApplicationInfo(): android.content.pm.ApplicationInfo = guestApplicationInfo

        /**
         * The package the guest believes it is.
         *
         * Library code resolves its own resources by name -- Nimble asks the
         * framework for "components.xml" of the package it thinks it is -- and
         * the framework would look for the container's package instead, find
         * nothing and hand back a null map. Paths the guest builds from this
         * name also have to be the archive's, or they point at the container's
         * (nonexistent) external directory.
         */
        override fun getPackageName(): String = guestPackage

        /**
         * The display a guest surface may be drawn on: the panel, not the
         * virtual screen.
         *
         * Guest code that asks how big its screen is goes through the window
         * manager, which still answers with the virtual display and its guest
         * metrics (see GuestDex.defaultDisplay). A WebView, however, creates a
         * window context on the display it reads from its context; when that
         * was the virtual display, Chromium rendered into a display whose
         * SurfaceTexture nobody consumes, and the page was never visible --
         * the Rovio ad view in Angry Birds Go blocked the game on it. Reports
         * the panel, so the guest's secondary windows are composed by the
         * real display and land in the host window tree.
         */
        override fun getDisplay(): Display = safeDisplay(baseContext)
            ?: error("default display unavailable")

        override fun getResources(): Resources = guestResources

        /**
         * AppCompat -- and any activity that calls applyOverrideConfiguration --
         * reads its resources from base.createConfigurationContext(config). The
         * platform builds that context from the container's package, so the
         * activity's getResources() and getAssets() became the container's:
         * Dungeon Crawl asked its AssetManager for dat/defaults/... and found
         * only the container's own assets, and aborted. The answer keeps this
         * context's behaviour and swaps in the archive's resources under the
         * requested configuration.
         */
        override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
            val merged = Configuration(guestResources.configuration).apply { updateFrom(overrideConfiguration) }
            val resources = if (merged == guestResources.configuration) {
                guestResources
            } else {
                ApkResources.configured(guestResources, guestApkPath, overrideConfiguration) ?: guestResources
            }
            return ConfiguredGuestContext(this, resources)
        }

        /**
         * The application context of a guest has to resolve the archive's
         * resources: SDKs inflate their own layouts and read their own strings
         * through it, and the container's resources do not contain those ids.
         *
         * It is the archive's Application, as on a device: code that keeps
         * process-wide state behind an `instanceof Application` check (the
         * playmods launcher of Slendytubbies does this in its own onCreate)
         * otherwise never initializes and dereferences a null singleton on
         * the first lifecycle callback. The Application is attached to this
         * context, so resources and package answers are still the archive's.
         */
        override fun getApplicationContext(): Context = guestApplication ?: this

        /**
         * A cloned inflater, so layouts referenced by the archive's ids are
         * inflated with the archive's resources instead of the container's.
         */
        private val guestInflater: android.view.LayoutInflater by lazy {
            android.view.LayoutInflater.from(baseContext).cloneInContext(this)
        }

        /**
         * The phone the archive sees. It has to be the guest's own class, not
         * the platform's: the archive's code casts what it gets to the
         * TelephonyManager its class loader resolves, and on a current platform
         * the real one throws a SecurityException at the identifiers that this
         * era of application reads before it does anything else.
         */
        private val guestTelephony: Any? by lazy {
            runCatching {
                guestLoader.loadClass(TELEPHONY_MANAGER)
                    .getDeclaredConstructor()
                    .newInstance()
            }.getOrNull()
        }

        override fun getSystemService(name: String): Any? = when (name) {
            LAYOUT_INFLATER_SERVICE -> guestInflater
            android.content.Context.TELEPHONY_SERVICE -> guestTelephony ?: super.getSystemService(name)
            else -> super.getSystemService(name)
        }

        override fun getAssets() = guestResources.assets

        override fun getClassLoader(): ClassLoader = guestLoader

        /**
         * Old games locate their raw data inside the package by seeking in the
         * package file: they take the asset's offset from the real asset manager
         * and read it from getPackageResourcePath(). Answering with the container
         * would point those reads into the container's own APK  Doodle Jump
         * reads its sound bank that way and turns into white noise without this.
         */
        /**
         * The framework always answers with an existing private directory and
         * creates it on demand; a portable runtime such as HockeyApp's setup
         * code stores the path at startup and dies later if it is null.
         *
         * The directory is the guest's own folder on the shared storage rather
         * than the container's private one: the guest's Java code runs in this
         * process and touches the host filesystem directly, so a path the
         * native side maps would never be reached from here. Both sides answer
         * the same tree instead -- tessella/android/data/<package>.
         */
        override fun getFilesDir(): File {
            val dir = File(GuestStorage.dataDir(guestPackage), "files")
            if (!dir.exists()) {
                GuestStorage.ensure(guestPackage)
            }
            return dir
        }

        override fun getCacheDir(): File {
            if (!nativeHost) {
                val externalCacheTree = File(GuestStorage.dataDir(guestPackage), "cache")
                if (!externalCacheTree.exists()) {
                    GuestStorage.ensure(guestPackage)
                }
            }
            return resolveGuestCacheDir(
                baseContext.cacheDir,
                GuestStorage.dataDir(guestPackage),
                guestPackage,
                nativeHost,
            )
        }

        override fun getCodeCacheDir(): File =
            resolveGuestCodeCacheDir(super.getCodeCacheDir(), guestPackage, nativeHost)

        /**
         * The framework keeps the internal and the external files directory
         * apart, and the difference is not cosmetic: an application is free to
         * wipe its external tree, because everything in it is data the user
         * could have put there, and old builds of several games delete it on
         * first run to drop what an earlier download left behind. They delete
         * the directory through the path this call hands them.
         */
        override fun getExternalFilesDir(type: String?): File {
            val root = GuestStorage.resolveExternalFilesDir(guestPackage)
            val dir = if (type == null) root else File(root, type)
            if (!dir.exists()) {
                GuestStorage.ensure(guestPackage)
                dir.mkdirs()
            }
            return dir
        }

        override fun getExternalFilesDirs(type: String?): Array<File?> =
            arrayOf(getExternalFilesDir(type))

        override fun getExternalCacheDir(): File {
            val dir = GuestStorage.externalCacheDir(guestPackage)
            if (!dir.exists()) {
                GuestStorage.ensure(guestPackage)
                dir.mkdirs()
            }
            return dir
        }

        override fun getExternalCacheDirs(): Array<File?> = arrayOf(getExternalCacheDir())

        /**
         * Where an application looks for its expansion files. Answered with the
         * shared tree so both a game that asks the framework and one that builds
         * /sdcard/Android/obb/<package> itself (the kernel maps that path) find
         * the files the user put there.
         */
        override fun getObbDir(): File = GuestStorage.obbDir(guestPackage).also {
            if (!it.exists()) {
                GuestStorage.ensure(guestPackage)
            }
        }

        // The list has to agree with getObbDir: a Unity player takes the
        // expansion directory from it, and the container's own list sent it to
        // the container's folder.
        override fun getObbDirs(): Array<File?> = arrayOf(getObbDir())

        override fun getPackageResourcePath(): String = guestApkPath

        override fun getPackageCodePath(): String = guestApkPath

        /**
         * Old applications still pass MODE_WORLD_READABLE/MODE_WORLD_WRITEABLE,
         * which the framework has rejected since Android 7. The guest's tree sits
         * on the shared storage, so dropping those bits keeps the files private
         * and lets the application run.
         */
        private fun legacyMode(mode: Int): Int =
            mode and (MODE_WORLD_READABLE or MODE_WORLD_WRITEABLE).inv()

        /**
         * The file APIs that name a file inside the application's private
         * directory.
         *
         * The framework answers them from the container's own directory, while
         * [getFilesDir] answers the guest's tree: an archive that writes a file
         * through the context and then reads it back from the path it asked for
         * would look in two different places. Protectors and updaters do exactly
         * that -- an unpacker copies its library with openFileOutput and hands
         * `getFilesDir()/name` to System.load -- so every name the context
         * resolves lives under [getFilesDir] here.
         */
        override fun openFileOutput(name: String, mode: Int): FileOutputStream {
            val file = getFileStreamPath(name)
            return if (mode and MODE_APPEND != 0) {
                FileOutputStream(file, true)
            } else {
                FileOutputStream(file)
            }
        }

        override fun openFileInput(name: String): FileInputStream =
            FileInputStream(getFileStreamPath(name))

        override fun deleteFile(name: String): Boolean = getFileStreamPath(name).delete()

        override fun fileList(): Array<String> = getFilesDir().list() ?: emptyArray()

        override fun getFileStreamPath(name: String): File {
            // What the framework validates, for the same reason: the name is a
            // file in the application's directory, not a path of its own.
            require(!name.contains(File.separatorChar)) {
                "File $name contains a path separator"
            }
            return File(getFilesDir(), name)
        }

        /**
         * The framework puts getDir under the application's data directory next
         * to files and cache, and an archive may hand that path to its own
         * native code. The guest's data directory is the same tree.
         */
        override fun getDir(name: String, mode: Int): File {
            require(!name.contains(File.separatorChar)) {
                "File $name contains a path separator"
            }
            val dir = File(GuestStorage.dataDir(guestPackage), "app_$name")
            dir.mkdirs()
            return dir
        }

        /**
         * Each guest keeps its own preferences, in its own data tree.
         *
         * The framework resolves a name inside the container's directory, which
         * every guest shares: two games that use the same name -- each
         * cocos2d-x game writes Cocos2dxPrefsFile, every Minetest fork
         * MinetestSettings -- read each other's values. freeminer found the
         * version code Luanti had saved there and waited for an unpack that
         * never ran. The file is the one native code reaches through
         * /data/data/<package>/shared_prefs, so both halves agree as well.
         *
         * A file still in the container's directory from before is copied the
         * first time the guest asks for it, so saved settings and progress stay.
         */
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val file = guestPreferences(name)
            val open = preferencesByFile
            if (file != null && open != null) {
                if (!file.exists()) {
                    val legacy = File(File(applicationInfo.dataDir, "shared_prefs"), "$name.xml")
                    if (legacy.isFile) {
                        runCatching { legacy.copyTo(file) }
                    }
                }
                try {
                    return open.invoke(baseContext, file, legacyMode(mode)) as SharedPreferences
                } catch (failure: java.lang.reflect.InvocationTargetException) {
                    throw failure.targetException
                }
            }
            return super.getSharedPreferences(name, legacyMode(mode))
        }

        override fun deleteSharedPreferences(name: String?): Boolean {
            val file = guestPreferences(name) ?: return super.deleteSharedPreferences(name)
            File(file.path + ".bak").delete()
            return !file.exists() || file.delete()
        }

        private fun guestPreferences(name: String?): File? {
            if (guestPackage.isEmpty() || !GuestStorage.isAvailable()) {
                return null
            }
            val dir = File(GuestStorage.dataDir(guestPackage), "shared_prefs")
            if (!dir.isDirectory && !dir.mkdirs()) {
                return null
            }
            return File(dir, "$name.xml")
        }

        private fun guestDatabaseDir(): File {
            if (guestPackage.isNotEmpty() && GuestStorage.isAvailable()) {
                val dir = File(GuestStorage.dataDir(guestPackage), "databases")
                if (dir.isDirectory || dir.mkdirs()) {
                    return dir
                }
            }
            val fallback = File(baseContext.filesDir, "guest_databases/${guestPackage.ifEmpty { "default" }}")
            fallback.mkdirs()
            return fallback
        }

        override fun getDatabasePath(name: String): File {
            if (name.startsWith(File.separator)) {
                return File(name)
            }
            val target = File(guestDatabaseDir(), name)
            if (!target.exists() && guestPackage.isNotEmpty()) {
                val legacy = super.getDatabasePath(name)
                if (legacy.isFile && legacy.absolutePath != target.absolutePath) {
                    runCatching {
                        target.parentFile?.mkdirs()
                        legacy.copyTo(target)
                    }
                }
            }
            return target
        }

        override fun databaseList(): Array<String> =
            guestDatabaseDir().list()?.filter { !it.endsWith("-journal") && !it.endsWith("-wal") && !it.endsWith("-shm") }
                ?.toTypedArray()
                ?: emptyArray()

        override fun deleteDatabase(name: String): Boolean {
            val file = getDatabasePath(name)
            return android.database.sqlite.SQLiteDatabase.deleteDatabase(file)
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: android.database.sqlite.SQLiteDatabase.CursorFactory?,
        ): android.database.sqlite.SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)

        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: android.database.sqlite.SQLiteDatabase.CursorFactory?,
            errorHandler: android.database.DatabaseErrorHandler?,
        ): android.database.sqlite.SQLiteDatabase {
            val file = getDatabasePath(name)
            file.parentFile?.mkdirs()
            // Avoid WAL on FUSE shared storage where -shm mmap may fail on some kernels;
            // rollback journal is fully POSIX-compatible and persists directly under the game tree.
            val flags = android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
            return try {
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    file.absolutePath,
                    factory,
                    flags,
                    errorHandler,
                )
            } catch (err: android.database.sqlite.SQLiteException) {
                TessellaLog.w(TAG, "guest db fallback for $name: ${err.message}")
                val fallbackDir = File(baseContext.filesDir, "guest_databases/${guestPackage.ifEmpty { "default" }}")
                fallbackDir.mkdirs()
                val fallbackFile = File(fallbackDir, File(name).name)
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    fallbackFile.absolutePath,
                    factory,
                    flags,
                    errorHandler,
                )
            }
        }

        /**
         * A service of another package does not exist on the device the guest
         * is presented with.
         *
         * That device has one package -- the archive -- and nothing else is
         * installed there. A service of the archive itself is hosted in this
         * process (see GuestServices); every other target is answered the way
         * such a device answered for an uninstalled package, because forwarding
         * it to the phone would start an application the guest is not allowed
         * to see. An intent that names no package at all is rejected by the
         * platform since API 21 with IllegalArgumentException ("Service Intent
         * must be explicit"); EA's push helper starts
         * com.google.android.c2dm.intent.REGISTER with an action alone, and
         * that exception on the guest's main thread ends the process before the
         * game appears.
         *
         * The answer is the one such a device gave when nothing installed
         * matched the intent: nothing starts, and the caller receives the
         * null/false of a missing service and carries on.
         */
        private fun refuseService(call: String, service: Intent) {
            val component = service.component
            val target = component?.let { "${it.packageName}/${it.className}" }
                ?: service.`package`
                ?: service.action
                ?: "service"
            if (!refusedServiceCalls.add("$call $target")) {
                return
            }
            TessellaLog.i(TAG, "$call refused: $target is not part of this device")
        }

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            if (guestServices.handles(service)) {
                return guestServices.bind(service, conn, flags)
            }
            refuseService("bindService", service)
            // A device registers the connection even when no service matches
            // and bindService answers false, so the unbindService a caller
            // makes on that path is accepted. OpenCV's loader does exactly
            // that and fails with "Service not registered" otherwise.
            synchronized(refusedConnections) { refusedConnections.add(conn) }
            return false
        }

        override fun unbindService(conn: ServiceConnection) {
            if (guestServicesHosted?.unbind(conn) == true) {
                return
            }
            if (synchronized(refusedConnections) { refusedConnections.remove(conn) }) {
                return
            }
            super.unbindService(conn)
        }

        private val refusedConnections: MutableSet<ServiceConnection> =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap())

        override fun startService(service: Intent): ComponentName? {
            if (guestServices.handles(service)) {
                return guestServices.start(service)
            }
            refuseService("startService", service)
            return null
        }

        /** A newer archive asks for a foreground service by a call of its own. */
        override fun startForegroundService(service: Intent): ComponentName? {
            if (guestServices.handles(service)) {
                return guestServices.start(service)
            }
            refuseService("startForegroundService", service)
            return null
        }

        override fun stopService(service: Intent): Boolean {
            if (guestServices.handles(service)) {
                return guestServices.stop(service)
            }
            refuseService("stopService", service)
            return false
        }

        /**
         * An archive can also open one of its own screens through a Context a
         * helper only holds; Activity.startActivity goes through the guest
         * Instrumentation, this is the same rule for the other door.
         */
        override fun startActivity(intent: Intent) {
            if (startGuest(intent)) return
            if (shouldSuppressExternalSettingsIntent(intent, packageName)) {
                TessellaLog.i(TAG, "guest context external settings intent suppressed: $intent")
                return
            }
            super.startActivity(intent)
        }

        override fun startActivity(intent: Intent, options: android.os.Bundle?) {
            if (startGuest(intent)) return
            if (shouldSuppressExternalSettingsIntent(intent, packageName)) {
                TessellaLog.i(TAG, "guest context external settings intent suppressed: $intent")
                return
            }
            super.startActivity(intent, options)
        }

        /**
         * A receiver registered for a non-system broadcast must name EXPORTED or
         * NOT_EXPORTED since Android 14, and that rule is checked against the
         * process's own target SDK - which is the container's, not the archive's.
         * An archive written for an older platform therefore throws
         * SecurityException on a call that was legal when it was built, so the
         * container answers as the platform did then.
         */
        private val wrappedReceivers = IdentityHashMap<BroadcastReceiver, BroadcastReceiver>()

        private fun wrapReceiver(receiver: BroadcastReceiver?): BroadcastReceiver? {
            if (receiver == null) return null
            return synchronized(wrappedReceivers) {
                wrappedReceivers.getOrPut(receiver) {
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            val dispatchContext: Context =
                                if (context is Activity) activeActivityProvider?.invoke() ?: this@GuestContext
                                else this@GuestContext
                            receiver.onReceive(dispatchContext, intent)
                        }
                    }
                }
            }
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            if (receiver == null) return
            val target = synchronized(wrappedReceivers) { wrappedReceivers.remove(receiver) } ?: receiver
            super.unregisterReceiver(target)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
        ): Intent? {
            val wrapped = wrapReceiver(receiver)
            if (Build.VERSION.SDK_INT < 33) {
                return super.registerReceiver(wrapped, filter)
            }
            return try {
                super.registerReceiver(wrapped, filter, RECEIVER_EXPORTED)
            } catch (error: SecurityException) {
                super.registerReceiver(wrapped, filter, RECEIVER_NOT_EXPORTED)
            }
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            flags: Int,
        ): Intent? {
            val wrapped = wrapReceiver(receiver)
            if (Build.VERSION.SDK_INT < 33) {
                return super.registerReceiver(wrapped, filter, flags)
            }
            if ((flags and (RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED)) != 0) {
                return super.registerReceiver(wrapped, filter, flags)
            }
            return super.registerReceiver(wrapped, filter, flags or RECEIVER_EXPORTED)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: android.os.Handler?,
        ): Intent? {
            val wrapped = wrapReceiver(receiver)
            if (Build.VERSION.SDK_INT < 33) {
                return super.registerReceiver(wrapped, filter, broadcastPermission, scheduler)
            }
            return try {
                super.registerReceiver(wrapped, filter, broadcastPermission, scheduler, RECEIVER_EXPORTED)
            } catch (error: SecurityException) {
                super.registerReceiver(wrapped, filter, broadcastPermission, scheduler, RECEIVER_NOT_EXPORTED)
            }
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: android.os.Handler?,
            flags: Int,
        ): Intent? {
            val wrapped = wrapReceiver(receiver)
            if (Build.VERSION.SDK_INT < 33) {
                return super.registerReceiver(wrapped, filter, broadcastPermission, scheduler, flags)
            }
            val effectiveFlags = if ((flags and (RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED)) != 0) {
                flags
            } else {
                flags or RECEIVER_EXPORTED
            }
            return super.registerReceiver(wrapped, filter, broadcastPermission, scheduler, effectiveFlags)
        }

        /**
         * A broadcast an archive addresses to itself (setPackage with its own
         * name, the usual way to reach a NOT_EXPORTED receiver) names a package
         * the platform does not have, and nobody receives it. Its receivers
         * were registered by this process under the container's package, so the
         * address is rewritten to that. Luanti's unzip service reports the end
         * of the first-run extraction that way; without this its loading screen
         * never ends.
         */
        private fun addressed(intent: Intent): Intent {
            val own = intent.`package` == guestPackage ||
                intent.component?.packageName == guestPackage
            if (!own) return intent
            val copy = Intent(intent)
            if (copy.`package` == guestPackage) copy.setPackage(baseContext.packageName)
            copy.component?.let {
                copy.component = android.content.ComponentName(baseContext.packageName, it.className)
            }
            return copy
        }

        private val mainLooperHandler by lazy { android.os.Handler(Looper.getMainLooper()) }

        /**
         * Delivers broadcasts to static manifest-declared `<receiver>` classes
         * of the guest archive: the platform never installs the archive, so
         * `super.sendBroadcast` only reaches dynamically registered receivers.
         */
        private fun dispatchStaticReceivers(intent: Intent) {
            val explicit = intent.component
            if (explicit != null && explicit.packageName != guestPackage) return
            val targetPackage = intent.`package`
            if (targetPackage != null && targetPackage != guestPackage) return
            val probe = if (explicit != null) {
                Intent(intent)
            } else {
                if (intent.action.isNullOrBlank() && intent.data == null) return
                Intent(intent).setPackage(guestPackage)
            }
            val matches = runCatching {
                guestPackageManager.queryBroadcastReceivers(probe, 0)
            }.getOrNull().orEmpty()
                .mapNotNull { it.activityInfo }
                .filter { it.packageName == guestPackage && !it.name.isNullOrBlank() }
                .map { it.name }
                .distinct()
            if (matches.isEmpty()) return
            val copy = Intent(intent)
            mainLooperHandler.post {
                for (className in matches) {
                    runCatching {
                        val type = Class.forName(className, true, guestLoader)
                        if (!BroadcastReceiver::class.java.isAssignableFrom(type)) return@runCatching
                        val ctor = type.getDeclaredConstructor()
                        ctor.isAccessible = true
                        val receiver = ctor.newInstance() as BroadcastReceiver
                        attachUnregisteredPendingResult(receiver)
                        receiver.onReceive(this@GuestContext, Intent(copy))
                    }.onFailure {
                        TessellaLog.w(TAG, "static receiver $className failed: $it")
                    }
                }
            }
        }

        override fun sendBroadcast(intent: Intent) {
            super.sendBroadcast(addressed(intent))
            dispatchStaticReceivers(intent)
        }

        override fun sendBroadcast(intent: Intent, receiverPermission: String?) {
            super.sendBroadcast(addressed(intent), receiverPermission)
            dispatchStaticReceivers(intent)
        }

        override fun sendOrderedBroadcast(intent: Intent, receiverPermission: String?) {
            super.sendOrderedBroadcast(addressed(intent), receiverPermission)
            dispatchStaticReceivers(intent)
        }

        override fun getTheme(): Resources.Theme {
            var current = guestTheme
            if (current == null) {
                current = guestResources.newTheme()
                guestTheme = current
            }
            return current
        }
    }


    /**
     * The virtual display as a guest measures it.
     *
     * From Android 12 on, Display.getRealSize() and getRealMetrics() answer
     * with the maximum window bounds of the Resources the Display object was
     * created with, not with the display's own size. The VirtualDisplay's
     * Display carries the container's resources, so those calls reported the
     * panel (1920x1080) for a 1280x720 virtual screen. Gameloft's wrapper
     * sizes its canvas with getRealSize (through reflection), and every frame
     * came out 1.5x too large with only its top-left corner visible. A display
     * context of the virtual display has resources whose bounds are that
     * display, so its Display answers every size call with the virtual size.
     */
    private fun measuredDisplay(screen: Display): Display {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return screen
        }
        val measured = runCatching { host.createDisplayContext(screen).display }
            .onFailure { TessellaLog.w(TAG, "guest display context failed: $it") }
            .getOrNull() ?: return screen
        if (!measuredLogged) {
            measuredLogged = true
            val before = android.graphics.Point().also { @Suppress("DEPRECATION") screen.getRealSize(it) }
            val after = android.graphics.Point().also { @Suppress("DEPRECATION") measured.getRealSize(it) }
            TessellaLog.i(TAG, "guest display real size: ${before.x}x${before.y} -> ${after.x}x${after.y}")
        }
        return measured
    }

    private var measuredLogged = false

    // Tessella: whether the archive's code asks for its action bar. An app that
    // builds its UI on the bar (Freedoom's launcher puts its tabs there) gets a
    // NullPointerException from the bar the container strips off every guest
    // window; such an app keeps the bar its theme gives it, like on a device.
    private var guestUsesActionBar = false
    private var guestUsesLegacyGcm = false

    /**
     * Hosts the guest's decor view at the virtual aspect ratio and maps touches
     * into its coordinate space.
     *
     * The guest's own decor is laid out at the virtual size and then scaled, so
     * the framework maps window coordinates into the guest's pixels for us, per
     * pointer, keeping the action index, pressure and event time a native
     * activity reads. A gesture that starts in the letterbox belongs to no guest
     * window and never reaches the guest; a gesture the view tree did not take is
     * offered to the activity itself (see dispatchTouchEvent).
     */
    private class GuestFrame(
        context: Context,
        private var virtualWidth: Int,
        private var virtualHeight: Int,
        private val guest: Activity,
    ) : FrameLayout(context) {
        private var factor = 1f
        private var shiftX = 0f
        private var shiftY = 0f

        /**
         * Gives the guest the canvas of a new shape, after the window rotated.
         *
         * The decor was laid out at the old size, so it is measured again at
         * the new one: the guest's own views then re-layout for the screen they
         * now describe, and the picture fills the window instead of sitting in
         * a letterbox.
         */
        fun resize(width: Int, height: Int) {
            virtualWidth = width
            virtualHeight = height
            val child = getChildAt(0) ?: return
            child.layoutParams = FrameLayout.LayoutParams(width, height)
            requestLayout()
            fit()
        }

        fun fit() {
            if (width == 0 || height == 0) {
                return
            }
            factor = min(width / virtualWidth.toFloat(), height / virtualHeight.toFloat())
            shiftX = (width - virtualWidth * factor) / 2f
            shiftY = (height - virtualHeight * factor) / 2f
            val child = getChildAt(0) ?: return
            child.pivotX = 0f
            child.pivotY = 0f
            child.scaleX = factor
            child.scaleY = factor
            child.translationX = shiftX
            child.translationY = shiftY
            TessellaLog.i(TAG, "guest surface ${virtualWidth}x$virtualHeight at ${factor}x, shift $shiftX,$shiftY")
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            fit()
        }

        /**
         * Puts the guest's surfaces where they actually appear on screen.
         *
         * The framework derives a SurfaceView's punch hole from its layout
         * bounds, so a scaled view tree makes the window transparent only over
         * the unscaled rectangle while SurfaceView does honour the ancestor
         * scale for its own SurfaceControl. The window then masks the surface
         * down to a guest-sized letterbox, and a guest that draws only through
         * a SurfaceView (a Canvas renderer, no GL) shows no picture at all.
         * The scaled rectangle is reported here; over-reporting transparency
         * only costs the compositor work, never a wrong pixel.
         */
        override fun gatherTransparentRegion(region: Region?): Boolean {
            val opaque = super.gatherTransparentRegion(region)
            if (region != null && factor != 1f) {
                unionSurfaces(region, this)
            }
            return opaque
        }

        private fun unionSurfaces(region: Region, group: ViewGroup) {
            for (i in 0 until group.childCount) {
                when (val child = group.getChildAt(i)) {
                    is SurfaceView -> {
                        if (child.visibility != View.VISIBLE) {
                            continue
                        }
                        // Layout coordinates only: the post-layout transform is
                        // the frame's, and it is applied here by hand.
                        val offset = offsetInFrame(child)
                        val left = shiftX + offset[0] * factor
                        val top = shiftY + offset[1] * factor
                        region.op(
                            left.toInt(),
                            top.toInt(),
                            (left + child.width * factor).toInt(),
                            (top + child.height * factor).toInt(),
                            Region.Op.UNION,
                        )
                    }
                    is ViewGroup -> unionSurfaces(region, child)
                }
            }
        }

        private fun offsetInFrame(view: View): FloatArray {
            var x = 0f
            var y = 0f
            var current: View = view
            while (current !== this) {
                val parent = current.parent as? View ?: break
                x += current.left - parent.scrollX
                y += current.top - parent.scrollY
                current = parent
            }
            return floatArrayOf(x, y)
        }

        private var forwarding = false
        private var touchReported = false
        private val native = isNativeActivity(guest)

        /**
         * Tessella: os controles podem tomar o toque (já em pixels do guest) para
         * fundi-lo com os dedos sintéticos do mapeamento gamepad→toque; o fluxo
         * fundido volta por [deliver].
         */
        var touchFilter: ((MotionEvent) -> Boolean)? = null

        /** Entrega um toque em pixels do guest pelo mesmo caminho de um toque real. */
        fun deliver(scaled: MotionEvent): Boolean =
            if (native && GuestNatives.touch(scaled)) {
                true
            } else {
                val java = withGuestRawCoordinates(scaled)
                try {
                    guest.dispatchTouchEvent(java)
                } finally {
                    java.recycle()
                }
            }

        /** Entrega uma tecla remapeada ao jogo (fila nativa ou árvore de views do guest). */
        fun deliverKey(event: KeyEvent): Boolean =
            (native && GuestNatives.key(event)) || super.dispatchKeyEvent(event)

        /**
         * Só a fila nativa, sem o desvio pela árvore de views: o caminho do
         * controle físico ([onInputKey]/[onInputMotion]) chama isto e decide
         * sozinho o que fazer quando o archive não pegou a fila.
         */
        internal var keyForwardReported = false
        internal var motionForwardReported = false
        private var forwardingActivityInput = false

        fun deliverKeyToActivity(event: KeyEvent, hostedActivity: Activity?): Boolean {
            if (hostedActivity == null || forwardingActivityInput) {
                return false
            }
            forwardingActivityInput = true
            return try {
                hostedActivity.dispatchKeyEvent(event)
            } finally {
                forwardingActivityInput = false
            }
        }

        fun deliverMotion(event: MotionEvent, hostedActivity: Activity?): Boolean {
            if (forwardingActivityInput) {
                return false
            }
            forwardingActivityInput = true
            val handled = try {
                (hostedActivity != null && hostedActivity.dispatchGenericMotionEvent(event)) ||
                    super.dispatchGenericMotionEvent(event)
            } finally {
                forwardingActivityInput = false
            }
            if (handled && !motionForwardReported) {
                motionForwardReported = true
                TessellaLog.i(
                    TAG,
                    "controllerCompat: first gamepad axes event " +
                        "(action=${event.actionMasked} source=${event.source} device=${event.deviceId}) " +
                        "delivered to the archive (java)",
                )
            }
            return handled
        }

        fun deliverKeyQueue(event: KeyEvent): Boolean {
            if (!native || !GuestNatives.key(event)) {
                return false
            }
            if (!keyForwardReported) {
                keyForwardReported = true
                TessellaLog.i(
                    TAG,
                    "controllerCompat: first gamepad key ${event.keyCode} " +
                        "(source=${event.source}) delivered to the archive",
                )
            }
            return true
        }

        /** Um evento de eixos do controle, na forma que o AInputEvent do archive responde. */
        fun deliverMotionQueue(event: MotionEvent): Boolean {
            if (!native || !GuestNatives.touch(event)) {
                return false
            }
            if (!motionForwardReported) {
                motionForwardReported = true
                TessellaLog.i(
                    TAG,
                    "controllerCompat: first gamepad axes event " +
                        "(action=${event.actionMasked} source=${event.source} device=${event.deviceId}) " +
                        "delivered to the archive",
                )
            }
            return true
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            // This frame is the guest's window: the one place an event enters
            // the archive, already in the archive's own pixels.
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                forwarding = false
                val x = (ev.x - shiftX) / factor
                val y = (ev.y - shiftY) / factor
                if (x < 0f || y < 0f || x >= virtualWidth || y >= virtualHeight) {
                    // The letterbox belongs to no window of the guest; a gesture
                    // begun there must not reach it.
                    return false
                }
                if (!touchReported) {
                    // One line per launch: a guest that ignores its touches is
                    // diagnosed from the mapping, not from a screenshot.
                    touchReported = true
                    TessellaLog.i(TAG, "input: first touch host ${ev.x},${ev.y} guest $x,$y")
                }
            } else if (!forwarding) {
                // Only a gesture this frame started belongs to the activity: a
                // view tree that consumed the down is not offered the rest of it.
                return false
            }
            val scaled = MotionEvent.obtain(ev)
            val matrix = android.graphics.Matrix()
            matrix.setScale(1f / factor, 1f / factor)
            matrix.postTranslate(-shiftX / factor, -shiftY / factor)
            scaled.transform(matrix)
            val handled = try {
                val filter = touchFilter
                // A window whose activity took the input queue reads touches
                // there and nowhere else; the platform stops dispatching such a
                // queue to the Java view tree, and the activity reaches Java
                // only with the event it dispatches back itself. An activity
                // that took no queue is an ordinary Java window: the event goes
                // to it and it hands the event to its views.
                // Only a native activity's window reads the native queue; a Java
                // activity on top of it gets its own touches, as on a device.
                if (filter != null && filter(scaled)) true else deliver(scaled)
            } finally {
                scaled.recycle()
            }
            // The activity's own dispatchTouchEvent may report false after it has
            // already fed the engine. The host stops sending a gesture to a view
            // that returned false on the down, so the frame has to keep it: an up
            // that never arrives leaves the guest's button stuck pressed.
            forwarding = ev.actionMasked != MotionEvent.ACTION_UP &&
                ev.actionMasked != MotionEvent.ACTION_CANCEL
            return handled || forwarding
        }

        /**
         * The same event with its raw coordinates in the guest's pixels.
         *
         * MotionEvent.transform() moves the points into the guest's space but
         * deliberately leaves getRawX()/getRawY() in the space of the device's
         * display. An engine of the 2.x era compares that pair with the screen
         * size it read from the display and hit-tests with it -- Doodle Jump
         * reads nothing but the raw pair -- so with the phone's coordinates
         * every touch landed outside the guest's screen. A rebuilt event has
         * no raw offset, which is what a full-screen window sees on a device,
         * and keeps the pointer ids, pressure, flags and history a guest may
         * read.
         */
        private fun withGuestRawCoordinates(ev: MotionEvent): MotionEvent {
            val count = ev.pointerCount
            val properties = Array(count) { MotionEvent.PointerProperties() }
            val current = Array(count) { MotionEvent.PointerCoords() }
            for (index in 0 until count) {
                ev.getPointerProperties(index, properties[index])
                ev.getPointerCoords(index, current[index])
            }
            val event = MotionEvent.obtain(
                ev.downTime, ev.eventTime, ev.action, count, properties, current,
                ev.metaState, ev.buttonState, ev.xPrecision, ev.yPrecision,
                ev.deviceId, ev.edgeFlags, ev.source, ev.flags,
            )
            if (ev.historySize > 0) {
                val history = Array(count) { MotionEvent.PointerCoords() }
                for (position in 0 until ev.historySize) {
                    for (index in 0 until count) {
                        ev.getHistoricalPointerCoords(index, position, history[index])
                    }
                    event.addBatch(ev.getHistoricalEventTime(position), history, ev.metaState)
                }
            }
            return event
        }
    }

    /**
     * One archive activity being hosted, with the window and the frame its
     * decor is placed in.
     *
     * An activity an archive started with startActivityForResult stays alive
     * until it is finished, exactly as a real back stack keeps the caller: the
     * result it waits for arrives from the activity above it.
     */
    private class Hosted(
        val info: ActivityInfo,
        val activity: Activity,
        val window: Window,
        val frame: GuestFrame,
        /** The code the caller asked for this activity's result with. */
        val requestCode: Int,
    ) {
        var started = false
        var resumed = false

        /**
         * The archive was handed this activity's input queue (see settle).
         *
         * On a device the queue belongs to the window and lives as long as it
         * does: an activity that comes back to the front after another one
         * covered it still has its queue and is not told about it again.
         */
        var inputQueueDelivered = false

        /** The window focus the activity and its views were last told about. */
        var windowFocused = false

        /** A focus was due while the window was not on screen yet (see settle). */
        var focusPending = false

        /** The archive called finish(); the result still has to be handed back. */
        var finished = false
        var destroyed = false

        /**
         * The result the archive had set when it called finish().
         *
         * The platform records the result at that moment, so a setResult() from
         * onDestroy never reaches the caller: it only matters here because the
         * activity is destroyed before the result is delivered.
         */
        var resultCode = Activity.RESULT_CANCELED
        var resultData: Intent? = null
    }

    /** One request the archive made about its own activities. */
    private sealed interface Action {
        class Start(
            val className: String,
            val intent: Intent,
            val requestCode: Int,
        ) : Action

        class Finish(val hosted: Hosted) : Action
    }

    /**
     * One launch of an archive: everything that outlives a single activity.
     *
     * An archive may hand its startup from a permission screen to its engine's
     * own activity, and a game may open another one of its own later. All of
     * them share the guest userland, the Application object and the virtual
     * display; only the activity, its window and the frame in the host change.
     */
    private class Session(
        val prepared: Prepared,
        val context: GuestContext,
        val application: Application,
        val screen: VirtualScreen,
        var virtualWidth: Int,
        var virtualHeight: Int,
    ) {
        /** The archive's activities, bottom first; the last one is on screen. */
        val stack = ArrayDeque<Hosted>()
    }

    private class VirtualScreen(
        val display: VirtualDisplay,
        val surface: Surface,
        val texture: SurfaceTexture,
    )

    private var session: Session? = null
    private var hosted: Hosted? = null
    private var closingNonTopActivity = false

    /**
     * Whether an archive activity has reached the host's window (see [settle]).
     *
     * Before the first one the host still shows its launch splash, so a
     * failure there has nowhere to appear and is passed to the launcher
     * instead of being logged and dropped (see [pump]).
     */
    private var settled = false

    /**
     * Watches the panel turn while the guest runs.
     *
     * The panel's rotation is not part of the window's shape: a flip through 180
     * degrees leaves the aspect alone, so [onConfigurationChanged] is not
     * guaranteed to fire and the sensor samples would stay in the frame of the
     * previous orientation. Registered while the world runs, dropped with it.
     */
    private var displayListener: DisplayManager.DisplayListener? = null

    /**
     * Keeps the archive's own protection flags at their values while it runs
     * (see [holdFlags]); null unless the archive asked for it.
     */
    private var protectionTimer: java.util.Timer? = null

    /**
     * Whether this process has already been claimed by a guest world.
     *
     * The native side keeps exactly one container per process: a second
     * loadArchive returns the first world instead of building a new one. The
     * Java side is bound to that world through JNI ids and one class loader, and
     * ART refuses to map the same library into a second loader. There is no way
     * back, so the process ends with its guest (see [endWorld]).
     */
    private var worldLoaded = false

    /**
     * The service this launcher started, and the binding that ties the service
     * to it.
     *
     * There is one foreground service per host process (see the manifest), and
     * only the launcher that started it may stop it: the launcher in the other
     * task has no session and must not take the running game's notification
     * away.
     */
    private var serviceClass: Class<out Service>? = null
    private var serviceConnection: ServiceConnection? = null


    /**
     * Activity requests the archive made, in the order it made them.
     *
     * startActivity and finish run inside a guest callback, so the activity
     * that asked cannot be replaced in the middle of its own onCreate: the
     * request is queued and [pump] applies it between lifecycle steps. A
     * request that arrives from an event handler is drained from the looper
     * instead, once that handler has unwound.
     */
    private val pending = java.util.concurrent.ConcurrentLinkedQueue<Action>()
    private var pumping = false

    /**
     * A request the archive sent outside the container and expects an answer to.
     *
     * `who` is the fragment the result belongs to, or null for an activity. The
     * code is the guest's own: the host was asked with a code of its own, and
     * the translation happens when the platform answers.
     */
    private class ExternalRequest(
        val activity: Activity?,
        val who: String?,
        val requestCode: Int,
    )

    /**
     * External requests waiting for the host activity's result, keyed by the
     * host's code.
     *
     * Requests and answers both run on the host UI thread, so the map needs no
     * locking. Host codes start below 0x10000: androidx's
     * ActivityResultRegistry hands out its own codes from 0x10000 upwards, and
     * a container request must never be mistaken for one of those.
     */
    private val externalRequests = HashMap<Int, ExternalRequest>()
    private var nextExternalRequestCode = 0x7700

    private fun allocateExternalRequestCode(): Int {
        while (true) {
            val code = nextExternalRequestCode
            nextExternalRequestCode = if (code >= 0xfffe) 0x7700 else code + 1
            if (!externalRequests.containsKey(code)) {
                return code
            }
        }
    }

    /**
     * Called once the archive has no activity left: the guest is done and the
     * host should show its own screen again.
     */
    var onFinished: (() -> Unit)? = null

    /** Called on the UI thread for every step of the boot sequence. */
    var onStage: ((LaunchStage) -> Unit)? = null

    /**
     * The guest's Instrumentation.
     *
     * Activity.startActivityForResult always hands the intent to
     * Instrumentation.execStartActivity. The platform marks that method hidden,
     * so it is absent from the SDK, but it is public and virtual in the runtime:
     * a method of the same name and descriptor below overrides it, and the
     * framework's call lands here instead of in the platform's implementation.
     * An archive is not installed, so the platform has no record of its
     * activities and answers an explicit intent naming one with
     * ActivityNotFoundException; the container hosts the requested activity
     * itself and never asks the platform for it.
     *
     * Anything the archive does not own still leaves the process through the
     * container's own activity, exactly as it did when the guest borrowed the
     * container's Instrumentation.
     */
    private inner class GuestInstrumentation : Instrumentation() {
        @Suppress("UNUSED_PARAMETER")
        fun execStartActivity(
            who: Context,
            contextThread: IBinder?,
            token: IBinder?,
            target: Activity?,
            intent: Intent,
            requestCode: Int,
            options: android.os.Bundle?,
        ): Instrumentation.ActivityResult? =
            leaveContainer(who, target, intent, requestCode, options)

        /**
         * The overload a fragment's request uses.
         *
         * Activity.startActivityForResult(String who, ...) -- the path
         * Fragment.requestPermissions and Fragment.startActivityForResult take
         * -- hands the instrumentation a result target instead of an Activity.
         * A permission request is not a screen: the container already holds the
         * grants the archive asks for, so the result is built here and
         * delivered through the activity's own dispatcher (see
         * [GuestNatives.dispatchActivityResult]), which is what calls the
         * requesting fragment back. Nothing is shown, and the platform is never
         * asked for a permission controller the archive is not installed with.
         */
        @Suppress("UNUSED_PARAMETER")
        fun execStartActivity(
            who: Context,
            contextThread: IBinder?,
            token: IBinder?,
            target: String?,
            intent: Intent,
            requestCode: Int,
            options: android.os.Bundle?,
        ): Instrumentation.ActivityResult? {
            if (intent.action == ACTION_REQUEST_PERMISSIONS) {
                answerPermissionRequest(who, target, intent, requestCode)
                return null
            }
            return leaveContainer(who, target, intent, requestCode, options)
        }

        /**
         * Activity.startActivities (TaskStackBuilder, a notification's back
         * stack) arrives here, hidden like execStartActivity. The platform
         * creates only the top activity and leaves the others in the back
         * stack, unborn; the container hosts that top one the way it hosts a
         * single start.
         */
        @Suppress("UNUSED_PARAMETER")
        fun execStartActivities(
            who: Context,
            contextThread: IBinder?,
            token: IBinder?,
            target: Activity?,
            intents: Array<Intent>,
            options: android.os.Bundle?,
        ) {
            intents.lastOrNull()?.let { leaveContainer(who, target, it, -1, options) }
        }

        /**
         * Answers a permission request from the grants this process holds.
         *
         * The archive is not installed, so the platform has no record of it,
         * and the permission controller's activity is not part of the
         * container; the request is answered locally instead. The reply is
         * posted, not delivered here: the platform sends it from ActivityThread
         * after the caller has returned, and a fragment that removes itself in
         * the callback must not do that while its onCreate is still running.
         */
        private fun answerPermissionRequest(
            who: Context,
            target: String?,
            intent: Intent,
            requestCode: Int,
        ) {
            val activity = who as? Activity
            val permissions = intent.getStringArrayExtra(EXTRA_REQUEST_PERMISSIONS_NAMES)
            if (activity == null || target == null || permissions == null) {
                return
            }
            val results = IntArray(permissions.size) { index ->
                if (who.checkSelfPermission(permissions[index]) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    PackageManager.PERMISSION_DENIED
                }
            }
            val result = Intent()
                .putExtra(EXTRA_REQUEST_PERMISSIONS_NAMES, permissions)
                .putExtra(EXTRA_REQUEST_PERMISSIONS_RESULTS, results)
            android.os.Handler(Looper.getMainLooper()).post {
                val delivered = GuestNatives.dispatchActivityResult(
                    activity,
                    target,
                    requestCode,
                    Activity.RESULT_OK,
                    result,
                )
                if (!delivered) {
                    TessellaLog.i(TAG, "permission result undeliverable: $target")
                }
            }
        }

        /**
         * Launches what the archive asked for, or lets the platform have it.
         *
         * An archive is not installed, so the platform has no record of its
         * activities and answers an explicit intent naming one with
         * ActivityNotFoundException; the container hosts the requested activity
         * itself. Anything the archive does not own still leaves the process
         * through the container's own activity, as before.
         *
         * A request that expects a result has to leave through
         * startActivityForResult on the host activity: the platform keys the
         * result on the activity that asked, and a guest activity is not one it
         * knows. The guest's target and request code wait in [externalRequests]
         * until the host activity receives the answer (see
         * [onHostActivityResult]).
         */
        private fun leaveContainer(
            who: Context,
            target: Any?,
            intent: Intent,
            requestCode: Int,
            options: android.os.Bundle?,
        ): Instrumentation.ActivityResult? {
            if (startGuestActivity(intent, requestCode)) {
                return null
            }
            val guestPackage = session?.prepared?.packageName
            if (shouldSuppressExternalSettingsIntent(intent, guestPackage)) {
                TessellaLog.i(TAG, "guest external settings intent suppressed: $intent")
                val activity = who as? Activity
                if (requestCode >= 0 && activity != null) {
                    val resultTarget = target as? Activity ?: activity
                    val resultWho = target as? String
                    android.os.Handler(Looper.getMainLooper()).post {
                        if (resultWho != null) {
                            GuestNatives.dispatchActivityResult(
                                resultTarget,
                                resultWho,
                                requestCode,
                                Activity.RESULT_CANCELED,
                                null,
                            )
                        } else {
                            deliverActivityResult(resultTarget, requestCode, Activity.RESULT_CANCELED, null)
                        }
                    }
                }
                return null
            }
            TessellaLog.i(TAG, "guest startActivity leaves the container: $intent")
            val activity = who as? Activity
            if (requestCode < 0 || activity == null) {
                // Keep external activities in their own task so they can never
                // become rootOfTask in the guest's task and break isTaskRoot().
                val external = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                host.startActivity(external, options)
                return null
            }
            val hostCode = allocateExternalRequestCode()
            externalRequests[hostCode] = ExternalRequest(
                activity = target as? Activity ?: activity,
                who = target as? String,
                requestCode = requestCode,
            )
            try {
                host.startActivityForResult(intent, hostCode, options)
            } catch (error: RuntimeException) {
                // The platform refused the start; no result will ever arrive.
                externalRequests.remove(hostCode)
                throw error
            }
            return null
        }
    }

    private val instrumentation by lazy { GuestInstrumentation() }

    /**
     * Everything a launch needs that does not touch the view hierarchy, done on
     * a worker thread.
     *
     * Booting the guest userland, mapping the archive's ARMv7 libraries and
     * running their JNI_OnLoad take seconds, and the platform kills an activity
     * whose main thread is unavailable for 5. The framework's input dispatcher
     * is what enforces that, so the work has to happen off the main thread.
     */
    private class Prepared(
        val name: String,
        val activityActivity: android.content.pm.ActivityInfo,
        val loader: ClassLoader,
        val resources: Resources,
        val archiveInfo: android.content.pm.ApplicationInfo?,
        val providers: Array<android.content.pm.ProviderInfo>?,
        val processName: String?,
        /** The process the manifest runs the application in: its package unless renamed. */
        val mainProcess: String,
        val targetSdk: Int,
        val apkPath: String,
        val screenOrientation: Int,
        val packageName: String,
        val virtualWidth: Int,
        val virtualHeight: Int,
        val densityDpi: Int,
        val resolution: GuestScreen.Resolution,
        val refreshRate: Float,
        // The archive's own 64-bit activity image, when it ships one and no
        // 32-bit image. Such an archive is not a guest at all: this process's
        // core is the architecture it was built for, so the platform maps it
        // and the container only has to start the activity it exports.
        val hostLibrary: String?,
        val nativeHost: Boolean = false,
    )

    private fun prepare(apkPath: String): Prepared {
        val activity = launchableActivity(apkPath)
            ?: throw IllegalStateException(host.getString(R.string.error_no_activity))
        val name = activity.name
        // The archive's package names its data and obb folder on the shared
        // storage. The guest itself answers as the container's package, so this
        // is read from the manifest rather than from the guest's context.
        @Suppress("DEPRECATION")
        val archivePackage = host.packageManager.getPackageArchiveInfo(apkPath, 0)
            ?.packageName.orEmpty()
        GuestStorage.ensure(archivePackage)
        TessellaLog.i(TAG, "guest package: $archivePackage")
        // Tessella: modo de execução, análise estática e mods, antes de qualquer
        // biblioteca do jogo ser mapeada.
        currentGuestPackage = archivePackage
        dev.tessella.engine.TessellaSession.prepare(host, apkPath, archivePackage)
        TessellaLog.i(TAG, "guest activity: $name theme=0x${archiveTheme(activity).toString(16)}")
        // The window is rotated while the archive is being prepared, not once
        // it starts: mapping its libraries takes seconds and the platform
        // rotates asynchronously, so asking here means the guest opens on a
        // window that already has the shape its manifest asked for.
        if (activity.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            TessellaLog.i(TAG, "guest requests orientation ${activity.screenOrientation}")
            host.requestedOrientation = activity.screenOrientation
        }

        val dataDir = GuestStorage.dataDir(archivePackage)
        val obbDir = GuestStorage.obbDir(archivePackage)
        GuestDexRuntime.configureGuest(
            packageName = archivePackage,
            dataDir = dataDir,
            obbDir = obbDir,
            cpuInfo = File(host.codeCacheDir, "cpuinfo").absolutePath,
            offlineLicense = GuestLicense.enabled(host, archivePackage),
            externalRoot = GuestStorage.root().absolutePath,
        )
        val dexFiles = GuestDex.prepare(
            host,
            apkPath,
            archivePackage,
            dataDir,
            obbDir,
            ::stage,
        )
        if (dexFiles.isEmpty()) {
            throw IllegalStateException(host.getString(R.string.error_no_dex))
        }
        guestUsesActionBar = dexFiles
            .filter { it.name != "guestplatform.dex" }
            .any {
                GuestDexScan.containsAny(
                    it,
                    listOf("getActionBar", "Ldev/tessella/runtime/GuestActionBar;"),
                )
            }
        if (guestUsesActionBar) {
            TessellaLog.i(TAG, "guest uses its action bar: the window keeps it")
        }
        guestUsesLegacyGcm = dexFiles
            .filter { it.name != "guestplatform.dex" }
            .any { GuestDexScan.containsAny(it, listOf("Lcom/google/android/gcm/GCMRegistrar;")) }
        if (guestUsesLegacyGcm) {
            TessellaLog.i(TAG, "guest uses legacy GCMRegistrar: exposing com.google.android.gsf")
        }
        // The archive's own target SDK, read before anything native happens: the
        // guest's linker needs it to keep the behaviour this build was tested
        // against.
        val targetSdk = activity.applicationInfo?.targetSdkVersion ?: 0
        stage(LaunchStage.NATIVE)
        val native = nativeLibraries(apkPath)
        // A 64-bit archive names its activity's library in the manifest, the
        // way android.app.NativeActivity reads it, and the container's stand-in
        // for that class never loads anything: the file is resolved here.
        val hostLibrary = if (native.host) {
            // The image belongs to the activity that names it, which is not
            // necessarily the one launched first: a store wrapper runs before
            // the native activity and hands over to it.
            val name = activityLibrary(apkPath)
            val library = native.directory?.let { dir ->
                name?.takeIf { it.isNotEmpty() }?.let { File(dir, "lib$it.so") }
            }
            if (library == null || !library.isFile) {
                TessellaLog.i(TAG, "native: 64-bit archive without a native activity image")
                null
            } else {
                library.absolutePath
            }
        } else {
            null
        }
        GuestPackageManager.emulatedGraphics = !native.host
        val loader = GuestClassLoader(
            dexFiles.joinToString(File.pathSeparator) { it.absolutePath },
            host.codeCacheDir.absolutePath,
            native.directory,
            host.classLoader,
            apkPath,
            native.host,
        )
        // The screen the guest is going to draw on is fixed here, before its
        // resources exist: an archive layouts its interface from the screen the
        // resources describe, and those have to be the pixels of the surface it
        // renders into, not the panel's. A size or a rate the user picked is
        // read here for the same reason: the guest's resources and its display
        // are built once, so a change made while it runs belongs to the next
        // launch.
        val landscape = wantsLandscape(activity.screenOrientation)
        val resolution = GuestScreen.resolution(host, archivePackage)
        val aspect = GuestScreen.aspect(host, archivePackage)
        val (virtualWidth, virtualHeight) = virtualSize(resolution, targetSdk, landscape, aspect)
        val densityDpi = virtualDensity(resolution, minOf(virtualWidth, virtualHeight))
        val fpsUnlocked = GuestScreen.fpsUnlocked(host, archivePackage)
        val targetFps = GuestScreen.targetFps(host, archivePackage)
        val refreshRate = guestRefreshRate(
            hz = GuestScreen.refreshRate(host, archivePackage),
            fpsUnlocked = fpsUnlocked,
            targetFps = targetFps,
        )
        val screen = ApkResources.Screen(virtualWidth, virtualHeight, densityDpi)
        stage(LaunchStage.RESOURCES)
        // A failed attach is fatal: serving the container's own resources would
        // hand the guest the wrong package's assets and hide the real reason
        // behind a screen that never loads.
        val resources = ApkResources.of(host, apkPath, screen)
            ?: error("apk resources not attached: $apkPath")
        // Tessella: assets dos mods ligados por cima dos do APK.
        dev.tessella.mods.ModManager.attachAssets(host, resources, archivePackage)
        val archivePackageInfo = runCatching {
            host.packageManager.getPackageArchiveInfo(
                apkPath,
                PackageManager.GET_META_DATA or PackageManager.GET_PROVIDERS,
            )
        }.getOrNull()
        val archiveInfo = archivePackageInfo?.applicationInfo
        // A component declared in a process of its own -- a provider, usually
        // the service side of the archive's own IPC -- is hosted here, in the
        // container's single process. That process therefore has to answer as
        // the one the manifest declared the component in; the platform already
        // expanded the name to `<package>:<name>`.
        val mainProcess = archiveInfo?.processName ?: archivePackage
        val guestProcess = archivePackageInfo?.providers
            ?.asSequence()
            ?.mapNotNull { it.processName }
            ?.firstOrNull { it != mainProcess }
        return Prepared(
            name = name,
            activityActivity = activity,
            loader = loader,
            resources = resources,
            archiveInfo = archiveInfo,
            providers = archivePackageInfo?.providers,
            processName = guestProcess,
            mainProcess = mainProcess,
            targetSdk = targetSdk,
            apkPath = apkPath,
            screenOrientation = activity.screenOrientation,
            packageName = archivePackage,
            virtualWidth = virtualWidth,
            virtualHeight = virtualHeight,
            densityDpi = densityDpi,
            resolution = resolution,
            refreshRate = refreshRate,
            hostLibrary = hostLibrary,
            nativeHost = native.host,
        )
    }

    /**
     * Keeps the archive's own state flags at their values, and reports every
     * write it has to undo.
     *
     * A guard reads such a flag long after the moment it expects it set -- this
     * one sleeps three minutes from the process start and then ends the process
     * unless the flag says its engine is running -- and the flag is raised from
     * the guard's native half, which is exactly the half that is not called
     * here. Holding it raised is what a process the guard accepts looks like. The
     * value is written before the archive's own code starts, and the class is
     * initialized then too, so the guard's own default (written by its static
     * initializer) cannot overwrite it later.
     *
     * Runs on its own timer: the guest's main thread is its UI thread and must
     * not be scheduled on.
     */
    private fun holdFlags(prepared: Prepared, holds: List<String>): java.util.Timer? {
        val fields = ArrayList<Triple<java.lang.reflect.Field, Any, String>>()
        for (entry in holds) {
            val typeName = entry.substringBefore('#', "")
            val rest = entry.substringAfter('#', "")
            val fieldName = rest.substringBefore('=', "")
            val text = rest.substringAfter('=', "")
            if (typeName.isEmpty() || fieldName.isEmpty() || text.isEmpty()) {
                TessellaLog.w(TAG, "protection: unusable flag \"$entry\"")
                continue
            }
            val type = runCatching { Class.forName(typeName, true, prepared.loader) }.getOrNull()
            val field = type
                ?.let { runCatching { it.getDeclaredField(fieldName) }.getOrNull() }
                ?.also { it.isAccessible = true }
            if (field == null) {
                TessellaLog.w(TAG, "protection: no field $typeName#$fieldName")
                continue
            }
            val value: Any = when (field.type) {
                java.lang.Boolean.TYPE -> text == "true" || text == "1"
                Integer.TYPE -> text.toIntOrNull() ?: 0
                else -> {
                    TessellaLog.w(TAG, "protection: $typeName#$fieldName has no held type")
                    continue
                }
            }
            runCatching { field.set(null, value) }
            fields.add(Triple(field, value, "$typeName#$fieldName"))
        }
        if (fields.isEmpty()) {
            return null
        }
        val timer = java.util.Timer("tessella-protection", true)
        timer.schedule(object : java.util.TimerTask() {
            private var reported = 0

            override fun run() {
                for ((field, value, name) in fields) {
                    val current = runCatching { field.get(null) }.getOrNull() ?: continue
                    if (current == value) {
                        continue
                    }
                    if (reported < 8) {
                        reported++
                        TessellaLog.i(TAG, "protection: the archive set $name to $current")
                    }
                    runCatching { field.set(null, value) }
                }
            }
        }, 200L, 500L)
        return timer
    }

    /**
     * Builds the guest's native world and hosts the archive's first activity.
     * Runs on the main thread: everything it creates belongs to the view
     * hierarchy, and the guest's own code has to start on the thread the
     * platform would have started it on (see loadArchive below).
     */
    private fun start(prepared: Prepared) {
        // The guest's notifications carry icons of its own package; they are
        // drawn into bitmaps before they reach the system (GuestNotifications).
        GuestNotifications.install(host, prepared.resources, prepared.packageName)
        dev.tessella.engine.TessellaSession.lastNativeHost = prepared.nativeHost
        GuestPresent.resetSession()
        GuestPresent.msaaSamples = GuestScreen.msaa(host, prepared.packageName)
        GuestPresent.fpsUnlocked = GuestScreen.fpsUnlocked(host, prepared.packageName)
        GuestNatives.setTargetFps(GuestScreen.targetFps(host, prepared.packageName))
        GuestNatives.graphicsTweaks(
            GuestScreen.fpsUnlocked(host, prepared.packageName),
            GuestScreen.msaa(host, prepared.packageName),
            GuestScreen.anisotropy(host, prepared.packageName),
        )
        GuestCheats.applySaved(prepared.packageName)
        GuestDevice.apply(host, prepared.packageName)
        // The archive's own network switch. The guest's sockets are answered by
        // the container, so the choice has to be in place before the kernel is
        // built, not when the first request arrives.
        GuestNatives.network(GuestNetwork.bind(host, prepared.packageName))
        // The archive's license switch. The dex rewrite already answered the
        // license checks (see GuestDex.licenseCompat); this records the answer
        // for the launch diagnostics.
        val licenseOffline = GuestLicense.bind(host, prepared.packageName)
        if (licenseOffline) {
            TessellaLog.i("Tessella", "offlineLicenseCompat: active for ${prepared.packageName}")
        }
        // The loader's Gameloft DRM patches (the installer's native start
        // gate) apply while the switch is on; the flag has to be in place
        // before the libraries are mapped below (see loadArchive).
        GuestNatives.licenseCompatPatches(licenseOffline)
        // The archive's controller switch. From here on the host's gamepad
        // keys and axes reach the archive's own input queue (see
        // onInputKey/onInputMotion), and while the Xbox mode is on the
        // archive's InputDevice queries are answered by the stand-in.
        GuestController.bind(host, prepared.packageName)
        // How the finished frame is treated on its way to the panel. The mode
        // is read here and nowhere else: the guest's context is created later,
        // and the native side takes it before that happens. The path is where
        // the run writes down the GL API it found, for the archive's page.
        GuestNatives.imageEnhance(
            GuestImage.mode(host, prepared.packageName),
            GuestImage.record(host, prepared.packageName),
        )
        // Guest code reads /proc/self/cmdline to learn which of its own
        // processes it runs in. A component the archive declares in another
        // process is hosted here, in the container's single one, so that file
        // has to answer with the name the manifest declared: without it a
        // provider that serves only the archive's other process refuses the
        // archive's own main code. Embedded mode shares the launcher's process,
        // whose name is the library's, so only the standalone host renames.
        // Without a second process in the manifest the name is the archive's
        // main one -- its package, as on a device. Libraries compare it with the
        // package to decide they run in the main process and name files after
        // it; ":guest" made them skip their setup or write names with ':'.
        val guestProcess = prepared.processName ?: prepared.mainProcess
        if (host is GuestActivity) {
            if (GuestNatives.setProcessName(guestProcess)) {
                TessellaLog.i(TAG, "guest process: $guestProcess")
            } else {
                TessellaLog.w(TAG, "guest process: $guestProcess was not applied")
            }
        }
        // From here on the process carries an application: it has to keep the
        // importance a running one has, or being covered by another window is
        // enough for the platform to end it. The notification closes this
        // activity, whichever one hosts the guest (see GuestActivity). The
        // service lives in the host's own process: importance is per process,
        // and the world is in this one.
        val service = if (host is GuestActivity) {
            GuestServiceGuest::class.java
        } else {
            GuestService::class.java
        }
        if (GuestService.start(host, host.javaClass, service)) {
            serviceClass = service
            connectService(service)
        }
        stage(LaunchStage.SURFACE)
        val targetSdk = prepared.targetSdk
        // An application that declares an orientation gets the window it asked
        // for. The platform rotates the whole activity for an application
        // installed on the device, and a guest that asked for a landscape screen
        // but was handed a portrait surface draws a rotated picture -- or a
        // letterboxed strip -- however correct its own layout is. The virtual
        // screen takes the same aspect, so the picture fills the window at the
        // resolution the application was written for.
        val landscape = wantsLandscape(prepared.screenOrientation)
        TessellaLog.i(TAG, "guest orientation ${prepared.screenOrientation} landscape=$landscape")
        if (prepared.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            host.requestedOrientation = prepared.screenOrientation
        }
        // The window belongs to a current application, so a 120 Hz phone gives
        // it 120 frames a second, and a guest that steps its world once per
        // frame runs at double speed. Ask the display for the rate the guest is
        // meant to see: the era's sixty unless the user chose another one.
        val panel = host.window.attributes
        panel.preferredRefreshRate = prepared.refreshRate
        host.window.attributes = panel
        GuestDisplay.refreshRate = prepared.refreshRate
        GuestNatives.setDisplayRefreshRate(prepared.refreshRate)
        val (virtualWidth, virtualHeight) = prepared.virtualWidth to prepared.virtualHeight
        TessellaLog.i(
            TAG,
            "guest screen ${virtualWidth}x$virtualHeight at ${prepared.densityDpi}dpi " +
                "for targetSdk $targetSdk, ${prepared.resolution} ${prepared.refreshRate}Hz",
        )
        val screen = createVirtualDisplay(
            virtualWidth,
            virtualHeight,
            prepared.densityDpi,
            prepared.refreshRate,
        )
        val context = GuestContext(
            host,
            prepared.resources,
            prepared.loader,
            prepared.apkPath,
            prepared.archiveInfo,
            prepared.providers,
            GUEST_LIBRARY_DIR,
            screen.display.display,
            prepared.packageName,
            startGuest = { startGuestActivity(it, -1) },
            nativeHost = prepared.nativeHost,
            autoServicesFramework = guestUsesLegacyGcm,
        )
        GuestDisplay.setVirtual(measuredDisplay(screen.display.display))
        val guestLibraries = File(host.codeCacheDir.absolutePath + GUEST_LIBRARY_DIR)
        GuestSoLoader.libraryDir = guestLibraries
        // The archive's own libraries are mapped here and not on the thread that
        // read the dex: mapping runs their initializers, and native code that
        // records the thread it was loaded on records the main thread on a
        // device, where that thread is the process itself (tid == pid). A worker
        // is gone by the time the guest asks about "its" thread, and the guest
        // sees a stale id where a device would answer.
        //
        // The two data roots are the guest's folders on the shared storage; the
        // runtime answers /data/data/<package> and /sdcard/Android/{data,obb}/
        // <package> from them, and /sdcard in general from the container's own
        // folder, which is the root its Java half sees.
        GuestNatives.loadArchive(
            prepared.apkPath,
            host.codeCacheDir.absolutePath,
            targetSdk,
            GuestStorage.dataDir(prepared.packageName).absolutePath,
            GuestStorage.obbDir(prepared.packageName).absolutePath,
            prepared.packageName,
            GuestStorage.root().absolutePath,
            prepared.loader,
        )
        GuestExec.configure(host, prepared.packageName, guestLibraries)
        // An archive that shipped a protection SDK may have asked the container
        // to leave it out of the picture (see Silence). Applied before any of
        // the archive's own code runs, and usually absent.
        Silence.plan(prepared.packageName)?.let { guard ->
            TessellaLog.i(
                TAG,
                "guest silence: silenced=[" + guard.silenced.replace('\n', ' ') + "]" +
                    " held=" + guard.holds.joinToString(" "),
            )
            if (guard.silenced.isNotEmpty()) {
                TessellaLog.i(TAG, GuestNatives.silence(guard.silenced).trim())
            }
            protectionTimer = holdFlags(prepared, guard.holds)
        }
        // From here the process belongs to this guest world; a second launch
        // cannot build another one (see worldLoaded and worldOwner).
        worldLoaded = true
        worldOwner = this
        // The archive's native methods have to be bound before its Java part
        // calls any of them, which starts with onCreate.
        GuestNatives.registerNatives(prepared.loader)
        // An archive whose native half is 64-bit runs on the platform's own
        // linker, not in the guest world. It is handed what the platform's
        // NativeActivity hands at this point -- its library, its AssetManager and
        // the real directories it opens -- so the container's stand-in for the
        // class only has to forward the window and the lifecycle to it.
        prepared.hostLibrary?.let { library ->
            TessellaLog.i(
                TAG,
                GuestNatives.hostImage(
                    library,
                    prepared.resources.assets,
                    File(GuestStorage.dataDir(prepared.packageName), "files").absolutePath,
                    GuestStorage.resolveExternalFilesDir(prepared.packageName).absolutePath,
                    GuestStorage.obbDir(prepared.packageName).absolutePath,
                    android.os.Build.VERSION.SDK_INT,
                ).trim(),
            )
        }
        // The platform creates the archive's Application before its first
        // activity and answers getApplication() with it. Creating it before
        // loading the launch activity also matches Android's ActivityThread order
        // and lets DEX-unpacking Application stubs (e.g. StubApp) install their
        // decrypted classes before the launcher activity class is resolved.
        val application = guestApplication(prepared, context)
        val guestActivity = prepared.loader.loadClass(prepared.name)
        if (!Activity::class.java.isAssignableFrom(guestActivity)) {
            throw IllegalStateException(
                host.getString(R.string.error_not_activity, prepared.name),
            )
        }
        val session = Session(prepared, context, application, screen, virtualWidth, virtualHeight)
        this.session = session
        GuestNatives.shouldSuppressSystemExit = {
            pending.any { it is Action.Start } || closingNonTopActivity
        }
        context.activeActivityProvider = {
            session.stack.lastOrNull { !it.destroyed && !it.finished }?.activity
        }
        @Suppress("DEPRECATION")
        val declaredActivities = host.packageManager.getPackageArchiveInfo(
            prepared.apkPath,
            PackageManager.GET_ACTIVITIES,
        )?.activities?.mapNotNull { it.name }.orEmpty()
        GuestLicense.bindLaunchContext(
            declaredActivities = declaredActivities,
            launchActivity = prepared.name,
            isActivityAlive = { target ->
                val live = this.session?.stack?.filter { !it.destroyed && !it.finished }.orEmpty()
                live.lastOrNull()?.info?.name == target ||
                    (live.size >= 2 && live[live.size - 2].info.name == target)
            },
            currentActivity = {
                this.session?.stack?.lastOrNull { !it.destroyed && !it.finished }?.activity
            },
        )
        // The guest's display cannot be rotated, so the runtime is told how the
        // phone actually stands: the host's sensors report in the panel's frame,
        // and the runtime turns them into the guest's screen frame. The listener
        // keeps the value current -- the panel can turn without the window's
        // shape changing.
        pushRotation()
        val displays = host.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                pushRotation()
            }
        }
        displays?.registerDisplayListener(listener, android.os.Handler(host.mainLooper))
        displayListener = listener
        stage(LaunchStage.ACTIVITY)
        request(
            Action.Start(
                prepared.name,
                // The intent carries standard launcher action/category and names the
                // archive so an application inspecting getIntent().getAction() or
                // its component sees the same launch intent a device delivers.
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(prepared.packageName, prepared.name),
                -1,
            ),
        )
    }

    /**
     * Applies every queued activity request until the archive makes no more.
     *
     * A request runs the lifecycle steps the platform would run and asks after
     * each of them whether the archive has already moved on: an activity that
     * hands over to another one from its own onCreate is never started, and one
     * that finishes itself is never resumed. The queue is applied here, after
     * the guest callback that filled it has returned, never in the middle of
     * that callback.
     */
    private fun pump() {
        if (pumping) {
            return
        }
        pumping = true
        try {
            while (true) {
                val session = session ?: break
                val action = pending.poll() ?: break
                when (action) {
                    is Action.Start -> open(session, action)
                    is Action.Finish -> close(session, action.hosted)
                }
            }
        } catch (error: Throwable) {
            TessellaLog.e(TAG, "guest activity failed", error)
            // Nothing of the archive is on screen yet, so the host still shows
            // its launch splash and this failure would leave it there forever:
            // launch() would also see start() return normally and report
            // success. Once a first activity was settled the container keeps
            // whatever it has, as before. A request posted from the guest
            // reaches the main looper as an uncaught exception, which is what a
            // device does with a throwing onCreate as well.
            if (!settled) {
                // lifecycle() calls the callback through reflection, so the
                // archive's own exception is the target: it carries the name
                // the user is shown.
                throw (error as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: error
            }
        } finally {
            pumping = false
        }
    }

    /** Queues a request, and applies it as soon as the caller has unwound. */
    private fun request(action: Action) {
        pending.add(action)
        if (pumping) {
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            pump()
        } else {
            host.window.decorView.post { pump() }
        }
    }

    /** Builds an activity the archive asked for and drives it to the screen. */
    private fun open(session: Session, start: Action.Start) {
        val liveStack = session.stack.filter { !it.destroyed && !it.finished }
        val existingLaunchMode = liveStack.lastOrNull { it.info.name == start.className }?.info?.launchMode
            ?: archiveActivity(session.prepared, start.className)?.launchMode
            ?: ActivityInfo.LAUNCH_MULTIPLE
        val (reuse, liveIdx) = resolveActivityReuse(
            stackNames = liveStack.map { it.info.name },
            targetName = start.className,
            launchMode = existingLaunchMode,
            intentFlags = start.intent.flags,
        )
        if (reuse != ActivityReuse.CREATE && liveIdx >= 0) {
            val existing = liveStack[liveIdx]
            val stackIdx = session.stack.indexOf(existing)
            if (stackIdx >= 0) {
                when (reuse) {
                    ActivityReuse.CLEAR_TO_EXISTING -> {
                        while (session.stack.lastIndex > stackIdx) {
                            destroyHosted(session.stack.removeLast())
                        }
                    }
                    ActivityReuse.REORDER_TO_FRONT -> {
                        if (stackIdx != session.stack.lastIndex) {
                            suspendHosted(session.stack.last())
                            val targetPos = session.stack.indexOf(existing)
                            if (targetPos >= 0) {
                                session.stack.removeAt(targetPos)
                                session.stack.addLast(existing)
                            }
                        }
                    }
                    ActivityReuse.REUSE_TOP, ActivityReuse.CREATE -> Unit
                }
                existing.activity.intent = start.intent
                TessellaLog.i(
                    TAG,
                    "guest activity reused ($reuse, launchMode=$existingLaunchMode): ${existing.info.name}",
                )
                runCatching {
                    Activity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                        .apply { isAccessible = true }
                        .invoke(existing.activity, start.intent)
                }.onFailure { TessellaLog.w(TAG, "guest onNewIntent ${existing.info.name}: $it") }
                if (pending.isNotEmpty()) {
                    return
                }
                if (!existing.started) {
                    startHosted(existing)
                    if (pending.isNotEmpty()) {
                        return
                    }
                }
                if (!existing.resumed) {
                    resumeHosted(existing)
                    if (pending.isNotEmpty()) {
                        return
                    }
                }
                if (this.hosted !== existing) {
                    settle(existing)
                }
                return
            }
        }
        val caller = session.stack.lastOrNull()
        if (caller != null) {
            suspendHosted(caller)
        }
        val created = createHosted(session, start)
        if (pending.isNotEmpty()) {
            return
        }
        startHosted(created)
        if (pending.isNotEmpty()) {
            return
        }
        resumeHosted(created)
        if (pending.isNotEmpty()) {
            return
        }
        settle(created)
    }

    /**
     * Ends an activity the archive finished and hands its result to the
     * activity that asked for it, which is then resumed.
     */
    private fun close(session: Session, hosted: Hosted) {
        if (hosted.destroyed) {
            return
        }
        if (session.stack.lastOrNull() !== hosted) {
            // It finished while another activity was on top of it: it is
            // already suspended, and nothing is waiting for its result yet.
            session.stack.remove(hosted)
            val prevClosing = closingNonTopActivity
            closingNonTopActivity = session.stack.any { !it.finished && !it.destroyed }
            try {
                destroyHosted(hosted)
            } finally {
                closingNonTopActivity = prevClosing
            }
            // The activity above it may have been created while this finish was
            // still queued (see open): the archive started the next screen and
            // ended itself from the same onCreate, so the open that built the
            // new one stopped before any of its own lifecycle steps. Nothing
            // else would drive it, and the archive would sit on a created but
            // never shown activity.
            val top = session.stack.lastOrNull() ?: return
            if (top.finished || top.destroyed) {
                return
            }
            if (!top.started) {
                startHosted(top)
                if (pending.isNotEmpty()) {
                    return
                }
            }
            if (!top.resumed) {
                resumeHosted(top)
                if (pending.isNotEmpty()) {
                    return
                }
            }
            if (this.hosted !== top) {
                settle(top)
            }
            return
        }
        session.stack.removeLast()
        destroyHosted(hosted)
        val caller = session.stack.lastOrNull()
        if (caller == null) {
            guestFinished()
            return
        }
        deliverResult(caller, hosted)
        if (!caller.started) {
            startHosted(caller)
            if (pending.isNotEmpty()) {
                return
            }
        }
        if (!caller.resumed) {
            resumeHosted(caller)
            if (pending.isNotEmpty()) {
                return
            }
        }
        settle(caller)
    }

    /**
     * The archive finished every activity it had: its session is over, and the
     * host is told so it can show its own screen again.
     */
    private fun guestFinished() {
        TessellaLog.i(TAG, "guest finished: the archive has no activity left")
        destroy()
        onFinished?.invoke()
    }

    /**
     * The framework's ActivityInfo for an activity of the archive.
     *
     * The archive is not installed, so its manifest entry is read out of the
     * package file: an activity that asked for a theme of its own, or for
     * orientation and configuration changes, has to be given them exactly as a
     * device would.
     */
    private fun archiveActivity(prepared: Prepared, className: String): ActivityInfo? {
        @Suppress("DEPRECATION")
        val archive = host.packageManager.getPackageArchiveInfo(
            prepared.apkPath,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA,
        ) ?: return null
        return archive.activities?.firstOrNull { it.name == className }
    }

    /**
     * The ActivityInfo for an activity the archive's own code starts but whose
     * manifest entry is missing.
     *
     * Some repacked archives carry the activity class in their dex without the
     * manifest declaration (Avatar's installer and billing activities do): on
     * a device the explicit intent would find nothing, but the class loads
     * from the archive's dex, so the activity is hosted with a default entry
     * instead of aborting the session. The application info carries the theme
     * and the label, as the platform gives an activity that declares neither;
     * everything else stays at the platform's defaults.
     */
    private fun undeclaredArchiveActivity(session: Session, className: String): ActivityInfo? {
        val type = runCatching {
            Class.forName(className, false, session.prepared.loader)
        }.getOrNull() ?: return null
        if (type.classLoader !== session.prepared.loader ||
            !Activity::class.java.isAssignableFrom(type)
        ) {
            return null
        }
        @Suppress("DEPRECATION")
        val pkg = host.packageManager.getPackageArchiveInfo(
            session.prepared.apkPath,
            PackageManager.GET_META_DATA,
        ) ?: return null
        val info = ActivityInfo()
        info.packageName = session.prepared.packageName
        info.name = className
        info.applicationInfo = pkg.applicationInfo
        return info
    }

    /**
     * The theme an activity of the archive runs with.
     *
     * The manifest can declare the theme on <application> instead of on the
     * activity, and the platform then answers ActivityInfo.getThemeResource
     * with the application's. An archive that declares it only there was being
     * started with the platform's default theme instead: a Holo title/action
     * bar the game never accounts for, taking 48dp off a full-screen surface
     * and shifting the picture down.
     */
    private fun archiveTheme(archive: ActivityInfo): Int =
        if (archive.theme != 0) archive.theme else archive.applicationInfo?.theme ?: 0

    /**
     * The ActivityInfo the guest sees. attach() publishes it, and Activity
     * reads the parent activity, theme and orientation from it.
     *
     * The identity fields are the archive's, like getPackageName() and the
     * component: an activity that reports the container's package here while
     * its context answers the archive's name sends every PackageManager round
     * trip -- AppCompat resolves the parent activity that way -- to a package
     * the container's manifest does not declare.
     */
    /** The label attach() takes for the title: the activity's, else the application's. */
    private fun archiveTitle(prepared: Prepared, archive: ActivityInfo): CharSequence {
        fun label(res: Int, plain: CharSequence?): CharSequence? =
            plain ?: if (res != 0) runCatching { prepared.resources.getText(res) }.getOrNull() else null
        return label(archive.labelRes, archive.nonLocalizedLabel)
            ?: archive.applicationInfo?.let { label(it.labelRes, it.nonLocalizedLabel) }
            ?: prepared.packageName
    }

    private fun hostedInfo(archive: ActivityInfo): ActivityInfo {
        val info = ActivityInfo()
        info.packageName = archive.packageName
        info.name = archive.name
        info.applicationInfo = archive.applicationInfo ?: host.applicationInfo
        info.theme = archiveTheme(archive)
        // NativeActivity takes the library it has to start from the activity's
        // own meta-data, so the archive's entry has to survive.
        info.metaData = archive.metaData
        info.screenOrientation = archive.screenOrientation
        info.configChanges = archive.configChanges
        info.launchMode = archive.launchMode
        return info
    }

    /**
     * Instantiates one archive activity and gives it everything attach() would
     * normally provide. onCreate is already run; the caller drives the rest.
     */
    private fun createHosted(session: Session, request: Action.Start): Hosted {
        val prepared = session.prepared
        val archive = archiveActivity(prepared, request.className)
            ?: undeclaredArchiveActivity(session, request.className)
            ?: throw IllegalStateException(
                host.getString(R.string.error_activity_not_declared, request.className),
            )
        val type = prepared.loader.loadClass(request.className)
        val activity = type.getDeclaredConstructor().newInstance() as Activity
        val context = session.context
        val theme = archiveTheme(archive).let { declared ->
            // An archive without a theme gets the platform default of its
            // target SDK on a device: API 11 (Honeycomb) introduced Theme.Holo
            // with an action bar as the default.
            if (declared == 0 && guestUsesActionBar &&
                (archive.applicationInfo?.targetSdkVersion ?: 0) >= 11
            ) {
                android.R.style.Theme_DeviceDefault_Light_DarkActionBar
            } else {
                declared
            }
        }
        // PhoneWindow takes its theme from the context as well as from the
        // Activity, so the archive's theme has to land here: otherwise the
        // decor grows a title/action bar that the guest does not know about.
        if (theme != 0) {
            context.theme.applyStyle(theme, true)
        }
        // The guest's window is the archive's whole screen. A title or action
        // bar the platform adds on its own takes that strip off the surface, so
        // the picture starts below it and the archive's layout and hit-testing
        // are off by its height. The platform's own NoTitleBar style is applied
        // last, after the archive's theme, so no theme of an archive can put the
        // bar back.
        if (!guestUsesActionBar) {
            context.theme.applyStyle(android.R.style.Theme_NoTitleBar, true)
        }
        attachBaseContext(activity, context)
        attachFragments(activity)
        field(activity, "mResources", prepared.resources)
        field(activity, "mApplication", session.application)
        // Activity.runOnUiThread compares against mUiThread, which attach() sets
        // and the non-SDK policy denies this application's classes (max-target-o).
        // Without it every runOnUiThread only posts: work an archive queues from
        // onCreate is still pending when onResume runs, and Jetpack Joyride's
        // Facebook client dereferences the singleton its posted runnable has not
        // created yet. The field is written from native code instead.
        if (!GuestNatives.setActivityUiThread(activity, Looper.getMainLooper().thread)) {
            TessellaLog.w(TAG, "guest ui thread not set")
        }
        optional(activity, "mMainThread", activityThread())
        // The guest activity is a child of the container's activity, which is
        // how an embedded activity is declared to the platform: the questions
        // it asks about the task it lives in (isTaskRoot, the task id, the
        // orientation) are answered for the task the container runs in, and
        // finish() comes back to the host instead of ending the container.
        optional(activity, "mToken", hostToken)
        // Written from native: the non-SDK policy denies this application's
        // classes the reflection for it (see GuestNatives.setActivityParent).
        if (!GuestNatives.setActivityParent(activity, host)) {
            TessellaLog.w(TAG, "guest parent not set")
        }
        optional(activity, "mInstrumentation", instrumentation)

        optional(activity, "mActivityInfo", hostedInfo(archive))
        // attach() publishes the application info too, and Activity.getTheme()
        // reads the archive's target SDK from it to choose the platform default
        // theme. Without it the theme starts empty and the first View the
        // archive inflates fails on an android:* attribute.
        optional(activity, "mApplicationInfo", archive.applicationInfo ?: host.applicationInfo)
        // The activity names the archive's package, not the container's: the
        // guest context answers getPackageName() with the archive's name, and
        // framework code that turns the component back into a PackageManager
        // query -- AppCompat asks NavUtils for the parent activity -- has to
        // land in GuestPackageManager, where only the archive's name is known.
        // With the container's name the query misses the archive's manifest and
        // surfaces as IllegalArgumentException from AppCompatDelegate onCreate.
        optional(
            activity, "mComponent",
            ComponentName(prepared.packageName, request.className),
        )

        // The guest's own window: its decor is what gets transplanted into the
        // host, but the window still behaves normally for the guest's
        // setContentView, findViewById and theme calls. Layout-in-screen keeps
        // the decor from insetting itself for system bars, which would shift
        // the picture away from the coordinates the guest hit-tests.
        //
        // The platform builds the window against the activity, not against the
        // activity's base context: the activity is the ContextThemeWrapper that
        // owns the theme, and the window's inflater and every view it creates
        // read the theme from there.
        val window = newWindow(activity)
        // The platform builds the decor layout from the window style, and the
        // style is read from the theme: asking for the feature as well is what
        // keeps the decor from installing an action bar even when the archive's
        // theme declares one. It has to happen before any content is added.
        if (!guestUsesActionBar) {
            window.requestFeature(Window.FEATURE_NO_TITLE)
        }
        // A guest dialog is a window of its own: Dialog captures the activity's
        // manager in its constructor and adds its decor through it. The window
        // below is the hosted window, and setWindowManager gives it the host's
        // token and registers it with the platform. The manager installed into
        // the activity field further down carries the same token itself, so a
        // dialog is added against the container's activity instead of with a
        // null token. The platform casts the argument to WindowManagerImpl,
        // which is what the container's own manager is.
        window.setWindowManager(host.windowManager, hostToken, host.packageName)
        // The manager the guest adds dialogs through: the window's own, which
        // carries the host token and reaches the host's display. The virtual
        // screen size comes from the dex rewrite of getDefaultDisplay()
        // (GuestDex.defaultDisplay); a WindowManagerImpl subclass cannot do it,
        // because the class is final on current releases and failed to verify.
        field(activity, "mWindowManager", window.windowManager)
        field(activity, "mWindow", window)
        window.callback = activity
        // Activity.attach makes the activity its window inflater's private
        // factory. The inflater here is a clone of the container's, and a clone
        // keeps the original's factory: the host activity's onCreateView then
        // answered every <fragment> tag through the platform's own
        // android.app.FragmentManager, which refuses an AndroidX fragment
        // ("NavHostFragment that is not a Fragment" in Flang). FragmentActivity
        // overrides onCreateView for exactly that tag.
        privateFactory?.let { setter ->
            runCatching { setter.invoke(window.layoutInflater, activity) }
                .onFailure { TessellaLog.w(TAG, "guest inflater factory not set: $it") }
        }
        // attach() also gives the activity its title, the label of the
        // manifest entry; getTitle() answered null and xw4 called toString on it.
        optional(activity, "mTitle", archiveTitle(prepared, archive))
        val attributes = window.attributes
        attributes.flags = attributes.flags or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        window.attributes = attributes

        // The archive's theme is what removes the title bar and the action
        // bar; without it the guest gets the platform default and its content
        // is laid out below a strip that the guest does not account for.
        if (theme != 0) {
            activity.setTheme(theme)
            if (guestUsesActionBar) {
                // A child activity's theme starts as a copy of its parent's --
                // the container's, which has no action bar -- and the archive's
                // style is laid over it without force, so the parent's
                // windowActionBar=false stays. An archive that uses its bar
                // needs its own style to win.
                activity.theme.applyStyle(theme, true)
            }
        }
        activity.setIntent(request.intent)

        // The activity joins the stack before onCreate runs. An archive may
        // finish an activity from inside its own onCreate -- Marmalade's
        // permission screen starts the loader and then ends itself -- and
        // finish() arrives here as finishFromChild on the host. An activity the
        // session does not know yet is mistaken for a foreign child, and the
        // host ends instead: the window goes away while the guest keeps running
        // behind it. Registered first, the same finish() becomes the ordinary
        // "finish while creating" the queue already supports.
        val frame = GuestFrame(host, session.virtualWidth, session.virtualHeight, activity)
        val hosted = Hosted(hostedInfo(archive), activity, window, frame, request.requestCode)
        session.stack.addLast(hosted)
        try {
            lifecycle(activity, "onCreate", null)
        } catch (error: Throwable) {
            session.stack.remove(hosted)
            throw error
        }
        TessellaLog.i(TAG, "lifecycle: onCreate returned")
        // The window's decor exists only once onCreate has set its content, so
        // it is transplanted into the frame after the callback, not before it.
        frame.addView(
            window.decorView,
            FrameLayout.LayoutParams(session.virtualWidth, session.virtualHeight),
        )
        return hosted
    }

    private fun startHosted(hosted: Hosted) {        lifecycle(hosted.activity, "onStart")
        hosted.started = true
        TessellaLog.i(TAG, "lifecycle: onStart returned")
    }

    private fun resumeHosted(hosted: Hosted) {
        lifecycle(hosted.activity, "onResume")
        hosted.resumed = true
        TessellaLog.i(TAG, "lifecycle: onResume returned")
        // The archive's activity is a child of the host (see
        // GuestNatives.setActivityParent), so its own setRequestedOrientation()
        // reaches the host's window. On a device the manager keeps the
        // orientation the activity was launched with across a stop and a start,
        // and the container is the one that asked for it; the call is repeated
        // here so the window comes back as the archive declared it instead of
        // whatever the guest decided while resuming. Without it a title that
        // pinned landscape returned from the background portrait, and the guest
        // was given a portrait canvas to draw its landscape in.
        if (hosted.info.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            runCatching {
                host.requestedOrientation = hosted.info.screenOrientation
            }.onFailure { TessellaLog.w(TAG, "guest orientation: $it") }
        }
        // The platform reports the focus of the window to the activity right
        // after the resume, and an archive may drive its whole engine from
        // there: Unity's player only wakes up in onWindowFocusChanged. The
        // guest's decor never sees the host's focus, so the call is made here.
        windowFocus(hosted, true)
    }

    // ---- Tessella: controles -------------------------------------------------

    /** Controles do jogo em execução (gamepad, toque virtual, overlay). */
    private var input: dev.tessella.input.TessellaInput? = null
    private var inGameOverlay: dev.tessella.ingame.InGameOverlayHost? = null

    private var controlsTouchReported = false

    /** Raiz que segura o frame do guest e, por cima, o overlay de controles. */
    private var stageRoot: FrameLayout? = null

    /** O frame em cena, para o caminho do controle físico (see onInputKey). */
    private var stagedFrame: GuestFrame? = null

    private fun stageWith(frame: GuestFrame): FrameLayout {
        val root = stageRoot ?: FrameLayout(host).also { stageRoot = it }
        input?.detach()
        inGameOverlay?.detach()
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is GuestFrame && child !== frame) {
                child.visibility = View.GONE
            }
        }
        if (frame.parent !== root) {
            (frame.parent as? ViewGroup)?.removeView(frame)
            root.addView(
                frame,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        frame.visibility = View.VISIBLE
        frame.bringToFront()
        stagedFrame = frame
        val session = session
        val pkg = currentGuestPackage
        if (session != null && pkg != null) {
            val controls = input ?: runCatching {
                dev.tessella.ui.theme.ThemeStore.init(host)
                dev.tessella.input.TessellaInput(
                    host,
                    pkg,
                    File(GuestStorage.root(), "controls/$pkg.json"),
                ).also { created ->
                    created.accent = dev.tessella.ui.theme.TessellaTokens.from(dev.tessella.ui.theme.ThemeStore.current).accent
                }
            }.onFailure { TessellaLog.w(TAG, "controles indisponíveis: $it") }.getOrNull()
            input = controls
            frame.touchFilter = controls?.let { c -> { event: MotionEvent -> c.onGuestTouch(event) } }
            controls?.attach(
                root,
                session.virtualWidth,
                session.virtualHeight,
                injectTouch = { event ->
                    if (!controlsTouchReported) {
                        controlsTouchReported = true
                        TessellaLog.i(TAG, "controles: primeiro toque entregue ao jogo ${event.actionMasked} " +
                            "${event.pointerCount} ponteiro(s) em ${event.x.toInt()},${event.y.toInt()} (pixels do guest)")
                    }
                    frame.deliver(event)
                },
                injectKey = { event -> frame.deliverKey(event) },
            )
            controls?.onOpenInGameMenu = { inGameOverlay?.toggleMenu() }
            controls?.onPanelVisibilityChanged = { open -> inGameOverlay?.setControlsOverlayOpen(open) }
            val overlay = inGameOverlay ?: dev.tessella.ingame.InGameOverlayHost(
                context = host,
                packageName = pkg,
                guestTitle = runCatching {
                    session.context.applicationInfo
                        .loadLabel(session.context.packageManager)
                        .toString()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg,
                onEditControls = { openControlsEditor() },
                onExitGame = { exitFromInGameMenu() },
                onRestartGame = { restartFromInGameMenu(pkg) },
                onRefreshRateUpdate = { unlocked, targetFps ->
                    applyHostRefreshRate(pkg, unlocked, targetFps)
                },
                nativeHost = session.prepared.nativeHost,
            ).also { inGameOverlay = it }
            controls?.let { overlay.setControlsOverlayOpen(it.isPanelOpen()) }
            overlay.attach(root)
        }
        return root
    }

    /** Tecla física: os controles do Tessella decidem primeiro (true = consumida). */
    fun onInputKey(event: KeyEvent): Boolean {
        if (inGameOverlay?.isMenuOpen == true) {
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                    inGameOverlay?.closeMenu()
                }
                return true
            }
            return false
        }
        if (runCatching { input?.onKeyEvent(event) == true }.getOrDefault(false)) {
            return true
        }
        return forwardControllerKey(event)
    }

    /** Eixos do gamepad: idem, e depois a fila de input do próprio archive. */
    fun onInputMotion(event: MotionEvent): Boolean {
        if (inGameOverlay?.isMenuOpen == true) {
            return false
        }
        if (runCatching { input?.onGenericMotionEvent(event) == true }.getOrDefault(false)) {
            return true
        }
        return forwardControllerMotion(event)
    }

    /**
     * O caminho do controle físico: a tecla de um gamepad chega à fila de
     * input do archive como num aparelho, em vez de morrer na árvore de views
     * do host. Só com o switch ligado e quando o evento vem do próprio
     * gamepad; BACK continua com o tratamento de sempre (o escape hatch).
     */
    private fun forwardControllerKey(event: KeyEvent): Boolean {
        if (!GuestController.forwards || event.keyCode == KeyEvent.KEYCODE_BACK) {
            return false
        }
        // The full constants compared as a mask: a plain keyboard shares the
        // CLASS_BUTTON bit with GAMEPAD and DPAD, and a partial mask would
        // forward every key of the host to the archive.
        val fromController =
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                (event.source and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
        if (!fromController) {
            return false
        }
        val frame = stagedFrame ?: return false
        if (frame.deliverKeyQueue(event)) {
            return true
        }
        // The archive's activity is not a NativeActivity: it has no native
        // input queue, so deliver to its view tree and hosted Activity
        // (SDLActivity / UnityPlayerActivity / GodotActivity override Activity
        // key handlers directly).
        if (frame.deliverKey(event) || frame.deliverKeyToActivity(event, hosted?.activity)) {
            if (!frame.keyForwardReported) {
                frame.keyForwardReported = true
                TessellaLog.i(
                    TAG,
                    "controllerCompat: first gamepad key ${event.keyCode} " +
                        "(source=${event.source}) delivered to the archive",
                )
            }
            return true
        }
        return false
    }

    private fun forwardControllerMotion(event: MotionEvent): Boolean {
        if (!GuestController.forwards) {
            return false
        }
        val fromController =
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!fromController) {
            return false
        }
        val frame = stagedFrame ?: return false
        if (frame.deliverMotionQueue(event)) {
            return true
        }
        return frame.deliverMotion(event, hosted?.activity)
    }

    /** Abre o editor de controles sobre o jogo. */
    fun openControlsEditor() {
        input?.openEditor()
    }

    fun openCheats() {
        input?.openCheats()
    }

    fun openInGameMenu() {
        inGameOverlay?.openMenu()
    }

    fun configureMonitorDebug(enabled: Boolean?, orientation: dev.tessella.monitor.MonitorOrientation?) {
        inGameOverlay?.configureMonitorDebug(enabled, orientation)
    }

    private fun exitFromInGameMenu() {
        TessellaLog.i(TAG, "exiting guest from in-game side menu")
        val finishHost = onFinished
        if (finishHost != null) {
            finishHost()
        } else {
            host.finish()
        }
    }

    private fun restartFromInGameMenu(packageName: String) {
        TessellaLog.i(TAG, "restarting guest $packageName from in-game side menu")
        val restartIntent = Intent(host, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_LAUNCH, packageName)
            .putExtra(MainActivity.EXTRA_RESTART_GUEST, true)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        runCatching { host.startActivity(restartIntent) }
        val finishHost = onFinished
        if (finishHost != null) {
            finishHost()
        } else {
            host.finish()
        }
    }

    /** Puts the activity's decor into the host and makes it the visible one. */
    private fun settle(hosted: Hosted) {
        val frame = hosted.frame
        // The guest decor is not a window of its own, so the host's system bar
        // insets must not reach it: they would shift its content down inside
        // the virtual area while the guest still hit-tests from 0.
        frame.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.view.WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }
        stage(LaunchStage.READY)
        val staged = stageWith(frame)
        // The stage is reused from one activity of the archive to the next, and
        // from the second one on it is already the host's content. Setting it
        // again takes it out of the window and puts it back, so every view of
        // the activity that was just added is detached at once: a
        // GLSurfaceView then asks its GL thread to exit and waits for it from
        // the main thread (Freedoom's game screen never appeared, its
        // MyGLSurfaceView waiting in requestExitAndWait). A device never
        // detaches a view that is staying on screen.
        if (staged.parent == null) {
            host.setContentView(staged)
        }
        // The archive is visible from here, so a later failure keeps what the
        // session already has instead of taking the splash down with it.
        settled = true
        // The queue a native activity reads its touches from. It belongs to the
        // window, and the container hands it over with every window the archive
        // names to it (see windowCreated); this call is for an archive that
        // installs its own surface and never names one, so the queue has to
        // reach that archive without a window of ours.
        //
        // Only a NativeActivity has a native input queue. A plain Java activity
        // the archive opens over it -- Toca Boca's intro video player is one --
        // never reaches onInputQueueCreated on a device; delivering it there
        // made Unity's input thread detach its queue, and the re-delivery when
        // the native activity came back left the queue on a looper the game
        // thread no longer polls, so no touch ever reached the game again.
        if (!hosted.inputQueueDelivered && isNativeActivity(hosted.activity)) {
            hosted.inputQueueDelivered = true
            GuestNatives.inputQueue()
        }
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(host.window, false)
        val bars = androidx.core.view.WindowCompat.getInsetsController(host.window, frame)
        bars.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        bars.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        this.hosted = hosted
        TessellaLog.i(TAG, "guest activity shown: ${hosted.info.name}")
        if (hosted.focusPending) {
            // The window is on screen now, so the focus that was withheld can
            // be reported (see windowFocus). It is posted rather than delivered
            // here because the platform reports the focus of a window after its
            // first traversal, not in the middle of adding it.
            frame.post {
                if (hosted.focusPending && hosted.resumed && this.hosted === hosted) {
                    windowFocus(hosted, true)
                }
            }
        }
    }

    /**
     * Takes an activity off the screen without ending it.
     *
     * Another activity of the archive is above it now, so it goes through the
     * two steps the platform runs for a covered activity, and keeps everything
     * it built: the frame, the views and its state stay for the moment it is
     * resumed again.
     */
    private fun suspendHosted(hosted: Hosted) {
        if (hosted.resumed) {
            windowFocus(hosted, false)
            lifecycle(hosted.activity, "onPause")
            hosted.resumed = false
        }
        if (hosted.started) {
            lifecycle(hosted.activity, "onStop")
            hosted.started = false
        }
        if (this.hosted === hosted) {
            this.hosted = null
        }
    }

    /**
     * Ends an activity for good.
     *
     * The archive's finish() arrives here through the host (see createHosted)
     * instead of through the activity service, so the container ends the
     * activity itself, in the order the platform would.
     */
    private fun destroyHosted(hosted: Hosted) {
        if (hosted.destroyed) {
            return
        }
        hosted.destroyed = true
        if (this.hosted === hosted) {
            this.hosted = null
        }
        runCatching {
            if (hosted.resumed) {
                windowFocus(hosted, false)
                TessellaLog.i(TAG, "destroy: pause ${hosted.info.name}")
                lifecycle(hosted.activity, "onPause")
                hosted.resumed = false
                TessellaLog.i(TAG, "destroy: paused ${hosted.info.name}")
            }
            if (hosted.started) {
                lifecycle(hosted.activity, "onStop")
                hosted.started = false
            }
            lifecycle(hosted.activity, "onDestroy")
            TessellaLog.i(TAG, "destroy: destroyed ${hosted.info.name}")
        }.onFailure { TessellaLog.w(TAG, "guest activity ${hosted.info.name}: $it") }
        dismissOrphanedDialogs(hosted)
        (hosted.frame.parent as? ViewGroup)?.removeView(hosted.frame)
        if (stagedFrame === hosted.frame) {
            stagedFrame = null
        }
    }

    private fun contextBelongsTo(context: Context?, target: Activity): Boolean {
        var current = context
        var depth = 0
        while (current != null && depth < 16) {
            if (current === target) {
                return true
            }
            current = (current as? ContextWrapper)?.baseContext
            depth++
        }
        return false
    }

    private fun snapshotWindowViews(): List<View> {
        val wmgClass = Class.forName("android.view.WindowManagerGlobal")
        val getInstance = runCatching { wmgClass.getMethod("getInstance") }.getOrNull()
            ?: GuestNatives.platformStaticMethod(
                wmgClass,
                "getInstance",
                "()Landroid/view/WindowManagerGlobal;",
            )?.apply { isAccessible = true }
            ?: return emptyList()
        val instance = getInstance.invoke(null) ?: return emptyList()
        val mViewsField = runCatching {
            wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
        }.getOrNull() ?: runCatching {
            GuestNatives.platformField(wmgClass, "mViews", "Ljava/util/ArrayList;")
                ?.apply { isAccessible = true }
        }.getOrNull()
        if (mViewsField != null) {
            val lock = runCatching {
                val lockField = runCatching {
                    wmgClass.getDeclaredField("mLock")
                }.getOrNull() ?: GuestNatives.platformField(wmgClass, "mLock", "Ljava/lang/Object;")
                lockField?.apply { isAccessible = true }?.get(instance)
            }.getOrNull()
            val list = if (lock != null) {
                synchronized(lock) { (mViewsField.get(instance) as? List<*>)?.filterIsInstance<View>() }
            } else {
                (mViewsField.get(instance) as? List<*>)?.filterIsInstance<View>()
            }
            if (list != null) {
                return list
            }
        }
        val namesMethod = runCatching { wmgClass.getMethod("getViewRootNames") }.getOrNull()
            ?: GuestNatives.platformMethod(wmgClass, "getViewRootNames", "()[Ljava/lang/String;")
                ?.apply { isAccessible = true }
        val names = runCatching { namesMethod?.invoke(instance) as? Array<*> }.getOrNull()
            ?: return emptyList()
        val getRootView = runCatching {
            wmgClass.getMethod("getRootView", String::class.java)
        }.getOrNull() ?: GuestNatives.platformMethod(
            wmgClass,
            "getRootView",
            "(Ljava/lang/String;)Landroid/view/View;",
        )?.apply { isAccessible = true }
            ?: return emptyList()
        return names.mapNotNull { name ->
            (name as? String)?.let { runCatching { getRootView.invoke(instance, it) as? View }.getOrNull() }
        }
    }

    private fun viewWindow(view: View): Window? {
        var cls: Class<*>? = view.javaClass
        while (cls != null && cls != View::class.java) {
            val field = runCatching {
                cls.getDeclaredField("mWindow").apply { isAccessible = true }
            }.getOrNull() ?: runCatching {
                GuestNatives.platformField(cls, "mWindow", "Lcom/android/internal/policy/PhoneWindow;")
                    ?: GuestNatives.platformField(cls, "mWindow", "Landroid/view/Window;")
            }.getOrNull()?.apply { isAccessible = true }
            if (field != null) {
                return runCatching { field.get(view) as? Window }.getOrNull()
            }
            cls = cls.superclass
        }
        return null
    }

    /**
     * Dismisses/removes any Dialog windows left behind by [hosted] so a finished
     * child activity (such as an installer checking a license dialog) does not
     * leave an orphaned modal overlay on top of the activity beneath it.
     */
    private fun dismissOrphanedDialogs(hosted: Hosted) {
        runCatching {
            val views = snapshotWindowViews()
            if (views.isEmpty()) {
                return
            }
            val protected = HashSet<View>()
            host.window?.peekDecorView()?.let { protected.add(it) }
            hosted.window.peekDecorView()?.let { protected.add(it) }
            session?.stack?.forEach { entry ->
                entry.window.peekDecorView()?.let { protected.add(it) }
            }
            for (view in views) {
                if (view in protected || !contextBelongsTo(view.context, hosted.activity)) {
                    continue
                }
                val dialog = viewWindow(view)?.callback as? Dialog
                if (dialog != null) {
                    runCatching { dialog.dismiss() }
                        .onSuccess {
                            TessellaLog.i(
                                TAG,
                                "destroy: dismissed orphaned dialog ${dialog.javaClass.name} for ${hosted.info.name}",
                            )
                        }
                        .onFailure {
                            TessellaLog.w(TAG, "destroy: dialog dismiss failed for ${hosted.info.name}: $it")
                        }
                }
                if (view.isAttachedToWindow) {
                    runCatching { host.windowManager.removeViewImmediate(view) }
                        .onSuccess {
                            TessellaLog.i(
                                TAG,
                                "destroy: removed orphaned window ${view.javaClass.name} for ${hosted.info.name}",
                            )
                        }
                }
            }
        }.onFailure {
            TessellaLog.w(TAG, "destroy: orphaned dialog sweep skipped for ${hosted.info.name}: $it")
        }
    }

    /**
     * An archive activity called finish().
     *
     * The guest activity is a child of the host activity (see createHosted), so
     * the platform hands that request here instead of ending the container's own
     * activity. It is queued: a finish() from onCreate must not run inside the
     * callback that made it.
     *
     * Returns false when the activity is not one of the archive's, so the host
     * can let the platform handle its own children.
     */
    fun finishGuestActivity(activity: Activity): Boolean {
        val hosted = session?.stack?.firstOrNull { it.activity === activity }
        if (hosted == null) {
            // A finish from one of the archive's own activities belongs to the
            // archive even when that activity is already gone — the archive calls
            // finish() from its own onDestroy, right after the container destroyed
            // it. Answering false hands the child to the platform, and the
            // platform finishes this activity, which ends the whole session.
            val prepared = session?.prepared
            if (prepared != null && activity.javaClass.classLoader === prepared.loader) {
                TessellaLog.i(TAG, "guest finish: ${activity.javaClass.name} already gone")
                return true
            }
            return false
        }
        if (hosted.finished) {
            return true
        }
        hosted.finished = true
        // Activity.isFinishing reads this field, and the platform would have set
        // it: an archive that checks it after finish() has to see the truth.
        optional(hosted.activity, "mFinished", true)
        hosted.resultCode = resultCode(hosted.activity)
        hosted.resultData = resultData(hosted.activity)
        request(Action.Finish(hosted))
        return true
    }

    /**
     * Activity.navigateUpTo from an archive activity, which the platform hands
     * to the host (navigateUpToFromChild) because the host is its parent. Left
     * to the platform, it would navigate the container's own task and end the
     * session. As on a device: the activities above the parent finish, or the
     * parent starts when it is not in the stack and the caller finishes.
     */
    fun navigateUpGuest(child: Activity, upIntent: Intent): Boolean {
        val session = session ?: return false
        if (session.stack.none { it.activity === child }) {
            return false
        }
        val component = upIntent.component ?: return false
        val className = resolveGuestActivity(session, component.className) ?: return false
        val stack = session.stack.toList()
        val parent = stack.indexOfLast { it.info.name == className && !it.finished }
        if (parent >= 0) {
            stack.drop(parent + 1).asReversed().forEach { finishGuestActivity(it.activity) }
            return true
        }
        if (!startGuestActivity(upIntent, -1)) {
            return false
        }
        stack.filter { !it.finished }.asReversed().forEach { finishGuestActivity(it.activity) }
        return true
    }

    /**
     * Hosts an intent that names one of the archive's own activities.
     *
     * The archive is not installed, so the platform has no record of its
     * activities and an explicit intent naming one comes back as
     * ActivityNotFoundException. The class itself is already loaded from the
     * archive's dex in this process, so the activity is built here instead.
     *
     * Returns false for anything the guest does not own, including a class its
     * class loader did not define: that intent has to leave the container.
     */
    fun startGuestActivity(intent: Intent, requestCode: Int): Boolean {
        val session = session ?: return false
        val component = intent.component ?: implicitGuestActivity(session, intent) ?: return false
        val className = resolveGuestActivity(session, component.className) ?: return false
        TessellaLog.i(TAG, "guest activity requested: $className")
        // The copy carries the resolved class and the archive's package: the
        // intent is handed to the guest through setIntent, so both halves have
        // to describe the package GuestPackageManager answers for.
        val forwarded = Intent(intent)
        forwarded.component = ComponentName(session.prepared.packageName, className)
        request(Action.Start(className, forwarded, requestCode))
        return true
    }

    /**
     * Hands an external result to the guest that asked for it.
     *
     * The platform answers the host activity, because that is the activity it
     * saw make the request (see [GuestInstrumentation.leaveContainer]). This
     * maps the host's code back to the guest's target and request code and
     * delivers the result the way the platform would have: through the
     * activity's own onActivityResult, or through its fragment dispatcher when
     * the guest asked from a fragment.
     *
     * Returns false for a code that belongs to neither the container nor a
     * running guest, so the host activity can leave it to the platform (and to
     * androidx).
     */
    fun onHostActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val request = externalRequests.remove(requestCode)
        if (request == null) {
            // A request that left through the platform's own instrumentation
            // rather than this launcher's still comes back to the host: the
            // guest activity carries the host token, so the platform keys the
            // result on this activity record and keeps the guest's own code.
            // The resumed guest is the one that asked.
            val current = hosted
            if (requestCode >= 0 && current != null) {
                deliverActivityResult(current.activity, requestCode, resultCode, data)
                return true
            }
            return false
        }
        val activity = request.activity ?: return true
        if (request.who != null) {
            val delivered = GuestNatives.dispatchActivityResult(
                activity,
                request.who,
                request.requestCode,
                resultCode,
                data,
            )
            if (!delivered) {
                TessellaLog.w(TAG, "activity result undeliverable: ${request.who}")
            }
            return true
        }
        deliverActivityResult(activity, request.requestCode, resultCode, data)
        return true
    }

    /** Invokes an activity's onActivityResult as the platform does. */
    private fun deliverActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        runCatching {
            val method = Activity::class.java.getDeclaredMethod(
                "onActivityResult",
                Integer.TYPE,
                Integer.TYPE,
                Intent::class.java,
            )
            method.isAccessible = true
            method.invoke(activity, requestCode, resultCode, data)
        }.onFailure { TessellaLog.w(TAG, "guest activity result: $it") }
    }

    /**
     * The activity an implicit intent that names the archive's package starts.
     *
     * The platform does not know the archive and answers such an intent with
     * ActivityNotFoundException; the guest's package manager resolves it from
     * the manifest, as a start does on a device (MATCH_DEFAULT_ONLY), and an
     * alias starts its target. An intent that names no package stays the
     * platform's.
     */
    private fun implicitGuestActivity(session: Session, intent: Intent): ComponentName? {
        if (intent.`package` != session.prepared.packageName) {
            return null
        }
        val info = session.context.packageManager
            .resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo ?: return null
        return ComponentName(info.packageName, info.targetActivity ?: info.name)
    }

    /**
     * The class an intent names when that intent belongs to the archive.
     *
     * A guest normally names the archive's own package, but the container's
     * name still reaches an intent built from a path or an identity the
     * platform reported, so a class name in the container's namespace is
     * resolved to the archive's part after it as well.
     */
    private fun resolveGuestActivity(session: Session, name: String): String? {
        val archive = session.prepared.packageName
        val container = host.packageName
        val candidates = buildList {
            add(name)
            if (name.startsWith("$container.")) {
                add(archive + name.removePrefix(container))
            }
            if (name.startsWith(".")) {
                add(archive + name)
            }
        }
        for (candidate in candidates) {
            val type = runCatching {
                Class.forName(candidate, false, session.prepared.loader)
            }.getOrNull() ?: continue
            if (type.classLoader === session.prepared.loader &&
                Activity::class.java.isAssignableFrom(type)
            ) {
                return candidate
            }
        }
        return null
    }

    /**
     * Hands the result of a finished activity to the one that asked for it,
     * which is the step ActivityThread takes before it resumes the caller.
     */
    private fun deliverResult(caller: Hosted, finished: Hosted) {
        val requestCode = finished.requestCode
        if (requestCode < 0) {
            return
        }
        // The activity is destroyed by the time the result is delivered, so the
        // result recorded when it called finish() is the one to hand back.
        deliverActivityResult(caller.activity, requestCode, finished.resultCode, finished.resultData)
    }

    /** The result an archive set before finishing, as the platform reads it. */
    private fun resultCode(activity: Activity): Int = runCatching {
        val field = runCatching {
            Activity::class.java.getDeclaredField("mResultCode")
        }.getOrNull() ?: GuestNatives.platformField(Activity::class.java, "mResultCode", "I")
        field?.apply { isAccessible = true }?.getInt(activity) ?: Activity.RESULT_CANCELED
    }.getOrDefault(Activity.RESULT_CANCELED)

    private fun resultData(activity: Activity): Intent? = runCatching {
        val field = runCatching {
            Activity::class.java.getDeclaredField("mResultData")
        }.getOrNull() ?: GuestNatives.platformField(
            Activity::class.java,
            "mResultData",
            "Landroid/content/Intent;",
        )
        field?.apply { isAccessible = true }?.get(activity) as? Intent
    }.getOrNull()

    /**
     * The token of the platform activity the guest is drawn in.
     *
     * The guest activity is a child of that activity, so this is the token the
     * platform knows: it is what makes isTaskRoot() answer about the task the
     * container lives in instead of about a record that does not exist.
     */
    private val hostToken: IBinder? by lazy {
        runCatching {
            val method = runCatching {
                Activity::class.java.getDeclaredMethod("getActivityToken")
            }.getOrNull() ?: GuestNatives.platformMethod(
                Activity::class.java,
                "getActivityToken",
                "()Landroid/os/IBinder;",
            )
            method?.apply { isAccessible = true }?.invoke(host) as? IBinder
        }.getOrNull()
    }

    /**
     * Starts an archive. Reading the archive's dex happens on a worker thread
     * (a cold run rewrites it for seconds); the guest's native world, its
     * window and its lifecycle are then created on the main thread.
     * The callback reports null on success.
     */
    fun launch(apkPath: String, onResult: (String?) -> Unit) {
        // One world per process: the JIT, the guest heap and the archive's
        // libraries are mapped once, and a second prepare would rebind native
        // methods the running world already uses. Two hosts can exist in one
        // process -- the library and a standalone guest activity (see
        // GuestActivity) -- so the claim is process-wide, not per activity.
        val owner = worldOwner
        if (owner != null && owner !== this) {
            TessellaLog.w(TAG, "launch refused: a guest world is already running")
            onResult(host.getString(R.string.error_app_running))
            return
        }
        worldOwner = this
        stage(LaunchStage.PREPARE)
        Thread({
            var prepared: Prepared? = null
            var failure: String? = null
            try {
                prepared = prepare(apkPath)
            } catch (error: Throwable) {
                TessellaLog.e(TAG, "guest launch failed", error)
                failure = "${error.javaClass.simpleName}: ${error.message ?: host.getString(R.string.error_no_message)}"
            }
            val ready = prepared
            host.runOnUiThread {
                // The activity may have gone away while the guest booted; putting
                // its view back at that point would resurrect a destroyed window.
                if (host.isDestroyed || host.isFinishing) {
                    return@runOnUiThread
                }
                if (ready == null) {
                    // Nothing was built, so the claim goes away with the failure.
                    releaseWorld()
                    onResult(failure)
                    return@runOnUiThread
                }
                onResult(try {
                    start(ready)
                    null
                } catch (error: Throwable) {
                    TessellaLog.e(TAG, "guest launch failed", error)
                    "${error.javaClass.simpleName}: ${error.message ?: host.getString(R.string.error_no_message)}"
                })
            }
        }, "tessella-launch").start()
    }

    private fun stage(value: LaunchStage) {
        TessellaLog.i(TAG, "launch stage: $value")
        host.runOnUiThread {
            if (!host.isDestroyed && !host.isFinishing) {
                onStage?.invoke(value)
            }
        }
    }

    /**
     * The platform paused the window the archive draws into.
     *
     * A pause stops the archive's engine -- Unity stops its player loop from
     * the focus change and from onPause, and from then on it neither renders
     * nor runs the code that answers the network -- so this is the exact point
     * at which a "the game hung" report either started or did not. The guest's
     * own onPause is arbitrary application code and may throw or take seconds,
     * and the previous silent `runCatching` left nothing in the log either
     * way; the outcome is recorded now because the rest of the session depends
     * on it.
     */
    fun pause() {
        val hosted = hosted ?: return
        hosted.resumed = false
        val start = android.os.SystemClock.uptimeMillis()
        try {
            windowFocus(hosted, false)
            lifecycle(hosted.activity, "onPause")
            TessellaLog.i(TAG, "paused: ${hosted.info.name} in ${since(start)} ms")
            // Ensure async SharedPreferences.Editor.apply() writes from guest onPause()
            // reach disk even if the user immediately swipes the app out of RAM.
            flushPendingDiskWrites()
            // Tessella: perfil quente, estatísticas do motor e relatório de mods
            // vão para o disco sempre que o jogo sai de cena.
            Thread({ dev.tessella.engine.TessellaSession.flush(currentGuestPackage) }, "tessella-flush").start()
        } catch (error: Throwable) {
            TessellaLog.w(TAG, "paused: ${hosted.info.name} failed in ${since(start)} ms: $error")
        }
    }

    /**
     * Flushes pending guest saves and engine reports synchronously when the host
     * activity stops (e.g. Home button or recents swipe before onDestroy fires).
     */
    fun flushOnStop() {
        flushPendingDiskWrites()
        runCatching { dev.tessella.engine.TessellaSession.flush(currentGuestPackage) }
        TessellaLog.flush()
    }

    /**
     * Drains Android's QueuedWork queue so every guest SharedPreferences.Editor.apply()
     * write hits disk before the :guest process is killed or swiped from RAM.
     */
    private fun flushPendingDiskWrites() {
        runCatching {
            val clazz = Class.forName("android.app.QueuedWork")
            val wait = runCatching { clazz.getMethod("waitToFinish") }.getOrNull()
                ?: GuestNatives.platformStaticMethod(clazz, "waitToFinish", "()V")
            wait?.apply { isAccessible = true }?.invoke(null)
        }.onFailure {
            TessellaLog.w(TAG, "flushPendingDiskWrites: ${it.message}")
        }
    }

    /** Tessella: pacote do jogo em execução (para o flush do motor e dos mods). */
    @Volatile
    var currentGuestPackage: String? = null
        private set

    /** Whether an archive is loaded and holding this process's window. */
    fun isRunning(): Boolean = session != null

    /**
     * The platform's back action, delivered where the archive actually reads it.
     *
     * A native activity never sees a key in Java: the platform's NativeActivity
     * takes its window's input queue, and every key reaches the archive's own
     * loop as an AINPUT_EVENT_TYPE_KEY event. That is where Minecraft answers
     * back -- its Java dispatchKeyEvent deliberately lets the key up go
     * unanswered and its onBackPressed is empty, so the pause screen is opened
     * natively from AKEYCODE_BACK. The queue is the same one touches go
     * through, so back is queued there first.
     *
     * An archive that never took the queue is an ordinary Java window, and the
     * key goes through its own key handling instead: a game answering in
     * dispatchKeyEvent or onKeyDown gets it, and the default chain ends the
     * archive's activity -- the archive leaving the screen, not the container
     * closing under it.
     *
     * Both halves of the press go to the same side: a game that acts on the key
     * up never sees it otherwise.
     *
     * Returns false when no archive is on screen, so the container keeps its
     * own back behaviour.
     */
    fun pressBack(): Boolean {
        if (input?.onBackPressed() == true) {
            return true
        }
        val overlay = inGameOverlay
        if (overlay != null && overlay.isMenuOpen) {
            overlay.closeMenu()
            return true
        }
        val hosted = hosted ?: return false
        if (overlay != null) {
            overlay.openMenu()
            return true
        }
        val time = android.os.SystemClock.uptimeMillis()
        val down = backKey(time, KeyEvent.ACTION_DOWN)
        val up = backKey(time, KeyEvent.ACTION_UP)
        if (isNativeActivity(hosted.activity) && GuestNatives.key(down)) {
            GuestNatives.key(up)
            TessellaLog.i(TAG, "back: ${hosted.info.name} queued")
            return true
        }
        val handled = runCatching {
            val downHandled = hosted.activity.dispatchKeyEvent(down)
            val upHandled = hosted.activity.dispatchKeyEvent(up)
            downHandled || upHandled
        }.onFailure { TessellaLog.w(TAG, "back: ${hosted.info.name}: $it") }.getOrDefault(false)
        TessellaLog.i(TAG, "back: ${hosted.info.name} handled=$handled")
        return true
    }

    /**
     * One half of a back press, shaped the way a device reports its own back
     * key: a keyboard source and the virtual device, no characters, no repeat.
     * An archive that inspects the event sees what it would see on a phone.
     */
    private fun backKey(time: Long, action: Int): KeyEvent = KeyEvent(
        time,
        time,
        action,
        KeyEvent.KEYCODE_BACK,
        0,
        0,
        KeyCharacterMap.VIRTUAL_KEYBOARD,
        0,
        0,
        InputDevice.SOURCE_KEYBOARD,
    )

    /**
     * The window the archive draws into is in front of the user again.
     *
     * The focus is what wakes an engine up -- Unity's player restarts from
     * the focus event, not from onResume -- and the guest's onResume is again
     * arbitrary application code. So the focus is delivered even when that
     * call throws: otherwise one failing callback leaves a paused engine that
     * keeps the last frame on screen for the rest of the session, with input,
     * network and rendering all silent and nothing in the log to say why.
     */
    fun resume() {
        val hosted = hosted ?: return
        val start = android.os.SystemClock.uptimeMillis()
        var failure: Throwable? = null
        try {
            lifecycle(hosted.activity, "onResume")
        } catch (error: Throwable) {
            failure = error
        }
        windowFocus(hosted, true)
        hosted.resumed = true
        if (failure == null) {
            TessellaLog.i(TAG, "resumed: ${hosted.info.name} in ${since(start)} ms")
        } else {
            TessellaLog.w(TAG, "resumed: ${hosted.info.name} onResume failed in ${since(start)} ms: $failure")
        }
    }

    /**
     * The window the guest draws into changed its shape.
     *
     * An archive that does not pin an orientation follows the phone -- osu!droid
     * asks for landscape from the onCreate of its menu activity -- and the
     * platform turns this activity with it. The guest's canvas was built for the
     * old shape, so the picture would be a small rectangle in the middle of the
     * window: the canvas is swapped for the new one and the archive is told
     * about the change, as it is told on the device.
     */
    fun onConfigurationChanged(config: Configuration) {
        val session = session ?: return
        // Before the shape check: a flip through 180 degrees leaves the window's
        // aspect alone while the panel the sensors report in has turned.
        pushRotation()
        val landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape == session.virtualWidth > session.virtualHeight) {
            return
        }
        // Queued: the platform is still walking its own configuration change,
        // and the activities below are torn down and built again.
        val copy = Configuration(config)
        host.window.decorView.post { rotate(copy) }
    }

    /** Gives the guest the canvas of the window's new shape (see above). */
    private fun rotate(config: Configuration) {
        val session = session ?: return
        val landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape == session.virtualWidth > session.virtualHeight) {
            return
        }
        val resolution = session.prepared.resolution
        val (width, height) = virtualSize(
            resolution,
            session.prepared.targetSdk,
            landscape,
            GuestScreen.aspect(host, session.prepared.packageName),
        )
        TessellaLog.i(TAG, "guest screen rotated: ${width}x$height")
        val densityDpi = virtualDensity(resolution, minOf(width, height))
        val metrics = android.util.DisplayMetrics()
        metrics.setTo(session.prepared.resources.displayMetrics)
        metrics.widthPixels = width
        metrics.heightPixels = height
        // The configuration the archive resolves its resources against has to
        // describe the canvas, not the panel: an archive with a landscape
        // layout folder has to see the folder its screen now matches.
        val updated = Configuration(config)
        updated.densityDpi = densityDpi
        updated.screenWidthDp = width * 160 / densityDpi
        updated.screenHeightDp = height * 160 / densityDpi
        updated.smallestScreenWidthDp = min(updated.screenWidthDp, updated.screenHeightDp)
        runCatching { session.prepared.resources.updateConfiguration(updated, metrics) }
            .onFailure { TessellaLog.w(TAG, "guest configuration: $it") }
        session.prepared.resources.displayMetrics.widthPixels = width
        session.prepared.resources.displayMetrics.heightPixels = height
        session.virtualWidth = width
        session.virtualHeight = height
        runCatching {
            session.screen.display.resize(width, height, densityDpi)
            session.screen.texture.setDefaultBufferSize(width, height)
        }
        // A renderer usually reads the surface once and follows it afterwards,
        // and an activity is told about the new configuration the way the
        // platform tells one that declares it handles the change: the window
        // hands it to the decor, and the view tree lays itself out again on the
        // canvas it now has. Tearing the activities down instead would rebuild
        // an engine in the middle of a session, which is the platform's answer
        // only for an activity that never asked to be kept.
        input?.setGuestSize(width, height)
        for (entry in session.stack) {
            entry.frame.resize(width, height)
            runCatching { entry.activity.onConfigurationChanged(config) }
                .onFailure { TessellaLog.w(TAG, "guest configuration ${entry.info.name}: $it") }
        }
    }

    fun destroy() {
        runCatching { GuestCheats.unfreezeAll() }
        runCatching { GuestCheats.reset() }
        runCatching { GuestPresent.resetSession() }
        GuestDexRuntime.clearGuest()
        runCatching { dev.tessella.engine.TessellaSession.flush(currentGuestPackage) }
        GuestDisplay.setVirtual(null)
        runCatching { inGameOverlay?.detach() }
        inGameOverlay = null
        runCatching { input?.detach() }
        input = null
        stageRoot?.removeAllViews()
        stageRoot = null
        stagedFrame = null
        displayListener?.let { listener ->
            runCatching {
                val displays = host.getSystemService(DisplayManager::class.java)
                displays?.unregisterDisplayListener(listener)
            }
        }
        displayListener = null
        // No guest, no requests: an activity an archive asks for while its
        // session is being torn down would otherwise be built on a released
        // display.
        pending.clear()
        session?.stack?.let { stack ->
            while (stack.isNotEmpty()) {
                destroyHosted(stack.removeLast())
            }
        }
        // Flush any SharedPreferences.Editor.apply() writes triggered during guest
        // onPause/onStop/onDestroy before Process.killProcess terminates :guest.
        flushPendingDiskWrites()
        hosted = null
        val session = session
        runCatching { session?.screen?.display?.release() }
        runCatching { session?.screen?.surface?.release() }
        runCatching { session?.screen?.texture?.release() }
        // A hosted guest service belongs to the guest world: its threads and its
        // callbacks must not outlive the session that started it.
        runCatching { session?.context?.destroyGuestServices() }
        this.session = null
        GuestNatives.shouldSuppressSystemExit = null
        GuestLicense.clearLaunchContext()
        // The library is a list, and a list belongs to whatever way the user
        // holds the phone; the archive's orientation only applies while it runs.
        runCatching { host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        // No guest, no guest frame rate: the window goes back to the panel's.
        runCatching {
            val panel = host.window.attributes
            panel.preferredRefreshRate = 0f
            host.window.attributes = panel
        }
        val service = serviceClass
        if (service != null) {
            serviceClass = null
            val connection = serviceConnection
            serviceConnection = null
            if (connection != null) {
                runCatching { host.unbindService(connection) }
                    .onFailure { TessellaLog.w(TAG, "guest service not unbound: ${it.message}") }
            }
            GuestService.stop(host, service)
        }
        // A session that never built a world leaves the process usable.
        releaseWorld()
        endWorld()
    }

    /**
     * Gives up the process-wide claim when nothing was built.
     *
     * A world that got as far as mapping the archive's libraries cannot be
     * handed back -- the native container has one world per process -- so the
     * claim stays until the process ends (see endWorld).
     */
    private fun releaseWorld() {
        if (!worldLoaded && worldOwner === this) {
            worldOwner = null
        }
    }

    /**
     * Binds this launcher to the guest service so the service ends with it.
     *
     * In the embedded mode the service runs in this same process -- the world
     * is here -- but a plain started service outlives the process that dies
     * without an orderly stop, which is exactly what a guest world does when it
     * exits. A binding disappears when its client does, and the service stops
     * itself on the last unbind (see [GuestService.onUnbind]), so a notification
     * cannot outlive the world it describes.
     */
    private fun connectService(service: Class<out Service>) {
        if (serviceConnection != null) {
            return
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val bound = runCatching {
            host.bindService(
                Intent(host, service),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        }.getOrDefault(false)
        if (!bound) {
            TessellaLog.w(TAG, "guest service not bound")
            return
        }
        serviceConnection = connection
    }

    /**
     * Ends the process together with the guest world it hosted.
     *
     * A guest leaves its JIT, its guest heap and its ARMv7 libraries mapped in
     * this process, ART will not map a library into a second class loader
     * ("already opened by ClassLoader ..., can't open in ClassLoader ..."), and
     * the native container has one world per process by construction. Keeping
     * the process alive would hand the next launch a dead world and a class
     * loader that cannot load a single library, which is exactly what happened
     * after the task was swiped away and the same archive was opened again. The
     * next launch therefore starts from a fresh process.
     *
     * In the standalone mode this is the guest's own process (see
     * GuestActivity): the launcher's process and the library in it are not
     * touched, and the guest's task simply goes away.
     */
    private fun endWorld() {
        if (!worldLoaded) {
            return
        }
        TessellaLog.i(TAG, "guest world ends with the process")
        protectionTimer?.cancel()
        TessellaLog.flush()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /**
     * Activity's lifecycle methods are protected, and performCreate/performStart
     * do bookkeeping that assumes a real attach(). Calling the overrides directly
     * is enough for an old application and keeps the host's own lifecycle intact.
     */
    private fun lifecycle(activity: Activity, name: String, argument: Any? = null) {
        // The platform's perform* methods prepare the activity's fragments
        // before the callback runs: performRestart and performStart clear the
        // saved-state flag so transactions may commit again, performStart and
        // performResume run what was committed meanwhile, and
        // performPause/performStop/performDestroy move them down.
        when (name) {
            "onRestart" -> fragments(activity) { it.noteStateNotSaved() }
            "onStart" -> fragments(activity) {
                it.noteStateNotSaved()
                it.execPendingActions()
            }
            "onResume" -> fragments(activity) { it.execPendingActions() }
            "onPause" -> fragments(activity) { it.dispatchPause() }
            "onStop" -> fragments(activity) { it.dispatchStop() }
            "onDestroy" -> fragments(activity) { it.dispatchDestroy() }
        }
        val method = if (name == "onCreate") {
            Activity::class.java.getDeclaredMethod(name, android.os.Bundle::class.java)
        } else {
            Activity::class.java.getDeclaredMethod(name)
        }
        method.isAccessible = true
        // Restart has no Pre/Post listeners.
        val phase = when (name) {
            "onCreate" -> "Created"
            "onStart" -> "Started"
            "onResume" -> "Resumed"
            "onPause" -> "Paused"
            "onStop" -> "Stopped"
            "onDestroy" -> "Destroyed"
            else -> null
        }
        if (phase != null) {
            dispatchLifecycleCallbacks(activity, phase, false, argument)
        }
        if (argument != null || name == "onCreate") {
            method.invoke(activity, argument)
        } else {
            method.invoke(activity)
        }
        if (phase != null) {
            dispatchLifecycleCallbacks(activity, phase, true, argument)
        }
        // ...and performCreate/performStart/performResume move them up after it.
        when (name) {
            "onCreate" -> fragments(activity) { it.dispatchActivityCreated() }
            "onStart" -> fragments(activity) { it.dispatchStart() }
            "onResume" -> fragments(activity) {
                it.dispatchResume()
                it.execPendingActions()
            }
        }
    }

    /**
     * The Pre and Post lifecycle callbacks the platform's perform* methods send
     * around each callback (API 29+). AndroidX moves a ComponentActivity's
     * Lifecycle from exactly these -- ReportFragment registers for
     * onActivityPostStarted and the rest -- so with the callbacks alone the
     * guest's Lifecycle stayed INITIALIZED for good: Compose keeps its frame
     * clock paused below STARTED and drew nothing (the DOOM & Wolfenstein RPG
     * launcher stayed white), and lifecycleScope and repeatOnLifecycle never
     * ran.
     *
     * The dispatchers (dispatchActivityPostStarted and the rest) are hidden
     * API, so they are looked up through GuestNatives.platformMethod. They
     * reach the activity's own listeners and the Application's, in the
     * platform's order.
     */
    private fun dispatchLifecycleCallbacks(activity: Activity, phase: String, post: Boolean, state: Any?) {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            return
        }
        val name = "dispatchActivity${if (post) "Post" else "Pre"}$phase"
        val withState = phase == "Created"
        if (!lifecycleDispatchers.containsKey(name)) {
            val method = runCatching {
                GuestNatives.platformMethod(
                    Activity::class.java,
                    name,
                    if (withState) "(Landroid/os/Bundle;)V" else "()V",
                )?.also { it.isAccessible = true }
            }.onFailure {
                TessellaLog.w(TAG, "lifecycle: $name is out of reach: $it")
            }.getOrNull()
            if (method == null) {
                TessellaLog.w(TAG, "lifecycle: $name is not on this release")
            }
            lifecycleDispatchers[name] = method
        }
        val method = lifecycleDispatchers[name] ?: return
        try {
            if (withState) method.invoke(activity, state) else method.invoke(activity)
        } catch (error: java.lang.reflect.InvocationTargetException) {
            // A listener the guest registered failed: on a device that is the
            // guest's exception, thrown from inside perform*.
            throw error.targetException
        }
    }

    private val lifecycleDispatchers = HashMap<String, java.lang.reflect.Method?>()

    /**
     * The activity's own android.app fragments, as the platform's perform*
     * methods drive them.
     *
     * The container calls the lifecycle callbacks themselves, not the
     * platform's perform* wrappers, and those wrappers are what move the
     * activity's FragmentController through its states: Activity.onStart and
     * onResume never do. A framework fragment added after onCreate therefore
     * stayed CREATED for good, and a DialogFragment shows its dialog from its
     * own onStart -- Toca Boca's permission explanation never appeared, and
     * the archive sat on a black screen waiting for an answer to it. The
     * support library's fragments are not affected: FragmentActivity drives
     * its own controller from the callbacks this container does call.
     */
    @Suppress("DEPRECATION")
    private fun fragments(activity: Activity, action: (android.app.FragmentController) -> Unit) {
        val controller = runCatching {
            val field = runCatching {
                Activity::class.java.getDeclaredField("mFragments")
            }.getOrNull() ?: GuestNatives.platformField(
                Activity::class.java,
                "mFragments",
                "Landroid/app/FragmentController;",
            )
            field?.apply { isAccessible = true }?.get(activity) as? android.app.FragmentController
        }.getOrNull()
        if (controller == null) {
            if (!fragmentsUnavailableReported) {
                fragmentsUnavailableReported = true
                TessellaLog.w(TAG, "fragments: the activity's controller is out of reach")
            }
            return
        }
        runCatching { action(controller) }.onFailure {
            TessellaLog.w(TAG, "fragments: ${activity.javaClass.name}: $it")
        }
    }

    private var fragmentsUnavailableReported = false

    private fun since(start: Long): Long = android.os.SystemClock.uptimeMillis() - start

    /**
     * The focus of the window, as the platform reports it to the activity.
     *
     * The guest's window is the host's window, and the guest's decor is only a
     * view inside it, so nothing would ever call this on the archive. An archive
     * may depend on it completely: Unity's activity forwards it to its player,
     * which is where the engine is told to resume rendering. Only the changes
     * are reported, as the platform reports them: the guest is never told it
     * lost a focus it never had.
     */
    private fun windowFocus(hosted: Hosted, hasFocus: Boolean) {
        if (!hasFocus) {
            hosted.focusPending = false
            if (!hosted.windowFocused) {
                return
            }
            dispatchWindowFocus(hosted, false)
            return
        }
        if (hosted.windowFocused) {
            return
        }
        // The platform reports the focus of a window that is on screen, and the
        // guest's decor may not be there yet: an archive that starts another
        // activity from its own onCreate is resumed and then covered by the
        // container before settle() ever puts its frame into the host, and the
        // platform never shows that window at all. Handing its views a focus
        // gain and a focus loss in that state arms engines that resume from the
        // second event: N.O.V.A. 3's renderer then calls GameResume() on its
        // first frame, before the engine has built its subsystems, and faults
        // on the null VoiceChat singleton. The focus waits for settle().
        if (!dispatchWindowFocus(hosted, true)) {
            hosted.focusPending = true
            TessellaLog.i(TAG, "window focus: ${hosted.info.name} waits for its window")
        }
    }

    /**
     * Tells the guest's activity and the decor's children about the focus.
     *
     * The archive's views need the same event. On a device the window's root
     * calls dispatchWindowFocusChanged on the decor: the decor's own handler
     * forwards it to the activity first, and then every view in the tree gets
     * its onWindowFocusChanged. Here the host's window already has the focus
     * when the guest decor is transplanted into it, so the views never heard of
     * it. Gameloft's copy of GLSurfaceView only lets its renderer call the
     * engine's step() after its own onWindowFocusChanged(true): N.O.V.A. 3
     * (GAND 1.0.8e) ran a frame loop that never drew, and the screen stayed
     * black until the host lost the focus and got it back. The decor's
     * children are dispatched to, in the platform's order after the activity,
     * and not the decor itself, which would call the activity a second time.
     *
     * A gain is refused while the decor is not attached to a window, because
     * the platform never delivers one in that state; a loss always goes out.
     * Returns false when the gain was refused.
     */
    private fun dispatchWindowFocus(hosted: Hosted, hasFocus: Boolean): Boolean {
        val decor = hosted.window.peekDecorView() as? ViewGroup
        if (hasFocus && (decor == null || !decor.isAttachedToWindow)) {
            return false
        }
        try {
            val method = Activity::class.java.getDeclaredMethod(
                "onWindowFocusChanged",
                java.lang.Boolean.TYPE,
            )
            method.isAccessible = true
            method.invoke(hosted.activity, hasFocus)
            TessellaLog.i(TAG, "window focus: $hasFocus delivered")
        } catch (error: Throwable) {
            TessellaLog.i(TAG, "window focus: $hasFocus failed: ${error.cause ?: error}")
        }
        hosted.windowFocused = hasFocus
        if (decor == null) {
            return true
        }
        for (index in 0 until decor.childCount) {
            val view = decor.getChildAt(index)
            try {
                view.dispatchWindowFocusChanged(hasFocus)
            } catch (error: Throwable) {
                TessellaLog.i(TAG, "window focus: $hasFocus to ${view.javaClass.name} failed: $error")
            }
        }
        return true
    }

    /**
     * The screen the application was written for, or the one the user picked.
     *
     * Games of the Android 2.x/4.x era were laid out for a 480x800 "normal"
     * phone or a 720p panel, and draw their interface in display pixels; later
     * ones expect a modern 1080p screen. The guest is given that size and the
     * picture is then scaled to the real display. A fixed size in Settings
     * replaces the era's, and the panel's own pixels replace both (see
     * GuestScreen.Resolution).
     *
     * In widescreen the short side keeps that size and the long one follows the
     * panel: these games scale their width and their height independently and
     * only lay out along the short side, so on a 19.5:9 phone the same
     * interface simply has more room, and the picture fills the display the way
     * it does when the application is installed on the device. The panel's own
     * size needs neither: it already has the panel's aspect.
     */
    private fun virtualSize(
        resolution: GuestScreen.Resolution,
        targetSdk: Int,
        landscape: Boolean,
        aspect: GuestScreen.Aspect,
    ): Pair<Int, Int> {
        if (resolution == GuestScreen.Resolution.NATIVE) {
            val (short, long) = GuestScreen.panelSize(host)
            return if (landscape) long to short else short to long
        }
        val (short, long) = when (resolution) {
            GuestScreen.Resolution.P720 -> 720 to 1280
            GuestScreen.Resolution.P1080 -> 1080 to 1920
            GuestScreen.Resolution.P1440 -> 1440 to 2560
            GuestScreen.Resolution.P2160 -> 2160 to 3840
            else -> when {
                targetSdk <= Build.VERSION_CODES.KITKAT -> 480 to 800
                targetSdk <= Build.VERSION_CODES.LOLLIPOP_MR1 -> 720 to 1280
                else -> 1080 to 1920
            }
        }
        val ratio = when (aspect) {
            GuestScreen.Aspect.ERA -> return if (landscape) long to short else short to long
            GuestScreen.Aspect.PANEL -> {
                val panel = host.resources.displayMetrics
                maxOf(panel.widthPixels, panel.heightPixels).toFloat() /
                    minOf(panel.widthPixels, panel.heightPixels)
            }
            else -> aspect.ratio
        }
        // Even: a codec or a mip chain the guest builds from the size is
        // happier with it, and the scaler maps it exactly.
        val wide = (short * ratio).toInt() and 1.inv()
        return if (landscape) wide to short else short to wide
    }

    /**
     * The density of a virtual screen.
     *
     * The guest lays its interface out in dp and the picture is scaled to the
     * panel afterwards, so the density belongs to the virtual screen, not to the
     * phone: 720p at xhdpi is the phone this era was written for, and the panel's
     * density on a 720p screen would draw every menu and dialog three times its
     * intended size. The bucket is the one nearest to that reference.
     *
     * A screen that is the panel itself answers with the panel's own density:
     * the guest then lays its interface out in the dp a real application gets on
     * this phone, which is the point of asking for the panel's pixels.
     */
    private fun virtualDensity(resolution: GuestScreen.Resolution, shortSide: Int): Int {
        if (resolution == GuestScreen.Resolution.NATIVE) {
            return host.resources.displayMetrics.densityDpi
        }
        val wanted = shortSide * 320 / 720
        return DENSITY_BUCKETS.minByOrNull { kotlin.math.abs(it - wanted) } ?: 320
    }

    /**
     * Whether the archive asked for a landscape window.
     *
     * The manifest's screenOrientation uses the same numbers as the platform's
     * requestedOrientation, so the container passes the value through unchanged;
     * this only answers the question the virtual screen has to know. An archive
     * that follows the device (unspecified, sensor, full sensor) gets the way
     * the phone is held: the display's rotation, not this activity's
     * configuration, which still describes the window the previous archive left
     * behind while the platform turns it back.
     */
    private fun wantsLandscape(screenOrientation: Int): Boolean = when (screenOrientation) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
        -> true

        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
        -> false

        else -> heldLandscape()
    }

    /**
     * Publishes how the phone stands, for the archives that ask.
     *
     * The guest's display is a virtual one and cannot be rotated: it always
     * answers zero, while a phone held in landscape answers 90 or 270. An
     * archive of the cocos2d-x era reads that answer to decide whether the
     * accelerometer samples it receives are already in screen axes, and with
     * zero it turns them an extra 90 degrees. The rewrite in [GuestDex] sends
     * those questions to [GuestDisplay], which answers this value. A flip
     * through 180 degrees keeps the window's shape, so it is pushed from the
     * display callback as well as from the configuration change.
     */
    private fun pushRotation() {
        val rotation = runCatching { safeDisplay(host)?.rotation }.getOrNull() ?: Surface.ROTATION_0
        GuestDisplay.update(rotation)
    }

    /** Whether the phone itself is held sideways, whatever the window still says. */
    private fun heldLandscape(): Boolean = runCatching {
        when (safeDisplay(host)?.rotation) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> true
            Surface.ROTATION_0, Surface.ROTATION_180 -> false
            else -> null
        }
    }.getOrNull()
        ?: (host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)

    /**
     * The rate asked of the window and of the guest's display.
     *
     * [GuestScreen.AUTO_RATE] means the rate the guest was written for, and that
     * is the era's sixty (see GUEST_FRAME_RATE); a chosen rate is passed through
     * as the preference it is, and the platform may still settle on another
     * mode when the panel is busy or the request is unsupported.
     */
    private fun guestRefreshRate(
        hz: Int,
        fpsUnlocked: Boolean = false,
        targetFps: Int = 0,
    ): Float = when {
        hz > GuestScreen.AUTO_RATE -> hz.toFloat()
        fpsUnlocked || targetFps > 60 -> GuestScreen.maxPanelRefreshRate(host).toFloat()
        else -> GUEST_FRAME_RATE
    }

    private fun applyHostRefreshRate(packageName: String, fpsUnlocked: Boolean, targetFps: Int) {
        val rate = guestRefreshRate(
            hz = GuestScreen.refreshRate(host, packageName),
            fpsUnlocked = fpsUnlocked,
            targetFps = targetFps,
        )
        GuestDisplay.refreshRate = rate
        GuestNatives.setDisplayRefreshRate(rate)
        host.runOnUiThread {
            runCatching {
                val panel = host.window.attributes
                if (panel.preferredRefreshRate != rate) {
                    panel.preferredRefreshRate = rate
                    host.window.attributes = panel
                    TessellaLog.i(TAG, "host preferredRefreshRate updated live -> ${rate}Hz (unlock=$fpsUnlocked, target=$targetFps)")
                }
            }
        }
    }

    private fun createVirtualDisplay(
        width: Int,
        height: Int,
        densityDpi: Int,
        refreshRate: Float,
    ): VirtualScreen {
        val manager = host.getSystemService(DisplayManager::class.java)
        val texture = SurfaceTexture(0)
        texture.setDefaultBufferSize(width, height)
        val surface = Surface(texture)
        // The guest paces itself after the display it draws on -- its
        // Choreographer, and any engine that asks the display for its rate,
        // read the virtual display's mode -- so the rate has to belong to that
        // display and not only to the host window. VirtualDisplayConfig is the
        // first public API that carries it, and it arrived in Android 14; below
        // it the display follows the panel and only the window requests a rate.
        val configurable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val display: VirtualDisplay? = if (configurable) {
            val config = VirtualDisplayConfig.Builder("tessella-guest", width, height, densityDpi)
                .setSurface(surface)
                .setRequestedRefreshRate(refreshRate)
                .build()
            manager.createVirtualDisplay(config)
        } else {
            manager.createVirtualDisplay(
                "tessella-guest",
                width,
                height,
                densityDpi,
                surface,
                0,
            )
        }
        if (display == null) {
            // Nothing will consume these; releasing them here keeps a refused
            // launch from leaving a large buffer behind in a live process.
            surface.release()
            texture.release()
            error("the platform refused the guest's virtual display")
        }
        return VirtualScreen(display, surface, texture)
    }

    /**
     * The permissions a guest may need before it starts.
     *
     * The archive's manifest is the declaration, and the container's own is
     * added to it: the guest asks the platform about its own package by the
     * container's name (the archive is not installed), so a permission only the
     * container declares would look like one of the guest's that it does not
     * hold.
     */
    fun declaredPermissions(apkPath: String): Set<String> {
        @Suppress("DEPRECATION")
        val archive = runCatching {
            host.packageManager.getPackageArchiveInfo(apkPath, PackageManager.GET_PERMISSIONS)
                ?.requestedPermissions
        }.getOrNull()
        @Suppress("DEPRECATION")
        val own = runCatching {
            host.packageManager.getPackageInfo(host.packageName, PackageManager.GET_PERMISSIONS)
                ?.requestedPermissions
        }.getOrNull()
        return buildSet {
            archive?.let { addAll(it) }
            own?.let { addAll(it) }
        }
    }

    /**
     * The archive's permissions that this package can actually be granted.
     *
     * The platform only grants a permission a package declares, and the archive
     * is not installed: the container's own manifest is what carries its
     * permissions. A request that mixes names the container declares with names
     * it does not comes back all-denied in one shot, because the framework
     * refuses the unknown ones before the dialog is drawn -- so an archive that
     * declares, say, camera access the container never asked for would have its
     * phone-state request silently refused as well, and the user would see a
     * dialog that closes by itself. Only the intersection is requested; the rest
     * stays denied, exactly as it would for a package that never declared it,
     * and the guest's own checks then see the platform's real answer.
     */
    fun requestablePermissions(apkPath: String): Set<String> {
        @Suppress("DEPRECATION")
        val archive = runCatching {
            host.packageManager.getPackageArchiveInfo(apkPath, PackageManager.GET_PERMISSIONS)
                ?.requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        @Suppress("DEPRECATION")
        val carried = runCatching {
            host.packageManager.getPackageInfo(host.packageName, PackageManager.GET_PERMISSIONS)
                ?.requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val requestable = (archive intersect carried) - satisfiedWithoutAsking()
        val notCarried = archive - carried
        if (notCarried.isNotEmpty()) {
            // The archive may rely on a permission the container does not
            // declare. The refusal is otherwise silent, so say it once.
            TessellaLog.i(TAG, "permissions not declared by the container: $notCarried")
        }
        return requestable
    }

    /**
     * The permissions that cannot be granted any more but that the guest already
     * sees as held.
     *
     * A current platform refuses READ and WRITE_EXTERNAL_STORAGE by target SDK,
     * so asking for them opens a dialog that closes itself with "denied" and the
     * launch then shows an error for a permission the guest never lacked. The
     * guest is answered from all files access instead (see GuestContext), so the
     * request is only noise and is skipped while that access is held.
     */
    private fun satisfiedWithoutAsking(): Set<String> =
        if (GuestStorage.isAvailable()) STORAGE_FROM_ALL_FILES else emptySet()

    private fun launchableActivity(apkPath: String): android.content.pm.ActivityInfo? {
        @Suppress("DEPRECATION")
        val archive = host.packageManager.getPackageArchiveInfo(
            apkPath,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA,
        ) ?: return null
        val activities = archive.activities ?: return null
        for (activity in activities) {
            TessellaLog.i(TAG, "activity in manifest: ${activity.name}")
        }
        // The entry point an icon starts, not the first component the manifest
        // lists: an archive may declare a helper before it (a store sign-in
        // wrapper, a licence check), and that helper then asks the platform for
        // a service the guest does not have -- a dialog where the application
        // should be. PackageManager drops intent filters, so the manifest is
        // read from the archive itself.
        val entry = runCatching {
            ZipFile(apkPath).use { zip ->
                val manifest = zip.getEntry(ApkManifest.FILE)
                if (manifest == null) {
                    null
                } else {
                    zip.getInputStream(manifest).use { ApkManifest.launcherActivity(it.readBytes()) }
                }
            }
        }.getOrNull()
        return activities.firstOrNull { it.name == entry } ?: activities.firstOrNull()
    }

    /**
     * The directory the guest's class loader resolves native library names in.
     *
     * An archive that only ships armeabi-v7a has no arm64 file for
     * System.loadLibrary to find, and the runtime refuses to continue when the
     * name is missing. The container puts its empty stand-in there under every
     * name the archive uses; the code that name refers to runs in the guest
     * world instead.
     *
     * The directory lives in the container's own cache, never in the data tree
     * the guest reads: an archive that keeps its own copies of the libraries
     * under files/ would otherwise find 64-bit stand-ins in place of the armv7
     * files it wrote, and the guest's loader cannot map those.
     */
    /**
     * The image a 64-bit archive's native activity names in its manifest.
     *
     * android.app.NativeActivity reads `android.app.lib_name` from the activity
     * it hosts, and the container asks the same entry. The archive's launcher
     * may be a wrapper that runs first and hands over to that activity, so the
     * whole manifest is scanned instead of the one activity being started.
     */
    private fun activityLibrary(apkPath: String): String? {
        @Suppress("DEPRECATION")
        val info = host.packageManager.getPackageArchiveInfo(
            apkPath,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA,
        ) ?: return null
        return info.activities?.firstNotNullOfOrNull { it.metaData?.getString(META_LIB_NAME) }
            ?: info.applicationInfo?.metaData?.getString(META_LIB_NAME)
    }

    private fun nativeLibraries(apkPath: String): NativeLibraries {
        // Android picks one ABI directory per application: armeabi-v7a when the
        // archive has one, armeabi otherwise. An archive built before the v7a
        // ABI existed still runs here, and System.loadLibrary has to find a
        // stand-in for it like any other. An archive with only 64-bit images is
        // the other case: this process's core is the architecture it was built
        // for, so the images are copied out and run on the platform's linker.
        val byAbi = LinkedHashMap<String, MutableList<String>>()
        ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement().name
                val abi = when {
                    entry.startsWith(ARM64_ABI) -> ARM64_ABI
                    entry.startsWith("lib/armeabi-v7a/") -> "lib/armeabi-v7a/"
                    entry.startsWith("lib/armeabi/") -> "lib/armeabi/"
                    else -> continue
                }
                if (entry.endsWith(".so")) {
                    byAbi.getOrPut(abi) { mutableListOf() } += entry.substringAfterLast('/')
                }
            }
        }
        val arm32 = byAbi["lib/armeabi-v7a/"] ?: byAbi["lib/armeabi/"]
        if (arm32 == null) {
            val arm64 = byAbi[ARM64_ABI]
            return if (arm64.isNullOrEmpty()) {
                NativeLibraries(null, false)
            } else {
                NativeLibraries(hostLibraries(apkPath, arm64), true)
            }
        }
        val names = arm32
        if (names.isEmpty()) {
            return NativeLibraries(null, false)
        }

        // The container's own APK stores native libraries uncompressed and does
        // not extract them to nativeLibraryDir, so the stand-in is read out of
        // the archive itself.
        val stub = ZipFile(host.applicationInfo.sourceDir).use { zip ->
            val entry = zip.getEntry("lib/arm64-v8a/${STUB_LIBRARY}") ?: return NativeLibraries(null, false)
            zip.getInputStream(entry).use { it.readBytes() }
        }

        val directory = File(
            host.codeCacheDir,
            "native-stubs/${File(apkPath).nameWithoutExtension}",
        )
        directory.deleteRecursively()
        directory.mkdirs()
        for (name in names) {
            File(directory, name).writeBytes(stub)
        }
        // Earlier builds wrote the same stand-ins under files/, where an archive
        // that keeps its own copy of the libraries finds them first. Remove that
        // directory only while it still holds nothing but the stand-ins.
        val legacy = File(host.filesDir, "native/${File(apkPath).nameWithoutExtension}")
        val leftovers = legacy.listFiles()
        if (leftovers != null && leftovers.isNotEmpty() &&
            leftovers.all { it.isFile && it.length().toInt() == stub.size &&
                it.readBytes().contentEquals(stub) }
        ) {
            legacy.deleteRecursively()
        }
        return NativeLibraries(directory.absolutePath, false)
    }

    /**
     * Copies an archive's 64-bit images out of the APK. A shared library inside
     * an archive has no path the platform's linker can open, and that linker is
     * exactly what is meant to map these: the process runs on the core they were
     * built for. The copy lives in the container's cache and is rebuilt on every
     * launch, so an update of the archive cannot leave the previous build's
     * images in place.
     */
    private fun hostLibraries(apkPath: String, names: List<String>): String {
        val directory = File(host.codeCacheDir, "native-host/${File(apkPath).nameWithoutExtension}")
        directory.deleteRecursively()
        directory.mkdirs()
        ZipFile(apkPath).use { zip ->
            for (name in names) {
                val entry = zip.getEntry("$ARM64_ABI$name") ?: continue
                zip.getInputStream(entry).use { input ->
                    File(directory, name).writeBytes(input.readBytes())
                }
            }
        }
        // The container's own images stay inside its APK: the platform keeps
        // them packed and loads them from there, so its "native library
        // directory" is empty and the linker cannot resolve one by name. The
        // trust-zone stub is exactly the image an archive expects to find by
        // name, because libnvsi lists it in DT_NEEDED, so it is unpacked next to
        // the archive's images and opened from that path first. An archive that
        // ships its own copy keeps it.
        if (names.none { it == TSEC_WRAPPER }) {
            ZipFile(host.applicationInfo.sourceDir).use { zip ->
                val entry = zip.getEntry("$ARM64_ABI$TSEC_WRAPPER") ?: return@use
                zip.getInputStream(entry).use { input ->
                    File(directory, TSEC_WRAPPER).writeBytes(input.readBytes())
                }
            }
        }
        return directory.absolutePath
    }

    /**
     * Where an archive's native libraries are answered from, and whether the
     * archive is a 64-bit one this process can run without the guest world.
     */
    private class NativeLibraries(val directory: String?, val host: Boolean)

    private fun attachBaseContext(activity: ContextWrapper, context: Context) {
        val method = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
        method.isAccessible = true
        method.invoke(activity, context)
    }

    /**
     * The Application a guest process starts with, made from the manifest's
     * <application android:name> exactly as the platform makes it.
     *
     * An archive that names none still gets one: that is what a device
     * installs, and it is the framework's own class attached to the archive's
     * base context. Falling back to the container's Application instead handed
     * the guest a context whose services are the container's -- HockeyApp asks
     * getApplication() for the phone service, receives the platform's
     * TelephonyManager, and the archive's cast to the guest class of that name
     * fails before its activity has started.
     */
    private fun guestApplication(prepared: Prepared, context: GuestContext): Application {
        // ActivityThread makes the package's loader the context class loader
        // of the thread that binds the application, and every thread the
        // archive starts afterwards inherits it. Left at the container's
        // loader, Thread.getContextClassLoader().getResourceAsStream() found
        // nothing in the archive: Feudal Tactics read a null
        // gameconfig.properties on its GL thread and died.
        Thread.currentThread().contextClassLoader = prepared.loader
        val className = prepared.archiveInfo?.className
        val application = if (className.isNullOrEmpty()) {
            Application()
        } else {
            runCatching {
                val type = Class.forName(className, true, prepared.loader)
                check(Application::class.java.isAssignableFrom(type)) {
                    "$className is not an Application"
                }
                val created = type.getDeclaredConstructor().newInstance() as Application
                TessellaLog.i(TAG, "application: $className")
                created
            }.getOrElse {
                TessellaLog.w(TAG, "application $className: $it")
                Application()
            }
        }
        // What Application.attach does before onCreate: the base context is
        // where getPackageName, getResources and getContentResolver answer from.
        attachBaseContext(application, context)
        // The platform answers getApplicationContext() with the Application
        // from inside its own onCreate as well, so publish it before that call.
        context.guestApplication = application
        // ActivityThread.handleBindApplication installs the process's providers
        // here, between attach and onCreate (see GuestContentProviders.installAll).
        context.installProviders(prepared.processName ?: prepared.mainProcess)
        application.onCreate()
        return application
    }

    /**
     * Activity.onCreate dispatches to the fragment manager, and the fragment
     * manager refuses to run until attachHost has been called: that happens in
     * Activity.attach, which is not used here.
     */
    private fun attachFragments(activity: Activity) {
        val field = runCatching {
            Activity::class.java.getDeclaredField("mFragments")
        }.getOrNull() ?: GuestNatives.platformField(
            Activity::class.java,
            "mFragments",
            "Landroid/app/FragmentController;",
        ) ?: return
        val controller = field.apply { isAccessible = true }.get(activity) ?: return
        val method = controller.javaClass.methods.firstOrNull { it.name == "attachHost" }
            ?: GuestNatives.platformMethod(
                controller.javaClass,
                "attachHost",
                "(Landroid/app/Fragment;)V",
            )
            ?: return
        method.isAccessible = true
        method.invoke(controller, null)
    }

    private fun activityThread(): Any? = runCatching {
        val type = Class.forName("android.app.ActivityThread")
        val method = runCatching { type.getDeclaredMethod("currentActivityThread") }.getOrNull()
            ?: GuestNatives.platformStaticMethod(
                type,
                "currentActivityThread",
                "()Landroid/app/ActivityThread;",
            )
        method?.apply { isAccessible = true }?.invoke(null)
    }.getOrNull()

    private fun newWindow(context: Context): Window {
        runCatching {
            val type = Class.forName("com.android.internal.policy.PhoneWindow")
            val constructor = runCatching {
                type.getDeclaredConstructor(Context::class.java)
            }.getOrNull() ?: GuestNatives.platformConstructor(
                type,
                "(Landroid/content/Context;)V",
            )
            if (constructor != null) {
                constructor.isAccessible = true
                return constructor.newInstance(context) as Window
            }
        }
        val policy = Class.forName("com.android.internal.policy.PolicyManager")
        val method = runCatching {
            policy.getDeclaredMethod("makeNewWindow", Context::class.java)
        }.getOrNull() ?: GuestNatives.platformStaticMethod(
            policy,
            "makeNewWindow",
            "(Landroid/content/Context;)Landroid/view/Window;",
        ) ?: error("PhoneWindow/PolicyManager unavailable")
        method.isAccessible = true
        return method.invoke(null, context) as Window
    }

    private fun field(target: Any, name: String, value: Any?) {
        // A guest class may declare a field with the same name as the
        // framework's (NFS Most Wanted's activity has its own `mResources`, a
        // Map). It hides the framework field by name only: skip any field that
        // is static or cannot hold the value and keep walking up to the one
        // the framework reads.
        var type: Class<*>? = target.javaClass
        while (type != null) {
            val field = try {
                type.getDeclaredField(name)
            } catch (missing: NoSuchFieldException) {
                platformFieldFallback(type, name)
            }
            if (field != null &&
                !java.lang.reflect.Modifier.isStatic(field.modifiers) &&
                (value == null || field.type.isPrimitive || field.type.isInstance(value))
            ) {
                field.isAccessible = true
                field.set(target, value)
                return
            }
            type = type.superclass
        }
        throw NoSuchFieldException("${target.javaClass.simpleName}.$name")
    }

    private fun platformFieldFallback(type: Class<*>, name: String): java.lang.reflect.Field? {
        val signature = PLATFORM_FIELD_SIGNATURES[type.name to name] ?: return null
        return runCatching { GuestNatives.platformField(type, name, signature) }.getOrNull()
    }

    private fun optional(target: Any, name: String, value: Any?) {
        runCatching { field(target, name, value) }
    }

    internal enum class ActivityReuse {
        CREATE,
        REUSE_TOP,
        CLEAR_TO_EXISTING,
        REORDER_TO_FRONT,
    }

    internal companion object {
        /**
         * Resolves Android activity reuse semantics (`singleTop`, `singleTask`, `singleInstance`,
         * `FLAG_ACTIVITY_SINGLE_TOP`, `FLAG_ACTIVITY_CLEAR_TOP`, `FLAG_ACTIVITY_REORDER_TO_FRONT`)
         * against the live hosted activity stack.
         */
        internal fun resolveActivityReuse(
            stackNames: List<String>,
            targetName: String,
            launchMode: Int,
            intentFlags: Int,
        ): Pair<ActivityReuse, Int> {
            val existingIndex = stackNames.indexOfLast { it == targetName }
            if (existingIndex < 0) {
                return ActivityReuse.CREATE to -1
            }
            val singleTaskOrInstance = launchMode == ActivityInfo.LAUNCH_SINGLE_TASK ||
                launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE
            val clearTop = (intentFlags and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0
            val singleTop = launchMode == ActivityInfo.LAUNCH_SINGLE_TOP ||
                (intentFlags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0
            val reorderToFront = (intentFlags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0
            return when {
                singleTaskOrInstance || (clearTop && singleTop) ->
                    ActivityReuse.CLEAR_TO_EXISTING to existingIndex
                singleTop && existingIndex == stackNames.lastIndex ->
                    ActivityReuse.REUSE_TOP to existingIndex
                reorderToFront ->
                    ActivityReuse.REORDER_TO_FRONT to existingIndex
                else ->
                    ActivityReuse.CREATE to -1
            }
        }
        /**
         * Resolves the cache directory visible to the guest via `Context.getCacheDir()`.
         *
         * In `native-host` mode (self-contained 64-bit archives running directly on the host linker),
         * POSIX contracts such as `unlink()` on an open temp file followed by `fstat(fd)->st_nlink == 0`
         * require real internal app storage (ext4/f2fs) instead of `/sdcard` FUSE. Emulated 32-bit games
         * preserve `GuestStorage.dataDir(guestPackage)/cache` so Java and runtime path mapping agree.
         */
        internal fun resolveGuestCacheDir(
            hostCacheDir: File,
            guestDataDir: File,
            guestPackage: String,
            nativeHost: Boolean,
        ): File = if (nativeHost) {
            File(hostCacheDir, "guest/$guestPackage").apply { mkdirs() }
        } else {
            File(guestDataDir, "cache").apply { mkdirs() }
        }

        /**
         * Resolves `Context.getCodeCacheDir()`, isolating `native-host` archives per package under the
         * host's private code cache while keeping 32-bit emulated archives unchanged.
         */
        internal fun resolveGuestCodeCacheDir(
            hostCodeCacheDir: File,
            guestPackage: String,
            nativeHost: Boolean,
        ): File = if (nativeHost) {
            File(hostCodeCacheDir, "guest/$guestPackage").apply { mkdirs() }
        } else {
            hostCodeCacheDir
        }
        const val TAG = "Tessella"
        // The launcher that owns this process's guest world, null until one is
        // built. The world belongs to the process (see endWorld), so a second
        // host -- the library and a standalone guest activity -- must not build
        // another one on top of it.
        @Volatile
        private var worldOwner: GuestLauncher? = null
        const val NATIVE_ACTIVITY = "android.app.NativeActivity"

        /** The platform class the Xbox switch answers with the stand-in. */
        const val INPUT_DEVICE = "android.view.InputDevice"

        /** The package the container's webkit stand-ins answer for (see GuestClassLoader). */
        const val WEBKIT_PACKAGE = "android.webkit."

        private val setPendingResultMethod: java.lang.reflect.Method? by lazy {
            runCatching {
                BroadcastReceiver::class.java.getMethod(
                    "setPendingResult",
                    BroadcastReceiver.PendingResult::class.java,
                )
            }.getOrNull() ?: GuestNatives.platformMethod(
                BroadcastReceiver::class.java,
                "setPendingResult",
                "(Landroid/content/BroadcastReceiver\$PendingResult;)V",
            )
        }

        private val UNINSTALLED_GUEST_SETTINGS_ACTIONS = setOf(
            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
        )

        /**
         * Returns true when a guest tries to launch an Android Settings screen
         * for its own uninstalled package (e.g. overlay permission prompts from
         * floating overlays/SDKs). Android Settings cannot list an uninstalled
         * guest package and kicking the user out to Settings disrupts gameplay
         * (and previously contaminated the guest task stack).
         */
        internal fun shouldSuppressExternalSettingsIntent(
            intent: Intent,
            guestPackage: String?,
        ): Boolean {
            val action = intent.action ?: return false
            if (action !in UNINSTALLED_GUEST_SETTINGS_ACTIONS) return false
            val data = intent.data
            if (action == android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION ||
                action == "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION"
            ) {
                return data == null ||
                    (data.scheme == "package" && (guestPackage == null || data.schemeSpecificPart == guestPackage))
            }
            if (data != null && data.scheme == "package" && guestPackage != null) {
                return data.schemeSpecificPart == guestPackage
            }
            val extraPkg = intent.getStringExtra("android.provider.extra.APP_PACKAGE")
            return guestPackage != null && extraPkg == guestPackage
        }

        /**
         * Creates an unregistered [BroadcastReceiver.PendingResult] (`TYPE_UNREGISTERED = 2`,
         * `ordered = false`, `token = null`) so static guest receivers calling `goAsync()`
         * (such as `FirebaseInstanceIdReceiver` or `GcmReceiver`) receive a non-null
         * handle whose background `finish()` is a safe no-op instead of throwing NPE.
         */
        internal fun createUnregisteredPendingResult(): BroadcastReceiver.PendingResult? {
            val cls = BroadcastReceiver.PendingResult::class.java
            for (ctor in cls.declaredConstructors) {
                val params = ctor.parameterTypes
                if (params.size == 9 &&
                    params[0] == Int::class.javaPrimitiveType &&
                    params[1] == String::class.java &&
                    params[2] == android.os.Bundle::class.java &&
                    params[3] == Int::class.javaPrimitiveType &&
                    params[4] == Boolean::class.javaPrimitiveType &&
                    params[5] == Boolean::class.javaPrimitiveType &&
                    params[7] == Int::class.javaPrimitiveType &&
                    params[8] == Int::class.javaPrimitiveType
                ) {
                    ctor.isAccessible = true
                    return runCatching {
                        ctor.newInstance(
                            0,
                            null,
                            null,
                            2,
                            false,
                            false,
                            null,
                            0,
                            0,
                        ) as BroadcastReceiver.PendingResult
                    }.getOrNull()
                }
            }
            return null
        }

        private fun attachUnregisteredPendingResult(receiver: BroadcastReceiver) {
            val pending = createUnregisteredPendingResult() ?: return
            runCatching {
                val setter = setPendingResultMethod
                if (setter != null) {
                    setter.invoke(receiver, pending)
                } else {
                    val field = runCatching {
                        BroadcastReceiver::class.java.getDeclaredField("mPendingResult")
                    }.getOrNull() ?: GuestNatives.platformField(
                        BroadcastReceiver::class.java,
                        "mPendingResult",
                        "Landroid/content/BroadcastReceiver\$PendingResult;",
                    )
                    field?.apply { isAccessible = true }?.set(receiver, pending)
                }
            }
        }

        /**
         * API 29-safe display lookup: uses `Context.display` on Android 11+
         * (API 30–37) and falls back to `DisplayManager.getDisplay(DEFAULT_DISPLAY)`
         * / `WindowManager.defaultDisplay` on Android 10 (API 29).
         */
        @Suppress("DEPRECATION")
        internal fun safeDisplay(context: Context): Display? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { context.display }.getOrNull()?.let { return it }
            }
            runCatching {
                context.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
            }.getOrNull()?.let { return it }
            return runCatching {
                (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
            }.getOrNull()
        }

        private val PLATFORM_FIELD_SIGNATURES: Map<Pair<String, String>, String> = mapOf(
            ("android.app.Activity" to "mWindow") to "Landroid/view/Window;",
            ("android.app.Activity" to "mWindowManager") to "Landroid/view/WindowManager;",
            ("android.app.Activity" to "mApplication") to "Landroid/app/Application;",
            ("android.app.Activity" to "mIntent") to "Landroid/content/Intent;",
            ("android.app.Activity" to "mComponent") to "Landroid/content/ComponentName;",
            ("android.app.Activity" to "mActivityInfo") to "Landroid/content/pm/ActivityInfo;",
            ("android.app.Activity" to "mInstrumentation") to "Landroid/app/Instrumentation;",
            ("android.app.Activity" to "mMainThread") to "Landroid/app/ActivityThread;",
            ("android.app.Activity" to "mToken") to "Landroid/os/IBinder;",
            ("android.app.Activity" to "mFragments") to "Landroid/app/FragmentController;",
            ("android.app.Activity" to "mResultCode") to "I",
            ("android.app.Activity" to "mResultData") to "Landroid/content/Intent;",
            ("android.app.Activity" to "mTitle") to "Ljava/lang/CharSequence;",
            ("android.app.Activity" to "mCurrentConfig") to "Landroid/content/res/Configuration;",
            ("android.view.ContextThemeWrapper" to "mResources") to "Landroid/content/res/Resources;",
            ("android.view.ContextThemeWrapper" to "mTheme") to "Landroid/content/res/Resources\$Theme;",
            ("android.view.ContextThemeWrapper" to "mThemeResource") to "I",
            ("android.content.ContextWrapper" to "mBase") to "Landroid/content/Context;",
        )

        /** Framework optional library attached to the host PathClassLoader via `<uses-library>`. */
        const val APACHE_HTTP_PACKAGE = "org.apache.http."

        internal fun shouldDelegateLegacyApacheFirst(name: String): Boolean =
            name.startsWith(APACHE_HTTP_PACKAGE)

        internal inline fun loadParentFirstWithGuestFallback(
            name: String,
            findLoaded: (String) -> Class<*>?,
            loadParent: (String) -> Class<*>,
            findGuest: (String) -> Class<*>,
        ): Class<*> {
            findLoaded(name)?.let { return it }
            return try {
                loadParent(name)
            } catch (_: ClassNotFoundException) {
                findGuest(name)
            }
        }

        /**
         * Context.getSharedPreferences(File, int): out of the public SDK, but in
         * every release since Android 7, and the framework's own path for a
         * preferences file it did not name itself. Null leaves the guest on the
         * container's directory.
         */
        /** LayoutInflater.setPrivateFactory, hidden; see createHosted. */
        val privateFactory: java.lang.reflect.Method? by lazy {
            GuestNatives.platformMethod(
                android.view.LayoutInflater::class.java,
                "setPrivateFactory",
                "(Landroid/view/LayoutInflater\$Factory2;)V",
            )
        }

        val preferencesByFile: java.lang.reflect.Method? by lazy {
            GuestNatives.platformMethod(
                Context::class.java,
                "getSharedPreferences",
                "(Ljava/io/File;I)Landroid/content/SharedPreferences;",
            )
        }
        const val TELEPHONY_MANAGER = "android.telephony.TelephonyManager"

        /**
         * Whether the archive's activity derives from NativeActivity. The guest
         * loader serves its own copy of that class (see GuestClassLoader), so
         * the check goes by name rather than by `is`.
         */
        fun isNativeActivity(activity: Activity): Boolean {
            var type: Class<*>? = activity.javaClass
            while (type != null) {
                if (type.name == NATIVE_ACTIVITY) {
                    return true
                }
                type = type.superclass
            }
            return false
        }
        // The NVIDIA system class a native library finds by name; the container
        // carries a copy (see NvSecureInterfaceUtil), and an archive that ships
        // its own keeps that one.
        const val NVSI_UTIL = "com.nvidia.nvsi.NvSecureInterfaceUtil"

        /** Classes of the container itself, which a guest reaches only through the dex rewrite. */
        const val CONTAINER_PACKAGE = "dev.tessella.runtime."

        const val STUB_LIBRARY = "libguestsdk.so"
        // The directory an archive's 64-bit images live in. This process's core
        // is the architecture they were built for, so they need no emulation.
        const val ARM64_ABI = "lib/arm64-v8a/"
        // The trust-zone wrapper an NVIDIA archive's security library links
        // against. The container ships the entry points (see tsec_wrapper.c).
        const val TSEC_WRAPPER = "libtsec_wrapper.so"
        // The manifest key android.app.NativeActivity reads to find the library
        // an activity is allowed to start.
        const val META_LIB_NAME = "android.app.lib_name"
        // Where the guest's own linker found the archive's libraries. An
        // application that dlopens from ApplicationInfo.nativeLibraryDir has to
        // land on the copies the container already loaded, not on the 64-bit
        // stand-ins the host class loader needs.
        const val GUEST_LIBRARY_DIR = "/tessella/app-libs"
        // The frame rate the guest's era assumes. Every archive the container
        // can run is 32-bit, so none of them was written for a faster panel: the
        // engine advances its simulation once per presented frame and counts on
        // sixty of them a second.
        const val GUEST_FRAME_RATE = 60f
        // The intent Fragment.requestPermissions and Activity.requestPermissions
        // hand to Instrumentation for the permission controller to answer, and
        // the extras its result carries. They are system API and absent from
        // the public SDK, so they are spelled out.
        const val ACTION_REQUEST_PERMISSIONS = "android.content.pm.action.REQUEST_PERMISSIONS"
        const val EXTRA_REQUEST_PERMISSIONS_NAMES =
            "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES"
        const val EXTRA_REQUEST_PERMISSIONS_RESULTS =
            "android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS"
        // The storage permissions of the Android 4 era, plus the media location
        // one that arrived with scoped storage, which all files access strictly
        // subsumes: the container itself runs from all files access and the
        // platform no longer grants any of these to any application, whatever
        // the user answers.
        val STORAGE_FROM_ALL_FILES = setOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.ACCESS_MEDIA_LOCATION",
        )
        // The densities the platform recognises. A virtual screen takes the one
        // nearest its reference, so a guest sees a real device's configuration.
        val DENSITY_BUCKETS = intArrayOf(120, 160, 240, 320, 480, 640)
    }
}
