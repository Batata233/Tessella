package dev.tessella.ingame

import android.content.SharedPreferences
import dev.armbat.GuestController
import dev.armbat.GuestScreen
import dev.tessella.engine.EngineSettings
import dev.tessella.engine.ExecutionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for [InGameMenuStore] live updates, restart-required draft tracking,
 * and cross-process override persistence.
 */
class InGameMenuStateTest {

    @Test
    fun liveSettingsApplyImmediatelyWithoutCreatingPendingRestartChanges() {
        val displayPrefs = InMemorySharedPreferences()
        val controllerPrefs = InMemorySharedPreferences()
        val enginePrefs = InMemorySharedPreferences()
        val monitorPrefs = InMemorySharedPreferences()
        val pkg = "com.crescentmoongames.neonshadow"

        val initial = InGameMenuStore.loadSnapshot(displayPrefs, controllerPrefs, enginePrefs, monitorPrefs, pkg)
        assertEquals(0, initial.targetFps)
        assertFalse(initial.fpsUnlocked)
        assertFalse(initial.hasPendingRestartChanges)

        val afterFps = InGameMenuStore.applyLiveTargetFps(initial, displayPrefs, pkg, 30)
        assertEquals(30, afterFps.targetFps)
        assertEquals(30, GuestScreen.targetFps(displayPrefs, pkg))
        assertFalse(afterFps.hasPendingRestartChanges)

        val afterUnlock = InGameMenuStore.applyLiveFpsUnlocked(afterFps, displayPrefs, pkg, true)
        assertTrue(afterUnlock.fpsUnlocked)
        assertTrue(GuestScreen.fpsUnlocked(displayPrefs, pkg))
        assertFalse(afterUnlock.hasPendingRestartChanges)
    }

    @Test
    fun restartDraftTracksPendingChangesAndCommitsOnlyModifiedOverrides() {
        val displayPrefs = InMemorySharedPreferences()
        val controllerPrefs = InMemorySharedPreferences()
        val enginePrefs = InMemorySharedPreferences()
        val monitorPrefs = InMemorySharedPreferences()
        val pkg = "com.gameloft.android.ANMP.GloftM3HM"

        // Set global baseline
        GuestScreen.setResolution(displayPrefs, null, GuestScreen.Resolution.P720)
        GuestScreen.setMsaa(displayPrefs, null, 0)
        GuestController.setGlobalMode(controllerPrefs, GuestController.MODE_NATIVE)
        EngineSettings.setGlobalMode(enginePrefs, ExecutionMode.DYNAMIC_JIT)

        val loaded = InGameMenuStore.loadSnapshot(displayPrefs, controllerPrefs, enginePrefs, monitorPrefs, pkg)
        assertFalse(loaded.hasPendingRestartChanges)

        // Mutate draft resolution + engine + controller
        val dirty = InGameMenuStore.updateDraft(loaded) {
            it.copy(
                resolution = GuestScreen.Resolution.P1080,
                engineMode = ExecutionMode.HYBRID_AUTO,
                controllerMode = GuestController.MODE_XBOX,
            )
        }
        assertTrue(dirty.hasPendingRestartChanges)

        // Reverting draft clears dirty flag cleanly
        val reverted = InGameMenuStore.updateDraft(dirty) { loaded.committed }
        assertFalse(reverted.hasPendingRestartChanges)

        // Commit modified overrides (MSAA untouched -> stays null/inheriting global)
        val committed = InGameMenuStore.commitRestartDraft(dirty, displayPrefs, controllerPrefs, enginePrefs, pkg)
        assertFalse(committed.hasPendingRestartChanges)
        assertEquals(GuestScreen.Resolution.P1080, GuestScreen.resolutionOverride(displayPrefs, pkg))
        assertEquals(ExecutionMode.HYBRID_AUTO, EngineSettings.gameOverride(enginePrefs, pkg))
        assertEquals(GuestController.MODE_XBOX, GuestController.modeOverride(controllerPrefs, pkg))
        assertNull(GuestScreen.msaaOverride(displayPrefs, pkg))
        assertEquals(GuestScreen.Resolution.P720, GuestScreen.resolution(displayPrefs, null))
    }
}

private class InMemorySharedPreferences : SharedPreferences {
    private val map = linkedMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
    override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (map[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
    override fun contains(key: String?): Boolean = map.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private var wipe = false
        private val writes = linkedMapOf<String, Any?>()
        private val deletes = linkedSetOf<String>()

        override fun putString(key: String?, value: String?) = apply {
            if (key != null) if (value == null) deletes.add(key) else {
                deletes.remove(key)
                writes[key] = value
            }
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
            if (key != null) if (values == null) deletes.add(key) else {
                deletes.remove(key)
                writes[key] = values.toSet()
            }
        }

        override fun putInt(key: String?, value: Int) = apply {
            if (key != null) { deletes.remove(key); writes[key] = value }
        }

        override fun putLong(key: String?, value: Long) = apply {
            if (key != null) { deletes.remove(key); writes[key] = value }
        }

        override fun putFloat(key: String?, value: Float) = apply {
            if (key != null) { deletes.remove(key); writes[key] = value }
        }

        override fun putBoolean(key: String?, value: Boolean) = apply {
            if (key != null) { deletes.remove(key); writes[key] = value }
        }

        override fun remove(key: String?) = apply {
            if (key != null) { writes.remove(key); deletes.add(key) }
        }

        override fun clear() = apply {
            wipe = true; writes.clear(); deletes.clear()
        }

        override fun commit(): Boolean {
            if (wipe) map.clear()
            for (k in deletes) map.remove(k)
            for ((k, v) in writes) map[k] = v
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
