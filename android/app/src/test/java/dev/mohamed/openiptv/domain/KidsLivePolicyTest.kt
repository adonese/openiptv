package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KidsLivePolicyTest {
    private fun category(id: String, name: String, locked: Boolean = false, hidden: Boolean = false) =
        Category(providerId = 1, remoteId = id, name = name, type = ContentType.LIVE, locked = locked, hidden = hidden)

    private fun channel(name: String, category: String = "general", locked: Boolean = false) =
        MediaEntry("1:LIVE:$name", 1, name, ContentType.LIVE, categoryRemoteId = category, name = name, locked = locked)

    @Test
    fun familyCategoriesQualifyButAdultHorrorLockedAndHiddenOnesDoNot() {
        val keys = KidsLivePolicy.categoryKeys(
            listOf(
                category("k", "Kids"),
                category("c", "Cartoons HD"),
                category("ar", "قنوات أطفال"),
                category("news", "News"),
                category("sport", "Sports"),
                category("adult", "Adult family 18+"),
                category("horror", "Horror Movies"),
                category("locked", "Kids", locked = true),
                category("hidden", "Kids", hidden = true),
            ),
        )
        assertEquals(setOf(1L to "k", 1L to "c", 1L to "ar"), keys)
    }

    @Test
    fun channelsQualifyByCategoryOrUnambiguousNameOnly() {
        val keys = setOf(1L to "kids")
        assertTrue(KidsLivePolicy.eligible(channel("Channel One", "kids"), keys))
        assertTrue(KidsLivePolicy.eligible(channel("Cartoon Network"), keys))
        assertTrue(KidsLivePolicy.eligible(channel("Spacetoon"), keys))
        assertFalse(KidsLivePolicy.eligible(channel("Al Jazeera News"), keys))
        assertFalse(KidsLivePolicy.eligible(channel("beIN Sports 1"), keys))
        // A locked, adult or horror channel never becomes a Kids pick, even in a kids category.
        assertFalse(KidsLivePolicy.eligible(channel("Toons", "kids", locked = true), keys))
        assertFalse(KidsLivePolicy.eligible(channel("Horror Kids", "kids"), keys))
        assertFalse(KidsLivePolicy.eligible(channel("XXX Cartoons", "kids"), keys))
        // Blocked words match whole words, not fragments of an unrelated name.
        assertTrue(KidsLivePolicy.eligible(channel("Essex Kids"), keys))
    }
}
