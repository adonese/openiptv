-- Only announced broadcasts participate in the Sports events window.
CREATE INDEX epg_guide_live_broadcasts
    ON epg_guide_programmes(provider_id, generation, start_at, channel_key)
    WHERE title LIKE 'Live %' OR title LIKE 'LIVE %' OR title LIKE 'Live:%'
        OR title LIKE 'LIVE:%' OR title LIKE 'Live-%' OR title LIKE 'LIVE-%';

-- Both lists resolve programme keys to playable channels in the active catalog.
CREATE INDEX media_visible_live_guide_key
    ON media(provider_id, generation, epg_channel_id)
    WHERE type='LIVE' AND hidden=0 AND locked=0;
