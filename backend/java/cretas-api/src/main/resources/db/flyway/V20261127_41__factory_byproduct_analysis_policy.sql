CREATE TABLE factory_byproduct_analysis_policy (
    factory_id VARCHAR(255) NOT NULL REFERENCES factories(id),
    version BIGINT NOT NULL CHECK (version > 0),
    effective_at TIMESTAMPTZ NOT NULL,
    mode VARCHAR(16) NOT NULL CHECK (mode IN ('NONE', 'WEIGHT', 'FIXED_RATIO')),
    main_share_pct NUMERIC(5, 2),
    PRIMARY KEY (factory_id, version),
    CHECK ((mode = 'FIXED_RATIO' AND main_share_pct IS NOT NULL
           AND main_share_pct > 0 AND main_share_pct <= 100)
           OR (mode <> 'FIXED_RATIO' AND main_share_pct IS NULL))
);
