-- Run with psql as a cluster administrator. See the tenant backup runbook.
-- This role is a NOLOGIN permission group for sequence snapshots. The existing
-- application login inherits only SELECT from it and retains its existing ACLs.
\set ON_ERROR_STOP on
BEGIN;

SELECT current_database() = :'expected_db' AS expected_database \gset
\if :expected_database
\else
    \echo Refusing to change sequence privileges in an unexpected database
    SELECT 1 / 0;
\endif

\if :{?rollback}
\else
    \set rollback false
\endif
SELECT format('Cretas SmartBI backup sequence reader: %I.%I for %I',
              current_database(), :'schema', :'backup_login') AS reader_tag \gset

\if :rollback
    SELECT EXISTS (
        SELECT 1 FROM pg_roles r
        WHERE r.rolname = :'reader' AND NOT r.rolcanlogin
          AND shobj_description(r.oid, 'pg_authid') = :'reader_tag'
          AND NOT EXISTS (
              SELECT 1 FROM pg_auth_members m
              WHERE m.member = r.oid
                 OR (m.roleid = r.oid AND m.member <> to_regrole(:'backup_login'))
          )
    ) AS expected_reader \gset
    \if :expected_reader
    \else
        \echo Refusing to roll back a role that is not dedicated to this backup login and schema
        SELECT 1 / 0;
    \endif
    REVOKE :"reader" FROM :"backup_login";
    SELECT format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA %I REVOKE SELECT ON SEQUENCES FROM %I',
                  owner, :'schema', :'reader')
      FROM unnest(string_to_array(:'owners', ',')) AS owner
    \gexec
    REVOKE SELECT ON ALL SEQUENCES IN SCHEMA :"schema" FROM :"reader";
    DROP ROLE :"reader";
\else
    CREATE ROLE :"reader" NOLOGIN;
    COMMENT ON ROLE :"reader" IS :'reader_tag';
    SELECT format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA %I GRANT SELECT ON SEQUENCES TO %I',
                  owner, :'schema', :'reader')
      FROM unnest(string_to_array(:'owners', ',')) AS owner
    \gexec
    GRANT SELECT ON ALL SEQUENCES IN SCHEMA :"schema" TO :"reader";
    GRANT :"reader" TO :"backup_login";
    SELECT pg_has_role(:'backup_login', :'reader', 'USAGE') AND NOT EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = :'schema' AND c.relkind = 'S'
          AND (NOT has_sequence_privilege(:'backup_login', c.oid, 'SELECT')
            OR has_sequence_privilege(:'reader', c.oid, 'USAGE')
            OR has_sequence_privilege(:'reader', c.oid, 'UPDATE'))
    ) AS sequence_acl_ok \gset
    \if :sequence_acl_ok
    \else
        \echo Sequence ACL verification failed
        SELECT 1 / 0;
    \endif
\endif

COMMIT;
