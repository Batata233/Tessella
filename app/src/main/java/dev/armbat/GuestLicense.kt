package dev.armbat

import android.content.Context

/**
 * Whether one archive answers its own license check offline.
 *
 * The Gameloft-era archives verify their license through the Google Play LVL
 * library: the check binds to the `com.android.vending` licensing service,
 * which is absent from most devices that run them, and the game then stalls
 * on the install screen ("Could not bind to service"). The archive's dex is
 * rewritten at launch (see [GuestDex]), and while the switch is on for the
 * package the license entry point is redirected to the static helpers below,
 * which fire the check's success callback themselves -- the same callback the
 * library would fire had it a license server to talk to.
 *
 * The choice belongs to the archive: only one archive runs at a time, so the
 * process holds one value.
 */
object GuestLicense {
    private const val PREFS = "armbat.license"
    private const val KEY = "offline"

    /** `Policy.LICENSED` of the LVL library. */
    private const val POLICY_LICENSED = 256

    /**
     * The switch of the archive this process is hosting.
     *
     * The dex rewrite reads the switch through [enabled]; this only records
     * the answer of the archive the guest process is hosting, for the launch
     * diagnostics (see GuestLauncher).
     */
    @Volatile
    var active: Boolean = false
        private set

    /** True unless this package was told to answer its license check offline. */
    fun enabled(context: Context, packageName: String): Boolean =
        prefs(context).getBoolean("$KEY.$packageName", false)

    /** Reads the switch for [packageName] and makes it this process's answer. */
    fun bind(context: Context, packageName: String): Boolean {
        val value = enabled(context, packageName)
        active = value
        return value
    }

    fun setEnabled(context: Context, packageName: String, enabled: Boolean) {
        prefs(context).edit().putBoolean("$KEY.$packageName", enabled).apply()
    }

    /**
     * The Google Play LVL entry point, in either shape the builds carry: the
     * library as published (`LicenseChecker.checkAccess(LicenseCheckerCallback)`)
     * or obfuscated (the method renamed, the callback interface a single
     * letter of the same package -- see GuestDex.licenseCompat). The receiver
     * is the checker and becomes the first argument.
     *
     * Static because the dex rewrite turns the check's virtual call into a
     * static one pointing here (see GuestDex.licenseCompat).
     */
    @JvmStatic
    fun checkAccess(checker: Any?, callback: Any?) {
        if (!fireValid(callback, "LVL")) {
            ArmbatLog.w(
                "Armbat",
                "offlineLicenseCompat: no license callback found on " +
                    callback?.javaClass?.name,
            )
        }
    }

    /**
     * Gameloft's own licensing shim (`licensing.d.a(listener)`), the archives
     * that dropped the Play library for their own carry. The listener is the
     * receiver's argument; no sample of this shape is in the lab yet, so the
     * callback is picked by name first and the generic strategies after.
     *
     * Static because the dex rewrite turns the call's virtual opcode into a
     * static one pointing here (see GuestDex.licenseCompat).
     */
    @JvmStatic
    fun a(checker: Any?, listener: Any?) {
        if (!fireValid(listener, "licensing")) {
            ArmbatLog.w(
                "Armbat",
                "offlineLicenseCompat: no licensing callback found on " +
                    listener?.javaClass?.name,
            )
        }
    }

    /**
     * Fires the success callback of [target], whichever shape the build has.
     *
     * The published library names the method `allow` and hands it the policy
     * code ([POLICY_LICENSED] for a licensed archive). An obfuscated build
     * keeps the library's call pattern instead -- the builds examined fire
     * the no-argument method on success and the coded method on failure, and
     * the two share one name (the no-argument `a()` next to `a(int)`) -- so
     * the no-argument method that shares its name with a coded one is the
     * valid answer. A name that says so wins over both, because Gameloft's
     * own shim keeps readable callback names.
     */
    private fun fireValid(target: Any?, origin: String): Boolean {
        if (target == null) {
            return false
        }
        val methods = target.javaClass.methods
            .filter { it.declaringClass != Any::class.java && !it.isSynthetic }
        val noArgVoid = methods.filter {
            it.parameterCount == 0 && it.returnType == Void.TYPE
        }
        val codedVoid = methods.filter {
            it.parameterCount == 1 && it.returnType == Void.TYPE
        }
        val chosen = methods.firstOrNull { it.name == "allow" && it.returnType == Void.TYPE }
            ?: noArgVoid.firstOrNull {
                val name = it.name.lowercase()
                name.contains("valid") && !name.contains("inval")
            }
            ?: noArgVoid.firstOrNull { candidate ->
                codedVoid.any { it.name == candidate.name }
            }
            ?: noArgVoid.minByOrNull { it.name }
        if (chosen == null) {
            return false
        }
        val argument = if (chosen.name == "allow" && chosen.parameterCount == 1) {
            POLICY_LICENSED
        } else {
            null
        }
        return try {
            if (argument != null) {
                chosen.invoke(target, argument)
            } else {
                chosen.invoke(target)
            }
            ArmbatLog.i(
                "Armbat",
                "offlineLicenseCompat: $origin success fired " +
                    "(${target.javaClass.name}.${chosen.name}())",
            )
            true
        } catch (error: Exception) {
            ArmbatLog.w(
                "Armbat",
                "offlineLicenseCompat: $origin callback refused " +
                    "${chosen.name}()",
                error,
            )
            false
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
