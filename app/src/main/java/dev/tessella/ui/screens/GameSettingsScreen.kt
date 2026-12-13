package dev.tessella.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.armbat.ApkInfo
import dev.armbat.GuestController
import dev.armbat.GuestDevice
import dev.armbat.GuestScreen
import dev.armbat.R
import dev.armbat.Silence
import dev.tessella.ui.components.TessellaSwitchRow
import dev.tessella.ui.theme.LocalTessella

/**
 * Os ajustes que pertencem a um jogo e não ao container inteiro: tela
 * (resolução e taxa; nulo = segue o global), rede, framework de serviços e
 * as entradas de silêncio do SDK de proteção do jogo.
 */
@Composable
fun GameSettingsScreen(
    app: ApkInfo,
    resolution: GuestScreen.Resolution?,
    globalResolution: GuestScreen.Resolution,
    onResolution: (GuestScreen.Resolution?) -> Unit,
    refreshRate: Int?,
    globalRefreshRate: Int,
    refreshChoices: List<Int>,
    onRefreshRate: (Int?) -> Unit,
    aspect: GuestScreen.Aspect?,
    globalAspect: GuestScreen.Aspect,
    onAspect: (GuestScreen.Aspect?) -> Unit,
    fpsUnlocked: Boolean,
    onFpsUnlocked: (Boolean) -> Unit,
    msaa: Int,
    onMsaa: (Int) -> Unit,
    anisotropy: Int,
    onAnisotropy: (Int) -> Unit,
    device: GuestDevice.Profile?,
    onDevice: (GuestDevice.Profile?) -> Unit,
    networkEnabled: Boolean,
    onNetwork: (Boolean) -> Unit,
    offlineLicense: Boolean,
    onOfflineLicense: (Boolean) -> Unit,
    controllerMode: String,
    onControllerMode: (String) -> Unit,
    frameworkShown: Boolean,
    onFramework: (Boolean) -> Unit,
    silenceState: Silence.State,
    onSilence: () -> Unit,
    onControls: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalTessella.current
    var resolutionOpen by remember { mutableStateOf(false) }
    var refreshOpen by remember { mutableStateOf(false) }
    var aspectOpen by remember { mutableStateOf(false) }
    var msaaOpen by remember { mutableStateOf(false) }
    var anisoOpen by remember { mutableStateOf(false) }
    var deviceOpen by remember { mutableStateOf(false) }
    var controllerOpen by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    InitialFocus(firstFocus, app.path)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight && maxWidth >= 600.dp
        val pad = if (landscape) tokens.spacing.xl else tokens.spacing.l
        Column(Modifier.fillMaxSize().padding(horizontal = pad, vertical = tokens.spacing.s)) {
            TopBar(stringResource(R.string.ui_game_settings), onBack, subtitle = app.label)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier
                        .widthIn(max = 760.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(tokens.spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(tokens.spacing.m),
                ) {
                    SectionPanel(stringResource(R.string.ui_settings_display), glyph = Glyph.Display) {
                        NavRow(
                            title = stringResource(R.string.screen_size),
                            summary = resolution?.let { resolutionLabel(it) }
                                ?: stringResource(R.string.display_inherit, resolutionLabel(globalResolution)),
                            onClick = { resolutionOpen = true },
                            focusRequester = firstFocus,
                        )
                        NavRow(
                            title = stringResource(R.string.refresh_rate),
                            summary = refreshRate?.let { refreshLabel(it) }
                                ?: stringResource(R.string.display_inherit, refreshLabel(globalRefreshRate)),
                            onClick = { refreshOpen = true },
                        )
                        NavRow(
                            title = stringResource(R.string.aspect_title),
                            summary = aspect?.let { aspectLabel(it) }
                                ?: stringResource(R.string.display_inherit, aspectLabel(globalAspect)),
                            onClick = { aspectOpen = true },
                        )
                        TessellaSwitchRow(
                            checked = fpsUnlocked,
                            onCheckedChange = onFpsUnlocked,
                            title = stringResource(R.string.fps_unlock),
                            description = stringResource(R.string.fps_unlock_desc),
                        )
                        NavRow(
                            title = stringResource(R.string.msaa_title),
                            summary = samplesLabel(msaa, R.string.msaa_value),
                            onClick = { msaaOpen = true },
                        )
                        NavRow(
                            title = stringResource(R.string.aniso_title),
                            summary = samplesLabel(anisotropy, R.string.aniso_value),
                            onClick = { anisoOpen = true },
                        )
                        Text(stringResource(R.string.graphics_next_launch), style = tokens.type.bodySmall, color = tokens.textSecondary)
                    }
                    SectionPanel(stringResource(R.string.ui_section_app), glyph = Glyph.Sliders) {
                        TessellaSwitchRow(
                            checked = networkEnabled,
                            onCheckedChange = onNetwork,
                            title = stringResource(R.string.network),
                            description = stringResource(if (networkEnabled) R.string.network_on else R.string.network_off),
                        )
                        TessellaSwitchRow(
                            checked = offlineLicense,
                            onCheckedChange = onOfflineLicense,
                            title = stringResource(R.string.license_compat),
                            description = stringResource(if (offlineLicense) R.string.license_compat_on else R.string.license_compat_off),
                        )
                        NavRow(
                            title = stringResource(R.string.controller_mode_title),
                            summary = controllerModeLabel(controllerMode),
                            onClick = { controllerOpen = true },
                        )
                        TessellaSwitchRow(
                            checked = frameworkShown,
                            onCheckedChange = onFramework,
                            title = stringResource(R.string.services_framework),
                            description = stringResource(
                                if (frameworkShown) R.string.services_framework_shown else R.string.services_framework_hidden,
                            ),
                        )
                        NavRow(
                            title = stringResource(R.string.device_title),
                            summary = deviceLabel(device ?: GuestDevice.Profile.REAL),
                            onClick = { deviceOpen = true },
                        )
                        NavRow(
                            title = stringResource(R.string.silence),
                            summary = stringResource(
                                when (silenceState) {
                                    Silence.State.DEFAULT -> R.string.silence_state_default
                                    Silence.State.EDITED -> R.string.silence_state_edited
                                    Silence.State.OFF -> R.string.silence_state_off
                                },
                            ),
                            onClick = onSilence,
                        )
                        NavRow(
                            title = stringResource(R.string.ui_controls),
                            summary = stringResource(R.string.ui_controls_game_desc),
                            glyph = Glyph.Controller,
                            onClick = onControls,
                        )
                    }
                }
            }
        }
    }

    if (resolutionOpen) {
        val options = listOf<Pair<GuestScreen.Resolution?, String>>(
            null to stringResource(R.string.display_inherit, resolutionLabel(globalResolution)),
        ) + GuestScreen.Resolution.entries.map { it to resolutionLabel(it) }
        ChoiceDialog(
            title = stringResource(R.string.screen_size),
            options = options,
            selected = resolution,
            onPick = {
                resolutionOpen = false
                onResolution(it)
            },
            onDismiss = { resolutionOpen = false },
        )
    }
    if (deviceOpen) {
        ChoiceDialog(
            title = stringResource(R.string.device_title),
            options = GuestDevice.Profile.entries.map<GuestDevice.Profile, Pair<GuestDevice.Profile?, String>> { it to deviceLabel(it) },
            selected = device ?: GuestDevice.Profile.REAL,
            onPick = {
                deviceOpen = false
                onDevice(it?.takeIf { p -> p != GuestDevice.Profile.REAL })
            },
            onDismiss = { deviceOpen = false },
        )
    }
    if (msaaOpen) {
        val options = GuestScreen.MSAA_CHOICES.map { it to samplesLabel(it, R.string.msaa_value) }
        ChoiceDialog(
            title = stringResource(R.string.msaa_title),
            options = options,
            selected = msaa,
            onPick = {
                msaaOpen = false
                onMsaa(it)
            },
            onDismiss = { msaaOpen = false },
        )
    }
    if (anisoOpen) {
        val options = GuestScreen.ANISOTROPY_CHOICES.map { it to samplesLabel(it, R.string.aniso_value) }
        ChoiceDialog(
            title = stringResource(R.string.aniso_title),
            options = options,
            selected = anisotropy,
            onPick = {
                anisoOpen = false
                onAnisotropy(it)
            },
            onDismiss = { anisoOpen = false },
        )
    }
    if (aspectOpen) {
        val options = listOf<Pair<GuestScreen.Aspect?, String>>(
            null to stringResource(R.string.display_inherit, aspectLabel(globalAspect)),
        ) + GuestScreen.Aspect.entries.map { it to aspectLabel(it) }
        ChoiceDialog(
            title = stringResource(R.string.aspect_title),
            options = options,
            selected = aspect,
            onPick = {
                aspectOpen = false
                onAspect(it)
            },
            onDismiss = { aspectOpen = false },
        )
    }
    if (refreshOpen) {
        val options = listOf<Pair<Int?, String>>(
            null to stringResource(R.string.display_inherit, refreshLabel(globalRefreshRate)),
        ) + refreshChoices.map { it to refreshLabel(it) }
        ChoiceDialog(
            title = stringResource(R.string.refresh_rate),
            options = options,
            selected = refreshRate,
            onPick = {
                refreshOpen = false
                onRefreshRate(it)
            },
            onDismiss = { refreshOpen = false },
        )
    }
    if (controllerOpen) {
        val options = listOf(
            GuestController.MODE_NATIVE to stringResource(R.string.controller_mode_native),
            GuestController.MODE_XBOX to stringResource(R.string.controller_mode_xbox),
            GuestController.MODE_OFF to stringResource(R.string.controller_mode_off),
        )
        ChoiceDialog(
            title = stringResource(R.string.controller_mode_title),
            options = options,
            selected = GuestController.normalizeMode(controllerMode),
            onPick = {
                controllerOpen = false
                onControllerMode(it)
            },
            onDismiss = { controllerOpen = false },
        )
    }
}

/**
 * As entradas de silêncio de um pacote como texto puro: o formato do arquivo
 * é a interface, então o que se edita é exatamente o que o arquivo guarda.
 */
@Composable
fun SilenceEditorScreen(
    title: String,
    packageName: String,
    initialText: String,
    onSave: (String) -> Unit,
    onReset: () -> String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalTessella.current
    var text by remember(packageName) { mutableStateOf(initialText) }
    var editorFocused by remember { mutableStateOf(false) }
    val saveFocus = remember { FocusRequester() }
    InitialFocus(saveFocus, packageName)
    val shape = RoundedCornerShape(tokens.radii.medium)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight && maxWidth >= 600.dp
        val pad = if (landscape) tokens.spacing.xl else tokens.spacing.l
        Column(Modifier.fillMaxSize().padding(horizontal = pad, vertical = tokens.spacing.s)) {
            TopBar(stringResource(R.string.silence), onBack, subtitle = title) {
                GlyphButton(stringResource(R.string.ui_reset), Glyph.Refresh, { text = onReset() })
                GlyphButton(stringResource(R.string.ui_save), Glyph.Check, { onSave(text) }, primary = true, focusRequester = saveFocus)
            }
            SectionPanel(packageName, Modifier.weight(1f), glyph = Glyph.Sliders) {
                Text(stringResource(R.string.silence_hint), style = tokens.type.bodySmall, color = tokens.textSecondary)
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it },
                        textStyle = tokens.type.mono.copy(color = tokens.textPrimary),
                        cursorBrush = SolidColor(tokens.accent),
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(shape)
                            .background(tokens.textPrimary.copy(alpha = 0.06f))
                            .border(1.dp, if (editorFocused) tokens.accent else tokens.panelBorder, shape)
                            .onFocusChanged { editorFocused = it.isFocused }
                            .padding(tokens.spacing.m),
                    )
                }
            }
        }
    }
}

/** Nome de uma proporção de tela. */
@Composable
fun aspectLabel(aspect: GuestScreen.Aspect): String = stringResource(
    when (aspect) {
        GuestScreen.Aspect.ERA -> R.string.aspect_era
        GuestScreen.Aspect.PANEL -> R.string.aspect_panel
        GuestScreen.Aspect.WIDE_21_9 -> R.string.aspect_21_9
        GuestScreen.Aspect.SUPER_32_9 -> R.string.aspect_32_9
    },
)

/** "Do jogo" para zero, senão o número no formato dado (4x, 16x). */
@Composable
private fun samplesLabel(value: Int, format: Int): String =
    if (value <= 0) stringResource(R.string.graphics_game_default) else stringResource(format, value)

/** Nome do modo de encaminhamento do controle físico. */
@Composable
private fun controllerModeLabel(mode: String): String = stringResource(
    when (GuestController.normalizeMode(mode)) {
        GuestController.MODE_XBOX -> R.string.controller_mode_xbox
        GuestController.MODE_OFF -> R.string.controller_mode_off
        else -> R.string.controller_mode_native
    },
)

/** Nome de um perfil de aparelho. */
@Composable
private fun deviceLabel(profile: GuestDevice.Profile): String =
    if (profile == GuestDevice.Profile.REAL) {
        stringResource(R.string.device_real)
    } else {
        stringResource(R.string.device_named, profile.model)
    }
