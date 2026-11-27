-- Roll back this view change before rolling back AI-LEVELS-S1.
BEGIN;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';
DROP VIEW smart_bi_ai_level_turns;
ALTER VIEW smart_bi_ai_level_turn_breakdown RENAME TO smart_bi_ai_level_turns;
COMMIT;
