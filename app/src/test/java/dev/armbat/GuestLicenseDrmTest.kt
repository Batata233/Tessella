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
}
