package wasm2kt.tooling

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies that third-party license notices for the self-hosted decomposer component are
 * packaged under `wasm2kt/tooling/` alongside the compiled classes and `.data` resources.
 */
class ThirdPartyLicensesPackagingTest {
    @Test
    fun `third party licenses resource is packaged and contains required notices`() {
        val resourcePath = "wasm2kt/tooling/THIRD_PARTY_LICENSES.txt"
        val stream = assertNotNull(
            javaClass.classLoader.getResourceAsStream(resourcePath),
            "Expected $resourcePath to be packaged on the classpath",
        )
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }

        assertTrue(text.isNotBlank(), "$resourcePath must not be empty")
        assertTrue(text.contains("wasmtime-environ"), "Expected wasmtime-environ in $resourcePath")
        assertTrue(text.contains("wit-component"), "Expected wit-component in $resourcePath")
        assertTrue(text.contains("wit-parser"), "Expected wit-parser in $resourcePath")
        assertTrue(text.contains("wit-bindgen"), "Expected wit-bindgen in $resourcePath")
        assertTrue(text.contains("wat "), "Expected wat in $resourcePath")
        assertTrue(text.contains("wast "), "Expected wast in $resourcePath")
        assertTrue(text.contains("unicode-ident"), "Expected unicode-ident in $resourcePath")
        assertTrue(text.contains("Rust Standard Library"), "Expected Rust Standard Library section in $resourcePath")
        assertTrue(text.contains("compiler-builtins"), "Expected compiler-builtins section in $resourcePath")
        assertFalse(text.contains("wasi-libc"), "$resourcePath must not list removed wasi-libc")
        assertFalse(text.contains("wasm32-wasip1"), "$resourcePath must not reference removed wasm32-wasip1 target")
        assertFalse(text.contains("/Users/"), "$resourcePath must not contain machine-local absolute paths")
    }
}
