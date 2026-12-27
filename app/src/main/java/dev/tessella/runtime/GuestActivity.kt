package dev.tessella.runtime

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

/**
 * An activity that carries one archive and nothing else.
 *
 * The launcher hosts a guest inside its own window (see [GuestLauncher]): the
 * library stays underneath, and the guest never owns the task it lives in. This
 * activity is the other arrangement. The guest is the root of its own task, so
 * the platform treats it as the running application: it sits in recents as an
 * entry of its own, the home screen brings it back, and the library shows up
 * only when the player asks for it.
 *
 * Everything below the activity is the same session the embedded mode uses --
 * one launcher class drives the archive's lifecycle, its virtual screen, its
 * input and its orientation. The launcher only ever needs an activity to put
 * the guest's frame into (see GuestLauncher.settle), which is why this class is
 * a host and not a second implementation.
 */
class GuestActivity : ComponentActivity() {

    private lateinit var guest: GuestLauncher

    /** The stage the boot screen shows while the archive is prepared. */
    private var stage by mutableStateOf(LaunchStage.PREPARE)

    /** Where the archive is, taken from the intent that started this activity. */
    private var archive: String? = null

    /** The archive's name, icon, and active engine mode for the boot screen. */
    private var label by mutableStateOf<String?>(null)
    private var iconPath by mutableStateOf<String?>(null)
    private var engineMode by mutableStateOf<dev.tessella.engine.ExecutionMode?>(null)

    private var launching = false
    private var asking = false
    private var askedPermissions = false
    private var askedStorage = false
    private var backKeyDelivered = false

    private val storagePermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        asking = false
        begin()
    }

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        asking = false
        // The guest starts whether or not every answer was "allow": the
        // platform's answer is the truth the archive reads through its own
        // checks, and refusing to start turned one denied optional permission
        // into an application that never runs.
        val denied = granted.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            TessellaLog.i(TAG, "permissions denied: $denied")
        }
        begin()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        guest = GuestLauncher(this)
        // The archive has no activity left, so the task is over. A world that
        // was built never gets here: destroying it ends the process (see
        // GuestLauncher.destroy).
        guest.onFinished = { finish() }
        guest.onStage = { value -> stage = value }
        // Back belongs to the archive while it runs, exactly as in the
        // launcher: the gesture arrives as a back invocation, not as a key.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (guest.pressBack()) {
                        return
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            },
        )
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK),
        )
        hideSystemBars()
        // The archive draws its own frames and asks for a screen that stays on
        // through its own window, which the platform never sees: the flag is
        // held by the activity the window really belongs to.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // A close request that reaches this activity is delivered to the host
        // of the running world (see GuestService): closing from the shade is
        // closing the application, and the library is what the next start shows.
        if (intent?.action == MainActivity.ACTION_CLOSE) {
            launching = true
            TessellaLog.i(TAG, "host closed from the notification")
            TessellaLog.flush()
            finish()
            return
        }
        // The activity is recreated with its own intent, so the archive is read
        // from the intent every time: the session itself never survives.
        archive = intent?.getStringExtra(EXTRA_ARCHIVE)
        label = intent?.getStringExtra(EXTRA_LABEL)
        iconPath = intent?.getStringExtra(EXTRA_ICON)
        engineMode = dev.tessella.engine.ExecutionMode.fromKey(intent?.getStringExtra(EXTRA_ENGINE_MODE))
        describeArchive()
        setContent { Boot() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.BUILD_TYPE == "debug" && intent.getBooleanExtra(MainActivity.EXTRA_CONTROLS_EDITOR, false)) {
            intent.removeExtra(MainActivity.EXTRA_CONTROLS_EDITOR)
            guest.openControlsEditor()
            return
        }
        if (BuildConfig.BUILD_TYPE == "debug" && intent.getBooleanExtra(MainActivity.EXTRA_CHEATS, false)) {
            intent.removeExtra(MainActivity.EXTRA_CHEATS)
            guest.openCheats()
            return
        }
        if (BuildConfig.BUILD_TYPE == "debug" && intent.hasExtra(MainActivity.EXTRA_HW_MONITOR)) {
            val mode = intent.getStringExtra(MainActivity.EXTRA_HW_MONITOR)
            intent.removeExtra(MainActivity.EXTRA_HW_MONITOR)
            when (mode?.lowercase()) {
                "off", "false", "0" -> guest.configureMonitorDebug(false, null)
                "vertical", "v" -> guest.configureMonitorDebug(true, dev.tessella.monitor.MonitorOrientation.VERTICAL)
                "horizontal", "h", "on", "true", "1" -> guest.configureMonitorDebug(true, dev.tessella.monitor.MonitorOrientation.HORIZONTAL)
            }
            return
        }
        if (BuildConfig.BUILD_TYPE == "debug" && intent.getBooleanExtra(MainActivity.EXTRA_IN_GAME_MENU, false)) {
            intent.removeExtra(MainActivity.EXTRA_IN_GAME_MENU)
            guest.openInGameMenu()
            return
        }
        if (intent.action == MainActivity.ACTION_CLOSE) {
            TessellaLog.i(TAG, "host closed from the notification")
            TessellaLog.flush()
            guest.destroy()
            finish()
            return
        }
        // One task, one world: a second start of another archive while one runs
        // only brings this task forward. The guard in GuestLauncher answers the
        // same way for a launch from the library.
        if (guest.isRunning() || launching) {
            return
        }
        archive = intent.getStringExtra(EXTRA_ARCHIVE) ?: return
        label = intent.getStringExtra(EXTRA_LABEL)
        iconPath = intent.getStringExtra(EXTRA_ICON)
        engineMode = dev.tessella.engine.ExecutionMode.fromKey(intent.getStringExtra(EXTRA_ENGINE_MODE))
        describeArchive()
        begin()
    }

    @Composable
    private fun Boot() {
        LaunchScreen(
            label = label,
            iconPath = iconPath,
            stage = stage,
            modifier = Modifier.fillMaxSize(),
            engineMode = engineMode,
        )
    }

    /**
     * Reads the archive's own name and icon when the intent did not carry them.
     *
     * The library sends both, so this is the fallback for an intent that lost
     * its extras (a task restored after a process death, a start from an old
     * caller). The archive is read directly: the guest process must not scan
     * the whole library to name one window.
     */
    private fun describeArchive() {
        val path = archive ?: return
        val icon = iconPath
        if (label != null && icon != null && File(icon).isFile) {
            return
        }
        Thread({
            val info = runCatching { Library(applicationContext).describe(path) }
                .getOrNull() ?: return@Thread
            runOnUiThread {
                if (archive != path) {
                    return@runOnUiThread
                }
                if (label == null) {
                    label = info.label
                }
                val described = info.iconPath
                if (described != null && File(described).isFile) {
                    iconPath = described
                }
            }
        }, "tessella-describe").apply { isDaemon = true }.start()
    }

    /**
     * Starts the archive once the activity can show a dialog and the shared
     * tree is readable. Called on every resume: the storage grant and the
     * permission answers both live on system screens outside this activity.
     */
    private fun begin() {
        if (launching || asking || guest.isRunning()) {
            return
        }
        val path = archive ?: return
        // The shared tree is the only place a guest can work in, so nothing is
        // started until the platform grants access to it. The request is made
        // once; coming back from that screen simply retries.
        if (!GuestStorage.isAvailable(this)) {
            if (askedStorage) {
                showError(getString(R.string.storage_access_detail))
                return
            }
            askedStorage = true
            if (GuestStorage.requiresLegacyRuntimePermission()) {
                asking = true
                storagePermissions.launch(GuestStorage.LEGACY_STORAGE_PERMISSIONS)
            } else {
                GuestStorage.request(this)
            }
            return
        }
        if (!askedPermissions) {
            val missing = GuestPermissions.missing(this, guest, path)
            if (missing.isNotEmpty()) {
                askedPermissions = true
                asking = true
                permissions.launch(missing)
                return
            }
        }
        launching = true
        TessellaLog.i(TAG, "standalone launch: $path")
        guest.launch(path) { error ->
            launching = false
            if (error != null) {
                showError(error)
            }
        }
    }

    /**
     * Replaces whatever is on screen with the reason the archive did not start.
     *
     * The boot screen is a Compose view, and a failed start may already have put
     * the guest's frame into the window: a plain view is the one thing that
     * always reaches the user, whatever the session left behind.
     */
    private fun showError(message: String) {
        TessellaLog.e(TAG, "standalone launch failed: $message")
        val inset = (24 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.rgb(0xD8, 0xA6, 0x57))
            typeface = Typeface.MONOSPACE
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(inset, inset, inset, inset)
            text = "$message\n\n${getString(R.string.tap_to_close)}"
            setOnClickListener { finish() }
        }
        setContentView(view)
    }

    override fun onResume() {
        super.onResume()
        TessellaLog.i(TAG, "host resume")
        guest.resume()
        hideSystemBars()
        begin()
    }

    override fun onPause() {
        TessellaLog.i(TAG, "host pause")
        guest.pause()
        super.onPause()
    }

    override fun onStop() {
        TessellaLog.i(TAG, "host stop")
        if (::guest.isInitialized) {
            guest.flushOnStop()
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        TessellaLog.i(TAG, "host focus: $hasFocus")
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        guest.onConfigurationChanged(newConfig)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Tessella: remapeamento, gamepad→toque e o atalho do editor de controles
        // (SELECT+START) decidem antes; teclas de sistema nunca são tomadas.
        if (guest.onInputKey(event)) {
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                backKeyDelivered = guest.pressBack()
                if (backKeyDelivered) {
                    return true
                }
            } else if (backKeyDelivered) {
                backKeyDelivered = false
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (guest.onInputMotion(event)) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        TessellaLog.i(TAG, "host destroy")
        guest.destroy()
        super.onDestroy()
    }

    /**
     * An archive activity is a child of this activity (see GuestLauncher), so
     * the platform hands its finish() and its startActivityForResult() here;
     * both belong to the guest.
     */
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (::guest.isInitialized &&
            guest.onHostActivityResult(requestCode, resultCode, data)
        ) {
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    @Suppress("DEPRECATION")
    override fun finishFromChild(child: Activity) {
        if (guest.finishGuestActivity(child)) {
            return
        }
        super.finishFromChild(child)
    }

    @Suppress("DEPRECATION")
    override fun navigateUpToFromChild(child: Activity, upIntent: Intent): Boolean {
        if (::guest.isInitialized && guest.navigateUpGuest(child, upIntent)) {
            return true
        }
        return super.navigateUpToFromChild(child, upIntent)
    }

    @Suppress("DEPRECATION")
    override fun startActivityFromChild(child: Activity, intent: Intent, requestCode: Int) {
        if (guest.startGuestActivity(intent, requestCode)) {
            return
        }
        super.startActivityFromChild(child, intent, requestCode)
    }

    @Suppress("DEPRECATION")
    override fun startActivityFromChild(
        child: Activity,
        intent: Intent,
        requestCode: Int,
        options: Bundle?,
    ) {
        if (guest.startGuestActivity(intent, requestCode)) {
            return
        }
        super.startActivityFromChild(child, intent, requestCode, options)
    }

    /** The archive draws into the whole window; the bars slide in on a swipe. */
    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        private const val TAG = "Tessella"
        private const val EXTRA_ARCHIVE = "archive"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_ICON = "icon"
        private const val EXTRA_ENGINE_MODE = "engine_mode"

        /**
         * Opens the archive in an activity of its own.
         *
         * A separate task is the whole point: the guest has to survive leaving
         * the library and has to be reachable from recents and from the home
         * screen. The task does not keep the library in it, so the back key
         * leaves the game rather than returning to a library that is not there.
         */
        fun start(
            context: Context,
            apkPath: String,
            label: String?,
            iconPath: String?,
            engineMode: dev.tessella.engine.ExecutionMode? = null,
        ) {
            val intent = Intent(context, GuestActivity::class.java)
                .putExtra(EXTRA_ARCHIVE, apkPath)
                .putExtra(EXTRA_LABEL, label)
                .putExtra(EXTRA_ICON, iconPath)
                .apply { engineMode?.let { putExtra(EXTRA_ENGINE_MODE, it.key) } }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            context.startActivity(intent)
        }
    }
}
