package app.jarvis.mobile.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class FileNamerTest {

    private val ctx = FileNamer.Context(
        game = "Genshin Impact",
        time = LocalDateTime.of(2026, 12, 15, 21, 4, 5),
        lengthSeconds = 30.4,
        trigger = "notification",
        counter = 7,
    )

    @Test
    fun theDefaultTemplateMatchesTheDesktopApp() {
        assertEquals("Genshin Impact_2026-12-15_21-04-05", FileNamer.render(FileNamer.DEFAULT_TEMPLATE, ctx))
    }

    @Test
    fun everyTokenRenders() {
        val all = FileNamer.TOKENS.sorted().joinToString("|") { "{$it}" }
        assertEquals(
            "7_2026-12-15_2026-12-15_21-04-05_Genshin Impact_30s_Default_21-04-05_notification",
            FileNamer.render(all, ctx),
        )
    }

    @Test
    fun doubledBracesAreLiteral() {
        assertEquals("{x}_7", FileNamer.render("{{x}}_{counter}", ctx))
    }

    @Test
    fun unknownTokensAndFormatSpecsAreRejected() {
        assertNotNull(FileNamer.validate("{gamez}"))
        assertNotNull(FileNamer.validate("{date:%Y}"))
        assertNotNull(FileNamer.validate("{game"))
        assertNotNull(FileNamer.validate("game}"))
        assertNotNull(FileNamer.validate("   "))
        assertNull(FileNamer.validate("{game} - {datetime} ({length})"))
    }

    @Test
    fun unsafeCharactersAreReplaced() {
        val odd = ctx.copy(game = "a/b\\c:d*e?f\"g<h>i|j\u0001")
        assertEquals("a_b_c_d_e_f_g_h_i_j_", FileNamer.render("{game}", odd))
    }

    @Test
    fun windowsReservedNamesAndTrailingDotsAreAvoided() {
        assertEquals("_CON", FileNamer.sanitize("CON"))
        assertEquals("_com1.clip", FileNamer.sanitize("com1.clip"))
        assertEquals("name", FileNamer.sanitize("name. . "))
        assertEquals("a b", FileNamer.sanitize("  a    b  "))
        // Like the desktop app, control characters (tabs, newlines) are replaced, not collapsed.
        assertEquals("a__b", FileNamer.sanitize("a\t\nb"))
    }

    @Test
    fun longNamesAreCutAndEmptyNamesGetADefault() {
        assertEquals(FileNamer.MAX_STEM_LENGTH, FileNamer.render("{game}", ctx.copy(game = "x".repeat(400))).length)
        assertEquals("clip", FileNamer.render("{game}", ctx.copy(game = "...")))
        assertTrue(FileNamer.render("{game}", ctx.copy(game = "  ")).isNotEmpty())
    }
}
