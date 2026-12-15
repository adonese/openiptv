package dev.mohamed.openiptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RepositoryInvalidationTest {
    @Test
    fun personalizationDoesNotAdvanceCatalogOrRecordingRevision() {
        val revisions = RepositoryInvalidationTracker()

        repeat(120) {
            revisions.mark(RepositoryInvalidation.PERSONALIZATION)
        }

        assertEquals(0L, revisions.catalog.value)
        assertEquals(0L, revisions.recordings.value)
        assertNotEquals(0L, revisions.personalization.value)
        assertEquals(revisions.personalization.value, revisions.aggregate.value)
    }

    @Test
    fun oneMutationCanInvalidateOnlyItsAffectedSurfaces() {
        val revisions = RepositoryInvalidationTracker()

        revisions.mark(
            RepositoryInvalidation.PROVIDERS,
            RepositoryInvalidation.CATALOG,
        )

        assertEquals(revisions.providers.value, revisions.catalog.value)
        assertEquals(revisions.catalog.value, revisions.aggregate.value)
        assertEquals(0L, revisions.personalization.value)
        assertEquals(0L, revisions.recordings.value)
    }
}
