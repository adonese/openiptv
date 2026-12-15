package dev.mohamed.openiptv.core

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlTvParserTest {
    @Test
    fun callbackParseEmitsProgramsIncrementally() {
        val emittedTitles = mutableListOf<String>()

        val count = XmlTvParser(providerId = 7L, offsetMinutes = 60).parse(
            input = xmlTv(
                programme("one", "20260802010000 +0000", "20260802020000 +0000", "First"),
                programme("two", "20260802020000 +0000", "20260802030000 +0000", "Second"),
            ),
            onProgram = { emittedTitles += it.title },
        )

        assertEquals(2, count)
        assertEquals(listOf("First", "Second"), emittedTitles)
    }

    @Test
    fun callbackParseChecksCancellationBetweenProgrammes() {
        val emittedTitles = mutableListOf<String>()
        var checks = 0

        val result = runCatching {
            XmlTvParser(providerId = 7L).parse(
                input = xmlTv(
                    programme("one", "20260802010000 +0000", "20260802020000 +0000", "First"),
                    programme("two", "20260802020000 +0000", "20260802030000 +0000", "Second"),
                ),
                checkCancelled = {
                    checks++
                    if (checks == 2) throw CancellationException("cancel test")
                },
                onProgram = { emittedTitles += it.title },
            )
        }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("First"), emittedTitles)
    }

    private fun xmlTv(vararg programmes: String): ByteArrayInputStream = ByteArrayInputStream(
        "<tv>${programmes.joinToString("")}</tv>".toByteArray(StandardCharsets.UTF_8),
    )

    private fun programme(channel: String, start: String, end: String, title: String): String =
        "<programme channel=\"$channel\" start=\"$start\" stop=\"$end\"><title>$title</title></programme>"
}
