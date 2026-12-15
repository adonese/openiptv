-- The provider's own account description (player_api.php without an
-- action): subscription state, connection limit, output formats and the
-- server timezone that archive (timeshift) URLs are expressed in. The payload
-- is the normalized ProviderAccount JSON; it never contains credentials.
CREATE TABLE provider_account_status(
    provider_id BIGINT PRIMARY KEY,
    payload TEXT NOT NULL CHECK(length(payload) BETWEEN 2 AND 16384),
    checked_at BIGINT NOT NULL
);

-- The provider's bulk XMLTV guide. Each import writes a new generation and
-- then publishes it in epg_guide_state, so readers never see a partial guide.
CREATE TABLE epg_guide_state(
    provider_id BIGINT PRIMARY KEY,
    generation BIGINT NOT NULL CHECK(generation >= 1),
    fetched_at BIGINT NOT NULL,
    channel_count BIGINT NOT NULL,
    programme_count BIGINT NOT NULL,
    source_bytes BIGINT NOT NULL
);

CREATE TABLE epg_guide_programmes(
    provider_id BIGINT NOT NULL,
    generation BIGINT NOT NULL,
    channel_key TEXT NOT NULL CHECK(length(channel_key) BETWEEN 1 AND 512),
    start_at BIGINT NOT NULL,
    end_at BIGINT NOT NULL CHECK(end_at > start_at),
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    -- Titles shaped like "Home - Away"; football fixtures are matched against
    -- these only.
    fixture_candidate BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY(provider_id, generation, channel_key, start_at)
);

CREATE INDEX epg_guide_fixture_candidates
    ON epg_guide_programmes(provider_id, generation, start_at)
    WHERE fixture_candidate;
