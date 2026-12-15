CREATE INDEX CONCURRENTLY media_live_vip_generation_updated
    ON media(provider_id, generation, updated_at DESC, locked)
    WHERE type='LIVE'
        AND lower(ltrim(name)) LIKE 'vip:%'
        AND length(trim(substr(ltrim(name), 5))) > 0;
