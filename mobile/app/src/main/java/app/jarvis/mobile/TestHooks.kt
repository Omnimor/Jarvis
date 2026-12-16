package app.jarvis.mobile

/**
 * Switches that only the instrumented tests (which run inside the app's process) can flip. Nothing in
 * the app's UI, settings or intents reaches them.
 */
object TestHooks {
    /**
     * The Android emulator has only software video encoders. The end-to-end tests allow them so the
     * capture pipeline can be tested there; the app itself never encodes in software.
     */
    @Volatile
    var allowSoftwareEncoder: Boolean = false

    /** A shorter wait before a capture stops once its game has left the front (tests don't wait 15 s). */
    @Volatile
    var leaveGraceMs: Long? = null
}
