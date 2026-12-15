package dev.mohamed.openiptv.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogCategoryTest {
    @Test
    fun descriptionIsTheDisplayLabelWhileRawNameRemainsAvailable() {
        val category = Category(
            providerId = 7L,
            remoteId = "news",
            name = "AR| NEWS",
            type = ContentType.LIVE,
            prefix = "AR",
            description = "NEWS",
        )

        assertEquals("AR| NEWS", category.name)
        assertEquals("AR", category.prefix)
        assertEquals("NEWS", category.displayLabel)
        assertEquals("AR| NEWS", category.copy(description = "").displayLabel)
    }
}
