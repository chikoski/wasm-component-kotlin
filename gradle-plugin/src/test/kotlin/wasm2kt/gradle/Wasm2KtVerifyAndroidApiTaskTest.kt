package wasm2kt.gradle

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wasm2KtVerifyAndroidApiTaskTest {
    @Test
    fun `isSatisfied enforces API 33 minimum including preview codenames`() {
        assertFalse(RelaxedSimdAndroidApiRules.isSatisfied(26, null))
        assertFalse(RelaxedSimdAndroidApiRules.isSatisfied(32, null))
        assertTrue(RelaxedSimdAndroidApiRules.isSatisfied(33, null))
        assertTrue(RelaxedSimdAndroidApiRules.isSatisfied(35, null))

        // AGP sets apiLevel to the preceding finalized API level when minSdkPreview is configured.
        assertFalse(RelaxedSimdAndroidApiRules.isSatisfied(31, "Sv2"))
        assertTrue(RelaxedSimdAndroidApiRules.isSatisfied(32, "Tiramisu"))
        assertTrue(RelaxedSimdAndroidApiRules.isSatisfied(35, "Baklava"))

        // Blank codenames are treated as finalized API levels.
        assertFalse(RelaxedSimdAndroidApiRules.isSatisfied(32, "   "))
    }

    @Test
    fun `parseUsesRelaxedSimd reads deterministic properties text and fails closed when malformed`() {
        assertFalse(RelaxedSimdAndroidApiRules.parseUsesRelaxedSimd("usesSimd128=false\nusesRelaxedSimd=false\n"))
        assertFalse(RelaxedSimdAndroidApiRules.parseUsesRelaxedSimd("usesSimd128=true\nusesRelaxedSimd=false\n"))
        assertTrue(RelaxedSimdAndroidApiRules.parseUsesRelaxedSimd("usesSimd128=true\nusesRelaxedSimd=true\n"))
        // Last key wins, matching CoreWasmFeatures.parsePropertiesText.
        assertTrue(RelaxedSimdAndroidApiRules.parseUsesRelaxedSimd("usesRelaxedSimd=false\nusesRelaxedSimd=true\n"))
        assertFailsWith<IllegalStateException> {
            RelaxedSimdAndroidApiRules.parseUsesRelaxedSimd("# comment\n")
        }
        assertFailsWith<IllegalStateException> {
            RelaxedSimdAndroidApiRules.parseUsesRelaxedSimd("usesSimd128=false\nusesRelaxedSimd=maybe\n")
        }
    }

    @Test
    fun `formatMinSdk distinguishes finalized and preview SDK values`() {
        assertEquals("26", RelaxedSimdAndroidApiRules.formatMinSdk(26, null))
        assertEquals(
            "32 (preview 'Tiramisu', effective API 33)",
            RelaxedSimdAndroidApiRules.formatMinSdk(32, "Tiramisu"),
        )
    }
}
