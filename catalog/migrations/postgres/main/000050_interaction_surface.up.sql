-- Where a content rating was given (details, player_pause, player_end), so the
-- recommender can weigh a mid-watch verdict apart from one given at the end.
-- '' is unknown: every earlier event and clients that do not send it. The API
-- validates the values; a constant default adds the column without a rewrite.
ALTER TABLE interaction_events ADD COLUMN surface TEXT NOT NULL DEFAULT '';
