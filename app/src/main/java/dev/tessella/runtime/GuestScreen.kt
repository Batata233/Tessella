package dev.tessella.runtime

import android.content.Context
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import kotlin.math.max
import kotlin.math.min

/**
 * The size and the refresh rate a guest is given.
 *
 * The default is the screen the archive was written for: an old game lays its
 * interface out in the pixels of a 480x800 phone, its layout has no room for a
 * 19.5:9 panel, and the picture is scaled to the panel with bars where the
 * aspect differs. Widescreen gives the guest the panel's aspect on its long
 * side instead -- the short side keeps the old pixel size -- so the layout has
 * the space it has on a modern phone and the picture fills the display, which
 * is what the same application does when installed on the device.
 *
 * On top of that the user may ask for a concrete size and rate: an engine that
 * renders into its window draws more detail on a bigger canvas, and one that
 * paces itself after the display follows the rate it is given. Both are
 * settings of the container, never a per-application branch in the emulator,
 * and an entry for one archive overrides the global one.
 *
 * A choice here takes effect on the next launch: the guest's resources and its
 * display are built once, before its own code runs.
 */
object GuestScreen {
    private const val PREFS = "tessella.screen"
    private const val KEY_WIDESCREEN = "widescreen"
    private const val KEY_RESOLUTION = "resolution"
    private const val KEY_REFRESH = "refresh"
    private const val KEY_ASPECT = "aspect"
    private const val KEY_FPS_UNLOCK = "fpsUnlock"
    private const val KEY_TARGET_FPS = "targetFps"
    private const val KEY_MSAA = "msaa"
    private const val KEY_ANISO = "anisotropy"

    /**
     * The size stored for a virtual screen.
     *
     * [AUTO] is the era's own screen, computed from the archive's target SDK
     * (see GuestLauncher.virtualSize). The others are fixed short sides, and
     * [NATIVE] is the panel itself.
     */
    enum class Resolution(val stored: String) {
        AUTO("auto"),
        P720("720"),
        P1080("1080"),
        P1440("1440"),
        P2160("2160"),
        NATIVE("native"),
        ;

        companion object {
            fun of(text: String?): Resolution? = entries.firstOrNull { it.stored == text }
        }
    }

    /** The automatic rate: the rate the guest's era assumes (see GuestLauncher). */
    const val AUTO_RATE = 0

    /**
     * The rates offered besides the automatic one, in Hz. An engine that steps
     * its world once per presented frame runs faster on a faster display, so
     * anything above the era's sixty is a choice and never a default.
     */
    val OFFERED_RATES = listOf(60, 90, 120)

    fun widescreen(context: Context): Boolean = widescreen(prefs(context))

    internal fun widescreen(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_WIDESCREEN, false)

    /**
     * The aspect of the guest's screen on its long side.
     *
     * [ERA] keeps the era's own screen (16:9 or 5:3), [PANEL] takes the
     * panel's aspect (the global "widescreen" switch), and the fixed ratios
     * are wider than any phone: the picture is fitted to the panel with bars
     * above and below, and fills an ultrawide monitor on the video output.
     * The short side keeps the chosen resolution in every case.
     */
    enum class Aspect(val stored: String, val ratio: Float) {
        ERA("era", 0f),
        PANEL("panel", 0f),
        WIDE_21_9("21:9", 21f / 9f),
        SUPER_32_9("32:9", 32f / 9f),
        ;

        companion object {
            fun of(text: String?): Aspect? = entries.firstOrNull { it.stored == text }
        }
    }

    /** The aspect a guest gets: its own choice, else the global switch. */
    fun aspect(context: Context, packageName: String? = null): Aspect =
        aspect(prefs(context), packageName)

    internal fun aspect(prefs: SharedPreferences, packageName: String? = null): Aspect {
        if (packageName != null) aspectOverride(prefs, packageName)?.let { return it }
        Aspect.of(prefs.getString(KEY_ASPECT, null))?.let { return it }
        return if (widescreen(prefs)) Aspect.PANEL else Aspect.ERA
    }

    fun aspectOverride(context: Context, packageName: String): Aspect? =
        aspectOverride(prefs(context), packageName)

    internal fun aspectOverride(prefs: SharedPreferences, packageName: String): Aspect? =
        Aspect.of(prefs.getString("$KEY_ASPECT.$packageName", null))

    fun setAspect(context: Context, packageName: String?, value: Aspect?) {
        setAspect(prefs(context), packageName, value)
    }

    internal fun setAspect(prefs: SharedPreferences, packageName: String?, value: Aspect?) {
        val key = if (packageName == null) KEY_ASPECT else "$KEY_ASPECT.$packageName"
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value.stored)
        }.commit()
    }

    /**
     * Whether the guest's own frame cap is lifted: an engine that asks EGL
     * for a swap interval of 1 or more gets 0 (fallback 1) so it presents freely.
     */
    fun fpsUnlocked(context: Context, packageName: String? = null): Boolean =
        fpsUnlocked(prefs(context), packageName)

    internal fun fpsUnlocked(prefs: SharedPreferences, packageName: String? = null): Boolean {
        if (packageName != null) {
            fpsUnlockedOverride(prefs, packageName)?.let { return it }
        }
        return prefs.getBoolean(KEY_FPS_UNLOCK, false)
    }

    fun fpsUnlockedOverride(context: Context, packageName: String): Boolean? =
        fpsUnlockedOverride(prefs(context), packageName)

    internal fun fpsUnlockedOverride(prefs: SharedPreferences, packageName: String): Boolean? {
        val key = "$KEY_FPS_UNLOCK.$packageName"
        return if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    }

    fun setFpsUnlocked(context: Context, packageName: String?, on: Boolean?) {
        setFpsUnlocked(prefs(context), packageName, on)
    }

    internal fun setFpsUnlocked(prefs: SharedPreferences, packageName: String?, on: Boolean?) {
        val key = if (packageName == null) KEY_FPS_UNLOCK else "$KEY_FPS_UNLOCK.$packageName"
        prefs.edit().apply {
            if (on == null) {
                if (packageName == null) putBoolean(key, false) else remove(key)
            } else {
                putBoolean(key, on)
            }
        }.commit()
    }

    /** Trava real de FPS do container em eglSwapBuffers (0 = sem limite). */
    fun targetFps(context: Context, packageName: String? = null): Int =
        targetFps(prefs(context), packageName)

    internal fun targetFps(prefs: SharedPreferences, packageName: String? = null): Int {
        if (packageName != null) {
            targetFpsOverride(prefs, packageName)?.let { return it }
        }
        return prefs.getInt(KEY_TARGET_FPS, 0).coerceAtLeast(0)
    }

    fun targetFpsOverride(context: Context, packageName: String): Int? =
        targetFpsOverride(prefs(context), packageName)

    internal fun targetFpsOverride(prefs: SharedPreferences, packageName: String): Int? {
        val key = "$KEY_TARGET_FPS.$packageName"
        return if (prefs.contains(key)) prefs.getInt(key, 0).coerceAtLeast(0) else null
    }

    fun setTargetFps(context: Context, packageName: String?, fps: Int?) {
        setTargetFps(prefs(context), packageName, fps)
    }

    internal fun setTargetFps(prefs: SharedPreferences, packageName: String?, fps: Int?) {
        val key = if (packageName == null) KEY_TARGET_FPS else "$KEY_TARGET_FPS.$packageName"
        prefs.edit().apply {
            if (fps == null) {
                if (packageName == null) putInt(key, 0) else remove(key)
            } else {
                putInt(key, fps.coerceAtLeast(0))
            }
        }.commit()
    }

    /** MSAA forced on the guest's EGL config: 0 (the game's), 2 or 4 samples. */
    fun msaa(context: Context, packageName: String? = null): Int =
        msaa(prefs(context), packageName)

    internal fun msaa(prefs: SharedPreferences, packageName: String? = null): Int {
        if (packageName != null) {
            msaaOverride(prefs, packageName)?.let { return it }
        }
        return prefs.getInt(KEY_MSAA, 0)
    }

    fun msaaOverride(context: Context, packageName: String): Int? =
        msaaOverride(prefs(context), packageName)

    internal fun msaaOverride(prefs: SharedPreferences, packageName: String): Int? {
        val key = "$KEY_MSAA.$packageName"
        return if (prefs.contains(key)) prefs.getInt(key, 0) else null
    }

    fun setMsaa(context: Context, packageName: String?, samples: Int?) {
        setMsaa(prefs(context), packageName, samples)
    }

    internal fun setMsaa(prefs: SharedPreferences, packageName: String?, samples: Int?) {
        val key = if (packageName == null) KEY_MSAA else "$KEY_MSAA.$packageName"
        prefs.edit().apply {
            if (samples == null) {
                if (packageName == null) putInt(key, 0) else remove(key)
            } else {
                putInt(key, samples)
            }
        }.commit()
    }

    /** Anisotropic filtering forced on mipmapped textures: 0 (the game's), 4, 8 or 16. */
    fun anisotropy(context: Context, packageName: String? = null): Int =
        anisotropy(prefs(context), packageName)

    internal fun anisotropy(prefs: SharedPreferences, packageName: String? = null): Int {
        if (packageName != null) {
            anisotropyOverride(prefs, packageName)?.let { return it }
        }
        return prefs.getInt(KEY_ANISO, 0)
    }

    fun anisotropyOverride(context: Context, packageName: String): Int? =
        anisotropyOverride(prefs(context), packageName)

    internal fun anisotropyOverride(prefs: SharedPreferences, packageName: String): Int? {
        val key = "$KEY_ANISO.$packageName"
        return if (prefs.contains(key)) prefs.getInt(key, 0) else null
    }

    fun setAnisotropy(context: Context, packageName: String?, level: Int?) {
        setAnisotropy(prefs(context), packageName, level)
    }

    internal fun setAnisotropy(prefs: SharedPreferences, packageName: String?, level: Int?) {
        val key = if (packageName == null) KEY_ANISO else "$KEY_ANISO.$packageName"
        prefs.edit().apply {
            if (level == null) {
                if (packageName == null) putInt(key, 0) else remove(key)
            } else {
                putInt(key, level)
            }
        }.commit()
    }

    val TARGET_FPS_CHOICES = listOf(0, 30, 45, 60, 90, 120)
    val MSAA_CHOICES = listOf(0, 2, 4)
    val ANISOTROPY_CHOICES = listOf(0, 4, 8, 16)

    fun setWidescreen(context: Context, on: Boolean) {
        setWidescreen(prefs(context), on)
    }

    internal fun setWidescreen(prefs: SharedPreferences, on: Boolean) {
        prefs.edit().putBoolean(KEY_WIDESCREEN, on).commit()
    }

    /**
     * The size a guest gets: the package's own choice when it has one, else the
     * global one. A package without an entry follows the global setting as it
     * changes; it never freezes the value that was current when it was added.
     */
    fun resolution(context: Context, packageName: String? = null): Resolution =
        resolution(prefs(context), packageName)

    internal fun resolution(prefs: SharedPreferences, packageName: String? = null): Resolution {
        if (packageName != null) {
            resolutionOverride(prefs, packageName)?.let { return it }
        }
        return Resolution.of(prefs.getString(KEY_RESOLUTION, null)) ?: Resolution.AUTO
    }

    /** The size chosen for this package alone, or null when it follows the global one. */
    fun resolutionOverride(context: Context, packageName: String): Resolution? =
        resolutionOverride(prefs(context), packageName)

    internal fun resolutionOverride(prefs: SharedPreferences, packageName: String): Resolution? =
        Resolution.of(prefs.getString("$KEY_RESOLUTION.$packageName", null))

    /** Writes a choice for a package, or null to put it back on the global one. */
    fun setResolution(context: Context, packageName: String?, value: Resolution?) {
        setResolution(prefs(context), packageName, value)
    }

    internal fun setResolution(prefs: SharedPreferences, packageName: String?, value: Resolution?) {
        val key = if (packageName == null) KEY_RESOLUTION else "$KEY_RESOLUTION.$packageName"
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value.stored)
        }.commit()
    }

    /**
     * The rate a guest asks for, in Hz, or [AUTO_RATE] when it should keep the
     * era's rate. The package's own choice wins over the global one.
     */
    fun refreshRate(context: Context, packageName: String? = null): Int =
        refreshRate(prefs(context), packageName)

    internal fun refreshRate(prefs: SharedPreferences, packageName: String? = null): Int {
        if (packageName != null) {
            refreshOverride(prefs, packageName)?.let { return it }
        }
        return prefs.getInt(KEY_REFRESH, AUTO_RATE)
    }

    /** The rate chosen for this package alone, or null when it follows the global one. */
    fun refreshOverride(context: Context, packageName: String): Int? =
        refreshOverride(prefs(context), packageName)

    internal fun refreshOverride(prefs: SharedPreferences, packageName: String): Int? {
        val key = "$KEY_REFRESH.$packageName"
        return if (prefs.contains(key)) prefs.getInt(key, AUTO_RATE) else null
    }

    /** Writes a rate for a package, or null to put it back on the global one. */
    fun setRefreshRate(context: Context, packageName: String?, hz: Int?) {
        setRefreshRate(prefs(context), packageName, hz)
    }

    internal fun setRefreshRate(prefs: SharedPreferences, packageName: String?, hz: Int?) {
        val key = if (packageName == null) KEY_REFRESH else "$KEY_REFRESH.$packageName"
        prefs.edit().apply {
            if (hz == null) remove(key) else putInt(key, hz)
        }.commit()
    }

    /**
     * The offered rates this display can actually show, ascending.
     *
     * A panel that offers only 60 and 120 must not be promised 90: the platform
     * would round the request to a mode it has, and the row would keep saying
     * something the guest never gets.
     */
    fun refreshRates(context: Context): List<Int> {
        val display = display(context) ?: return listOf(60)
        // A mode may carry the rates it can switch between without a mode
        // change, and a panel with a single mode exposes its rates only there.
        val panel = display.supportedModes
            .flatMap { mode -> listOf(mode.refreshRate) + modeAlternativeRates(mode) }
            .map { Math.round(it) }
        return OFFERED_RATES.filter { rate -> panel.contains(rate) }.ifEmpty { listOf(60) }
    }

    /** Highest refresh rate (Hz) the physical panel can drive (e.g., 120 on a 120 Hz screen). */
    fun maxPanelRefreshRate(context: Context): Int {
        val display = display(context) ?: return 60
        val peak = display.supportedModes
            .flatMap { mode -> listOf(mode.refreshRate) + modeAlternativeRates(mode) }
            .maxOfOrNull { Math.round(it) } ?: 60
        return max(60, peak)
    }

    internal fun modeAlternativeRates(mode: Display.Mode, sdkInt: Int = Build.VERSION.SDK_INT): List<Float> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sdkInt >= Build.VERSION_CODES.S) {
            mode.alternativeRefreshRates.asList()
        } else {
            emptyList()
        }

    /**
     * Every rate worth showing in a picker: the automatic one, the rates the
     * display supports, and whatever is stored even if this display no longer
     * supports it -- otherwise a choice made on another display would look like
     * the automatic one while still being in force.
     */
    fun refreshChoices(context: Context, current: Int): List<Int> {
        val supported = refreshRates(context)
        val rates = (supported + current).filter { it != AUTO_RATE }.distinct().sorted()
        return listOf(AUTO_RATE) + rates
    }

    /**
     * The panel's own pixels, short side first, in its natural orientation.
     *
     * The largest mode is the panel: the current one may be a reduced mode the
     * system picked for power, and "native" has to mean the display's limit,
     * not whatever it is running at this second.
     */
    fun panelSize(context: Context): Pair<Int, Int> {
        val display = display(context)
        val mode = display?.supportedModes?.maxByOrNull {
            it.physicalWidth.toLong() * it.physicalHeight
        } ?: display?.mode
        val width = mode?.physicalWidth ?: context.resources.displayMetrics.widthPixels
        val height = mode?.physicalHeight ?: context.resources.displayMetrics.heightPixels
        return min(width, height) to max(width, height)
    }

    private fun display(context: Context): Display? = runCatching {
        context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
    }.getOrNull()

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
