package main

import "time"

// Taste changes should not wait until midnight, but must not reshuffle the screen
// after every impression/progress event. Availability and explicit suppressions
// continue to be reconciled at serving time, independently of this ranking policy.
const recommendationFeedbackRefreshInterval = 30 * time.Minute

func recommendationFeedbackRefreshDue(nowMS, publishedAtMS, dirtyRevision, publishedRevision int64) bool {
	return dirtyRevision > publishedRevision && recommendationRefreshCooldownElapsed(nowMS, publishedAtMS)
}

// recommendationRefreshCooldownElapsed reports whether a feed published at
// publishedAtMS may be replaced by a refresh at nowMS.
func recommendationRefreshCooldownElapsed(nowMS, publishedAtMS int64) bool {
	if publishedAtMS <= 0 || nowMS < publishedAtMS {
		return false
	}
	return nowMS-publishedAtMS >= recommendationFeedbackRefreshInterval.Milliseconds()
}
