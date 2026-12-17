CREATE TABLE material_issue_requests (
    id BIGSERIAL PRIMARY KEY,
    factory_id VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    batch_id VARCHAR(64) NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    result_json TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_material_issue_request UNIQUE (factory_id, idempotency_key)
);
