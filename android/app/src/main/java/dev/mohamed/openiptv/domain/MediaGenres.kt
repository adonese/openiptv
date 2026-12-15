package dev.mohamed.openiptv.domain

/** A movie or series genre the catalog browses by, and how many titles it holds there. */
data class MediaGenre(val id: String, val name: String, val count: Int)

/** Movie and series genre ids the app treats specially; the catalog names every genre itself. */
object MediaGenres {
    const val ACTION = "action"
    const val ADVENTURE = "adventure"
    const val ANIMATION = "animation"
    const val ANIME = "anime"
    const val COMEDY = "comedy"
    const val CRIME = "crime"
    const val DOCUMENTARY = "documentary"
    const val DRAMA = "drama"
    const val FAMILY = "family"
    const val FANTASY = "fantasy"
    const val HISTORY = "history"
    const val HORROR = "horror"
    const val KIDS = "kids"
    const val MUSIC = "music"
    const val MYSTERY = "mystery"
    const val REALITY = "reality"
    const val ROMANCE = "romance"
    const val SCIENCE_FICTION = "science_fiction"
    const val SPORT = "sport"
    const val TALK = "talk"
    const val THRILLER = "thriller"
    const val WAR = "war"
    const val WESTERN = "western"

    /** The only genres a Kids viewer browses by. */
    val KIDS_VIEWER: Set<String> = setOf(KIDS, FAMILY, ANIMATION)
}
