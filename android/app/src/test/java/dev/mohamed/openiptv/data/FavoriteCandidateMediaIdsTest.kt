package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.provider.AccountFavoriteSnapshot
import dev.mohamed.openiptv.provider.CatalogServerProviderClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FavoriteCandidateMediaIdsTest {
    private fun media(localId: String, serverId: String?) = MediaEntry(
        id = localId, providerId = 7L, remoteId = localId.substringAfterLast(':'), type = ContentType.MOVIE, name = localId,
        metadata = serverId?.let { mapOf(CatalogServerProviderClient.METADATA_SERVER_ID to it) }.orEmpty(),
    )

    @Test
    fun responseMediaCoveringEveryFavoriteNamesTheRowsToRead() {
        val snapshot = AccountFavoriteSnapshot(
            serverMediaIds = setOf("1:movie:10", "1:movie:11"),
            complete = true,
            media = listOf(media("7:movie:10", "1:movie:10"), media("7:movie:11", "1:movie:11")),
        )
        assertEquals(setOf("7:movie:10", "7:movie:11"), favoriteCandidateMediaIds(snapshot))
    }

    @Test
    fun aFavoriteWithoutItsMediaFallsBackToTheFullScan() {
        val snapshot = AccountFavoriteSnapshot(
            serverMediaIds = setOf("1:movie:10", "1:movie:12"),
            complete = true,
            media = listOf(media("7:movie:10", "1:movie:10"), media("7:movie:13", null)),
        )
        assertNull(favoriteCandidateMediaIds(snapshot))
    }

    @Test
    fun noFavoritesReadsOnlyTheCurrentOnes() {
        assertEquals(emptySet<String>(), favoriteCandidateMediaIds(AccountFavoriteSnapshot(emptySet(), complete = true)))
    }
}
