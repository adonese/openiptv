-- The claim takes the highest-priority due jobs. Without an index in that
-- order it sorted every due job (about 628k) on disk before the LIMIT.
CREATE INDEX CONCURRENTLY stream_probe_jobs_claim_order
    ON stream_probe_jobs(priority DESC, due_at, episode_id);
