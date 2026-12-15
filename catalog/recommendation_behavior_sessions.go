package main

// Snapshot building and offline replay coalesce cumulative playback measures
// into one signal per attempt, playable target and installation.
func collapseRecommendationBehaviors(input []RecommendationBehavior) []RecommendationBehavior {
	result := make([]RecommendationBehavior, 0, len(input))
	indices := make(map[string]int)
	for _, behavior := range input {
		kind := string(behavior.EventType)
		playback := false
		switch behavior.EventType {
		case QualifiedPlay, ProgressEvent, CompletionEvent:
			kind, playback = "playback", true
		case DetailsOpen, SearchSelection:
		default:
			result = append(result, behavior)
			continue
		}
		if behavior.SessionID == "" {
			result = append(result, behavior)
			continue
		}
		key := behavior.InstallationID + "\x00" + behavior.SessionID + "\x00" + behavior.WorkID + "\x00" + kind
		if playback {
			key += "\x00" + behavior.PlaybackTarget
		}
		index, exists := indices[key]
		if !exists {
			indices[key] = len(result)
			result = append(result, behavior)
			continue
		}
		prior := result[index]
		latest := behavior
		if prior.OccurredAt.After(behavior.OccurredAt) ||
			(prior.OccurredAt.Equal(behavior.OccurredAt) && prior.EventID > behavior.EventID) {
			latest = prior
		}
		if playback {
			latest.PositionMS = max(prior.PositionMS, behavior.PositionMS)
			latest.DurationMS = max(prior.DurationMS, behavior.DurationMS)
			if prior.EngagedMS != nil || behavior.EngagedMS != nil {
				var engaged int64
				if prior.EngagedMS != nil {
					engaged = *prior.EngagedMS
				}
				if behavior.EngagedMS != nil {
					engaged = max(engaged, *behavior.EngagedMS)
				}
				latest.EngagedMS = &engaged
			}
			if prior.EventType == CompletionEvent || behavior.EventType == CompletionEvent {
				latest.EventType = CompletionEvent
			} else if prior.EventType == QualifiedPlay || behavior.EventType == QualifiedPlay {
				latest.EventType = QualifiedPlay
			}
		}
		result[index] = latest
	}
	return result
}
