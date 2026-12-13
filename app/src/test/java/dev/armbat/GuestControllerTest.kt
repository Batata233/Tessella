package dev.armbat

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestControllerTest {

    @Test
    fun defaultModeIsNativeToAvoidInputDeviceClassloaderSplit() {
        assertEquals(GuestController.MODE_NATIVE, GuestController.DEFAULT_MODE)
        assertEquals(GuestController.MODE_NATIVE, GuestController.mode)
    }

    @Test
    fun normalizeModeAcceptsValidModesAndFallsBackToNative() {
        assertEquals(GuestController.MODE_OFF, GuestController.normalizeMode(GuestController.MODE_OFF))
        assertEquals(GuestController.MODE_NATIVE, GuestController.normalizeMode(GuestController.MODE_NATIVE))
        assertEquals(GuestController.MODE_XBOX, GuestController.normalizeMode(GuestController.MODE_XBOX))
        assertEquals(GuestController.DEFAULT_MODE, GuestController.normalizeMode(null))
        assertEquals(GuestController.DEFAULT_MODE, GuestController.normalizeMode(""))
        assertEquals(GuestController.DEFAULT_MODE, GuestController.normalizeMode("unknown"))
    }
}
