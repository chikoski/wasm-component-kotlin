package wasm2kt

import org.junit.jupiter.api.Test
import wasm2kt.cli.Wasm2KtCommand
import kotlin.test.assertEquals

/** CLI argument dispatch checks preserved after removing the `bridge` subcommand (ADR-0027). */
class CliCommandTest {
    @Test
    fun `arguments without a subcommand are a generate command`() {
        assertEquals(listOf("generate", "x.wit", "-o", "out"), Wasm2KtCommand.withDefaultSubcommand(listOf("x.wit", "-o", "out")))
        assertEquals(listOf("generate", "--from-json", "-o", "out"), Wasm2KtCommand.withDefaultSubcommand(listOf("--from-json", "-o", "out")))
        assertEquals(listOf("generate", "-o", "out"), Wasm2KtCommand.withDefaultSubcommand(listOf("generate", "-o", "out")))
        assertEquals(listOf("--help"), Wasm2KtCommand.withDefaultSubcommand(listOf("--help")))
    }
}
