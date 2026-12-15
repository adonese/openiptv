-- Schedules of major sports channels that the provider's own guide lacks or
-- gets wrong (beIN SPORTS MENA, Alkass), read from the broadcasters' public
-- pages by the Temporal worker (openiptv.sports-guide.v1). Each source's
-- snapshot is replaced in one transaction. Rows name the broadcaster's channel,
-- not a provider stream: the catalog links them to live channels by name
-- within the listed provider regions (category prefixes such as "AR").
CREATE TABLE sports_guide_programmes(
    source TEXT NOT NULL CHECK(length(source) BETWEEN 1 AND 64),
    channel_name TEXT NOT NULL CHECK(length(channel_name) BETWEEN 1 AND 128),
    regions TEXT NOT NULL DEFAULT '' CHECK(length(regions) <= 128),
    start_at BIGINT NOT NULL,
    end_at BIGINT NOT NULL CHECK(end_at > start_at),
    title TEXT NOT NULL CHECK(length(title) BETWEEN 1 AND 512),
    competition TEXT NOT NULL DEFAULT '' CHECK(length(competition) <= 256),
    -- The broadcaster marks the programme as a live broadcast.
    live BOOLEAN NOT NULL DEFAULT FALSE,
    observed_at BIGINT NOT NULL,
    PRIMARY KEY(source, channel_name, start_at)
);

CREATE INDEX sports_guide_programmes_window ON sports_guide_programmes(end_at, start_at);
