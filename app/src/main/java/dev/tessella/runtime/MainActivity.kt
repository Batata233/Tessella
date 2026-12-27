package dev.tessella.runtime

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.StatFs
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.tessella.engine.EngineSettings
import dev.tessella.ui.FirstRun
import dev.tessella.ui.glass.BackdropHost
import dev.tessella.ui.screens.BuiltInControllerTest
import dev.tessella.ui.screens.ConfirmDialog
import dev.tessella.ui.screens.ControlsHookScreen
import dev.tessella.ui.screens.DataDialog
import dev.tessella.ui.screens.DataProgressDialog
import dev.tessella.ui.screens.GameMenuDialog
import dev.tessella.ui.screens.Glyph
import dev.tessella.ui.screens.GamepadProbe
import dev.tessella.ui.screens.LibraryScreen
import dev.tessella.ui.screens.LibraryViewMode
import dev.tessella.ui.screens.LibraryViewPrefs
import dev.tessella.ui.screens.MessageDialog
import dev.tessella.ui.screens.OnboardingScreen
import dev.tessella.ui.screens.SettingsScreen
import dev.tessella.ui.screens.SettingsSection
import dev.tessella.ui.screens.UpdateSheet
import dev.tessella.ui.theme.TessellaTheme
import dev.tessella.ui.theme.ThemeStore
import dev.tessella.ui.wallpaper.Wallpaper
import dev.tessella.update.UpdateNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The launcher: imported archives in the Tessella library.
 *
 * Tessella: a interface fica em dev.tessella.ui.screens (biblioteca, página do
 * jogo, configurações, assistente), sobre um único fundo desfocável. Um toque
 * (ou A) inicia o jogo; segurar, Y ou Menu abrem o menu do jogo; X abre a
 * página do jogo. B do controle é o "voltar" fora dos jogos.
 */
class MainActivity : ComponentActivity() {

    private data class Notice(val title: String, val text: String? = null)

    /**
     * As telas do Shell. Tessella: a página do jogo substitui os antigos
     * "Detalhes"; "Sobre" e "Apps" viraram seção das Configurações e a própria
     * biblioteca; o assistente e o gancho de controles são novos.
     */
    private sealed interface Screen {
        data object Home : Screen
        data class Game(val app: ApkInfo) : Screen
        data class GameSettings(val app: ApkInfo, val back: Screen) : Screen
        data object Settings : Screen
        // O editor pertence a quem o abriu: os ajustes do jogo.
        data class SilenceEdit(val app: ApkInfo, val back: Screen) : Screen
        /** Gancho dos controles (pacote nulo = todos os jogos); ver ControlsHookScreen. */
        data class Controls(val packageName: String?, val back: Screen) : Screen
        /** Assistente; [firstRun] falso quando reaberto pelas Configurações. */
        data class Onboarding(val firstRun: Boolean) : Screen
    }

    private lateinit var guest: GuestLauncher
    private lateinit var library: Library

    /** Incremented when `:guest` writes back in-game settings via [dev.tessella.ingame.InGamePrefsSync]. */
    private var prefsSyncVersion by mutableIntStateOf(0)

    /** A back key of the guest's that this activity took and must finish. */
    private var backKeyDelivered = false

    /**
     * Intercepts system Back only while an embedded guest session is running.
     * Keeping it disabled in the launcher shell avoids interfering with Compose
     * [BackHandler] and Android 15+/16 predictive back across Activity
     * recreations (e.g. changing language in portrait Settings).
     */
    private val guestBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!guest.pressBack()) {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    /**
     * Work the shell wants repeated when this activity comes back into view --
     * returning from the platform's install-permission screen is the one case.
     * Set while the shell is composed and cleared with it.
     */
    private var onResumed: (() -> Unit)? = null

    /** An archive handed over by another application, consumed by [Shell]. */
    private var pendingImport by mutableStateOf<Uri?>(null)

    /** Tessella (só depuração): caminho local passado via `--es install <caminho>`. */
    private var pendingInstallPath by mutableStateOf<String?>(null)

    /**
     * An archive the shell has been asked to start from outside itself: the dev
     * hook over adb, or a shortcut pinned on the phone's home screen. Consumed
     * once the library it names is loaded.
     */
    private var launchRequest by mutableStateOf<String?>(null)
    private var restartDelayRequested = false

    /** Where the boot screen is while [GuestLauncher] prepares an archive. */
    private var launchStage by mutableStateOf(LaunchStage.PREPARE)

    /**
     * Whether the shared tree the guests live in can be read. The permission is
     * granted on a system screen outside this activity, so the answer is read
     * again on every resume rather than once at start.
     */
    private var storageReady by mutableStateOf(false)

    /** Tessella: a notificação de atualização pediu para mostrar a oferta. */
    private var showUpdateRequest by mutableStateOf(false)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        guest = GuestLauncher(this)
        guest.onFinished = { showLibrary() }
        guest.onStage = { stage -> launchStage = stage }
        // Back belongs to the archive while it runs: it is the game's own pause
        // screen or its own way out, not the container's. The platform turns
        // the gesture into a back invocation on this activity (the application
        // targets a current SDK, so it no longer arrives as a key event), and
        // that invocation is handed to the guest; a guest with nothing to do
        // about it ends itself, and the launcher comes back. The callback is
        // added before the shell is composed, so every screen of the shell
        // keeps priority over it.
        onBackPressedDispatcher.addCallback(this, guestBackCallback)
        library = Library(this)
        storageReady = GuestStorage.isAvailable(this)
        // Tessella: o tema (estilo, cores, papel de parede) é lido antes da
        // primeira composição, para o primeiro quadro já sair com ele.
        ThemeStore.init(this)
        // Barras transparentes: o papel de parede vai até as bordas e cada tela
        // aplica os insets (barras, recorte da câmera) por conta própria.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        // A close request that reaches a process with no guest is the remains of
        // an earlier one: the shell simply comes up, and the archive the activity
        // was started for is dropped with the request.
        intent?.let { request ->
            if (request.action == ACTION_CLOSE) {
                request.removeExtra(EXTRA_LAUNCH)
                request.action = null
            }
        }
        Updates.loadOverride(this)
        applyUpdatesExtra(intent)
        applyWallpaperExtra(intent)
        if (dev.tessella.ingame.InGamePrefsSync.consume(this)) {
            prefsSyncVersion++
        }
        applyModeExtra(intent)
        applyNetworkExtra(intent)
        applyLicenseExtra(intent)
        applyControllerExtra(intent)
        applyGraphicsExtras(intent)
        applyShowUpdateExtra(intent)
        applyInstallExtra(intent)
        if (intent?.getBooleanExtra(EXTRA_RESTART_GUEST, false) == true) {
            intent?.removeExtra(EXTRA_RESTART_GUEST)
            restartDelayRequested = true
        }
        launchRequest = intent?.getStringExtra(EXTRA_LAUNCH)
        // Only on a fresh start: after a recreation the view intent is still
        // attached, and importing the same archive twice is exactly what the
        // library refuses.
        if (savedInstanceState == null) {
            pendingImport = viewArchive(intent)
        }
        setContent { ShellRoot() }
    }

    /** Tessella (só depuração): `--es install <caminho>` dispara o instalador universal. */
    private fun applyInstallExtra(request: Intent?) {
        if (BuildConfig.BUILD_TYPE != "debug") return
        val path = request?.getStringExtra(EXTRA_INSTALL) ?: return
        request.removeExtra(EXTRA_INSTALL)
        pendingInstallPath = path
    }

    /** Tessella: toque na notificação de atualização abre a oferta na biblioteca. */
    private fun applyShowUpdateExtra(request: Intent?) {
        if (request?.getBooleanExtra(UpdateNotifier.EXTRA_SHOW_UPDATE, false) != true) return
        request.removeExtra(UpdateNotifier.EXTRA_SHOW_UPDATE)
        showUpdateRequest = true
    }

    /**
     * Tessella: o gancho de desenvolvimento aceita `--es mode <dynamic_jit|
     * static_recomp_full|hybrid_auto|default>` junto de `--es launch <pacote>`,
     * gravando o modo do jogo antes do início (automação da validação via adb).
     */
    /**
     * Gancho de desenvolvimento: `--es wallpaper <NOME>` troca o papel de
     * parede (medição de desempenho de cada um via adb). Só no build debug.
     */
    private fun applyWallpaperExtra(request: Intent?) {
        if (BuildConfig.BUILD_TYPE != "debug") return
        val name = request?.getStringExtra(EXTRA_WALLPAPER) ?: return
        request.removeExtra(EXTRA_WALLPAPER)
        val id = dev.tessella.ui.wallpaper.WallpaperId.fromName(name)
        dev.tessella.ui.theme.ThemeStore.update { it.copy(wallpaper = id) }
        TessellaLog.i("Tessella", "papel de parede por intent: $id")
    }

    private fun applyUpdatesExtra(request: Intent?) {
        val api = request?.getStringExtra(EXTRA_UPDATES_API) ?: return
        request.removeExtra(EXTRA_UPDATES_API)
        Updates.setApiOverride(this, api.takeIf { it != "default" })
        TessellaLog.i("Tessella", "API de atualização (depuração): $api")
    }

    private fun applyModeExtra(request: Intent?) {
        val target = request?.getStringExtra(EXTRA_LAUNCH) ?: return
        val mode = request.getStringExtra(EXTRA_MODE) ?: return
        request.removeExtra(EXTRA_MODE)
        dev.tessella.engine.EngineSettings.setGameOverride(
            this,
            target,
            dev.tessella.engine.ExecutionMode.fromKey(mode),
        )
        TessellaLog.i("Tessella", "modo de $target definido por intent: $mode")
    }

    /**
     * Só depuração: `--es network on|off` junto com `--es launch` grava a
     * opção "Rede" do jogo antes de abri-lo (testes pelo adb).
     */
    private fun applyNetworkExtra(request: Intent?) {
        if (BuildConfig.BUILD_TYPE != "debug") return
        val target = request?.getStringExtra(EXTRA_LAUNCH) ?: return
        val network = request.getStringExtra(EXTRA_NETWORK) ?: return
        request.removeExtra(EXTRA_NETWORK)
        GuestNetwork.setEnabled(this, target, network == "on")
        TessellaLog.i("Tessella", "rede de $target definida por intent: $network")
    }

    /**
     * Só depuração: `--es license on|off` junto com `--es launch` liga ou
     * desliga a compatibilidade offline de licença do jogo (testes pelo adb).
     */
    private fun applyLicenseExtra(request: Intent?) {
        if (BuildConfig.BUILD_TYPE != "debug") return
        val target = request?.getStringExtra(EXTRA_LAUNCH) ?: return
        val license = request.getStringExtra(EXTRA_LICENSE) ?: return
        request.removeExtra(EXTRA_LICENSE)
        GuestLicense.setEnabled(this, target, license == "on")
        TessellaLog.i("Tessella", "offlineLicenseCompat de $target definida por intent: $license")
    }

    /**
     * Só depuração: `--es controller xbox|native|off` junto com `--es launch`
     * define o modo de controle do jogo (testes pelo adb).
     */
    private fun applyControllerExtra(request: Intent?) {
        if (BuildConfig.BUILD_TYPE != "debug") return
        val target = request?.getStringExtra(EXTRA_LAUNCH) ?: return
        val controller = request.getStringExtra(EXTRA_CONTROLLER) ?: return
        request.removeExtra(EXTRA_CONTROLLER)
        GuestController.setMode(this, target, controller)
        TessellaLog.i("Tessella", "controllerCompat de $target definida por intent: $controller")
    }

    /**
     * Tessella: com `--es launch <pacote>`, o build de depuração aceita
     * `--es aspect era|panel|21:9|32:9|default`, `--es fps on|off`,
     * `--ei msaa 0|2|4` e `--ei aniso 0|4|8|16`, gravados no jogo antes do
     * início (validação via adb dos ajustes gráficos).
     */
    private fun applyGraphicsExtras(request: Intent?) {
        if (BuildConfig.BUILD_TYPE != "debug") return
        val target = request?.getStringExtra(EXTRA_LAUNCH) ?: return
        request.getStringExtra(EXTRA_ASPECT)?.let { value ->
            request.removeExtra(EXTRA_ASPECT)
            GuestScreen.setAspect(this, target, GuestScreen.Aspect.of(value))
        }
        request.getStringExtra(EXTRA_FPS)?.let { value ->
            request.removeExtra(EXTRA_FPS)
            GuestScreen.setFpsUnlocked(this, target, value == "on")
        }
        if (request.hasExtra(EXTRA_MSAA)) {
            GuestScreen.setMsaa(this, target, request.getIntExtra(EXTRA_MSAA, 0))
            request.removeExtra(EXTRA_MSAA)
        }
        if (request.hasExtra(EXTRA_ANISO)) {
            GuestScreen.setAnisotropy(this, target, request.getIntExtra(EXTRA_ANISO, 0))
            request.removeExtra(EXTRA_ANISO)
        }
        if (request.hasExtra(EXTRA_TARGET_FPS)) {
            GuestScreen.setTargetFps(this, target, request.getIntExtra(EXTRA_TARGET_FPS, 0))
            request.removeExtra(EXTRA_TARGET_FPS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (dev.tessella.ingame.InGamePrefsSync.consume(this)) {
            prefsSyncVersion++
        }
        if (intent.action == ACTION_CLOSE) {
            closeGuest()
            return
        }
        applyWallpaperExtra(intent)
        // A shortcut on the phone's home screen starts this activity again while
        // it already exists; the archive it names is handed to the shell the same
        // way a start from adb is. The extra is taken off the intent after each
        // request, so a recreation does not start the same archive twice.
        if (dev.tessella.ingame.InGamePrefsSync.consume(this)) {
            prefsSyncVersion++
        }
        applyModeExtra(intent)
        applyNetworkExtra(intent)
        applyLicenseExtra(intent)
        applyControllerExtra(intent)
        applyGraphicsExtras(intent)
        // Tessella (só depuração): abre o editor de controles sobre o jogo em
        // execução, o mesmo que segurar SELECT+START no gamepad.
        if (BuildConfig.BUILD_TYPE == "debug" && intent.getBooleanExtra(EXTRA_CONTROLS_EDITOR, false)) {
            intent.removeExtra(EXTRA_CONTROLS_EDITOR)
            guest.openControlsEditor()
            // O jogo pode estar na GuestActivity (tarefa e processo próprios).
            runCatching {
                startActivity(
                    Intent(this, GuestActivity::class.java)
                        .putExtra(EXTRA_CONTROLS_EDITOR, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        // Tessella (só depuração): painel de cheats sobre o jogo (SELECT+R1).
        if (BuildConfig.BUILD_TYPE == "debug" && intent.getBooleanExtra(EXTRA_CHEATS, false)) {
            intent.removeExtra(EXTRA_CHEATS)
            guest.openCheats()
            runCatching {
                startActivity(
                    Intent(this, GuestActivity::class.java)
                        .putExtra(EXTRA_CHEATS, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        if (BuildConfig.BUILD_TYPE == "debug" && intent.hasExtra(EXTRA_HW_MONITOR)) {
            val mode = intent.getStringExtra(EXTRA_HW_MONITOR)
            intent.removeExtra(EXTRA_HW_MONITOR)
            when (mode?.lowercase()) {
                "off", "false", "0" -> guest.configureMonitorDebug(false, null)
                "vertical", "v" -> guest.configureMonitorDebug(true, dev.tessella.monitor.MonitorOrientation.VERTICAL)
                "horizontal", "h", "on", "true", "1" -> guest.configureMonitorDebug(true, dev.tessella.monitor.MonitorOrientation.HORIZONTAL)
            }
            runCatching {
                startActivity(
                    Intent(this, GuestActivity::class.java)
                        .putExtra(EXTRA_HW_MONITOR, mode)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        if (BuildConfig.BUILD_TYPE == "debug" && intent.getBooleanExtra(EXTRA_IN_GAME_MENU, false)) {
            intent.removeExtra(EXTRA_IN_GAME_MENU)
            guest.openInGameMenu()
            runCatching {
                startActivity(
                    Intent(this, GuestActivity::class.java)
                        .putExtra(EXTRA_IN_GAME_MENU, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        applyShowUpdateExtra(intent)
        applyInstallExtra(intent)
        if (intent.getBooleanExtra(EXTRA_RESTART_GUEST, false)) {
            intent.removeExtra(EXTRA_RESTART_GUEST)
            restartDelayRequested = true
        }
        intent.getStringExtra(EXTRA_LAUNCH)?.let { target ->
            intent.removeExtra(EXTRA_LAUNCH)
            launchRequest = target
        }
        pendingImport = viewArchive(intent)
    }

    /** The URI of an APK handed over by a file manager, or null for a normal start. */
    private fun viewArchive(intent: Intent?): Uri? {
        when (intent?.action) {
            Intent.ACTION_VIEW, Intent.ACTION_INSTALL_PACKAGE -> Unit
            else -> return null
        }
        // Most managers put the archive in the data URI, a few older ones in the
        // stream extra of the same intent.
        @Suppress("DEPRECATION")
        return intent.data ?: intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }

    override fun onResume() {
        super.onResume()
        TessellaLog.i("Tessella", "host resume")
        if (dev.tessella.ingame.InGamePrefsSync.consume(this)) {
            prefsSyncVersion++
        }
        storageReady = GuestStorage.isAvailable(this)
        guest.resume()
        keepScreenOn()
        hideSystemNav()
        onResumed?.invoke()
    }

    /**
     * A guest that draws its own frames expects the display to stay awake while
     * it runs, but it asks through its own window, and that window is a window
     * inside this one: the flag never reaches the real display. A display
     * timeout would pause the guest mid-load, so the container holds the flag
     * for as long as a guest is running here.
     */
    private fun keepScreenOn() {
        if (guest.isRunning()) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /**
     * The launcher draws its own navigation bar, so the platform's has to stay
     * out of the way; it comes back with a swipe from the edge, as expected.
     */
    private fun hideSystemNav() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.navigationBars())
    }

    override fun onPause() {
        // The platform decides when this happens and never says why: a dialog
        // above us, the shade, the keyguard, the screen going off and a switch
        // to another application all arrive here the same way, and the guest
        // stops its engine on every one of them. The line makes the difference
        // between "the archive froze" and "the archive was paused" readable in
        // a log that otherwise only carries the archive's own output.
        TessellaLog.i("Tessella", "host pause")
        guest.pause()
        super.onPause()
    }

    /**
     * A key guard that came and went between two pause/resume pairs can leave
     * the platform's focus state in the guest's engine ahead of ours, so the
     * real focus is recorded next to the pause the container synthesises.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        TessellaLog.i("Tessella", "host focus: $hasFocus")
        super.onWindowFocusChanged(hasFocus)
    }

    /**
     * The window was rotated. The guest's canvas is the shape of the window it
     * draws into, so it has to follow; the shell's own layout follows on its
     * own.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        guest.onConfigurationChanged(newConfig)
    }

    /**
     * A back key from a keyboard or a remote reaches the activity this way
     * rather than through the dispatcher. It is the archive's back all the
     * same, so it is offered to the guest first and never treated as the
     * container's own; the key up of a press the guest already got is
     * swallowed with it, or the platform's key tracking would turn the same
     * press into a second back.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Tessella: o teste de controle observa toda tecla (sem consumir).
        GamepadProbe.dispatchKey(event)
        // Tessella: aberta por toque, a interface fica em modo toque e sem View
        // com foco; só o D-pad tira o Android desse modo sozinho. Um botão do
        // controle (A, B, X, Y, L1, R1...) também tira, para chegar à tela.
        if (event.action == KeyEvent.ACTION_DOWN && KeyEvent.isGamepadButton(event.keyCode) &&
            !guest.isRunning() && window.decorView.isInTouchMode
        ) {
            findViewById<android.view.ViewGroup>(android.R.id.content)?.getChildAt(0)?.requestFocusFromTouch()
        }
        // Tessella: remapeamento, gamepad→toque e o atalho do editor de controles
        // (SELECT+START) decidem antes; teclas de sistema nunca são tomadas.
        if (guest.onInputKey(event)) {
            return true
        }
        // Tessella: na biblioteca, o B do controle é o "voltar" (o mesmo
        // caminho do gesto). Com um jogo rodando a tecla é dele, e com o teste
        // de controle focado ela é só mais um botão a testar.
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B && !guest.isRunning() && !GamepadProbe.capturing) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                onBackPressedDispatcher.onBackPressed()
            }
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
        if (super.dispatchKeyEvent(event)) {
            return true
        }
        // Tessella: o mapa de teclas genérico do Android dá a botões não
        // tratados uma tecla reserva (X e START viram DPAD_CENTER, Y vira BACK).
        // Na interface isso clicava o item focado (X abria o seletor de APK) ou
        // saía do app (Y). Fora do jogo, botões do controle que a tela não usou
        // são engolidos; o A continua sendo o "confirmar".
        return KeyEvent.isGamepadButton(event.keyCode) &&
            event.keyCode != KeyEvent.KEYCODE_BUTTON_A &&
            event.keyCode != KeyEvent.KEYCODE_BUTTON_B &&
            !guest.isRunning()
    }

    /** Tessella: eixos do controle — teste de controle (só observa) e mapeamento. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        GamepadProbe.dispatchMotion(event)
        if (guest.onInputMotion(event)) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        // The window is going away for good: whatever the guest built dies with
        // the process, so this is the last point at which the log can say the
        // app was closed rather than crashed.
        TessellaLog.i("Tessella", "host destroy")
        guest.destroy()
        super.onDestroy()
    }

    /**
     * An archive activity is a child of this activity (see GuestLauncher), so
     * the platform hands its finish() and its startActivityForResult() here.
     * Both belong to the guest: the container ends the archive's activity and
     * resumes the one under it, and a request for another of its activities
     * stays inside the session. Anything else is the platform's business, as
     * before.
     */
    @Suppress("DEPRECATION")
    override fun finishFromChild(child: Activity) {
        if (guest.finishGuestActivity(child)) {
            return
        }
        super.finishFromChild(child)
    }

    /**
     * The answer to a guest request that left the container.
     *
     * The platform knows only this activity as the requester (see
     * GuestLauncher), so results from the document picker, the camera or any
     * other external screen arrive here; the launcher maps the code back to the
     * guest that asked and calls its onActivityResult. Codes the container did
     * not issue stay with the platform.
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

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == GuestStorage.LEGACY_STORAGE_REQUEST_CODE) {
            storageReady = GuestStorage.isAvailable(this)
        }
    }

    /**
     * The archive has no activity left: its session is over, so the launcher
     * comes back instead of leaving the last frame of a finished game on
     * screen. The dev hook's extra is dropped first, or the shell would start
     * the same archive again the moment it is composed.
     */
    private fun showLibrary() {
        guestBackCallback.isEnabled = false
        intent?.removeExtra(EXTRA_LAUNCH)
        setContent { ShellRoot() }
    }

    /**
     * Ends the running application when the player closes it from the shade.
     *
     * The guest world cannot outlive its process: its JIT, its guest heap and
     * one class loader per archive stay mapped, and ART refuses to map the same
     * libraries into a second one, so [GuestLauncher.destroy] ends the process
     * with the world.
     *
     * The shell is not brought back afterwards. The platform only allows an
     * activity start from a PendingIntent if its creator or its sender is
     * currently entitled to start activities from the background, and neither
     * is: the container is gone by the time the request is delivered, and the
     * alarm service that delivers it has no such privilege of its own. An exact
     * alarm cannot outrace that either -- it needs a permission this container
     * does not hold. So closing from the shade is closing the application, and
     * the library is what the next start shows.
     */
    private fun closeGuest() {
        intent?.removeExtra(EXTRA_LAUNCH)
        if (!guest.isRunning()) {
            // The notification outlived its guest only if the session was already
            // gone; there is nothing to close.
            showLibrary()
            return
        }
        TessellaLog.i("Tessella", "guest closed from the notification")
        TessellaLog.flush()
        // The process ends here once a world was loaded; the shell below is what
        // a session that never got that far falls back to.
        guest.destroy()
        showLibrary()
    }

    /**
     * Tessella: o tema e um único fundo desfocável para o Shell inteiro. Todo
     * GlassPanel do Shell desfoca este mesmo papel de parede.
     */
    @Composable
    private fun ShellRoot() {
        val theme by ThemeStore.settings.collectAsState()
        TessellaTheme(theme) {
            BackdropHost(
                Modifier.fillMaxSize(),
                backdrop = { Wallpaper(theme.wallpaper, theme, Modifier.fillMaxSize()) },
            ) {
                Shell()
            }
        }
    }

    @Composable
    private fun Shell() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var apps by remember { mutableStateOf<List<ApkInfo>>(emptyList()) }
        // Primeira execução: o assistente antes de tudo. A tela e o passo
        // sobrevivem à recriação que a troca de idioma provoca.
        var firstRunDone by remember { mutableStateOf(FirstRun.isDone(context)) }
        var screenKey by rememberSaveable { mutableStateOf("") }
        var settingsSection by rememberSaveable { mutableStateOf(SettingsSection.APPEARANCE) }
        var onboardingStep by rememberSaveable { mutableIntStateOf(0) }
        var screen by remember {
            mutableStateOf<Screen>(
                when {
                    !firstRunDone -> Screen.Onboarding(firstRun = true)
                    screenKey == KEY_SETTINGS -> Screen.Settings
                    screenKey == KEY_ONBOARDING -> Screen.Onboarding(firstRun = false)
                    else -> Screen.Home
                },
            )
        }
        val theme by ThemeStore.settings.collectAsState()
        var viewMode by remember { mutableStateOf(LibraryViewPrefs.load(context)) }
        var globalMode by remember { mutableStateOf(EngineSettings.globalMode(context)) }
        // Muda quando um modo por jogo muda, para os selos da biblioteca.
        var modeVersion by remember { mutableIntStateOf(0) }
        // O jogo aberto por último: a biblioteca devolve o foco a ele.
        var lastOpened by remember { mutableStateOf<String?>(null) }
        var folders by remember { mutableStateOf<List<Pair<String, Boolean>>>(emptyList()) }
        var query by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var running by remember { mutableStateOf<String?>(null) }
        var notice by remember { mutableStateOf<Notice?>(null) }
        // O menu de um jogo (segurar, Y ou Menu na biblioteca).
        var menuApp by remember { mutableStateOf<ApkInfo?>(null) }
        // The archive a confirmation is being asked about; null is no question.
        var deleteApp by remember { mutableStateOf<ApkInfo?>(null) }
        var warn64Bit by remember { mutableStateOf<ApkInfo?>(null) }
        var launchError by remember { mutableStateOf("") }
        var waitingForPermission by remember { mutableStateOf<ApkInfo?>(null) }
        var localeTag by remember { mutableStateOf(AppLocale.current(context)) }
        var logLevel by remember { mutableStateOf(TessellaLog.level()) }
        var widescreen by remember { mutableStateOf(GuestScreen.widescreen(context)) }
        var standalone by remember { mutableStateOf(LaunchMode.standalone(context)) }
        var resolution by remember { mutableStateOf(GuestScreen.resolution(context, null)) }
        var screenRate by remember { mutableStateOf(GuestScreen.refreshRate(context, null)) }
        var globalAspect by remember { mutableStateOf(GuestScreen.aspect(context, null)) }
        var globalTargetFps by remember { mutableStateOf(GuestScreen.targetFps(context, null)) }
        var globalFpsUnlocked by remember { mutableStateOf(GuestScreen.fpsUnlocked(context, null)) }
        var globalMsaa by remember { mutableStateOf(GuestScreen.msaa(context, null)) }
        var globalAnisotropy by remember { mutableStateOf(GuestScreen.anisotropy(context, null)) }
        var imageMode by remember { mutableStateOf(GuestImage.mode(context, null)) }
        var hwMonitor by remember { mutableStateOf(dev.tessella.monitor.HardwareMonitorSettings.global(context)) }
        var globalControllerMode by remember { mutableStateOf(GuestController.globalMode(context)) }
        var globalNetworkEnabled by remember { mutableStateOf(GuestNetwork.globalEnabled(context)) }
        var globalOfflineLicense by remember { mutableStateOf(GuestLicense.globalEnabled(context)) }
        // Data import: the two files a game needs besides its own archive, which
        // a current platform no longer lets a file manager place by hand.
        var zipQueue by remember { mutableStateOf<List<Pair<Uri, String>>>(emptyList()) }
        var zipApp by remember { mutableStateOf<ApkInfo?>(null) }
        var zipTarget by remember { mutableStateOf(GuestData.Target.ROOT) }
        var importTargetApp by remember { mutableStateOf<ApkInfo?>(null) }
        var dataVersion by remember { mutableStateOf(0) }
        var dataName by remember { mutableStateOf("") }
        var dataDetail by remember { mutableStateOf("") }
        // -1 when nothing is being written; the panel reads it as a percentage.
        var dataPercent by remember { mutableStateOf(-1) }
        var dataJob by remember { mutableStateOf<Job?>(null) }
        var channel by remember { mutableStateOf(Updates.channel(context)) }
        var updateStatus by remember { mutableStateOf<Updates.Status>(Updates.Status.Idle) }
        var updateOffer by remember { mutableStateOf<Updates.Update?>(null) }
        // -1 when nothing is being fetched; the dialog reads it as a percentage.
        var updateDownload by remember { mutableStateOf(-1) }
        // The offer whose file is already in the cache and only waits for the
        // platform's install permission.
        var pendingInstall by remember { mutableStateOf<Updates.Update?>(null) }
        // Tessella: a oferta mostrada como cartão na biblioteca (dispensável).
        var libraryUpdate by remember { mutableStateOf<Updates.Update?>(null) }
        val version = remember(context) {
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull().orEmpty()
        }

        suspend fun refresh() {
            apps = withContext(Dispatchers.IO) { library.read() }
            TessellaLog.i("Tessella", "library: ${apps.size} apk")
        }

        /**
         * Asks the chosen channel whether something newer exists.
         *
         * The launch check is quiet unless there is something to offer; the
         * settings row shows the answer either way, so a tap that finds nothing
         * still says so. Answers are cached for a few minutes and a turned-down
         * offer is not repeated in the same run, so coming back from a guest
         * does not put the same panel on screen again.
         */
        suspend fun checkUpdates(manual: Boolean) {
            if (!Updates.enabled) {
                return
            }
            val wanted = Updates.channel(context)
            updateStatus = Updates.Status.Checking
            val result = Updates.check(context, fresh = manual)
            // A check started before the channel was switched answers a question
            // nobody is asking any more.
            if (Updates.channel(context) != wanted) {
                return
            }
            updateStatus = result
            val found = (result as? Updates.Status.Available)?.update ?: return
            if (Updates.shouldAnnounce(found)) {
                // Tessella: a verificação automática vira um cartão discreto na
                // biblioteca (e uma notificação do sistema); só o pedido manual
                // abre a oferta na hora.
                if (!manual) UpdateNotifier.notify(context, found)
                libraryUpdate = found
            }
            if (manual) {
                updateOffer = found
            }
        }

        suspend fun deliverUpdate(update: Updates.Update) {
            val file = try {
                Updates.download(this@MainActivity, update) { percent ->
                    updateDownload = percent
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateDownload = -1
                notice = Notice(
                    context.getString(R.string.update_failed),
                    error.message ?: error.javaClass.simpleName,
                )
                return
            }
            updateDownload = -1
            if (Updates.install(this@MainActivity, file)) {
                pendingInstall = null
                updateOffer = null
                libraryUpdate = null
                Updates.dismiss(update)
                return
            }
            // The platform wants its own switch flipped before it opens the
            // installer. The verified file stays in the cache, so coming back
            // from that screen installs it instead of fetching it again.
            pendingInstall = update
            notice = Notice(
                context.getString(R.string.install_permission_title),
                context.getString(R.string.install_permission_detail),
            )
            Updates.requestInstallPermission(this@MainActivity)
        }

        /** Fetches the offered build and hands it to the platform installer. */
        fun installUpdate(update: Updates.Update) {
            if (updateDownload >= 0) {
                return
            }
            updateDownload = 0
            scope.launch { deliverUpdate(update) }
        }

        /** Called when the activity comes back, e.g. from the install permission screen. */
        suspend fun resumeInstall() {
            val update = pendingInstall ?: return
            if (updateDownload >= 0) {
                return
            }
            updateDownload = 0
            deliverUpdate(update)
        }

        lateinit var permission: androidx.activity.result.ActivityResultLauncher<Array<String>>

        /**
         * The runtime permissions the archive declares that the platform has
         * not granted yet.
         *
         * The guest cannot ask for one itself: the dialog belongs to a real
         * activity and the answer is delivered to a real ActivityThread, so a
         * guest that waits for it waits forever. The container asks here,
         * before the guest starts, and the guest then reads the platform's
         * answer through its own checks.
         */
        fun missingPermissions(apkPath: String): Array<String> =
            GuestPermissions.missing(this@MainActivity, guest, apkPath)

        fun startGuest(app: ApkInfo) {
            // Preparing an archive rewrites the extracted dex and rebinds its
            // JNI entry points in the shared native world, so a second prepare
            // does not just waste a launch: it leaves the first guest's native
            // methods unresolved. The dev hook and the launcher can both reach
            // here for the same start (a recomposition restarts the effect), and
            // a tap during a start is the same story.
            if (running != null) {
                return
            }
            // Standalone: the archive gets an activity and a task of its own
            // (see GuestActivity). The library stays behind in its own task, so
            // no shell of it is on screen under the guest.
            if (LaunchMode.standalone(this@MainActivity)) {
                GuestActivity.start(
                    this@MainActivity,
                    app.path,
                    app.label,
                    app.iconPath,
                    engineMode = EngineSettings.modeFor(this@MainActivity, app.packageName),
                )
                return
            }
            launchError = ""
            launchStage = LaunchStage.PREPARE
            running = app.path
            // The native world is built on a worker thread: booting the guest
            // userland and mapping the archive's libraries takes seconds, and
            // this thread is the one the platform watches.
            guestBackCallback.isEnabled = true
            guest.launch(app.path) { error ->
                running = null
                launchError = error ?: ""
                if (error != null) {
                    guestBackCallback.isEnabled = false
                }
                keepScreenOn()
            }
        }

        /**
         * The shared tree is the only place a guest can work in, so nothing is
         * imported or started until the platform grants access to it.
         */
        fun requireStorage(): Boolean {
            if (GuestStorage.isAvailable(this@MainActivity)) {
                return true
            }
            if (!GuestStorage.requiresLegacyRuntimePermission()) {
                notice = Notice(
                    title = context.getString(R.string.storage_access_title),
                    text = context.getString(R.string.storage_access_detail),
                )
            }
            GuestStorage.request(this@MainActivity)
            return false
        }

        fun run(app: ApkInfo, accepted64Bit: Boolean = false) {
            if (!requireStorage()) {
                return
            }
            // A 64-bit-only archive is outside what the container translates:
            // say so before it fails, and let the player go on if they insist.
            if (app.only64Bit && !accepted64Bit) {
                warn64Bit = app
                return
            }
            val missing = missingPermissions(app.path)
            if (missing.isEmpty()) {
                startGuest(app)
            } else {
                waitingForPermission = app
                permission.launch(missing)
            }
        }

        /**
         * Asks the system launcher for a shortcut on the phone's own home
         * screen. The launcher owns that screen, so the container cannot draw
         * the icon itself: the platform shows its own confirmation instead.
         */
        fun pinShortcut(app: ApkInfo) {
            scope.launch {
                val pinned = withContext(Dispatchers.IO) {
                    Shortcuts.pin(this@MainActivity, app)
                }
                if (!pinned) {
                    notice = Notice(
                        title = context.getString(R.string.shortcut_title),
                        text = context.getString(R.string.shortcut_unsupported),
                    )
                }
            }
        }

        permission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) { granted ->
            val app = waitingForPermission ?: return@rememberLauncherForActivityResult
            waitingForPermission = null
            // The guest starts whether or not every answer was "allow": the
            // platform's answer is the truth the guest reads through its own
            // checks, and an application that needs a permission it did not get
            // says so in its own words. Refusing to start here turned one
            // denied optional permission into an application that never runs.
            val denied = granted.filterValues { !it }.keys
            if (denied.isNotEmpty()) {
                TessellaLog.i("Tessella", "permissions denied: $denied")
            }
            startGuest(app)
        }

        LaunchedEffect(storageReady) {
            // Tessella: as pastas do Tessella (mods, controles, cache) existem
            // assim que o acesso existe; o assistente mostra o estado de cada.
            folders = withContext(Dispatchers.IO) {
                TESSELLA_FOLDERS.map { name ->
                    val folder = File(GuestStorage.root(), name)
                    if (storageReady) folder.mkdirs()
                    folder.absolutePath to (storageReady && folder.isDirectory)
                }
            }
            if (!storageReady) {
                // Asked once the shell exists, so the answer comes back to a
                // resumed activity rather than to a window still being built.
                // Tessella: na primeira execução quem pede é o assistente, no
                // passo de armazenamento.
                if (firstRunDone) GuestStorage.request(this@MainActivity)
                return@LaunchedEffect
            }
            refresh()
        }

        // A notificação de atualização foi tocada: verificar e mostrar a oferta.
        LaunchedEffect(showUpdateRequest) {
            if (showUpdateRequest) {
                showUpdateRequest = false
                checkUpdates(manual = true)
            }
        }

        LaunchedEffect(screen) {
            screenKey = when (screen) {
                Screen.Settings -> KEY_SETTINGS
                is Screen.Onboarding -> if (firstRunDone) KEY_ONBOARDING else ""
                else -> ""
            }
        }

        // Dev hook and pinned shortcut: `am start -e launch <package>` and a home
        // screen icon both name an archive instead of a tap. The request waits
        // for the library scan and is dropped once it was answered, so a
        // recomposition never starts the same archive twice.
        LaunchedEffect(storageReady, launchRequest, apps) {
            if (!storageReady || apps.isEmpty()) {
                return@LaunchedEffect
            }
            val target = launchRequest ?: return@LaunchedEffect
            val delayRestart = restartDelayRequested
            restartDelayRequested = false
            launchRequest = null
            intent?.removeExtra(EXTRA_LAUNCH)
            if (delayRestart) {
                kotlinx.coroutines.delay(500L)
            }
            apps.firstOrNull { it.packageName == target }?.let { run(it) }
        }

        // The launcher is the only place the container is shown, so a start of
        // it is the moment to ask whether a newer build exists.
        LaunchedEffect(Unit) {
            checkUpdates(manual = false)
        }

        // The install permission is granted on a system screen, so the only
        // thing that tells this activity the answer changed is its own resume.
        DisposableEffect(Unit) {
            onResumed = {
                if (pendingInstall != null && Updates.canInstall(this@MainActivity)) {
                    scope.launch { resumeInstall() }
                }
            }
            onDispose { onResumed = null }
        }

        fun installStageLabel(stage: PackageInstaller.InstallStage): String = when (stage) {
            PackageInstaller.InstallStage.STAGING -> context.getString(R.string.install_stage_staging)
            PackageInstaller.InstallStage.INSPECTING -> context.getString(R.string.install_stage_inspecting)
            PackageInstaller.InstallStage.EXTRACTING_APK -> context.getString(R.string.install_stage_extracting_apk)
            PackageInstaller.InstallStage.MERGING_SPLITS -> context.getString(R.string.install_stage_merging_splits)
            PackageInstaller.InstallStage.IMPORTING_APK -> context.getString(R.string.install_stage_importing_apk)
            PackageInstaller.InstallStage.EXTRACTING_OBB -> context.getString(R.string.install_stage_extracting_obb)
            PackageInstaller.InstallStage.EXTRACTING_DATA -> context.getString(R.string.install_stage_extracting_data)
        }

        /**
         * Places an expansion file next to the game it names.
         *
         * The name carries a package and a version, but the version in it is
         * whatever the site the file came from shipped. A game looks its
         * expansion file up by the version code it reads from its own
         * application info, and the container reports the archive's code there;
         * the copy is therefore named after that code. Without the rename the
         * file sits on disk and the game never opens it.
         */
        suspend fun placeExpansion(
            expansion: GuestData.Expansion,
            name: String,
            uri: Uri,
        ): Boolean {
            val app = apps.firstOrNull { it.packageName == expansion.packageName }
                ?: withContext(Dispatchers.IO) {
                    library.read().firstOrNull { it.packageName == expansion.packageName }
                }
            if (app == null) {
                notice = Notice(
                    context.getString(R.string.data_no_package, name, expansion.packageName),
                )
                return false
            }
            @Suppress("DEPRECATION")
            val code = runCatching {
                this@MainActivity.packageManager.getPackageArchiveInfo(app.path, 0)?.versionCode
            }.getOrNull() ?: expansion.version.toIntOrNull()
            if (code == null) {
                notice = Notice(context.getString(R.string.data_failed, name))
                return false
            }
            val directory = GuestStorage.obbDir(expansion.packageName)
            val target = File(directory, "${expansion.kind}.$code.${expansion.packageName}.obb")
            val expected = GuestData.size(this@MainActivity, uri)
            val free = runCatching { StatFs(directory.absolutePath).availableBytes }
                .getOrDefault(Long.MAX_VALUE)
            if (!GuestData.hasEnoughFreeSpace(free, expected, FREE_MARGIN)) {
                notice = Notice(context.getString(R.string.data_no_space, name))
                return false
            }
            directory.mkdirs()
            dataName = name
            dataDetail = installStageLabel(PackageInstaller.InstallStage.EXTRACTING_OBB)
            dataPercent = 0
            val done = withContext(Dispatchers.IO) {
                val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                if (input == null) {
                    return@withContext false
                }
                GuestData.copy(input, target, expected, cancelled = { !isActive }) { percent ->
                    dataPercent = percent
                }
            }
            // Stopped from the panel: there is no result to report, and the
            // .part file is already gone.
            if (dataJob?.isActive != true) {
                return false
            }
            dataPercent = -1
            dataDetail = ""
            if (done) {
                // The game looks the file up by its own version code and reads
                // no other one, so a copy named after the previous version is
                // dead weight rather than a spare. It is removed only once the
                // new file is in place: a failed copy must not take the working
                // file with it.
                directory.listFiles { file ->
                    file.name.startsWith("${expansion.kind}.") && file.name.endsWith(".obb")
                }?.forEach { if (it != target) it.delete() }
            }
            if (!done) {
                notice = Notice(context.getString(R.string.data_failed, name))
            }
            return done
        }

        /**
         * Unpacks a cache archive into the folder it was packed from.
         *
         * A game reads its cache through paths the container maps, so the four
         * destinations are the four layouts that occur in the wild. The first
         * one is the shared tree: the archive usually wraps its dump in a folder
         * of its own, so [GuestData.shared] finds the `Android/obb` or
         * `Android/data` part wherever it sits and drops everything above it.
         */
        suspend fun unpack(uri: Uri, name: String) {
            val app = zipApp
            if (zipTarget != GuestData.Target.ROOT && app == null) {
                return
            }
            val directory = when (zipTarget) {
                GuestData.Target.ROOT -> GuestStorage.root()
                GuestData.Target.INTERNAL ->
                    File(GuestStorage.dataDir(app!!.packageName), "files")

                GuestData.Target.EXTERNAL -> GuestStorage.externalFilesDir(app!!.packageName)
                GuestData.Target.DATA -> GuestStorage.dataDir(app!!.packageName)
            }
            val expected = GuestData.size(this@MainActivity, uri)
            val free = runCatching { StatFs(directory.absolutePath).availableBytes }
                .getOrDefault(Long.MAX_VALUE)
            // The packed size of a zip says little about what it holds; three
            // times is where a full volume stops being a surprise, and an
            // archive that is actually bigger still fails cleanly.
            if (!GuestData.hasEnoughFreeSpace(free, if (expected > 0) expected * 3 else 0L, FREE_MARGIN)) {
                notice = Notice(context.getString(R.string.data_no_space, name))
                return
            }
            directory.mkdirs()
            dataName = name
            dataDetail = installStageLabel(PackageInstaller.InstallStage.EXTRACTING_DATA)
            dataPercent = 0
            // The shared tree is the archive's own Android/obb and Android/data
            // layout, one folder deep or not; the other placements are a folder
            // the user picked, and an archive that names a path of its own there
            // is kept exactly as it is.
            val place: (String) -> String =
                if (zipTarget == GuestData.Target.ROOT) GuestData::shared else { name -> name }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: return@runCatching null
                    input.use {
                        GuestData.extract(
                            it,
                            directory,
                            expected,
                            cancelled = { !isActive },
                            place = place,
                        ) { percent -> dataPercent = percent }
                    }
                }.getOrNull()
            }
            if (dataJob?.isActive != true) {
                return
            }
            dataPercent = -1
            dataDetail = ""
            notice = when {
                result == null -> Notice(context.getString(R.string.data_failed, name))
                result.files == 0 -> Notice(context.getString(R.string.data_empty_zip, name))
                else -> Notice(context.getString(R.string.data_done_zip, result.files))
            }
        }

        suspend fun processStagedArchive(
            stagedFile: File,
            displayName: String,
            shouldDeleteSource: Boolean,
        ): PackageInstaller.InstallSummary {
            val storageRoot = GuestStorage.root()
            storageRoot.mkdirs()
            val inspection = withContext(Dispatchers.IO) {
                PackageInstaller.inspectZip(stagedFile, displayName)
            }
            val freeStorage = runCatching { StatFs(storageRoot.absolutePath).availableBytes }
                .getOrDefault(Long.MAX_VALUE)
            if (inspection.estimatedExtractBytes > 0L && freeStorage < inspection.estimatedExtractBytes) {
                if (shouldDeleteSource) stagedFile.delete()
                return PackageInstaller.InstallSummary(
                    app = null,
                    duplicate = false,
                    kind = inspection.kind,
                    obbCount = 0,
                    dataFileCount = 0,
                    splitMerged = false,
                    error = "no_space",
                )
            }
            return try {
                withContext(Dispatchers.IO) {
                    PackageInstaller.installFromFile(
                        context = this@MainActivity,
                        library = library,
                        sourceFile = stagedFile,
                        displayName = displayName,
                        storageRoot = storageRoot,
                        cancelled = { !isActive },
                    ) { stage, pct ->
                        dataDetail = installStageLabel(stage)
                        dataPercent = pct
                    }
                }
            } finally {
                if (shouldDeleteSource) stagedFile.delete()
            }
        }

        fun summaryNotice(
            displayName: String,
            summary: PackageInstaller.InstallSummary,
        ): Notice? {
            when (summary.error) {
                "cancelled" -> return null
                "no_space" -> return Notice(context.getString(R.string.data_no_space, displayName))
                "no_apk" -> return Notice(
                    title = context.getString(R.string.install_failed_title, displayName),
                    text = context.getString(R.string.install_failed_no_apk),
                )
                "unreadable", "extract_apk_failed" -> return Notice(
                    title = context.getString(R.string.install_failed_title, displayName),
                    text = context.getString(R.string.error_read_apk),
                )
            }

            val app = summary.app
            if (app != null) {
                val hasExtras = summary.obbCount > 0 || summary.dataFileCount > 0
                if (summary.duplicate && !hasExtras) {
                    return Notice(
                        title = context.getString(R.string.error_already_added),
                        text = context.getString(R.string.error_already_added_detail, app.label),
                    )
                }
                if (app.only64Bit) {
                    val base64 = context.getString(R.string.only_64bit_import, app.label)
                    val extra = if (hasExtras) {
                        "\n" + context.getString(R.string.install_done_detail_full, summary.obbCount, summary.dataFileCount)
                    } else {
                        ""
                    }
                    return Notice(
                        title = context.getString(R.string.only_64bit_title),
                        text = base64 + extra,
                    )
                }
                val detail = when {
                    hasExtras -> context.getString(R.string.install_done_detail_full, summary.obbCount, summary.dataFileCount)
                    summary.kind == PackageInstaller.PackageKind.WRAPPER_INSTALLER ->
                        context.getString(R.string.install_done_detail_wrapper)
                    summary.splitMerged ->
                        context.getString(R.string.install_done_detail_bundle)
                    else -> null
                }
                // Para APK avulso sem dados extras, entra direto na biblioteca sem pop-up extra.
                return if (detail != null || hasExtras) {
                    Notice(
                        title = context.getString(R.string.install_done_title, app.label),
                        text = detail,
                    )
                } else {
                    null
                }
            }

            if (summary.obbCount > 0 || summary.dataFileCount > 0) {
                return Notice(
                    title = context.getString(R.string.install_done_updated_title),
                    text = context.getString(R.string.install_done_detail_full, summary.obbCount, summary.dataFileCount),
                )
            }
            return null
        }

        fun installSortPriority(name: String): Int {
            val lower = name.lowercase()
            return when {
                lower.endsWith(".apk") ||
                    lower.endsWith(".xapk") ||
                    lower.endsWith(".apks") ||
                    lower.endsWith(".apkm") -> 0
                lower.endsWith(".zip") -> 1
                lower.endsWith(".obb") -> 2
                else -> 3
            }
        }

        /**
         * Universal entry point for any picked, viewed, or multi-selected files
         * (.apk, wrapper installer .apk, .xapk, .apks, .apkm, bundle/cache .zip, .obb).
         */
        fun installSelection(uris: List<Uri>, targetApp: ApkInfo? = null) {
            if (uris.isEmpty() || !requireStorage()) {
                return
            }
            dataJob = scope.launch {
                val fallbackZips = mutableListOf<Pair<Uri, String>>()
                var addedApps = 0
                var duplicateApps = 0
                var totalExtras = 0
                var singleResult: Pair<String, PackageInstaller.InstallSummary>? = null
                var singleObbOk: String? = null
                val targetVersionCode = targetApp?.let { target ->
                    @Suppress("DEPRECATION")
                    runCatching {
                        this@MainActivity.packageManager.getPackageArchiveInfo(target.path, 0)?.versionCode?.toLong()
                    }.getOrNull()
                }
                try {
                    val named = uris.map { uri ->
                        val fallbackName = uri.lastPathSegment?.substringAfterLast('/') ?: "package.bin"
                        uri to (GuestData.displayName(this@MainActivity, uri) ?: fallbackName)
                    }.sortedBy { (_, name) -> installSortPriority(name) }

                    for ((uri, name) in named) {
                        if (!isActive) break
                        val expansion = GuestData.resolveObbTarget(
                            fileName = name,
                            targetPackage = targetApp?.packageName,
                            targetVersionCode = targetVersionCode,
                        )
                        if (expansion != null) {
                            if (placeExpansion(expansion, name, uri)) {
                                totalExtras++
                                singleObbOk = name
                                dataVersion++
                            }
                            continue
                        }

                        dataName = name
                        dataDetail = installStageLabel(PackageInstaller.InstallStage.STAGING)
                        dataPercent = 0

                        val localFile = uri.takeIf { it.scheme == "file" }?.path?.let(::File)?.takeIf { it.isFile }
                        val (stagedFile, shouldDeleteSource) = if (localFile != null) {
                            localFile to false
                        } else {
                            val expected = GuestData.size(this@MainActivity, uri)
                            val freeCache = runCatching { StatFs(cacheDir.absolutePath).availableBytes }
                                .getOrDefault(Long.MAX_VALUE)
                            if (expected > 0 && freeCache < expected + FREE_MARGIN) {
                                notice = Notice(context.getString(R.string.data_no_space, name))
                                continue
                            }
                            val temp = File(cacheDir, "installer-stage-${System.nanoTime()}.bin")
                            val copied = withContext(Dispatchers.IO) {
                                val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                                    ?: return@withContext false
                                GuestData.copy(input, temp, expected, cancelled = { !isActive }) { pct ->
                                    dataPercent = pct
                                }
                            }
                            if (!copied) {
                                temp.delete()
                                if (isActive) notice = Notice(context.getString(R.string.data_failed, name))
                                continue
                            }
                            temp to true
                        }

                        val summary = processStagedArchive(stagedFile, name, shouldDeleteSource)
                        if (summary.kind == PackageInstaller.PackageKind.DATA_ONLY_ZIP &&
                            summary.error == null &&
                            summary.obbCount == 0 &&
                            summary.dataFileCount == 0
                        ) {
                            if (name.endsWith(".zip", ignoreCase = true)) {
                                fallbackZips += uri to name
                            } else {
                                notice = Notice(context.getString(R.string.data_unknown, name))
                            }
                            continue
                        }

                        if (summary.app != null && !summary.duplicate) {
                            addedApps++
                            refresh()
                        } else if (summary.duplicate) {
                            duplicateApps++
                        }
                        totalExtras += summary.obbCount + summary.dataFileCount
                        singleResult = name to summary
                    }

                    if (addedApps > 0) {
                        screen = Screen.Home
                        refresh()
                    }

                    if (named.size == 1 && singleResult != null && fallbackZips.isEmpty()) {
                        summaryNotice(singleResult.first, singleResult.second)?.let { notice = it }
                    } else if (named.size == 1 && singleObbOk != null && fallbackZips.isEmpty()) {
                        notice = Notice(context.getString(R.string.data_done_obb, singleObbOk))
                    } else if (named.size > 1 && fallbackZips.isEmpty() && (addedApps > 0 || totalExtras > 0 || duplicateApps > 0)) {
                        notice = Notice(
                            title = context.getString(R.string.install_batch_done, named.size),
                            text = context.getString(R.string.install_batch_summary, addedApps, totalExtras, duplicateApps),
                        )
                    }

                    if (fallbackZips.isNotEmpty()) {
                        val first = fallbackZips.first()
                        zipApp = targetApp ?: apps.firstOrNull {
                            first.second.contains(it.packageName, ignoreCase = true)
                        } ?: apps.singleOrNull()
                        zipTarget = GuestData.Target.ROOT
                        zipQueue = fallbackZips
                    }
                    if (totalExtras > 0) {
                        dataVersion++
                    }
                } finally {
                    dataPercent = -1
                    dataDetail = ""
                    dataJob = null
                }
            }
        }

        /** Places one archive of the queue; the panel then moves to the next. */
        fun startUnpack(uri: Uri, name: String) {
            dataJob = scope.launch {
                try {
                    unpack(uri, name)
                    dataVersion++
                } finally {
                    dataPercent = -1
                    dataDetail = ""
                    dataJob = null
                    zipQueue = zipQueue.filterNot { it.first == uri }
                }
            }
        }

        val dataPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments(),
        ) { uris ->
            val bound = importTargetApp
            importTargetApp = null
            installSelection(uris, targetApp = bound)
        }

        val picker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments(),
        ) { uris -> installSelection(uris) }

        // An archive opened from a file manager arrives as a VIEW intent with a
        // read grant for its content URI; the activity hands it over once and
        // clears it so a recreation does not import the same file again.
        val incoming = pendingImport
        LaunchedEffect(incoming) {
            val uri = incoming ?: return@LaunchedEffect
            pendingImport = null
            installSelection(listOf(uri))
        }

        val installPath = pendingInstallPath
        LaunchedEffect(installPath) {
            val path = installPath ?: return@LaunchedEffect
            pendingInstallPath = null
            val file = File(path)
            if (file.isFile) {
                installSelection(listOf(file.toUri()))
            } else {
                notice = Notice(context.getString(R.string.install_failed_title, file.name))
            }
        }

        val filtering = query.isNotBlank()
        val visible = remember(apps, query) {
            if (!filtering) {
                apps
            } else {
                apps.filter {
                    it.label.contains(query, ignoreCase = true) ||
                        it.packageName.contains(query, ignoreCase = true)
                }
            }
        }

        val modes = remember(apps, modeVersion, globalMode, prefsSyncVersion) {
            apps.associate { it.packageName to EngineSettings.modeFor(context, it.packageName) }
        }
        val overriddenModes = remember(apps, modeVersion, globalMode, prefsSyncVersion) {
            EngineSettings.overriddenPackages(context)
        }
        val installedOverriddenCount = remember(apps, overriddenModes) {
            apps.count { it.packageName in overriddenModes }
        }

        // Teste de controle do onboarding e da tela geral de controles: o embutido
        // conversa com o GamepadProbe (B não volta enquanto ele está focado). A
        // tela de controles de cada jogo (ControlsSettingsScreen) tem o próprio
        // painel de teste do pacote dev.tessella.input.
        val controllerTest: @Composable () -> Unit = { BuiltInControllerTest() }

        fun openControls(packageName: String?) {
            screen = Screen.Controls(packageName, back = screen)
        }

        fun openGame(app: ApkInfo) {
            lastOpened = app.path
            screen = Screen.Game(app)
        }

        fun finishOnboarding() {
            val reopened = firstRunDone
            FirstRun.markDone(context)
            firstRunDone = true
            onboardingStep = 0
            screen = if (reopened) Screen.Settings else Screen.Home
        }

        fun openLink(url: String) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
        }

        fun navigateTo(next: Screen) {
            screenKey = when (next) {
                Screen.Settings -> KEY_SETTINGS
                is Screen.Onboarding -> if (firstRunDone) KEY_ONBOARDING else ""
                else -> ""
            }
            screen = next
        }

        val firstRunWizard = (screen as? Screen.Onboarding)?.firstRun == true
        BackHandler(enabled = screen != Screen.Home && !firstRunWizard) {
            navigateTo(
                when (val current = screen) {
                    is Screen.SilenceEdit -> current.back
                    is Screen.GameSettings -> current.back
                    is Screen.Controls -> current.back
                    is Screen.Onboarding -> Screen.Settings
                    else -> Screen.Home
                },
            )
        }

        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                when (val current = screen) {
                    Screen.Home -> LibraryScreen(
                        apps = visible,
                        totalCount = apps.size,
                        query = query,
                        onQueryChange = { query = it },
                        modes = modes,
                        overriddenModes = overriddenModes,
                        running = running,
                        busy = busy,
                        message = launchError,
                        storageReady = storageReady,
                        update = libraryUpdate,
                        focusKey = lastOpened,
                        viewMode = viewMode,
                        onViewModeChange = { next ->
                            viewMode = next
                            LibraryViewPrefs.save(this@MainActivity, next)
                        },
                        onLaunch = { app ->
                            lastOpened = app.path
                            run(app)
                        },
                        onMenu = { app ->
                            lastOpened = app.path
                            menuApp = app
                        },
                        onOpenGame = { openGame(it) },
                        onGameSettings = { app ->
                            lastOpened = app.path
                            navigateTo(Screen.GameSettings(app, back = Screen.Home))
                        },
                        onControls = { app ->
                            lastOpened = app.path
                            openControls(app.packageName)
                        },
                        onOpenMods = { openGame(it) },
                        onAddApk = { picker.launch(arrayOf("*/*")) },
                        onAddData = { dataPicker.launch(arrayOf("*/*")) },
                        onSettings = { navigateTo(Screen.Settings) },
                        onGrantStorage = { GuestStorage.request(this@MainActivity) },
                        onOpenUpdate = { updateOffer = libraryUpdate },
                        onDismissUpdate = {
                            libraryUpdate?.let { Updates.dismiss(it) }
                            libraryUpdate = null
                        },
                    )

                    is Screen.Game -> GamePageRoute(
                        app = current.app,
                        launching = running == current.app.path,
                        launchError = launchError,
                        onPlay = { run(current.app) },
                        onBack = { screen = Screen.Home },
                        onGameSettings = { screen = Screen.GameSettings(current.app, back = current) },
                        onControls = { openControls(current.app.packageName) },
                        onDelete = { deleteApp = current.app },
                        onModeChanged = { modeVersion++ },
                        dataVersion = dataVersion,
                        onImportData = {
                            importTargetApp = current.app
                            dataPicker.launch(arrayOf("*/*"))
                        },
                    )

                    is Screen.GameSettings -> GameSettingsRoute(
                        app = current.app,
                        onSilence = { screen = Screen.SilenceEdit(current.app, back = current) },
                        onControls = { openControls(current.app.packageName) },
                        onBack = { screen = current.back },
                    )

                    is Screen.SilenceEdit -> SilenceRoute(
                        app = current.app,
                        onDone = { screen = current.back },
                    )

                    // Controles de um jogo: perfil em /sdcard/Tessella/controls/<pacote>.json.
                    // Sem jogo (Configurações > Controles): teste do controle conectado.
                    is Screen.Controls -> if (current.packageName != null) {
                        dev.tessella.input.ControlsSettingsScreen(
                            packageName = current.packageName,
                            profileFile = java.io.File(GuestStorage.root(), "controls/${current.packageName}.json"),
                            onBack = { screen = current.back },
                            accent = dev.tessella.ui.theme.LocalTessella.current.accent,
                        )
                    } else ControlsHookScreen(
                        gameLabel = current.packageName?.let { pkg ->
                            apps.firstOrNull { it.packageName == pkg }?.label ?: pkg
                        },
                        onBack = { screen = current.back },
                        controllerTest = controllerTest,
                    )

                    Screen.Settings -> SettingsScreen(
                        section = settingsSection,
                        onSection = { settingsSection = it },
                        theme = theme,
                        onTheme = { next -> ThemeStore.update { next } },
                        globalMode = globalMode,
                        onGlobalMode = { mode ->
                            EngineSettings.setGlobalMode(this@MainActivity, mode)
                            globalMode = mode
                            modeVersion++
                        },
                        engineOverrideCount = installedOverriddenCount,
                        onClearEngineOverrides = {
                            EngineSettings.clearAllGameOverrides(this@MainActivity)
                            modeVersion++
                            notice = Notice(context.getString(R.string.ui_engine_overrides_cleared))
                        },
                        localeTag = localeTag,
                        onLocale = { tag ->
                            localeTag = tag
                            AppLocale.set(this@MainActivity, tag)
                        },
                        widescreen = widescreen,
                        onWidescreen = { on ->
                            widescreen = on
                            GuestScreen.setWidescreen(this@MainActivity, on)
                        },
                        standalone = standalone,
                        onStandalone = { on ->
                            standalone = on
                            LaunchMode.setStandalone(this@MainActivity, on)
                        },
                        resolution = resolution,
                        onResolution = { picked ->
                            resolution = picked
                            GuestScreen.setResolution(this@MainActivity, null, picked)
                        },
                        refreshRate = screenRate,
                        refreshChoices = GuestScreen.refreshChoices(this@MainActivity, screenRate),
                        onRefreshRate = { hz ->
                            screenRate = hz
                            GuestScreen.setRefreshRate(this@MainActivity, null, hz)
                        },
                        aspect = globalAspect,
                        onAspect = { picked ->
                            globalAspect = picked
                            GuestScreen.setAspect(this@MainActivity, null, picked)
                        },
                        targetFps = globalTargetFps,
                        onTargetFps = { fps ->
                            globalTargetFps = fps
                            GuestScreen.setTargetFps(this@MainActivity, null, fps)
                        },
                        fpsUnlocked = globalFpsUnlocked,
                        onFpsUnlocked = { unlocked ->
                            globalFpsUnlocked = unlocked
                            GuestScreen.setFpsUnlocked(this@MainActivity, null, unlocked)
                        },
                        msaa = globalMsaa,
                        onMsaa = { samples ->
                            globalMsaa = samples
                            GuestScreen.setMsaa(this@MainActivity, null, samples)
                        },
                        anisotropy = globalAnisotropy,
                        onAnisotropy = { aniso ->
                            globalAnisotropy = aniso
                            GuestScreen.setAnisotropy(this@MainActivity, null, aniso)
                        },
                        imageMode = imageMode,
                        onImageMode = { picked ->
                            imageMode = picked
                            GuestImage.setMode(this@MainActivity, null, picked)
                        },
                        hwMonitor = hwMonitor,
                        onHwMonitorEnabled = { on ->
                            hwMonitor = hwMonitor.copy(enabled = on)
                            dev.tessella.monitor.HardwareMonitorSettings.setGlobalEnabled(this@MainActivity, on)
                        },
                        onHwMonitorOrientation = { orient ->
                            hwMonitor = hwMonitor.copy(orientation = orient)
                            dev.tessella.monitor.HardwareMonitorSettings.setGlobalOrientation(this@MainActivity, orient)
                        },
                        onHwMonitorResetPos = {
                            dev.tessella.monitor.HardwareMonitorSettings.resetPosition(this@MainActivity, null)
                            hwMonitor = dev.tessella.monitor.HardwareMonitorSettings.global(this@MainActivity)
                        },
                        controllerMode = globalControllerMode,
                        onControllerMode = { picked ->
                            globalControllerMode = picked
                            GuestController.setGlobalMode(this@MainActivity, picked)
                        },
                        networkEnabled = globalNetworkEnabled,
                        onNetwork = { on ->
                            globalNetworkEnabled = on
                            GuestNetwork.setGlobalEnabled(this@MainActivity, on)
                        },
                        offlineLicense = globalOfflineLicense,
                        onOfflineLicense = { on ->
                            globalOfflineLicense = on
                            GuestLicense.setGlobalEnabled(this@MainActivity, on)
                        },
                        updatesEnabled = Updates.enabled,
                        channel = channel,
                        onChannel = { picked ->
                            channel = picked
                            Updates.setChannel(this@MainActivity, picked)
                            updateStatus = Updates.Status.Idle
                            // Anything found for the other channel is not an
                            // answer about this one.
                            updateOffer = null
                            libraryUpdate = null
                            pendingInstall = null
                            // The point of picking a channel is to see what
                            // it offers, so the check follows the tap.
                            scope.launch { checkUpdates(manual = true) }
                        },
                        updateStatus = updateStatus,
                        onCheckUpdates = { scope.launch { checkUpdates(manual = true) } },
                        onOpenUpdate = {
                            (updateStatus as? Updates.Status.Available)?.let { updateOffer = it.update }
                        },
                        logLevel = logLevel,
                        onLogLevel = { level ->
                            logLevel = level
                            TessellaLog.setLevel(level)
                        },
                        version = version,
                        appCount = apps.size,
                        onOpenControls = { openControls(null) },
                        controllerTest = controllerTest,
                        onRunSetup = {
                            onboardingStep = 0
                            screen = Screen.Onboarding(firstRun = false)
                        },
                        onOpenLink = { openLink(it) },
                        onBack = { navigateTo(Screen.Home) },
                    )

                    is Screen.Onboarding -> OnboardingScreen(
                        step = onboardingStep,
                        onStep = { onboardingStep = it },
                        localeTag = localeTag,
                        onLocale = { tag ->
                            localeTag = tag
                            AppLocale.set(this@MainActivity, tag)
                        },
                        theme = theme,
                        onTheme = { next -> ThemeStore.update { next } },
                        globalMode = globalMode,
                        onGlobalMode = { mode ->
                            EngineSettings.setGlobalMode(this@MainActivity, mode)
                            globalMode = mode
                            modeVersion++
                        },
                        storageReady = storageReady,
                        onRequestStorage = { GuestStorage.request(this@MainActivity) },
                        folders = folders,
                        controllerTest = controllerTest,
                        onFinish = { finishOnboarding() },
                        onClose = if (current.firstRun) null else ({ screen = Screen.Settings }),
                    )
                }
            }

            // O menu de um jogo. Cada entrada fecha o menu antes de agir.
            menuApp?.let { app ->
                GameMenuDialog(
                    app = app,
                    mode = modes[app.packageName] ?: globalMode,
                    overridden = app.packageName in overriddenModes,
                    onPlay = { run(app) },
                    onOpenGame = { openGame(app) },
                    onSettings = { screen = Screen.GameSettings(app, back = Screen.Home) },
                    onControls = { openControls(app.packageName) },
                    onShortcut = { pinShortcut(app) },
                    onDelete = { deleteApp = app },
                    onDismiss = { menuApp = null },
                )
            }

            // Deleting removes the archive, not the game's data: a save
            // is the one thing the container cannot get back.
            deleteApp?.let { app ->
                ConfirmDialog(
                    title = context.getString(R.string.delete_confirm_title),
                    text = context.getString(R.string.delete_confirm_detail, app.label),
                    confirm = context.getString(R.string.ui_delete),
                    onConfirm = {
                        deleteApp = null
                        scope.launch {
                            busy = true
                            withContext(Dispatchers.IO) { library.delete(app) }
                            busy = false
                            // Every screen that names the archive is
                            // about a file that no longer exists.
                            screen = Screen.Home
                            refresh()
                        }
                    },
                    onDismiss = { deleteApp = null },
                )
            }

            warn64Bit?.let { app ->
                ConfirmDialog(
                    title = context.getString(R.string.only_64bit_title),
                    text = context.getString(R.string.only_64bit_launch, app.label),
                    confirm = context.getString(R.string.only_64bit_open_anyway),
                    confirmGlyph = Glyph.Play,
                    onConfirm = {
                        warn64Bit = null
                        run(app, accepted64Bit = true)
                    },
                    onDismiss = { warn64Bit = null },
                )
            }

            updateOffer?.let { offer ->
                UpdateSheet(
                    update = offer,
                    download = updateDownload,
                    onInstall = { installUpdate(offer) },
                    onLater = {
                        if (updateDownload < 0) {
                            updateOffer = null
                            libraryUpdate = null
                            Updates.dismiss(offer)
                        }
                    },
                )
            }

            zipQueue.firstOrNull()?.let { (uri, name) ->
                DataDialog(
                    fileName = name,
                    apps = apps,
                    app = zipApp,
                    target = zipTarget,
                    onApp = { zipApp = it },
                    onTarget = { zipTarget = it },
                    onUnpack = { startUnpack(uri, name) },
                    onDismiss = { zipQueue = emptyList() },
                )
            }

            if (dataPercent >= 0) {
                DataProgressDialog(
                    name = dataName,
                    percent = dataPercent,
                    detail = dataDetail,
                    onCancel = { dataJob?.cancel() },
                )
            }

            // An alert of the updater (a failed download, a missing
            // install permission) has to be readable over the offer that
            // caused it, so it is drawn last.
            notice?.let { current ->
                MessageDialog(
                    title = current.title,
                    text = current.text,
                    onDismiss = { notice = null },
                )
            }

            if (running != null) {
                val runningApp = apps.firstOrNull { it.path == running }
                LaunchScreen(
                    app = runningApp,
                    stage = launchStage,
                    engineMode = runningApp?.let { modes[it.packageName] ?: globalMode },
                )
            }
        }
    }

    companion object {
        /** What the notification's close button asks this activity to do. */
        const val ACTION_CLOSE = "dev.tessella.runtime.CLOSE"

        /**
         * The package an outside start asks the shell to run: the dev hook's
         * extra and the intent a pinned home-screen shortcut carries.
         */
        const val EXTRA_LAUNCH = "launch"

        /** Tessella: modo de execução pedido junto do gancho de desenvolvimento. */
        const val EXTRA_MODE = "mode"

        /** Tessella (só depuração): abre o editor de controles do jogo em execução. */
        const val EXTRA_CONTROLS_EDITOR = "controls_editor"
        const val EXTRA_CHEATS = "cheats"
        const val EXTRA_IN_GAME_MENU = "in_game_menu"
        const val EXTRA_HW_MONITOR = "hw_monitor"
        const val EXTRA_RESTART_GUEST = "restart_guest"
        const val EXTRA_NETWORK = "network"
        const val EXTRA_LICENSE = "license"
        const val EXTRA_CONTROLLER = "controller"
        const val EXTRA_ASPECT = "aspect"
        const val EXTRA_FPS = "fps"
        const val EXTRA_TARGET_FPS = "targetFps"
        const val EXTRA_MSAA = "msaa"
        const val EXTRA_ANISO = "aniso"

        /** Tessella (só depuração): URL de API de releases alternativa, ou "default". */
        const val EXTRA_UPDATES_API = "updates_api"
        const val EXTRA_WALLPAPER = "wallpaper"
        const val EXTRA_INSTALL = "install"

        /**
         * How much room an expansion file or an archive needs on top of its own
         * size. A volume filled to the last byte makes the write fail halfway
         * through, which is the one outcome the .part file cannot hide.
         */
        private const val FREE_MARGIN = 16L * 1024 * 1024

        /** Tessella: pastas criadas em /sdcard/Tessella assim que há acesso. */
        private val TESSELLA_FOLDERS = listOf("mods", "controls", "cache")

        /** Chaves salvas da tela atual (sobrevivem à recriação por idioma). */
        private const val KEY_SETTINGS = "settings"
        private const val KEY_ONBOARDING = "onboarding"
    }
}
