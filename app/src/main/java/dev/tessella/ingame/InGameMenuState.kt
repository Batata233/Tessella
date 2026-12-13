package dev.tessella.ingame

import android.content.Context
import android.content.SharedPreferences
import dev.armbat.GuestController
import dev.armbat.GuestScreen
import dev.tessella.engine.EngineSettings
import dev.tessella.engine.ExecutionMode
import dev.tessella.monitor.HardwareMonitorConfig
import dev.tessella.monitor.HardwareMonitorSettings
import dev.tessella.monitor.MonitorOrientation

data class RestartOverridesDraft(
    val resolution: GuestScreen.Resolution,
    val aspect: GuestScreen.Aspect,
    val msaa: Int,
    val anisotropy: Int,
    val engineMode: ExecutionMode,
    val controllerMode: String,
)

data class InGameMenuSnapshot(
    val menuOpen: Boolean = false,
    val targetFps: Int = 0,
    val fpsUnlocked: Boolean = false,
    val hwMonitor: HardwareMonitorConfig = HardwareMonitorConfig(),
    val committed: RestartOverridesDraft,
    val draft: RestartOverridesDraft = committed,
) {
    val hasPendingRestartChanges: Boolean
        get() = draft != committed
}

/** Pure state machine + cross-process persistence helpers for the in-game quick menu. */
object InGameMenuStore {

    fun loadSnapshot(context: Context, packageName: String): InGameMenuSnapshot {
        val committed = RestartOverridesDraft(
            resolution = GuestScreen.resolution(context, packageName),
            aspect = GuestScreen.aspect(context, packageName),
            msaa = GuestScreen.msaa(context, packageName),
            anisotropy = GuestScreen.anisotropy(context, packageName),
            engineMode = EngineSettings.modeFor(context, packageName),
            controllerMode = GuestController.normalizeMode(GuestController.modeOf(context, packageName)),
        )
        return InGameMenuSnapshot(
            menuOpen = false,
            targetFps = GuestScreen.targetFps(context, packageName),
            fpsUnlocked = GuestScreen.fpsUnlocked(context, packageName),
            hwMonitor = HardwareMonitorSettings.effective(context, packageName),
            committed = committed,
            draft = committed,
        )
    }

    internal fun loadSnapshot(
        displayPrefs: SharedPreferences,
        controllerPrefs: SharedPreferences,
        enginePrefs: SharedPreferences,
        monitorPrefs: SharedPreferences,
        packageName: String,
    ): InGameMenuSnapshot {
        val committed = RestartOverridesDraft(
            resolution = GuestScreen.resolution(displayPrefs, packageName),
            aspect = GuestScreen.aspect(displayPrefs, packageName),
            msaa = GuestScreen.msaa(displayPrefs, packageName),
            anisotropy = GuestScreen.anisotropy(displayPrefs, packageName),
            engineMode = EngineSettings.modeFor(enginePrefs, packageName),
            controllerMode = GuestController.normalizeMode(GuestController.modeOf(controllerPrefs, packageName)),
        )
        return InGameMenuSnapshot(
            menuOpen = false,
            targetFps = GuestScreen.targetFps(displayPrefs, packageName),
            fpsUnlocked = GuestScreen.fpsUnlocked(displayPrefs, packageName),
            hwMonitor = HardwareMonitorSettings.effective(monitorPrefs, packageName),
            committed = committed,
            draft = committed,
        )
    }

    fun applyLiveTargetFps(
        snapshot: InGameMenuSnapshot,
        context: Context,
        packageName: String,
        fps: Int,
    ): InGameMenuSnapshot {
        val clean = if (fps > 0) fps else 0
        GuestScreen.setTargetFps(context, packageName, clean)
        return snapshot.copy(targetFps = clean)
    }

    internal fun applyLiveTargetFps(
        snapshot: InGameMenuSnapshot,
        displayPrefs: SharedPreferences,
        packageName: String,
        fps: Int,
    ): InGameMenuSnapshot {
        val clean = if (fps > 0) fps else 0
        GuestScreen.setTargetFps(displayPrefs, packageName, clean)
        return snapshot.copy(targetFps = clean)
    }

    fun applyLiveFpsUnlocked(
        snapshot: InGameMenuSnapshot,
        context: Context,
        packageName: String,
        unlocked: Boolean,
    ): InGameMenuSnapshot {
        GuestScreen.setFpsUnlocked(context, packageName, unlocked)
        return snapshot.copy(fpsUnlocked = unlocked)
    }

    internal fun applyLiveFpsUnlocked(
        snapshot: InGameMenuSnapshot,
        displayPrefs: SharedPreferences,
        packageName: String,
        unlocked: Boolean,
    ): InGameMenuSnapshot {
        GuestScreen.setFpsUnlocked(displayPrefs, packageName, unlocked)
        return snapshot.copy(fpsUnlocked = unlocked)
    }

    fun applyLiveMonitorEnabled(
        snapshot: InGameMenuSnapshot,
        context: Context,
        packageName: String,
        enabled: Boolean,
    ): InGameMenuSnapshot {
        HardwareMonitorSettings.setOverrideEnabled(context, packageName, enabled)
        return snapshot.copy(hwMonitor = HardwareMonitorSettings.effective(context, packageName))
    }

    fun applyLiveMonitorOrientation(
        snapshot: InGameMenuSnapshot,
        context: Context,
        packageName: String,
        orientation: MonitorOrientation,
    ): InGameMenuSnapshot {
        HardwareMonitorSettings.setOverrideOrientation(context, packageName, orientation)
        return snapshot.copy(hwMonitor = HardwareMonitorSettings.effective(context, packageName))
    }

    fun resetMonitorPosition(
        snapshot: InGameMenuSnapshot,
        context: Context,
        packageName: String,
    ): InGameMenuSnapshot {
        val updated = HardwareMonitorSettings.resetPosition(context, packageName)
        return snapshot.copy(hwMonitor = updated)
    }

    fun updateDraft(
        snapshot: InGameMenuSnapshot,
        transform: (RestartOverridesDraft) -> RestartOverridesDraft,
    ): InGameMenuSnapshot = snapshot.copy(draft = transform(snapshot.draft))

    fun commitRestartDraft(
        snapshot: InGameMenuSnapshot,
        context: Context,
        packageName: String,
    ): InGameMenuSnapshot {
        val draft = snapshot.draft
        val committed = snapshot.committed
        if (draft.resolution != committed.resolution) {
            GuestScreen.setResolution(context, packageName, draft.resolution)
        }
        if (draft.aspect != committed.aspect) {
            GuestScreen.setAspect(context, packageName, draft.aspect)
        }
        if (draft.msaa != committed.msaa) {
            GuestScreen.setMsaa(context, packageName, draft.msaa)
        }
        if (draft.anisotropy != committed.anisotropy) {
            GuestScreen.setAnisotropy(context, packageName, draft.anisotropy)
        }
        if (draft.engineMode != committed.engineMode) {
            EngineSettings.setGameOverride(context, packageName, draft.engineMode)
        }
        if (draft.controllerMode != committed.controllerMode) {
            GuestController.setMode(context, packageName, GuestController.normalizeMode(draft.controllerMode))
        }
        return snapshot.copy(committed = draft, draft = draft)
    }

    internal fun commitRestartDraft(
        snapshot: InGameMenuSnapshot,
        displayPrefs: SharedPreferences,
        controllerPrefs: SharedPreferences,
        enginePrefs: SharedPreferences,
        packageName: String,
    ): InGameMenuSnapshot {
        val draft = snapshot.draft
        val committed = snapshot.committed
        if (draft.resolution != committed.resolution) {
            GuestScreen.setResolution(displayPrefs, packageName, draft.resolution)
        }
        if (draft.aspect != committed.aspect) {
            GuestScreen.setAspect(displayPrefs, packageName, draft.aspect)
        }
        if (draft.msaa != committed.msaa) {
            GuestScreen.setMsaa(displayPrefs, packageName, draft.msaa)
        }
        if (draft.anisotropy != committed.anisotropy) {
            GuestScreen.setAnisotropy(displayPrefs, packageName, draft.anisotropy)
        }
        if (draft.engineMode != committed.engineMode) {
            EngineSettings.setGameOverride(enginePrefs, packageName, draft.engineMode)
        }
        if (draft.controllerMode != committed.controllerMode) {
            GuestController.setMode(controllerPrefs, packageName, GuestController.normalizeMode(draft.controllerMode))
        }
        return snapshot.copy(committed = draft, draft = draft)
    }
}
