SET LOCAL lock_timeout='3s';

-- Fresh databases may not have the Hibernate-owned table at Flyway startup.
DO $$
BEGIN
    IF to_regclass('purchase_receive_records') IS NULL THEN
        RETURN;
    END IF;
    ALTER TABLE purchase_receive_records DROP CONSTRAINT IF EXISTS ck_prr_status;
    ALTER TABLE purchase_receive_records ADD CONSTRAINT ck_prr_status
        CHECK (status IN ('DRAFT', 'PENDING_QC', 'CONFIRMED', 'REJECTED', 'CANCELLED')) NOT VALID;
    ALTER TABLE purchase_receive_records VALIDATE CONSTRAINT ck_prr_status;
END $$;
