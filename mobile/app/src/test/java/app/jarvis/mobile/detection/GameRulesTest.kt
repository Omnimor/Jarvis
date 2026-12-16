package app.jarvis.mobile.detection

import app.jarvis.mobile.settings.AppMode
import app.jarvis.mobile.settings.AppRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameRulesTest {

    @Test
    fun autoFollowsGameDetection() {
        assertTrue(GameRules.shouldArm(AppRule(AppMode.AUTO), isGame = true))
        assertFalse(GameRules.shouldArm(AppRule(AppMode.AUTO), isGame = false))
    }

    @Test
    fun alwaysAndNeverOverrideDetection() {
        assertTrue(GameRules.shouldArm(AppRule(AppMode.ALWAYS), isGame = false))
        assertFalse(GameRules.shouldArm(AppRule(AppMode.NEVER), isGame = true))
    }

    @Test
    fun systemDialogsAndJarvisItselfAreTransient() {
        val own = "app.jarvis.mobile"
        assertTrue(GameRules.isTransient(own, own))
        assertTrue(GameRules.isTransient("com.android.systemui", own))
        assertTrue(GameRules.isTransient("com.google.android.permissioncontroller", own))
        assertFalse(GameRules.isTransient("com.sec.android.app.launcher", own))
        assertFalse(GameRules.isTransient("com.example.game", own))
    }
}
