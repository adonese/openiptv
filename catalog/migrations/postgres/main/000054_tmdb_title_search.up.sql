-- Bound an exact lookup by the displayed title even when the provider indexes
-- the copy under a different name. Original names already have an alias index.
CREATE INDEX metadata_facts_tmdb_title_lookup ON metadata_facts(lower(value_json), work_id)
    WHERE field='title' AND source='tmdb' AND confidence>=0.90;

-- The shared media read takes the best fact for one work without a sort.
CREATE INDEX metadata_facts_tmdb_display_title ON metadata_facts(work_id, confidence DESC, observed_at DESC, source_record_id)
    WHERE field='title' AND source='tmdb' AND confidence>=0.90;
