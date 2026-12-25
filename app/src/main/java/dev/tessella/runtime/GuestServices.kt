package dev.tessella.runtime

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * The services an archive declares, hosted in this process.
 *
 * The platform only instantiates a Service for a component of an installed
 * package: the component is in the system's registry, the caller's intent is
 * routed to the process named after the package, and the lifecycle calls come
 * from ActivityThread. None of that holds for a guest archive -- it is not
 * installed, so its services are in no registry, and a bind or a start for one
 * of its own services answers exactly like a call for a package that is absent.
 * Resident Evil 4 is such a case: Bio4PreActivity binds and then starts its
 * ApkDownloaderService -- a Play APK Expansions downloader -- and shows progress
 * only while that service answers through its own Messenger, so with the service
 * missing the expansion file is never fetched and the screen waits forever.
 *
 * A guest Service is an ordinary Android Service built from the archive's own
 * class loader and attached to the guest context, so every Context call it makes
 * (package name, package manager, storage, receivers) goes through the guest, as
 * it would on a device. The class is taken from the intent, not from the
 * manifest: a repacked archive (App Cloner and the like) can lose a component
 * declaration while its code still calls it by class name.
 *
 * Lifecycle calls are delivered on the main looper, where the platform delivers
 * them, and every one of them is guarded: a guest exception ends that service,
 * not the container.
 */
class GuestServices(
    private val context: Context,
    private val loader: ClassLoader,
    private val packageName: String,
    private val application: () -> Application?,
    private val resolveImplicit: (Intent) -> ComponentName? = { null },
) {
    private class Instance(val name: String, val service: Service, val binder: IBinder?) {
        /** Started once and not stopped yet: a bind alone does not keep it alive. */
        var started = false

        /** The id of the newest start: stopSelf(startId) only ends the service with it. */
        var lastStartId = 0

        val connections: MutableSet<ServiceConnection> = LinkedHashSet()
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val instances: MutableMap<String, Instance> = HashMap()
    private val bindings: MutableMap<ServiceConnection, String> = HashMap()
    private val usable: MutableMap<String, Boolean> = HashMap()
    private var nextStartId = 1

    /**
     * Resolves an explicit or pre-Lollipop implicit [Intent] to an explicit
     * [Intent] targeting a service of this guest, or null when none matches.
     *
     * Pre-Lollipop APKs routinely pass implicit intents (action only, without
     * a ComponentName) to startService / bindService. Converting a manifest
     * match into an explicit ComponentName keeps those services working in
     * process instead of refusing them or throwing IllegalArgumentException.
     */
    fun resolveIntent(intent: Intent): Intent? {
        val explicit = intent.component
        if (explicit != null) {
            return if (explicit.packageName == packageName && explicit.className.isNotEmpty()) {
                intent
            } else {
                null
            }
        }
        val targetPackage = intent.`package`
        if (targetPackage != null && targetPackage != packageName) {
            return null
        }
        val resolved = runCatching { resolveImplicit(intent) }.getOrNull() ?: return null
        if (resolved.packageName != packageName || resolved.className.isEmpty()) {
            return null
        }
        return Intent(intent).setComponent(resolved)
    }

    /** Whether the intent targets a service of this guest (explicit or manifest-resolved). */
    fun handles(intent: Intent): Boolean = resolveIntent(intent) != null

    /** Answers a bind, or false when the guest has no such service. */
    fun bind(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
        val resolved = resolveIntent(intent) ?: return false
        val name = resolved.component?.className ?: return false
        if (!isService(name)) {
            return false
        }
        val bindIntent = Intent(resolved)
        // Registered now, not when the post runs: the caller may unbind before
        // the main thread gets to it (an activity stopped on the launch thread
        // right after it bound), and a device accepts that unbind.
        synchronized(lock) {
            if (bindings.containsKey(connection)) {
                return true
            }
            bindings[connection] = name
        }
        main.post {
            if (synchronized(lock) { bindings[connection] != name }) {
                return@post
            }
            val instance = obtain(name, bindIntent) ?: return@post
            val added = synchronized(lock) { instance.connections.add(connection) }
            if (!added) {
                return@post
            }
            val binder = instance.binder ?: return@post
            runCatching {
                connection.onServiceConnected(ComponentName(packageName, name), binder)
            }.onFailure {
                TessellaLog.e(TAG, "guest service $name not connected", it)
            }
        }
        return true
    }

    /** Answers a start, or null when the guest has no such service. */
    fun start(intent: Intent): ComponentName? {
        val resolved = resolveIntent(intent) ?: return null
        val name = resolved.component?.className ?: return null
        if (!isService(name)) {
            return null
        }
        val startIntent = Intent(resolved)
        val startId = synchronized(lock) { nextStartId++ }
        main.post {
            val instance = obtain(name, null) ?: return@post
            instance.started = true
            instance.lastStartId = startId
            runCatching { instance.service.onStartCommand(startIntent, 0, startId) }
                .onFailure {
                    TessellaLog.e(TAG, "guest service $name did not start", it)
                    end(instance)
                }
        }
        return ComponentName(packageName, name)
    }

    fun stop(intent: Intent): Boolean {
        val resolved = resolveIntent(intent) ?: return false
        val name = resolved.component?.className ?: return false
        val instance = synchronized(lock) { instances[name] } ?: return false
        main.post { end(instance) }
        return true
    }

    /**
     * Service.stopSelf and stopSelfResult, reported through the activity manager
     * the service was attached with (see [attach]).
     *
     * The platform rule: a start id other than the newest one leaves the
     * service running, because a later start is still being handled; -1 stops
     * it whatever came after. A service that is still bound stays alive until
     * the last connection goes, as on a device. IntentService stops itself this
     * way after each job, and the work it reports from onDestroy -- the "done"
     * broadcast of freeminer's first-run unpack -- never happened while the
     * call was a no-op.
     */
    private fun stopSelf(name: String, startId: Int): Boolean {
        val instance = synchronized(lock) { instances[name] } ?: return false
        val idle = synchronized(lock) {
            if (startId >= 0 && startId != instance.lastStartId) {
                return false
            }
            instance.started = false
            instance.connections.isEmpty()
        }
        if (idle) {
            main.post { end(instance) }
        }
        return true
    }

    /**
     * The activity manager a hosted service is attached with: it answers
     * stopServiceToken with [stopSelf] and every other call with the neutral
     * value of its type, which is what a platform call that did nothing returns.
     * Null when the interface is not there to implement.
     */
    private val activityManager: Any? by lazy {
        runCatching {
            val type = Class.forName("android.app.IActivityManager")
            java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
                when (method.name) {
                    "stopServiceToken" -> {
                        val component = args?.getOrNull(0) as? ComponentName
                        val startId = args?.getOrNull(2) as? Int ?: -1
                        component?.let { stopSelf(it.className, startId) } ?: false
                    }
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "GuestServices.activityManager"
                    else -> neutral(method.returnType)
                }
            }
        }.onFailure { TessellaLog.e(TAG, "guest services: no activity manager for stopSelf", it) }
            .getOrNull()
    }

    private fun neutral(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> 0.toChar()
        else -> null
    }

    /**
     * Answers an unbind this container took, or false when it took none.
     *
     * The connection has to leave the map synchronously: the caller may ask
     * again, and the platform's own map would then see a connection it never
     * registered and throw.
     */
    fun unbind(connection: ServiceConnection): Boolean {
        val name = synchronized(lock) { bindings.remove(connection) } ?: return false
        main.post {
            val instance = synchronized(lock) { instances[name] } ?: return@post
            synchronized(lock) { instance.connections.remove(connection) }
            runCatching {
                instance.service.onUnbind(Intent().setClassName(packageName, name))
            }.onFailure {
                TessellaLog.e(TAG, "guest service $name not unbound", it)
            }
            val idle = synchronized(lock) {
                instance.connections.isEmpty() && !instance.started
            }
            if (idle) {
                end(instance)
            }
        }
        return true
    }

    /** Ends every service the guest left running; a service is part of its world. */
    fun destroyAll() {
        val live = synchronized(lock) { instances.values.toList() }
        for (instance in live) {
            end(instance)
        }
    }

    /**
     * The hosted instance, created on first use.
     *
     * onBind is answered here rather than per bind: a platform service answers
     * it once per connection but returns the same binder, and the caller has
     * to receive the binder in the same main-loop turn the connection is
     * published in.
     */
    private fun obtain(name: String, bindIntent: Intent?): Instance? {
        synchronized(lock) { instances[name] }?.let { return it }
        if (!isService(name)) {
            return null
        }
        val service = runCatching {
            val type = Class.forName(name, true, loader)
            val constructor = type.getDeclaredConstructor()
            constructor.isAccessible = true
            constructor.newInstance() as Service
        }.getOrElse {
            TessellaLog.e(TAG, "guest service $name not instantiated", it)
            remember(name, false)
            return null
        }
        val binder = runCatching {
            attach(service, name)
            service.onCreate()
            service.onBind(bindIntent ?: Intent().setClassName(packageName, name))
        }.getOrElse {
            TessellaLog.e(TAG, "guest service $name failed", it)
            remember(name, false)
            runCatching { service.onDestroy() }
            return null
        }
        TessellaLog.i(TAG, "guest service: $packageName/$name")
        val instance = Instance(name, service, binder)
        synchronized(lock) { instances[name] = instance }
        return instance
    }

    private fun end(instance: Instance) {
        val removed = synchronized(lock) { instances.remove(instance.name) != null }
        if (!removed) {
            return
        }
        synchronized(lock) { bindings.entries.removeAll { it.value == instance.name } }
        runCatching { instance.service.onDestroy() }
            .onFailure { TessellaLog.e(TAG, "guest service ${instance.name} not destroyed", it) }
    }

    /**
     * Gives the Service its guest base context.
     *
     * A Service reaches everything through the base context it is attached to,
     * and the field setters of the platform's attach() (mClassName,
     * mApplication) are not part of the public API. mActivityManager is the
     * container's own (see [activityManager]), so stopSelf reaches [stopSelf];
     * mToken stays null, the proxy never looks at it.
     */
    private fun attach(service: Service, name: String) {
        val method = ContextWrapper::class.java
            .getDeclaredMethod("attachBaseContext", Context::class.java)
        method.isAccessible = true
        method.invoke(service, context)
        field(service, "mClassName", name)
        application()?.let { field(service, "mApplication", it) }
        activityManager?.let { manager ->
            runCatching { field(service, "mActivityManager", manager) }
                .onFailure { TessellaLog.e(TAG, "guest service $name: stopSelf stays a no-op", it) }
        }
    }

    private fun field(target: Any, name: String, value: Any?) {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                val found = type.getDeclaredField(name)
                found.isAccessible = true
                found.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        throw NoSuchFieldException(name)
    }

    /** Whether the class is a Service of the archive with a usable constructor. */
    private fun isService(name: String): Boolean {
        synchronized(lock) { usable[name] }?.let { return it }
        val result = runCatching {
            val type = Class.forName(name, false, loader)
            Service::class.java.isAssignableFrom(type) && type.getDeclaredConstructor() != null
        }.getOrElse {
            TessellaLog.e(TAG, "guest service $name is not a service", it)
            false
        }
        remember(name, result)
        return result
    }

    private fun remember(name: String, result: Boolean) {
        synchronized(lock) { usable[name] = result }
    }

    /**
     * Pure manifest component description used to resolve pre-Lollipop implicit
     * service and broadcast intents without touching Android framework singletons.
     */
    data class ComponentCandidate(
        val packageName: String,
        val className: String,
        val actions: Set<String> = emptySet(),
        val categories: Set<String> = emptySet(),
        val priority: Int = 0,
        val enabled: Boolean = true,
    )

    /** Result of resolving an explicit or implicit guest service intent. */
    data class ResolvedTarget(
        val packageName: String,
        val className: String,
        val wasImplicit: Boolean,
    )

    companion object {
        private const val TAG = "Tessella"

        /**
         * Safely resolves a service request for [guestPackage], converting
         * matching pre-Lollipop implicit intents into an explicit target
         * (`packageName`, `className`) instead of failing with
         * `IllegalArgumentException`.
         */
        fun resolveServiceTarget(
            guestPackage: String,
            explicitPackage: String?,
            explicitClass: String?,
            intentPackage: String?,
            action: String?,
            categories: Set<String> = emptySet(),
            declaredServices: List<ComponentCandidate>,
        ): ResolvedTarget? {
            if (!explicitPackage.isNullOrBlank() && !explicitClass.isNullOrBlank()) {
                return if (explicitPackage == guestPackage) {
                    ResolvedTarget(explicitPackage, explicitClass, wasImplicit = false)
                } else {
                    null
                }
            }
            if (!intentPackage.isNullOrBlank() && intentPackage != guestPackage) {
                return null
            }
            if (action.isNullOrBlank()) {
                return null
            }
            val matched = declaredServices
                .asSequence()
                .filter { it.enabled && it.packageName == guestPackage && it.className.isNotBlank() }
                .filter { action in it.actions }
                .filter { candidate -> categories.isEmpty() || categories.all { it in candidate.categories } }
                .sortedByDescending { it.priority }
                .firstOrNull() ?: return null
            return ResolvedTarget(matched.packageName, matched.className, wasImplicit = true)
        }

        /**
         * Resolves manifest-declared [BroadcastReceiver] targets for [guestPackage]
         * in priority order, deduplicated by class name.
         */
        fun resolveBroadcastReceivers(
            guestPackage: String,
            explicitPackage: String?,
            explicitClass: String?,
            intentPackage: String?,
            action: String?,
            categories: Set<String> = emptySet(),
            declaredReceivers: List<ComponentCandidate>,
        ): List<String> {
            if (!explicitPackage.isNullOrBlank() && !explicitClass.isNullOrBlank()) {
                if (explicitPackage != guestPackage) return emptyList()
                val explicitMatch = declaredReceivers.firstOrNull {
                    it.enabled && it.packageName == guestPackage && it.className == explicitClass
                }
                return listOfNotNull(explicitMatch?.className ?: explicitClass)
            }
            if (!intentPackage.isNullOrBlank() && intentPackage != guestPackage) {
                return emptyList()
            }
            if (action.isNullOrBlank()) {
                return emptyList()
            }
            return declaredReceivers
                .asSequence()
                .filter { it.enabled && it.packageName == guestPackage && it.className.isNotBlank() }
                .filter { action in it.actions }
                .filter { candidate -> categories.isEmpty() || categories.all { it in candidate.categories } }
                .sortedByDescending { it.priority }
                .map { it.className }
                .distinct()
                .toList()
        }
    }
}
