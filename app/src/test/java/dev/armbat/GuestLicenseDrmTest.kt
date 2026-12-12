package dev.armbat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The offline answers of the Gameloft DRM policy and of the install-screen
 * bypass (see GuestLicense and GuestDex.drmCompat).
 */
class GuestLicenseDrmTest {

    @Test
    fun drmStubsAnswerWithoutNativeState() {
        // The policy's constructor round-trips through these; a constant
        // preference file and keys keep it off the zeroed native state.
        assertEquals("gdrm", GuestLicense.drmConstString(null, 0))
        assertEquals("gdrm", GuestLicense.drmConstString(null, 8))
        assertEquals("gdrm", GuestLicense.drmPrefFile(null))
        // The allow question answers licensed -- `1` is the policy's own code.
        assertEquals(1, GuestLicense.drmNativeAllow(null, 0L))
        // The stores and the server entry drop what they are given; the calls
        // themselves are the assertion -- a wrong signature would not get here.
        GuestLicense.drmSetConst(null, 1, 2)
        GuestLicense.drmSetLongConst(null, 1, 2L)
        GuestLicense.drmSetTime(null, 3L)
        GuestLicense.drmProcessServer(null, 1, 2)
        GuestLicense.drmInitNativeAP(1, 2, 3)
    }

    @Test
    fun billingStubsAnswerOffline() {
        // The IAB shim's natives are answered from Java while the switch is
        // on: the init and the data round-trip drop what they are given, and
        // the active question answers "no billing" so the game skips it.
        GuestLicense.drmBillingInit(null)
        assertNull(GuestLicense.drmBillingSendData(null))
        assertEquals(0, GuestLicense.drmBillingActive(null))
    }

    @Test
    fun skipInstallerStartsTheInstallerItFinds() {
        val installer = FakeInstaller()

        GuestLicense.skipInstaller(FakeScreen(installer))

        assertTrue(installer.licenseRan)
        assertTrue(installer.started)
    }

    /** Stands in for the installer: the screen reaches it through a field. */
    private class FakeInstaller {
        var licenseRan = false
        var started = false

        @Suppress("unused")
        fun b() {
            licenseRan = true
        }

        @Suppress("unused")
        fun startGame() {
            started = true
        }
    }

    @Test
    fun drmNativeStartWithoutCallbackIsSafe() {
        // No license callback fired yet: the gate must warn and return,
        // never throw into the guest thread that called it.
        GuestLicense.drmNativeStart()
        assertTrue(true)
    }

    /** Stands in for the obfuscated screen class: the installer is a field. */
    private class FakeScreen(@Suppress("unused") val installer: FakeInstaller)

    @Test
    fun codedOnlyLicensingCallbackFiresAllowNotError() {
        // GT Racing 2's shape: the obfuscated interface keeps no no-arg
        // method, so the old shapes find nothing. The coded fallback must
        // fire the allow slot (`a`, the licensed policy) and never the
        // error slot (`b`).
        val callback = CodedOnlyCallback()

        GuestLicense.checkAccess(null, callback)

        assertTrue(callback.allowCode == 256)
        assertTrue(callback.errorCode == null)
    }

    @Test
    fun codedOnlyFallbackStaysInsideTheLicensingPackage() {
        // A target with the same coded shape but outside the licensing
        // package is not an LVL callback: the fallback must leave it alone
        // rather than fire a blind int method.
        val callback = PlainCodedCallback()

        GuestLicense.checkAccess(null, callback)

        assertTrue(callback.allowCode == null)
    }

    /** Stands in for the coded-only obfuscated callback (allow + error). */
    private class CodedOnlyCallback :
        com.google.android.vending.licensing.ObfuscatedLicenseCallback {
        var allowCode: Int? = null
        var errorCode: Int? = null

        override fun a(policy: Int) {
            allowCode = policy
        }

        override fun b(error: Int) {
            errorCode = error
        }
    }

    /** Same coded shape, but not an LVL callback: the fallback skips it. */
    private class PlainCodedCallback {
        var allowCode: Int? = null

        @Suppress("unused")
        fun a(policy: Int) {
            allowCode = policy
        }
    }

    @Test
    fun updateCheckBypassFiresTheLaunchTransitionOnce() {
        // Avatar HD's k() stalls on the dead confirmation server and the
        // dispatcher re-invokes it for the question screens; the bypass
        // restores the launch path's guards and sets the launch screen code
        // directly (e(21) would redirect to 23), once, and the one-shot
        // guard keeps a second pass from touching it again.
        val installer = FakeUpdateCheckInstaller()
        val flag = GuestLicense::class.java.getDeclaredField("updateCheckSkipped")
        flag.isAccessible = true
        flag.setBoolean(GuestLicense, false)
        installer.U = 3
        installer.o = false
        installer.u = true
        installer.l = 23

        GuestLicense.skipUpdateCheck(installer)
        GuestLicense.skipUpdateCheck(installer)

        assertEquals(emptyList<Int>(), installer.codes)
        assertEquals(21, installer.l)
        assertEquals(0, installer.U)
        assertEquals(true, installer.o)
        assertEquals(false, installer.u)
    }

    @Test
    fun installerDialogSuppressionNeverFiresATransition() {
        // The spawner only drops the window: the update-check helper owns
        // the transition, and a second trigger would re-enter the
        // dispatcher. The suppression must not throw without a looper and
        // must not fire any transition.
        val installer = FakeUpdateCheckInstaller()

        GuestLicense.skipInstallerDialog(installer, 0x7f03001c)
        GuestLicense.skipInstallerDialog(installer, 0x7f03002b)

        assertEquals(emptyList<Int>(), installer.codes)
    }

    @Test
    fun launchScreenIsForcedEvenWhenTheGuardFieldsAreMissing() {
        // A fake without the U/o/u fields: the guard restoration fails, but
        // the launch screen must still be written -- run()'s pre-check
        // reads it before anything else.
        val installer = GuardlessInstaller()
        val flag = GuestLicense::class.java.getDeclaredField("updateCheckSkipped")
        flag.isAccessible = true
        flag.setBoolean(GuestLicense, false)

        GuestLicense.skipUpdateCheck(installer)

        assertEquals(21, installer.l)
    }

    @Test
    fun videoFocusChangesAreCountedAndNeverMoveTheTask() {
        // The rewrite replaced the intro video's onWindowFocusChanged with
        // the absorber: both edges must be swallowed -- the original called
        // moveTaskToBack on focus loss and hid the whole guest task.
        val counter = GuestLicense::class.java.getDeclaredField("videoFocusChanges")
        counter.isAccessible = true
        val base = counter.getInt(GuestLicense)

        GuestLicense.videoFocusChanged(FakeUpdateCheckInstaller(), false)
        GuestLicense.videoFocusChanged(FakeUpdateCheckInstaller(), true)

        assertEquals(base + 2, counter.getInt(GuestLicense))
    }

    /** Stands in for a machine the helper cannot fully read: e(I) is a no-op. */
    private class GuardlessInstaller {
        @JvmField
        var l = 0
    }

    /** Stands in for the obfuscated state machine: e(I) records the code. */
    private class FakeUpdateCheckInstaller {
        val codes = mutableListOf<Int>()

        // No @Suppress on the fields: property annotations generate
        // getU$annotations accessors, and U/u share the JVM getter name.
        @JvmField
        var l = 0

        @JvmField
        var U = 0

        @JvmField
        var o = true

        @JvmField
        var u = true

        @Suppress("unused")
        fun e(code: Int) {
            codes.add(code)
        }
    }
}
