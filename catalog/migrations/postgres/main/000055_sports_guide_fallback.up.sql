-- Marks non-sports broadcaster schedules that fill only missing or placeholder
-- provider EPG entries without overwriting real XMLTV programmes or entering
-- sports fixture inference. Existing sports override rows remain FALSE.
ALTER TABLE sports_guide_programmes ADD COLUMN fallback BOOLEAN NOT NULL DEFAULT FALSE;
