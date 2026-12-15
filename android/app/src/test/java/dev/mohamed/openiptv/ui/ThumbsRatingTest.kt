package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.data.ContentRating
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThumbsRatingTest {
    @Test
    fun thumbsReadLowToHighAndOkOnTheRatingRemovesIt() {
        assertEquals(listOf(ContentRating.NOT_MY_THING, ContentRating.LIKED_IT, ContentRating.LOVED_IT), ThumbsOrder)
        assertEquals(listOf("Not for me", "I like this", "Love this"), ThumbsOrder.map(ContentRating::label))
        assertEquals(ContentRating.LOVED_IT, thumbsNextRating(null, ContentRating.LOVED_IT))
        assertEquals(ContentRating.LOVED_IT, thumbsNextRating(ContentRating.LIKED_IT, ContentRating.LOVED_IT))
        assertNull(thumbsNextRating(ContentRating.LIKED_IT, ContentRating.LIKED_IT))
    }

    @Test
    fun labelsNameTheFocusedChoiceAndWhatASaveDid() {
        assertEquals(ThumbsLabel("Love this"), thumbsFocusLabel(ContentRating.LOVED_IT, ContentRating.LIKED_IT))
        assertEquals(ThumbsLabel("I like this", "OK removes your rating"), thumbsFocusLabel(ContentRating.LIKED_IT, ContentRating.LIKED_IT))
        assertEquals(ThumbsLabel("Saved", "Love this", ThumbsLabelTone.Saved), thumbsSavedLabel(ContentRating.LOVED_IT))
        assertEquals(
            ThumbsLabel("Saved", "Hidden from your recommendations", ThumbsLabelTone.Saved),
            thumbsSavedLabel(ContentRating.NOT_MY_THING),
        )
        assertEquals(ThumbsLabel("Rating removed"), thumbsSavedLabel(null))
    }

    @Test
    fun feedbackFollowsTheScreensSaveState() {
        val feedback = ThumbsSaveFeedback()
        // Nothing pressed: state changes from elsewhere say nothing.
        feedback.observe(ContentRating.LIKED_IT, saving = false, failed = false)
        assertNull(feedback.result)

        // A save that lands within one frame still counts.
        feedback.request(ContentRating.LOVED_IT)
        feedback.observe(ContentRating.LOVED_IT, saving = false, failed = false)
        assertEquals("Saved", feedback.result?.primary)
        assertEquals(ContentRating.LOVED_IT, feedback.savedChoice)
        assertEquals(1, feedback.savedSignal)

        // Saving, then back to the old rating: the save failed.
        feedback.request(ContentRating.NOT_MY_THING)
        assertNull(feedback.result)
        feedback.observe(ContentRating.LOVED_IT, saving = true, failed = false)
        assertNull(feedback.result)
        feedback.observe(ContentRating.LOVED_IT, saving = false, failed = false)
        assertEquals(ThumbsFailedLabel, feedback.result)

        // The player reports failure directly.
        feedback.request(null)
        feedback.observe(ContentRating.LOVED_IT, saving = false, failed = true)
        assertEquals(ThumbsFailedLabel, feedback.result)

        // Removing a rating is a success with its own words, and pops no thumb.
        feedback.request(null)
        feedback.observe(null, saving = false, failed = false)
        assertEquals(ThumbsLabel("Rating removed"), feedback.result)
        assertEquals(1, feedback.savedSignal)
    }
}
