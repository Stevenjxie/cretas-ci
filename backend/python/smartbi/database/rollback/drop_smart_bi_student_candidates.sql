-- V20261213_01. Disable capture first. Discards unsigned pairs and daily budgets.
BEGIN;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';
DROP TRIGGER IF EXISTS student_consent_revoked ON training_consent;
DROP FUNCTION IF EXISTS purge_unsigned_student();
DROP TABLE IF EXISTS smart_bi_student_candidates;
DROP TABLE IF EXISTS smart_bi_student_daily;
DROP TABLE IF EXISTS smart_bi_student_total;
-- Allow the runner to reapply this file. Direct SQL installs may have no tracker.
DO $$
BEGIN
    IF to_regclass('smartbi_migrations') IS NOT NULL THEN
        DELETE FROM smartbi_migrations WHERE filename = 'V20261213_01__smart_bi_student_candidates.sql';
    END IF;
END $$;
COMMIT;
