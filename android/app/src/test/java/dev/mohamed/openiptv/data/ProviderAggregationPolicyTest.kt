package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderAggregationPolicyTest {
    @Test
    fun allProvidersIncludesEveryEnabledProviderWhenACatalogServerExists() {
        val direct = provider(1L, ProviderType.XTREAM)
        val catalog = provider(2L, ProviderType.CATALOG_SERVER)
        val disabled = provider(3L, ProviderType.M3U, enabled = false)

        assertEquals(listOf(direct, catalog), listOf(direct, catalog, disabled).enabledLibraryProviders())
    }

    @Test
    fun providerOrderDoesNotLetTheFirstProviderConsumeTheWholePage() {
        val items = buildList {
            repeat(20) { add(media(providerId = 1L, remoteId = "primary-$it")) }
            add(media(providerId = 2L, remoteId = "local"))
            add(media(providerId = 3L, remoteId = "secondary"))
        }

        val page = balancedProviderOrderItems(items, providerOrder = listOf(1L, 2L, 3L), limit = 10)

        assertEquals(10, page.size)
        assertEquals(listOf(1L, 2L, 3L), page.map(MediaEntry::providerId).distinct())
        assertEquals("local", page.single { it.providerId == 2L }.remoteId)
        assertEquals("secondary", page.single { it.providerId == 3L }.remoteId)
    }

    @Test
    fun itemCountsRedistributeUnusedSharesInConfiguredProviderOrder() {
        val counts = balancedProviderItemCounts(
            itemCountsByProvider = mapOf(
                1L to 89,
                2L to 70,
                3L to 55,
                4L to 71,
                5L to 4,
            ),
            providerOrder = listOf(1L, 2L, 3L, 4L, 5L),
            limit = 64,
        )

        assertEquals(
            mapOf(1L to 21, 2L to 13, 3L to 13, 4L to 13, 5L to 4),
            counts,
        )
    }

    @Test
    fun candidateSlicesRemainSufficientWhenALaterProviderHasAShortPage() {
        val providerOrder = listOf(1L, 2L, 3L, 4L, 5L)
        val availableCounts = mapOf(1L to 89, 2L to 70, 3L to 55, 4L to 71, 5L to 4)
        val candidateCounts = mutableMapOf<Long, Int>()
        providerOrder.forEach { providerId ->
            candidateCounts[providerId] = providerOrderCandidateItemCount(
                retainedItemCountsByProvider = candidateCounts,
                incomingProviderId = providerId,
                incomingItemCount = availableCounts.getValue(providerId),
                providerOrder = providerOrder,
                limit = 64,
            )
        }

        assertEquals(
            balancedProviderItemCounts(availableCounts, providerOrder, limit = 64),
            balancedProviderItemCounts(candidateCounts, providerOrder, limit = 64),
        )
        assertEquals(mapOf(1L to 64, 2L to 32, 3L to 21, 4L to 16, 5L to 4), candidateCounts)
    }

    private fun provider(id: Long, type: ProviderType, enabled: Boolean = true) =
        ProviderProfile(
            id = id,
            name = "Provider $id",
            type = type,
            enabled = enabled,
        )

    private fun media(providerId: Long, remoteId: String) = MediaEntry(
        id = "$providerId:live:$remoteId",
        providerId = providerId,
        remoteId = remoteId,
        type = ContentType.LIVE,
        name = remoteId,
    )
}
