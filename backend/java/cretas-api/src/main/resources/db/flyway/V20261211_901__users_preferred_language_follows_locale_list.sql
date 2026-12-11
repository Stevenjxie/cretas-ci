-- B281: adding a language must only need the locale list + message files (Steve 2026-11-24).
-- V20261122_01 pinned users.preferred_language to ('zh-CN', 'en-US', 'it-IT') with an inline CHECK,
-- so a 4th language in the list could be chosen but never saved. The supported list is enforced in
-- the application (SupportedLocale.requireSupported on every write); the database only keeps a
-- shape check so free text still cannot land in the column. Existing rows are not touched.

DO $$
DECLARE
    stale record;
BEGIN
    FOR stale IN
        SELECT con.conname
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        JOIN pg_namespace ns ON ns.oid = rel.relnamespace
        WHERE ns.nspname = current_schema()
          AND rel.relname = 'users'
          AND con.contype = 'c'
          AND pg_get_constraintdef(con.oid) LIKE '%preferred_language%'
    LOOP
        EXECUTE format('ALTER TABLE users DROP CONSTRAINT %I', stale.conname);
    END LOOP;
END $$;

ALTER TABLE users ADD CONSTRAINT chk_users_preferred_language_format
    CHECK (preferred_language IS NULL OR preferred_language ~ '^[a-z]{2,3}(-[A-Za-z0-9]{2,8}){0,2}$');
