package dev.armbat.installer

/**
 * Test stand-in whose runtime class name ends with `.installer.GameInstaller`,
 * matching [dev.armbat.GuestLicense.drmNativeStart]'s installer lookup.
 */
class GameInstaller {
    var packageNameValue = "com.example.game"
    var finished = false
    var startedIntent: Any? = null

    @Suppress("unused")
    fun getPackageName(): String = packageNameValue

    @Suppress("unused")
    fun startActivity(intent: Any?) {
        startedIntent = intent
    }

    @Suppress("unused")
    fun finish() {
        finished = true
    }

    companion object {
        @JvmField
        var sbStarted = false
    }
}
