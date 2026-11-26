# Factory export v2 restore contract

v2 packages are tenant-row exports, not standalone database dumps. The package
contains safe source descriptors and fingerprints; it deliberately does not
contain raw defaults, CHECK/index/function DDL, credentials, or a redaction key.

## Required inputs

The restore operator must supply, separately and privately:

- a schema-only PostgreSQL custom archive for `CRETAS`;
- a schema-only PostgreSQL custom archive for `SMARTBI`;
- one sidecar JSON per archive with format
  `cretas-factory-schema-baseline/1`, archive SHA-256, schema fingerprint,
  migration fingerprint, and the source PostgreSQL major version;
- two owned target databases and an explicit target system identifier, with
  empty databases for ordinary packages;
- an ownership receipt from `create-owned-factory-restore-pg.py`. This helper
  only initializes a previously nonexistent directory. The receipt binds the
  PGDATA nonce, system identifier, loopback port, database role, postmaster PID,
  creation identity and executable. A restart requires a fresh verified receipt;
  an arbitrary local PostgreSQL instance is never an implicit restore target.

The target must be loopback and a high port, and its database names must start
with `restore_` or `cretas_restore_`. No production host, database, default
connection, or password is accepted implicitly.

`--verify-owner-only` performs the same read-only identity check before a test
fixture creates its databases. `--ownership-receipt` is mandatory with `--apply`.
The default requires the source PostgreSQL major to match the target. For an
explicitly selected isolated PG13-to-PG17 restoration, `--allow-pg13-to-pg17`
records both versions in each database receipt. This option does not relax any
schema, migration, sequence or typed row comparison; compatibility is confirmed
only by that package's successful complete restore. Other major transitions are
refused. A different backup's earlier restore never proves this package passed.

## Restore order

Run `scripts/backup/restore-factory-export-v2.py` first without `--apply`.
It verifies ZIP hashes, v2 metadata, HMAC redaction policy, schema and
migration fingerprints, and both baseline archives. Only after that validation
may the operator repeat with `--apply`:

1. `pg_restore --section=pre-data` for each protected baseline;
2. insert typed tenant JSON rows, checking every declared tenant column;
3. `pg_restore --section=post-data` to enable the real constraints, indexes,
   sequences and trigger objects from the baseline;
4. verify every exported row as a typed multiset (including high-precision
   numeric values), migration-ledger rows, per-sequence last-value/is-called
   state, structure descriptors/fingerprint, and that every constraint is
   validated against loaded rows. Source `NOT VALID` CHECK/FK constraints keep
   their exact source definition and validation state: after structure matching,
   PostgreSQL `VALIDATE CONSTRAINT` runs inside a savepoint and rolls back that
   catalog change. A violation still refuses the restore and triggers the same
   two-target cleanup; no constraint or row is disabled, discarded or repaired.

The two databases are separate transactions. The package records
`crossDatabaseAtomic=false`; a successful restore in one database never claims
the other database succeeded. A missing or mismatched baseline, unknown type,
unresolved external FK dependency, unsupported sensitive CHECK/unique shape, or target
system mismatch is a hard refusal. Constraints are never disabled and missing
rows from another tenant are never copied to satisfy an FK.

Tenant backups with missing external parent rows record
`MISSING_FOREIGN_KEY_DEPENDENCIES` in the database manifest and list those FKs
as `DEPENDENCY_ROWS_NOT_INCLUDED` in the schema metadata. For a database with
such dependencies, install the same protected archive's pre-data section in
the isolated target and seed its approved shared catalog. The CLI supports
`factory_templates.id` in CRETAS and `external_benchmark_source.source_code`
in SmartBI. Leave other target tables empty and post-data for the CLI.
Use client tools with `pg_dump` and a `pg_restore` that supports
`--restrict-key`. Supply `--ownership-receipt` for shared dependency
preflight even when omitting `--apply`.

The preflight derives keys from packaged child rows and checks both owned
destinations before any writes. It compares the target pre-data schema to the
protected archive. Apply holds table locks from the key check through commit.
The receipt lists checked and missing keys by table. Missing keys refuse the
restore without changing either target. Import and post-data run in one
transaction per preseeded database. Verification checks that shared catalog
row content and sequence state match their preflight values.
Manual factory exports still refuse packages with referenced parent rows
outside the package.

An external FK whose selected tenant rows all contain NULL is a schema-only
dependency, not missing reference data. The producer proves the zero count in
the same read-only snapshot. The CLI independently requires the exact FK,
factory and same-schema descriptor, plus an explicit NULL in every canonical
JSON child row. Missing/forged proof, a non-NULL value or cross-schema parent
still refuses before mutation. Parent columns, PK/UNIQUE definitions, indexes
and triggers remain independently compared against the protected schema archive;
no shared parent rows enter the package or become tenant-owned.
FK enumeration and ordinal column pairing use PostgreSQL catalogs, including
when the exporter has only SELECT on a child table. A COPY table can supply a
schema-only dependency, and its rows are never part of the ZIP inventory. The
exporter checks both database scopes for cross-tenant hits before the first ZIP
entry and reports constraint relationships and counts without row keys. In
those same snapshots it compares column descriptions with the full catalog
inventory and checks that every internal FK from a selected row has a selected
parent. A missing column description or parent blocks the export.
Composite MATCH FULL keys must be entirely NULL or resolve to a selected
parent. MATCH SIMPLE keys with a NULL component remain exempt.

While CRETAS writes its ZIP entries, a read-only heartbeat keeps the waiting
SmartBI transaction on its original snapshot. The exporter releases CRETAS
before writing SmartBI and joins the heartbeat before returning the SmartBI
connection to the export thread.

Existing v2 packages with legacy constraint descriptors and internal FKs use
the original constraint dictionary for exact target comparison. The CLI
independently checks the target catalog for cross-schema FKs on that path.
Legacy descriptors cannot authorize an external FK or a zero-reference proof.
Before opening a target connection, the CLI recomputes the package structure
fingerprint and checks it against the package declaration and both protected
baseline records, including when running in validation-only mode.

Both empty destinations are checked before the first schema restore. Rows and
migration rows share a transaction per database. PostgreSQL sequence changes
and external `pg_restore` stages cannot form a cross-database transaction: on
failure the CLI closes its own connections and attempts plain `DROP DATABASE`
only for its registered, initially empty, identity-verified targets. It never
uses FORCE or terminates other sessions. `--receipt` records each database's
last stage, cleanup proof, and `partialTargetRequiresDestroy`; a blocked cleanup
remains a failure requiring the owner. An initially empty first database is
also destroyed if the second restore fails. A preseeded target is preserved.
Its uncommitted restore rolls back. If a later commit fails after an earlier
commit succeeds, the receipt identifies the committed target and any
unconfirmed commit for owner review.

`restore-factory-export-v2-local-fixture.py` now contains focused negative and
typed readback tests, using randomized targets only after the ownership gate.
The actual package roundtrip is the separate Java
`FactoryDataPackageRestorePostgresContractTest`, with CLI execution explicitly
enabled. Neither test substitutes for a production-generated bundle restore.

The redaction mapping is package-scoped HMAC-SHA256. Its key is never included
in the package, and equal source credential values map consistently while
distinct values remain distinct for supported widths.
