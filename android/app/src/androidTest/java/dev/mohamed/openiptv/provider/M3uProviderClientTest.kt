package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M3uProviderClientTest {
    @Test
    fun streamingSyncPropagatesProgramStageFailures() = runBlocking {
        withLocalProviderFiles(validXmlTv()) { playlist, guide ->
            val client = client(playlist, guide)

            val result = runCatching {
                client.syncCatalog(
                    replaceCatalog = { writer -> writer({ _ -> }, { _ -> }) },
                    replacePrograms = { writer ->
                        writer { throw ProgramStageFailure() }
                    },
                    progress = { _, _, _ -> },
                )
            }

            assertTrue(result.exceptionOrNull() is ProgramStageFailure)
        }
    }

    @Test
    fun streamingSyncTreatsOnlyGuideLoadingFailuresAsOptional() = runBlocking {
        val phases = mutableListOf<String>()
        withLocalProviderFiles("<tv><programme>") { playlist, malformedGuide ->
            val client = client(playlist, malformedGuide)

            client.syncCatalog(
                replaceCatalog = { writer -> writer({ _ -> }, { _ -> }) },
                replacePrograms = { writer -> writer { _ -> } },
                progress = { phase, _, _ -> phases += phase },
            )
        }

        assertTrue(phases.any { it.startsWith("Guide skipped:") })
        assertTrue(phases.contains("Completed"))
    }

    private fun client(playlist: File, guide: File): M3uProviderClient {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return M3uProviderClient(
            context = context,
            profile = ProviderProfile(
                id = 42L,
                name = "Local M3U",
                type = ProviderType.M3U,
                playlistUrl = playlist.toURI().toString(),
                epgUrl = guide.toURI().toString(),
            ),
            secrets = ProviderSecrets(),
            http = HttpClient(context),
            epgOffsetMinutes = 0,
        )
    }

    private suspend fun withLocalProviderFiles(
        guideContents: String,
        block: suspend (playlist: File, guide: File) -> Unit,
    ) {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val playlist = File.createTempFile("streaming-sync-", ".m3u", cacheDir)
        val guide = File.createTempFile("streaming-guide-", ".xml", cacheDir)
        try {
            playlist.writeText(
                """
                    #EXTM3U
                    #EXTINF:-1 group-title="News",Local News
                    https://media.example/news.m3u8
                """.trimIndent(),
            )
            guide.writeText(guideContents)
            block(playlist, guide)
        } finally {
            playlist.delete()
            guide.delete()
        }
    }

    private fun validXmlTv(): String = """
        <tv>
          <programme channel="news" start="20260802010000 +0000" stop="20260802020000 +0000">
            <title>Local News</title>
          </programme>
        </tv>
    """.trimIndent()
}

private class ProgramStageFailure : RuntimeException("program stage failed")
