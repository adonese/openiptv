-- Audio and subtitle tracks the stream probe read from an episode's file:
-- {"source":"FFPROBE","observed_at":...,"tracks":[{"index","kind","codec","language","title",flags}]}
-- in stream order. Samsung TVs report subtitle tracks with no language or name.
-- NULL until probed; cleared when the episode's stream changes. A nullable
-- column without a default or check adds no table rewrite; the service bounds
-- the value (episode_stream_tracks.go).
ALTER TABLE episodes ADD COLUMN stream_tracks_json TEXT;
