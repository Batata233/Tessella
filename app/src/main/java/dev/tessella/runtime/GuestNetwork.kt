package dev.tessella.runtime

import android.content.Context
import android.content.SharedPreferences

/**
 * Whether one archive may reach the network.
 *
 * The container answers the guest's own sockets, so a single application can be
 * kept offline while the device stays connected: the platform's resolver and
 * every public peer fail as if the interface had no route, while loopback keeps
 * working. The choice belongs to the archive because only it knows whether its
 * first run needs the network to finish, and an application that checks for a
 * connection on start reads the answer the container gives it.
 */
object GuestNetwork {
    private const val PREFS = "tessella.network"
    private const val KEY = "enabled"

    /**
     * The switch of the archive this process is hosting.
     *
     * The guest's own code asks the framework whether there is a network; that
     * answer belongs to the archive, not to the phone, so the launch records
     * the choice here and [GuestConnectivity] answers from it. Only one archive
     * runs at a time, so the process holds one value.
     */
    @Volatile
    var blocked: Boolean = false
        private set

    fun globalEnabled(context: Context): Boolean = globalEnabled(prefs(context))

    internal fun globalEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY, true)

    fun setGlobalEnabled(context: Context, enabled: Boolean) {
        setGlobalEnabled(prefs(context), enabled)
    }

    internal fun setGlobalEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(KEY, enabled).commit()
    }

    fun enabledOverride(context: Context, packageName: String): Boolean? =
        enabledOverride(prefs(context), packageName)

    internal fun enabledOverride(prefs: SharedPreferences, packageName: String): Boolean? {
        val key = "$KEY.$packageName"
        return if (prefs.contains(key)) prefs.getBoolean(key, true) else null
    }

    /** True unless this package (or the global default) was told to stay offline. */
    fun enabled(context: Context, packageName: String): Boolean =
        enabled(prefs(context), packageName)

    internal fun enabled(prefs: SharedPreferences, packageName: String): Boolean =
        enabledOverride(prefs, packageName) ?: globalEnabled(prefs)

    /** Reads the switch for [packageName] and makes it this process's answer. */
    fun bind(context: Context, packageName: String): Boolean {
        val enabled = enabled(context, packageName)
        blocked = !enabled
        return enabled
    }

    fun setEnabled(context: Context, packageName: String?, enabled: Boolean?) {
        setEnabled(prefs(context), packageName, enabled)
    }

    internal fun setEnabled(prefs: SharedPreferences, packageName: String?, enabled: Boolean?) {
        if (packageName == null) {
            setGlobalEnabled(prefs, enabled ?: true)
            return
        }
        val key = "$KEY.$packageName"
        prefs.edit().apply {
            if (enabled == null) remove(key) else putBoolean(key, enabled)
        }.commit()
    }

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
