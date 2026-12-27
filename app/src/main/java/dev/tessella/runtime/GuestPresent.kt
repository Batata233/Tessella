package dev.tessella.runtime

import android.opengl.EGL14
import android.opengl.GLSurfaceView
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface
import javax.microedition.khronos.opengles.GL10

/**
 * The presentation of an application whose EGL lives in Java.
 *
 * The container sees an engine only when the engine itself calls EGL: a native
 * engine creates its window surface through the guest's `libEGL`, that call is
 * ours, and the frame is sharpened between the last draw and the swap. Engines
 * that let the framework present -- Marmalade's loader, every GLSurfaceView,
 * anything using `EGL10` or `EGL14` from Java -- go around the container, so the
 * finished frame is caught here instead, on the thread that presents, with its
 * context current and one swap away from the panel.
 *
 * The calls arrive because [GuestDex] rewrites the archive's `eglSwapBuffers` and
 * `GLSurfaceView.setRenderer` to point here. The prototypes are the framework's
 * own, so a call site needs no other change and the answer is what the framework
 * would have returned.
 */
object GuestPresent {

    /** Sharpens the frame the current context has just finished. */
    @JvmStatic
    fun present() {
        nativePresent()
    }

    /** The native half; called once per presentation, never on its own. */
    private external fun nativePresent()

    /** `EGL10.eglSwapBuffers` and `EGL11.eglSwapBuffers`, as a static call. */
    @JvmStatic
    fun eglSwapBuffers(egl: EGL10, display: EGLDisplay, surface: EGLSurface): Boolean {
        syncSwapInterval(null)
        present()
        return egl.eglSwapBuffers(display, surface)
    }

    /** `EGL14.eglSwapBuffers`, which is static already. */
    @JvmStatic
    fun eglSwapBuffers(display: android.opengl.EGLDisplay, surface: android.opengl.EGLSurface): Boolean {
        syncSwapInterval(display)
        present()
        return EGL14.eglSwapBuffers(display, surface)
    }

    /**
     * `GLSurfaceView.setRenderer`, with the renderer wrapped so that the frame it
     * draws is sharpened before the framework's own swap.
     */
    @JvmStatic
    fun setRenderer(view: GLSurfaceView, renderer: GLSurfaceView.Renderer) {
        // A second call with the same renderer must not wrap what is already a
        // wrapper: the frame would be sharpened twice.
        if (renderer is Presenting) {
            view.setRenderer(renderer)
            return
        }
        // A subclass that overrides setRenderer gets the archive's own
        // renderer: its override may keep it as its own type (Axmol casts it
        // to AxmolRenderer), and the wrapper would fail that cast. The
        // override's own super call reaches [setRendererSuper], which wraps.
        if (overridesSetRenderer(view.javaClass)) {
            view.setRenderer(renderer)
            return
        }
        multisample(view)
        view.setRenderer(Presenting(renderer))
    }

    /**
     * `super.setRenderer(renderer)` from a GLSurfaceView subclass. The
     * framework's method has to run, not the subclass's: a virtual call from
     * here would land in the override that made this call, and the wrapper
     * would reach the override's cast.
     */
    @JvmStatic
    fun setRendererSuper(view: GLSurfaceView, renderer: GLSurfaceView.Renderer) {
        val wrapped = if (renderer is Presenting) {
            renderer
        } else {
            multisample(view)
            Presenting(renderer)
        }
        nativeSetRenderer(view, wrapped)
    }

    /** GLSurfaceView.setRenderer called non-virtually (JNI CallNonvirtualVoidMethod). */
    private external fun nativeSetRenderer(view: GLSurfaceView, renderer: GLSurfaceView.Renderer)

    private val overrides = java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>()

    private fun overridesSetRenderer(type: Class<*>): Boolean = overrides.getOrPut(type) {
        var current: Class<*>? = type
        var found = false
        while (current != null && current != GLSurfaceView::class.java) {
            if (runCatching {
                    current!!.getDeclaredMethod("setRenderer", GLSurfaceView.Renderer::class.java)
                }.isSuccess
            ) {
                found = true
                break
            }
            current = current.superclass
        }
        found
    }

    /**
     * Tessella: amostras de MSAA e destravamento de FPS pedidas para o jogo.
     * O caminho nativo aplica o mesmo no HLE (guest_android.cpp); aqui fica
     * a metade dos jogos que configuram EGL10/EGL14 pelo Java.
     */
    @Volatile
    var msaaSamples: Int = 0

    @Volatile
    var fpsUnlocked: Boolean = false

    @Volatile
    private var guestRequestedSwapInterval: Int = 1

    private val appliedSwapInterval = ThreadLocal<Int>()

    /**
     * Dynamically applies EGL swap interval on the active GL thread so games using
     * GLSurfaceView / EGL10 / EGL14 that never call eglSwapInterval() — as well as
     * live FPS Unlock toggles from the in-game drawer — unlock immediately.
     */
    private fun syncSwapInterval(explicitDisplay: android.opengl.EGLDisplay?) {
        val unlocked = fpsUnlocked
        val guestReq = guestRequestedSwapInterval
        val desired = if (unlocked && guestReq > 0) 0 else guestReq
        if (appliedSwapInterval.get() == desired) return
        val display = explicitDisplay ?: runCatching { EGL14.eglGetCurrentDisplay() }.getOrNull()
        if (display == null || display == EGL14.EGL_NO_DISPLAY) return
        var applied = desired
        var zeroRejected = false
        var ok = runCatching { EGL14.eglSwapInterval(display, desired) }.getOrDefault(false)
        if (!ok && desired == 0) {
            zeroRejected = true
            applied = 1
            ok = runCatching { EGL14.eglSwapInterval(display, 1) }.getOrDefault(false)
            if (!ok && guestReq > 1) {
                applied = guestReq
                ok = runCatching { EGL14.eglSwapInterval(display, guestReq) }.getOrDefault(false)
            }
        }
        if (ok) {
            appliedSwapInterval.set(applied)
            runCatching { GuestNatives.reportJavaSwapInterval(guestReq, applied, zeroRejected) }
            if (unlocked) {
                logSwapInterval("java-egl", guestReq, applied)
            }
        } else if (zeroRejected) {
            appliedSwapInterval.set(guestReq)
            runCatching { GuestNatives.reportJavaSwapInterval(guestReq, guestReq, true) }
        }
    }

    @JvmStatic
    fun eglSwapInterval(display: android.opengl.EGLDisplay, interval: Int): Boolean {
        guestRequestedSwapInterval = interval
        appliedSwapInterval.remove()
        if (fpsUnlocked && interval > 0) {
            if (EGL14.eglSwapInterval(display, 0)) {
                appliedSwapInterval.set(0)
                runCatching { GuestNatives.reportJavaSwapInterval(interval, 0, false) }
                logSwapInterval("java-egl14", interval, 0)
                return true
            }
            if (EGL14.eglSwapInterval(display, 1)) {
                appliedSwapInterval.set(1)
                runCatching { GuestNatives.reportJavaSwapInterval(interval, 1, true) }
                logSwapInterval("java-egl14", interval, 1)
                return true
            }
            runCatching { GuestNatives.reportJavaSwapInterval(interval, interval, true) }
        }
        val ok = EGL14.eglSwapInterval(display, interval)
        if (ok) {
            appliedSwapInterval.set(interval)
            runCatching { GuestNatives.reportJavaSwapInterval(interval, interval, false) }
        }
        return ok
    }

    @JvmStatic
    fun eglChooseConfig(
        display: android.opengl.EGLDisplay,
        attribList: IntArray?,
        attribListOffset: Int,
        configs: Array<android.opengl.EGLConfig?>?,
        configsOffset: Int,
        configSize: Int,
        numConfig: IntArray?,
        numConfigOffset: Int,
    ): Boolean {
        val wanted = withSamples(attribList, attribListOffset)
        if (wanted != null) {
            val found = IntArray(1)
            if (EGL14.eglChooseConfig(
                    display,
                    wanted,
                    0,
                    configs,
                    configsOffset,
                    configSize,
                    found,
                    0,
                ) && found[0] > 0
            ) {
                if (numConfig != null && numConfigOffset >= 0 && numConfigOffset < numConfig.size) {
                    numConfig[numConfigOffset] = found[0]
                }
                logMultisample("java-egl14")
                return true
            }
            if (!fallbackLogged) {
                fallbackLogged = true
                runCatching { GuestNatives.reportJavaMsaa(false, true) }
                TessellaLog.i("Tessella", "msaa: EGL14 sem configuração com $msaaSamples amostras; usando a do jogo")
            }
        }
        return EGL14.eglChooseConfig(
            display,
            attribList,
            attribListOffset,
            configs,
            configsOffset,
            configSize,
            numConfig,
            numConfigOffset,
        )
    }

    /**
     * `EGL10.eglChooseConfig` com MSAA: os atributos do jogo ganham
     * EGL_SAMPLE_BUFFERS/EGL_SAMPLES quando ele não pediu amostras. Sem
     * configuração com essas amostras, a busca original é refeita, então o jogo
     * recebe no pior caso o que receberia sem o ajuste. Cobre as cópias do
     * GLSurfaceView que os motores trazem (a da Gameloft é com.gameloft.glf).
     */
    @JvmStatic
    fun eglChooseConfig(
        egl: EGL10,
        display: EGLDisplay,
        attribs: IntArray?,
        configs: Array<EGLConfig?>?,
        size: Int,
        count: IntArray?,
    ): Boolean {
        val wanted = withSamples(attribs)
        if (wanted != null) {
            val found = IntArray(1)
            if (egl.eglChooseConfig(display, wanted, configs, size, found) && found[0] > 0) {
                count?.let { it[0] = found[0] }
                logMultisample("java")
                return true
            }
            if (!fallbackLogged) {
                fallbackLogged = true
                runCatching { GuestNatives.reportJavaMsaa(false, true) }
                TessellaLog.i("Tessella", "msaa: nenhuma configuração com $msaaSamples amostras para ${attribs?.joinToString(",") { Integer.toHexString(it) }}; usando a do jogo")
            }
        }
        return egl.eglChooseConfig(display, attribs, configs, size, count)
    }

    /** The attribute list with samples added, or null when nothing should change. */
    internal fun withSamples(attribs: IntArray?, offset: Int = 0): IntArray? {
        val samples = msaaSamples
        if (samples <= 1 || attribs == null || offset < 0 || offset >= attribs.size) return null
        // As in the native path: the game's own sample request (Unity passes
        // EGL_SAMPLES 0) is replaced by the player's choice.
        val out = ArrayList<Int>(attribs.size - offset + 4)
        var i = offset
        while (i + 1 < attribs.size && attribs[i] != EGL10.EGL_NONE) {
            if (attribs[i] != EGL10.EGL_SAMPLES && attribs[i] != EGL10.EGL_SAMPLE_BUFFERS) {
                out += attribs[i]
                out += attribs[i + 1]
            }
            i += 2
        }
        out += listOf(EGL10.EGL_SAMPLE_BUFFERS, 1, EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE)
        return out.toIntArray()
    }

    private var multisampleLogged = false
    private var fallbackLogged = false
    private var swapIntervalLogged = false

    /** Resets per-session static state so a relaunched game never inherits stale EGL/MSAA flags. */
    fun resetSession() {
        msaaSamples = 0
        fpsUnlocked = false
        guestRequestedSwapInterval = 1
        appliedSwapInterval.remove()
        multisampleLogged = false
        fallbackLogged = false
        swapIntervalLogged = false
        overrides.clear()
        synchronized(views) { views.clear() }
    }

    private fun logMultisample(path: String) {
        runCatching { GuestNatives.reportJavaMsaa(true, false) }
        if (multisampleLogged) return
        multisampleLogged = true
        TessellaLog.i("Tessella", "msaa: $msaaSamples amostras forçadas ($path)")
    }

    private fun logSwapInterval(path: String, requested: Int, applied: Int) {
        if (swapIntervalLogged) return
        swapIntervalLogged = true
        TessellaLog.i("Tessella", "fps: $path eglSwapInterval($requested) -> $applied (destravado)")
    }

    /**
     * The framework GLSurfaceView picks its configuration inside the framework,
     * where no rewritten call reaches. Before the renderer is set, its chooser
     * (the game's own, or the default the framework would build) is wrapped:
     * the configuration it picks is looked up again with samples, keeping its
     * colour, depth, stencil and API, and kept as is when no such one exists.
     */
    private fun multisample(view: GLSurfaceView) {
        if (msaaSamples <= 1) return
        val chosen = synchronized(views) { views[view] } ?: Chosen()
        runCatching { view.setEGLConfigChooser(Multisampled(chosen.chooser, chosen.version)) }
            .onFailure { TessellaLog.w("Tessella", "msaa: GLSurfaceView sem ajuste: $it") }
    }

    /**
     * What the game told its GLSurfaceView before setRenderer. The framework
     * keeps both in hidden fields, so the calls are recorded on the way in
     * (GuestDex points them here) instead of read back.
     */
    private class Chosen(var chooser: GLSurfaceView.EGLConfigChooser? = null, var version: Int = 0)

    private val views = java.util.WeakHashMap<GLSurfaceView, Chosen>()

    private fun chosen(view: GLSurfaceView): Chosen = synchronized(views) { views.getOrPut(view) { Chosen() } }

    /** `GLSurfaceView.setEGLContextClientVersion`, recorded. */
    @JvmStatic
    fun setEGLContextClientVersion(view: GLSurfaceView, version: Int) {
        chosen(view).version = version
        view.setEGLContextClientVersion(version)
    }

    /** `GLSurfaceView.setEGLConfigChooser(EGLConfigChooser)`, recorded. */
    @JvmStatic
    fun setEGLConfigChooser(view: GLSurfaceView, chooser: GLSurfaceView.EGLConfigChooser?) {
        chosen(view).chooser = chooser
        view.setEGLConfigChooser(chooser)
    }

    /** `GLSurfaceView.setEGLConfigChooser(boolean)`: RGB888, depth 16 or none. */
    @JvmStatic
    fun setEGLConfigChooser(view: GLSurfaceView, needDepth: Boolean) {
        val record = chosen(view)
        record.chooser = Sized(8, 8, 8, 0, if (needDepth) 16 else 0, 0) { record.version }
        view.setEGLConfigChooser(needDepth)
    }

    /** `GLSurfaceView.setEGLConfigChooser(r, g, b, a, depth, stencil)`, recorded. */
    @JvmStatic
    fun setEGLConfigChooser(
        view: GLSurfaceView, red: Int, green: Int, blue: Int, alpha: Int, depth: Int, stencil: Int,
    ) {
        val record = chosen(view)
        record.chooser = Sized(red, green, blue, alpha, depth, stencil) { record.version }
        view.setEGLConfigChooser(red, green, blue, alpha, depth, stencil)
    }

    private fun renderable(version: Int): Int = when {
        version >= 3 -> 0x40 // EGL_OPENGL_ES3_BIT_KHR
        version == 2 -> 4 // EGL_OPENGL_ES2_BIT
        else -> 1 // EGL_OPENGL_ES_BIT
    }

    /**
     * The framework's ComponentSizeChooser: exact colour sizes, at least the
     * depth and stencil asked for, first match in the driver's order.
     */
    private class Sized(
        private val red: Int, private val green: Int, private val blue: Int, private val alpha: Int,
        private val depth: Int, private val stencil: Int, private val version: () -> Int,
    ) : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            val attribs = intArrayOf(
                EGL10.EGL_RED_SIZE, red, EGL10.EGL_GREEN_SIZE, green, EGL10.EGL_BLUE_SIZE, blue,
                EGL10.EGL_ALPHA_SIZE, alpha, EGL10.EGL_DEPTH_SIZE, depth, EGL10.EGL_STENCIL_SIZE, stencil,
                EGL10.EGL_RENDERABLE_TYPE, renderable(version()), EGL10.EGL_NONE,
            )
            val found = IntArray(1)
            require(egl.eglChooseConfig(display, attribs, null, 0, found) && found[0] > 0) { "eglChooseConfig failed" }
            val configs = arrayOfNulls<EGLConfig>(found[0])
            egl.eglChooseConfig(display, attribs, configs, configs.size, found)
            fun attr(config: EGLConfig, name: Int) = IntArray(1).also { egl.eglGetConfigAttrib(display, config, name, it) }[0]
            return configs.filterNotNull().firstOrNull { c ->
                attr(c, EGL10.EGL_DEPTH_SIZE) >= depth && attr(c, EGL10.EGL_STENCIL_SIZE) >= stencil &&
                    attr(c, EGL10.EGL_RED_SIZE) == red && attr(c, EGL10.EGL_GREEN_SIZE) == green &&
                    attr(c, EGL10.EGL_BLUE_SIZE) == blue && attr(c, EGL10.EGL_ALPHA_SIZE) == alpha
            } ?: throw IllegalArgumentException("No config chosen")
        }
    }

    private class Multisampled(
        private val inner: GLSurfaceView.EGLConfigChooser?,
        private val version: Int,
    ) : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            // The framework's default: RGB888 with a 16-bit depth buffer.
            val base = (inner ?: Sized(8, 8, 8, 0, 16, 0) { version }).chooseConfig(egl, display)
            fun attr(name: Int): Int = IntArray(1).also { egl.eglGetConfigAttrib(display, base, name, it) }[0]
            if (attr(EGL10.EGL_SAMPLES) > 1) return base
            val red = attr(EGL10.EGL_RED_SIZE)
            val green = attr(EGL10.EGL_GREEN_SIZE)
            val blue = attr(EGL10.EGL_BLUE_SIZE)
            val alpha = attr(EGL10.EGL_ALPHA_SIZE)
            val wanted = intArrayOf(
                EGL10.EGL_RED_SIZE, red, EGL10.EGL_GREEN_SIZE, green, EGL10.EGL_BLUE_SIZE, blue,
                EGL10.EGL_ALPHA_SIZE, alpha,
                EGL10.EGL_DEPTH_SIZE, attr(EGL10.EGL_DEPTH_SIZE),
                EGL10.EGL_STENCIL_SIZE, attr(EGL10.EGL_STENCIL_SIZE),
                EGL10.EGL_RENDERABLE_TYPE, attr(EGL10.EGL_RENDERABLE_TYPE),
                EGL10.EGL_SURFACE_TYPE, attr(EGL10.EGL_SURFACE_TYPE),
                EGL10.EGL_SAMPLE_BUFFERS, 1, EGL10.EGL_SAMPLES, msaaSamples,
                EGL10.EGL_NONE,
            )
            val found = IntArray(1)
            if (!egl.eglChooseConfig(display, wanted, null, 0, found) || found[0] <= 0) {
                runCatching { GuestNatives.reportJavaMsaa(false, true) }
                return base
            }
            val configs = arrayOfNulls<EGLConfig>(found[0])
            egl.eglChooseConfig(display, wanted, configs, configs.size, found)
            // eglChooseConfig sorts deeper colour first; keep the game's exact format.
            val match = configs.firstOrNull { config ->
                config != null &&
                    IntArray(1).also { egl.eglGetConfigAttrib(display, config, EGL10.EGL_RED_SIZE, it) }[0] == red &&
                    IntArray(1).also { egl.eglGetConfigAttrib(display, config, EGL10.EGL_GREEN_SIZE, it) }[0] == green &&
                    IntArray(1).also { egl.eglGetConfigAttrib(display, config, EGL10.EGL_BLUE_SIZE, it) }[0] == blue &&
                    IntArray(1).also { egl.eglGetConfigAttrib(display, config, EGL10.EGL_ALPHA_SIZE, it) }[0] == alpha
            } ?: return base
            logMultisample("GLSurfaceView")
            return match
        }
    }

    /** The archive's renderer, with the presentation appended to each frame. */
    private class Presenting(
        private val target: GLSurfaceView.Renderer,
    ) : GLSurfaceView.Renderer {

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            appliedSwapInterval.remove()
            syncSwapInterval(null)
            target.onSurfaceCreated(gl, config)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            target.onSurfaceChanged(gl, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            syncSwapInterval(null)
            target.onDrawFrame(gl)
            // The renderer has drawn and the framework has not swapped yet, which
            // is the one moment in a Java-owned EGL the frame is complete.
            present()
        }
    }
}
