package app.jarvis.mobile.settings

import androidx.datastore.core.CorruptionException
import app.jarvis.mobile.buffer.FileNamer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class SettingsSerializerTest {

    @Test
    fun settingsSurviveARoundTrip() = runTest {
        val settings = Settings(clipSeconds = 45, quality = QualityPreset.QUALITY, captureMode = CaptureMode.ENTIRE_SCREEN)
        val out = ByteArrayOutputStream()
        SettingsSerializer.writeTo(settings, out)
        assertEquals(settings, SettingsSerializer.readFrom(ByteArrayInputStream(out.toByteArray())))
    }

    @Test
    fun unknownFieldsAndValuesFallBackToDefaults() {
        val settings = SettingsSerializer.decode("""{"clipSeconds": 20, "fromTheFuture": true, "quality": "ULTRA"}""")
        assertEquals(20, settings.clipSeconds)
        assertEquals(QualityPreset.BALANCED, settings.quality)
    }

    @Test
    fun outOfRangeValuesAreClamped() {
        val settings = SettingsSerializer.decode("""{"clipSeconds": 9999, "postTriggerSeconds": -3, "cooldownSeconds": 500, "filenameTemplate": "{nope}"}""")
        assertEquals(600, settings.clipSeconds)
        assertEquals(0, settings.postTriggerSeconds)
        assertEquals(120, settings.cooldownSeconds)
        assertEquals(FileNamer.DEFAULT_TEMPLATE, settings.filenameTemplate)
    }

    @Test(expected = CorruptionException::class)
    fun brokenJsonIsReportedAsCorruption() {
        SettingsSerializer.decode("{not json")
    }

    @Test
    fun theBufferCoversTheClipAndThePostTriggerTime() {
        assertEquals(40, Settings(clipSeconds = 30, postTriggerSeconds = 10).bufferSeconds)
    }

    @Test
    fun aPhaseOneFileGetsTheNewDefaults() {
        val settings = SettingsSerializer.decode(
            """{"schemaVersion": 1, "clipSeconds": 45, "quality": "QUALITY", "captureMode": "ONE_APP"}""",
        )
        assertEquals(45, settings.clipSeconds)
        assertTrue(settings.autoArm)
        assertTrue(settings.startOnBoot)
        assertFalse(settings.askConsentOnGameOpen)
        assertEquals(BubbleSettings(), settings.bubble)
        assertEquals(emptyMap<String, AppRule>(), settings.appRules)
    }

    @Test
    fun perAppOverridesApplyToThatAppOnly() {
        val settings = Settings(
            clipSeconds = 30,
            quality = QualityPreset.BALANCED,
            appRules = mapOf("com.example.game" to AppRule(AppMode.ALWAYS, clipSeconds = 60, quality = QualityPreset.QUALITY)),
        )
        val game = settings.forApp("com.example.game")
        assertEquals(60, game.clipSeconds)
        assertEquals(QualityPreset.QUALITY, game.quality)
        assertEquals(30, settings.forApp("com.example.other").clipSeconds)
        assertEquals(settings, settings.forApp(null))
    }

    @Test
    fun rulesThatSayNothingAreDroppedAndOverridesAreClamped() {
        val settings = SettingsSerializer.decode(
            """{"appRules": {"a": {"mode": "AUTO"}, "b": {"mode": "NEVER"}, "c": {"clipSeconds": 9000}, "": {"mode": "ALWAYS"}}}""",
        )
        assertEquals(setOf("b", "c"), settings.appRules.keys)
        assertEquals(Settings.MAX_CLIP_SECONDS, settings.appRules.getValue("c").clipSeconds)
        assertEquals(AppMode.AUTO, settings.ruleFor("a").mode)
    }

    @Test
    fun rulesSurviveARoundTrip() = runTest {
        val settings = Settings(
            appRules = mapOf("com.example.game" to AppRule(AppMode.ALWAYS, clipSeconds = 90, voice = false)),
            bubble = BubbleSettings(sizeDp = 56, edge = BubbleEdge.LEFT, verticalFraction = 0.7f),
        )
        val out = ByteArrayOutputStream()
        SettingsSerializer.writeTo(settings, out)
        assertEquals(settings, SettingsSerializer.readFrom(ByteArrayInputStream(out.toByteArray())))
    }

    @Test
    fun bubbleValuesAreKeptInRange() {
        val bubble = SettingsSerializer.decode(
            """{"bubble": {"sizeDp": 500, "idleOpacity": 0.0, "fadeAfterSeconds": 0, "verticalFraction": 7}}""",
        ).bubble
        assertEquals(72, bubble.sizeDp)
        assertEquals(0.15f, bubble.idleOpacity, 0.0001f)
        assertEquals(1, bubble.fadeAfterSeconds)
        assertEquals(1f, bubble.verticalFraction, 0.0001f)
    }
}
