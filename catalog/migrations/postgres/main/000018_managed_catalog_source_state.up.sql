CREATE TABLE managed_catalog_source_state(
    id BIGINT PRIMARY KEY CHECK(id=1),
    completed_revision BIGINT NOT NULL CHECK(completed_revision>0),
    updated_at BIGINT NOT NULL
);
