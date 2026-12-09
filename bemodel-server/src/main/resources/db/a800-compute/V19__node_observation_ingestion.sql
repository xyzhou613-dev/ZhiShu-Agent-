-- NULL denotes a legacy or simulator observation. Only receiver writes carry an ingestion identity.
ALTER TABLE resource_observation
    ADD COLUMN ingest_key BINARY(32),
    ADD COLUMN ingest_source_kind VARCHAR(24),
    ADD UNIQUE KEY uk_observation_ingest (ingest_key),
    ADD CHECK ((ingest_key IS NULL AND ingest_source_kind IS NULL)
        OR (ingest_key IS NOT NULL AND ingest_source_kind IS NOT NULL
            AND ingest_source_kind IN ('SIMULATED', 'CONNECTED')));
