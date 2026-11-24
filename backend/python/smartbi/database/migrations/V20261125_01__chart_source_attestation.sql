-- Only a verified price-visible actor can attest chart source metadata.
-- Earlier analytics-read confirmations have no such authority.
ALTER TABLE smart_bi_mapping_review_queue
    ADD COLUMN IF NOT EXISTS chart_source_attested BOOLEAN NOT NULL DEFAULT false;
