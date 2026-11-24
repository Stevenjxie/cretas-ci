-- Manual database-owner rollback after reverting all AI-level application workers.
-- Keeps the existing usage history and its level columns intact.
BEGIN;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';
DROP VIEW IF EXISTS smart_bi_ai_level_turns;
DROP FUNCTION IF EXISTS smartbi_ai_level_enrollments();
REVOKE ALL ON smart_bi_ai_level_factory, smart_bi_ai_level_catalog FROM smartbi_user;
COMMIT;
