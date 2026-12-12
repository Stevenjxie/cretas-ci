-- V20261213_01. Disable capture first. Discards unsigned pairs and daily budgets.
BEGIN;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';
DROP TRIGGER IF EXISTS student_consent_revoked ON training_consent;
DROP FUNCTION IF EXISTS purge_unsigned_student();
DROP TABLE IF EXISTS smart_bi_student_candidates;
DROP TABLE IF EXISTS smart_bi_student_daily;
DROP TABLE IF EXISTS smart_bi_student_total;
COMMIT;
