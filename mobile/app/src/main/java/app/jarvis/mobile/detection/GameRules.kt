package app.jarvis.mobile.detection

import app.jarvis.mobile.settings.AppMode
import app.jarvis.mobile.settings.AppRule

/** Which apps Jarvis gets ready for. */
object GameRules {

    /**
     * Apps that come to the front briefly on top of a game: Android's own dialogs (including the
     * screen-capture dialog), the share sheet, Samsung's Game Booster panel, and Jarvis itself. They
     * neither arm Jarvis nor count as leaving the game.
     */
    private val TRANSIENT_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.intentresolver",
        "com.samsung.android.game.gametools",
    )

    fun isTransient(packageName: String, ownPackage: String): Boolean =
        packageName == ownPackage || packageName in TRANSIENT_PACKAGES

    /** True if Jarvis should get ready while [rule]'s app is in front. */
    fun shouldArm(rule: AppRule, isGame: Boolean): Boolean = when (rule.mode) {
        AppMode.ALWAYS -> true
        AppMode.NEVER -> false
        AppMode.AUTO -> isGame
    }
}
