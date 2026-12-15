package dev.mohamed.openiptv.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ContentRatingProjectionTest {
    @Test fun offlineClearWithoutAttributionClearsTheEarlierCanonicalSuppression() {
        val ratings = resolveContentRatingOverrides(listOf(
            signal("work-one", "movie-one", RecommendationFeedbackType.NOT_MY_THING, 1),
            signal("", "movie-one", RecommendationFeedbackType.CLEAR_RATING, 2),
        ))
        assertEquals(RecommendationFeedbackType.CLEAR_RATING, ratings["work:work-one"])
        assertEquals(RecommendationFeedbackType.CLEAR_RATING, ratings["media:movie-one"])
    }

    @Test fun laterLegacyFeedbackAndCanonicalAliasesShareOneLatestChoice() {
        val ratings = resolveContentRatingOverrides(listOf(
            signal("work-one", "movie-one", RecommendationFeedbackType.LOVED_IT, 1),
            signal("work-one", "movie-hd", RecommendationFeedbackType.NOT_INTERESTED, 2),
            signal("", "movie-one", RecommendationFeedbackType.LIKED_IT, 3),
        ))
        assertEquals(setOf(RecommendationFeedbackType.LIKED_IT), ratings.values.toSet())
        assertEquals(RecommendationFeedbackType.LIKED_IT, ratings["media:movie-hd"])
    }

    private fun signal(work: String, media: String, type: RecommendationFeedbackType, time: Long) =
        ContentRatingSignal(work, media, type, time, "event-$time")
}
