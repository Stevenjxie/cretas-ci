-- One initial price per batch. Frozen entries are requests, never effective prices.
CREATE TABLE pending_finished_cost_entries (
    id varchar(64) PRIMARY KEY,
    factory_id varchar(191) NOT NULL,
    batch_id varchar(191) NOT NULL,
    unit varchar(20) NOT NULL,
    quantity numeric NOT NULL,
    old_unit_cost numeric(15,4),
    unit_cost numeric(15,4) NOT NULL CHECK (unit_cost > 0),
    document_ref varchar(200) NOT NULL CHECK (btrim(document_ref) <> ''),
    attachment_ref varchar(500),
    effective_version bigint NOT NULL,
    idempotency_key varchar(100) NOT NULL,
    entered_by bigint NOT NULL,
    entered_at timestamptz NOT NULL DEFAULT now(),
    workflow_id varchar(191),
    UNIQUE (factory_id,batch_id),
    UNIQUE (factory_id,idempotency_key)
);

CREATE TABLE pending_finished_cost_effects (
    entry_id varchar(64) NOT NULL REFERENCES pending_finished_cost_entries(id),
    kind varchar(20) NOT NULL,
    target_id varchar(191) NOT NULL,
    old_price numeric,
    new_price numeric,
    PRIMARY KEY(entry_id,kind,target_id)
);
