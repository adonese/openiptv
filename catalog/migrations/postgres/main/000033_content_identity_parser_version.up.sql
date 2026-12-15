-- The provider title parser version that content identity title keys were
-- derived with. A store whose parser differs re-derives the keys of movies,
-- series and their episodes, and carries stored progress with them, before it
-- serves (refreshContentIdentitiesForParser). Empty means not yet recorded.
ALTER TABLE content_identity_epoch
    ADD COLUMN parser_version TEXT NOT NULL DEFAULT '' CHECK(length(parser_version) <= 64);
