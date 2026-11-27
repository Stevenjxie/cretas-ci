CREATE TABLE import_recon_source_profiles (
    factory_id varchar(50) NOT NULL,
    header_signature text NOT NULL CHECK (octet_length(header_signature) <= 64),
    role text NOT NULL CHECK (role IN ('OUTPUT_BY_DAY', 'OUTPUT_BY_LOT')),
    date_column text,
    code_column text NOT NULL,
    lot_column text,
    quantity_column text NOT NULL,
    unit text NOT NULL CHECK (unit IN ('BOX', 'KG')),
    independent boolean NOT NULL DEFAULT false,
    enabled boolean NOT NULL DEFAULT false,
    PRIMARY KEY (factory_id, header_signature),
    CHECK (role <> 'OUTPUT_BY_LOT' OR lot_column IS NOT NULL)
);

CREATE TABLE import_recon_workbooks (
    factory_id varchar(50) NOT NULL,
    file_hash char(64) NOT NULL,
    file_name text NOT NULL,
    sheets jsonb NOT NULL,
    PRIMARY KEY (factory_id, file_hash)
);

CREATE TABLE import_recon_queue (
    factory_id varchar(50) PRIMARY KEY,
    queued_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE import_recon_runs (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    factory_id varchar(50) NOT NULL,
    checked_at timestamptz NOT NULL DEFAULT now(),
    status text NOT NULL CHECK (status IN ('MEASURED', 'PARTIAL', 'NOT_MEASURED', 'FAILED')),
    checked_days integer NOT NULL,
    differences integer NOT NULL,
    omitted integer NOT NULL,
    unchecked jsonb NOT NULL
);
CREATE INDEX import_recon_runs_factory_id_idx ON import_recon_runs (factory_id, id DESC);

CREATE TABLE import_recon_diffs (
    factory_id varchar(50) NOT NULL,
    biz_date date NOT NULL,
    product_code text NOT NULL,
    evidence jsonb NOT NULL,
    first_run_id bigint NOT NULL REFERENCES import_recon_runs (id),
    last_run_id bigint NOT NULL REFERENCES import_recon_runs (id),
    open boolean NOT NULL DEFAULT true,
    PRIMARY KEY (factory_id, biz_date, product_code)
);
CREATE INDEX import_recon_open_factory_idx ON import_recon_diffs (factory_id, biz_date DESC, product_code)
    WHERE open;
