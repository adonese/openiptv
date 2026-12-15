package dev.mohamed.openiptv.domain

/**
 * Live recommendation eligibility for a Kids household viewer.
 *
 * This only narrows what "Live for you" suggests. It is not a parental lock: browsing, search and
 * playback are unchanged. A channel qualifies when its provider category, or failing that its own
 * name, is clearly for children or families, and nothing marks it locked, adult or horror. When
 * provider metadata is insufficient the Kids viewer simply gets no live suggestions.
 */
internal object KidsLivePolicy {
    private val kidsWords = Regex(
        "\\b(kids?|children|child|cartoons?|toons?|family|families|junior|jr|bab(y|ies)|pre-?school|" +
            "disney|nick(elodeon)?|nick ?jr|boomerang|cbeebies|cartoonito|spacetoon|baraem|jeem|majid)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val kidsPhrases = listOf("أطفال", "اطفال", "كرتون", "براعم", "سبيستون", "ماجد", "عائلة", "عائلي")
    private val blockedWords = Regex(
        "\\b(adults?|xxx|porn\\w*|erotic\\w*|sex\\w*|horror|nsfw)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val blockedPhrases = listOf("18+", "+18", "للكبار", "رعب")

    fun blocked(text: String): Boolean =
        blockedWords.containsMatchIn(text) || blockedPhrases.any { it in text }

    fun isKidsText(text: String): Boolean =
        text.isNotBlank() && !blocked(text) && (kidsWords.containsMatchIn(text) || kidsPhrases.any { it in text })

    fun isKidsCategory(category: Category): Boolean =
        category.type == ContentType.LIVE && !category.hidden && !category.locked &&
            (isKidsText(category.name) || isKidsText(category.groupName) && !blocked(category.name))

    /** Provider-scoped keys of the Kids live categories among [categories]. */
    fun categoryKeys(categories: Collection<Category>): Set<Pair<Long, String>> = categories.asSequence()
        .filter(::isKidsCategory)
        .map { it.providerId to it.remoteId }
        .toSet()

    fun eligible(entry: MediaEntry, kidsCategories: Set<Pair<Long, String>>): Boolean =
        entry.isLive && !entry.locked && !entry.hidden && !entry.userHidden && !blocked(entry.name) &&
            ((entry.providerId to entry.categoryRemoteId) in kidsCategories || isKidsText(entry.name))
}
