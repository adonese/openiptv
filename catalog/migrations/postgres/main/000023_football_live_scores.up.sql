ALTER TABLE football_fixtures ADD COLUMN status TEXT NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE football_fixtures ADD COLUMN home_score BIGINT CHECK(home_score >= 0);
ALTER TABLE football_fixtures ADD COLUMN away_score BIGINT CHECK(away_score >= 0);
ALTER TABLE football_fixtures ADD COLUMN match_clock TEXT NOT NULL DEFAULT '';
ALTER TABLE football_fixtures ADD COLUMN status_observed_at BIGINT;
