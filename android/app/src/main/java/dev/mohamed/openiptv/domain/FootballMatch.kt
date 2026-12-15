package dev.mohamed.openiptv.domain

/**
 * One match's centre from the catalog: the timeline, the team statistics and the line-ups. Sections
 * the publisher has not released yet (statistics before kickoff, line-ups until announced) are empty.
 */
data class FootballMatchDetails(
    val fixtureId: String,
    val status: FootballMatchStatus = FootballMatchStatus.UNKNOWN,
    val matchClock: String = "",
    val homeScore: Int? = null,
    val awayScore: Int? = null,
    val halfTime: FootballScore? = null,
    val home: FootballMatchTeam,
    val away: FootballMatchTeam,
    val events: List<FootballMatchEvent> = emptyList(),
    val stats: List<FootballMatchStat> = emptyList(),
    val referee: String = "",
    /** Data attribution shown beside the statistics. */
    val source: String = "",
    val updatedAt: Long? = null,
) {
    val hasLineups: Boolean get() = home.starters.isNotEmpty() || away.starters.isNotEmpty()
}

data class FootballScore(val home: Int, val away: Int)

data class FootballMatchTeam(
    val name: String,
    val shortName: String = "",
    val code: String = "",
    val formation: String = "",
    val manager: String = "",
    val starters: List<FootballMatchPlayer> = emptyList(),
    val substitutes: List<FootballMatchPlayer> = emptyList(),
)

data class FootballMatchPlayer(
    val name: String,
    val shirtNumber: Int? = null,
    val position: String = "",
    val captain: Boolean = false,
    val goals: Int = 0,
    val yellowCards: Int = 0,
    val redCard: Boolean = false,
    val subbedOff: String = "",
    val subbedOn: String = "",
)

enum class FootballMatchEventType {
    GOAL, PENALTY_GOAL, OWN_GOAL, YELLOW_CARD, SECOND_YELLOW, RED_CARD, SUBSTITUTION;

    val isGoal: Boolean get() = this == GOAL || this == PENALTY_GOAL || this == OWN_GOAL
    val isDismissal: Boolean get() = this == RED_CARD || this == SECOND_YELLOW
}

/** [home] is the side credited: an own goal sits with the team it counted for. */
data class FootballMatchEvent(
    val type: FootballMatchEventType,
    val home: Boolean,
    val timeLabel: String,
    val minute: Int,
    val addedTime: Int = 0,
    val player: String,
    val playerOff: String = "",
)

/** One comparison row. [unit] is "%" for shares; [decimals] is how many digits to show. */
data class FootballMatchStat(
    val key: String,
    val label: String,
    val home: Double,
    val away: Double,
    val unit: String = "",
    val decimals: Int = 0,
)
