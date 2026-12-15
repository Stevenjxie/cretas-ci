SET LOCAL lock_timeout = '3s';

CREATE TABLE IF NOT EXISTS collaboration_documents (
    id varchar(36) PRIMARY KEY,
    factory_id varchar(50) NOT NULL REFERENCES factories(id),
    task_id varchar(191) NOT NULL,
    title varchar(200) NOT NULL,
    owner_role varchar(64) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('OPEN','DONE','CANCELLED')),
    closed_at timestamp,
    version bigint NOT NULL DEFAULT 0,
    created_at timestamp NOT NULL DEFAULT now(),
    updated_at timestamp NOT NULL DEFAULT now(),
    deleted_at timestamp,
    CHECK ((status = 'OPEN') = (closed_at IS NULL))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_collaboration_live_task ON collaboration_documents(factory_id, task_id)
    WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS batch_fee_documents (
    factory_id varchar(50) NOT NULL REFERENCES factories(id),
    fee_number varchar(80) NOT NULL,
    amount numeric(16,2) NOT NULL CHECK (amount > 0),
    registered_at timestamp NOT NULL DEFAULT now(),
    PRIMARY KEY (factory_id, fee_number)
);
CREATE TABLE IF NOT EXISTS batch_fee_lines (
    factory_id varchar(50) NOT NULL,
    fee_number varchar(80) NOT NULL,
    batch_id varchar(191) NOT NULL REFERENCES material_batches(id),
    PRIMARY KEY (factory_id, fee_number, batch_id),
    FOREIGN KEY (factory_id, fee_number) REFERENCES batch_fee_documents(factory_id, fee_number)
);
