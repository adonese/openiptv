package dev.mohamed.openiptv.provider

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogResponse
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogImportContractTest {
    @Test
    fun aRepeatedCursorFailsBeforeTheClientReplaysThePageAgain() = runBlocking {
        var mediaRequests = 0
        val access = CatalogAccess {
            mediaRequests++
            check(mediaRequests <= 2) { "The same continuation was fetched again" }
            """{"items":[{"id":"1:movie:one","provider_id":1,"type":"MOVIE","name":"One"}],
                "next_cursor":"same-page","catalog_generation":17}"""
        }

        val failure = runCatching { client(access).remoteSearch("one", limit = 30) }.exceptionOrNull()

        assertTrue(failure is ProviderException)
        assertEquals("Server catalog repeated a pagination cursor", failure?.message)
        assertEquals(2, mediaRequests)
    }

    @Test
    fun uniqueEmptyContinuationsCannotKeepASearchRunningForever() = runBlocking {
        var mediaRequests = 0
        val access = CatalogAccess {
            mediaRequests++
            check(mediaRequests <= 8) { "Empty continuations were not bounded" }
            """{"items":[],"next_cursor":"page-$mediaRequests","catalog_generation":17}"""
        }

        val failure = runCatching { client(access).remoteSearch("one") }.exceptionOrNull()

        assertTrue(failure is ProviderException)
        assertEquals("Server catalog pagination returned no usable entries", failure?.message)
        assertEquals(8, mediaRequests)
    }

    @Test
    fun changedGenerationAcrossTypesCannotPublishACombinedCatalog() = runBlocking {
        var mediaRequests = 0
        val access = CatalogAccess {
            mediaRequests++
            if (mediaRequests == 1) livePage() else """{"items":[],"catalog_generation":18}"""
        }

        val failure = runCatching { client(access).fetchCatalog() }.exceptionOrNull()

        assertTrue(failure is ProviderException)
        assertEquals("Server catalog changed while paging", failure?.message)
        assertEquals(2, mediaRequests)
    }

    @Test
    fun emptyReplacementFailsInsideTheWriterBeforeCatalogOrGuideCommit() = runBlocking {
        var catalogCommitted = false
        var guideReplaced = false
        val access = CatalogAccess { """{"items":[],"catalog_generation":17}""" }

        val failure = runCatching {
            client(access).syncCatalog(
                replaceCatalog = { writer ->
                    writer({}, {})
                    catalogCommitted = true
                },
                replacePrograms = { guideReplaced = true },
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertFalse("The replacement callback must fail before its caller commits", catalogCommitted)
        assertFalse("An invalid catalog must not clear the existing guide", guideReplaced)
        // Import errors are catchable. They must not poison the caller's coroutine or leave
        // a bridge job attached, so the same caller can suspend and perform another import.
        currentCoroutineContext().ensureActive()
        yield()
        var retryPages = 0
        client(CatalogAccess {
            if (retryPages++ == 0) livePage() else """{"items":[],"catalog_generation":17}"""
        }).syncCatalog(
            replaceCatalog = { writer ->
                writer({}, {})
                catalogCommitted = true
            },
            replacePrograms = { guideReplaced = true },
        )
        assertTrue(catalogCommitted)
        assertTrue(guideReplaced)
    }

    @Test
    fun cancellingAStalledImportUnwindsTheWriterWithoutPublishingOrWaitingForThePage() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requestCancelled = AtomicBoolean(false)
        val catalogCommitted = AtomicBoolean(false)
        val guideReplaced = AtomicBoolean(false)
        val access = CatalogAccess {
            entered.complete(Unit)
            try {
                release.await()
                livePage()
            } finally {
                requestCancelled.set(!release.isCompleted)
            }
        }
        val worker = launch(Dispatchers.IO) {
            client(access).syncCatalog(
                replaceCatalog = { writer ->
                    writer({}, {})
                    catalogCommitted.set(true)
                },
                replacePrograms = { guideReplaced.set(true) },
            )
        }
        try {
            withTimeout(2_000L) { entered.await() }
            worker.cancel()
            withTimeout(2_000L) { worker.join() }
            assertTrue("Caller cancellation must reach the in-flight page", requestCancelled.get())
            assertFalse(catalogCommitted.get())
            assertFalse(guideReplaced.get())
        } finally {
            release.complete(Unit)
            worker.cancelAndJoin()
        }
    }

    @Test
    fun asynchronousPageReadsReturnToTheSynchronousWriterThread() = runBlocking {
        var mediaRequests = 0
        var inserts = 0
        var committed = false
        val access = CatalogAccess {
            withContext(Dispatchers.Default) {
                mediaRequests++
                if (mediaRequests == 1) livePage() else """{"items":[],"catalog_generation":17}"""
            }
        }

        withContext(Dispatchers.IO) {
            client(access).syncCatalog(
                replaceCatalog = { writer ->
                    val transactionThread = Thread.currentThread().id
                    writer(
                        { assertEquals(transactionThread, Thread.currentThread().id); inserts++ },
                        { assertEquals(transactionThread, Thread.currentThread().id); inserts++ },
                    )
                    committed = true
                },
                replacePrograms = {},
            )
        }

        assertTrue(committed)
        assertEquals(2, inserts)
    }

    private fun client(access: CatalogAccess) = CatalogServerProviderClient(
        profile = ProviderProfile(
            id = 42L, ownerNamespace = ACCOUNT, name = "Catalog import", type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test",
        ),
        secrets = ProviderSecrets(),
        http = HttpClient(InstrumentationRegistry.getInstrumentation().targetContext),
        accountCatalogAccess = access,
    )

    private class CatalogAccess(private val page: suspend (URI) -> String) : AccountCatalogAccess {
        override fun activeNamespace(catalogBaseUrl: String) = ACCOUNT
        override fun isActive(namespace: String) = namespace == ACCOUNT
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>): AccountCatalogResponse {
            assertEquals(ACCOUNT, expectedNamespace)
            val uri = URI(url)
            val body = when (uri.path) {
                "/v1/status" -> """{"provider":{"id":1},"counts":{"LIVE":1}}"""
                "/v1/categories" -> """{"items":[{"id":"live","type":"LIVE","name":"Live"}],"catalog_generation":17}"""
                "/v1/media" -> page(uri)
                else -> error("Unexpected request: ${uri.path}")
            }
            return AccountCatalogResponse(ACCOUNT, body)
        }
        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?): AccountCatalogResponse =
            error("Catalog import must not write account state")
    }

    companion object {
        private const val ACCOUNT = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private fun livePage() = """{"items":[{"id":"1:live:one","provider_id":1,"type":"LIVE","name":"One"}],"catalog_generation":17}"""
    }
}
