package app.jarvis.mobile.settings

import androidx.datastore.core.CorruptionException
import app.jarvis.mobile.buffer.FileNamer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
