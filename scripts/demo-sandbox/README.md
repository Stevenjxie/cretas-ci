# Factory-scoped resettable demo sandbox

Each manager owns one physically isolated, resettable demo slot. The Java
gateway's existing enable flag and F006 settings retain their behavior. Other
factories require an explicit gateway allowlist entry and a separately
provisioned manager. The same code serves all slots.

With `cretas.demo.sandbox.enabled=true`, the gateway validates F006 at startup.
If `factories[F006]` is absent, the legacy F006 manager URL and
`cretas.demo.sandbox.control-key` supply that slot. The legacy key must be at
least 32 characters even when LSMDEMO is the only explicit map entry. A missing
or invalid key prevents startup. Use the existing F006 key on both gateway
colors and inject a distinct key for LSMDEMO.

The browser fills normal forms and uses normal business endpoints. An active
session routes those requests through the gateway and loopback manager to an
independent Java service, PostgreSQL database and Redis. Production JWTs and
cookies are never passed to the isolated service. The node uses a separate
signing key and its network has no external access.

`baseline_export.py` exports only the selected factory's approved demo masters and their
required parents, scrubs sensitive fields, and records schema/catalog/data
fingerprints. Its output is restricted private material: never commit it.
Business source rows are read in a repeatable-read, read-only transaction.
It does not copy the existing production demonstration transactions or photos.

`create_private_config.py` creates a new private directory, independent secrets,
an immutable JAR copy and fixed-topology configuration. It requires the SHA-256
fingerprint of the production signing key, never that key. On Windows it removes
inherited ACLs and grants only the current account and SYSTEM.

Use `hooks/sandbox_hook.py provision --config <runtime.private.json>` to create
the task's containers/network/volumes, then `bootstrap` once to establish a clean
baseline and an empty session manifest. Existing resources are never adopted.
Interrupted provisioning requires explicit identity review. PostgreSQL has no
host port; psql runs through Docker exec. The real cached pgvector dependency is
installed before the first restore without stopping PostgreSQL.

F006 Java 10040 and Redis 6387 retain strictly loopback-only HostConfig bindings;
PostgreSQL has none. The internal-network transport does not depend on those
bindings being reachable (Docker Desktop may expose no effective host port).
It executes the image's real curl inside the registered Java container, using
`curl -q --config -`, HTTP only, with JWT/configuration and UTF-8 business bodies
on stdin. It never places node credentials in argv or follows redirects. Binary
demo attachments use the manager's local file endpoint. First preparation may
take several minutes on a local Docker host; enter before starting the demo.

Run the manager:

```text
python scripts/demo-sandbox/runtime.py --config C:\path\sandbox.private.json
```

The control key is sent as `X-Sandbox-Control-Key`; the actor is an integer in
`X-Sandbox-Actor-Id`. Each new manager also checks `X-Sandbox-Factory-Id` and
`X-Sandbox-Slot`. The proxy route is
`/sessions/{uuid}/proxy/api/mobile/{factoryId}/...`, with the prefix bound to
the slot. Existing F006 relay clients can omit the two new headers.

The checked-in template intentionally contains no token or credential.

Lifecycle: `PREPARING` → `READY` → `ENDING` → `ENDED`. Any incomplete preparation,
identity check or reset becomes `FAILED`; business requests remain blocked and
the owner can retry ending the session. A missing/corrupt manifest cannot silently
unlock an existing slot. On restart, interrupted sessions require cleanup.

Ending a session drains active requests, stops only this slot's Java container,
resets all public tables in one transaction, restores approved masters, resets
sequences, clears this slot's Redis and deletes only the session's attachment
directory. It verifies registered container/network/volume/database identities,
JAR/configuration hashes, full table-content hashes and schema hash. The Java
root filesystem is read-only; writable runtime paths are tmpfs. PostgreSQL and
Redis volumes are retained. No Docker daemon/WSL shutdown, volume removal,
production transaction deletion or shared cache flush is performed.

Preparation creates one clearly named isolated finance-review fixture so the
normal approval chain has a valid independent role. Its password is disabled,
its platform access is empty and the manager never issues credentials for it.
The presenter continues using the configured demo actor. The fixture is removed by reset along
with the round's other added rows. Each preparation also renews the fixed demo
actor's 24-hour node token using the independent node key; an old token in the
private startup file does not prevent demonstrating again on a later day.

The finished flow remains available for cost and reverse-trace viewing until
the user clicks **结束演示并清空**. A new round is available only after `ENDED`.
Historical SmartBI and photo examples remain in production and are accessed
outside an active isolated round; the isolated node cannot call external AI.
The exact pure form-assistant parse endpoint can generate visible field prefills
at the gateway; form submission still writes through the isolated session.

The gateway intercepts only `POST /api/mobile/{factoryId}/smart-bi/factory-analysis`
because this route requires Python SmartBI. The gateway reads the session state
from the manager.
For a READY session it returns HTTP 409 `DEMO_SANDBOX_ANALYSIS_UNAVAILABLE`
with a localized message to end the demo and ask again. The analysis itself
never reaches the node. Missing or non-READY sessions keep the manager's
generic conflict message and HTTP 409. The state check is a read-only snapshot.
The browser rewrites this request only while its session is READY.

The route comparison removes semicolon path parameters. Encoded path rejection
and the handling of repeated slashes, trailing slashes, and dot segments follow
the existing proxy behavior.

`local_relay.py` is an optional same-origin Vite development bridge at
127.0.0.1:10050. It authenticates against production, limits the caller to the
identity in the private slot config, forbids production business mutations, and blocks ordinary production
business reads while a sandbox session exists. It is not a production gateway
deployment. Use a separate local browser profile and Vite port 5186. Never make
the manager, private configuration or relay publicly accessible.

Tests: `python -m unittest discover -s scripts/demo-sandbox/tests -v`.
Real acceptance additionally requires two complete business rounds, resetting
between them and verifying old session access is rejected and all isolated
content returns to the registered baseline. Unit tests alone do not prove this.

## Linux service template (review-only)

On Linux, private configuration is created only in a new direct child of
`/var/lib/cretas/f006-demo-sandbox`; the approved parent itself, existing
directories, repository paths, and symlink escapes are rejected. The slot
directory is mode 700 and generated private files are mode 600. Unsupported
platforms fail closed. The generator accepts only the production signing-key
SHA-256 fingerprint and creates independent sandbox keys; it never reads a
production secret.

`linux_service.py` renders, without running systemd or touching a remote
host, a review-only unit for the loopback manager at `127.0.0.1:10041` and
the fixed runtime config
`/var/lib/cretas/f006-demo-sandbox/runtime/runtime.private.json`. The unit
uses the dedicated
`/opt/cretas/f006-demo-sandbox/venv/bin/python` interpreter (Python 3.9+)
and read-only code directory. It also writes a clearly labelled blue/green
gateway environment review file using the real Spring relaxed-binding names
`CRETAS_DEMO_SANDBOX_ENABLED`,
`CRETAS_DEMO_SANDBOX_MANAGER_BASE_URL`, and
`CRETAS_DEMO_SANDBOX_CONTROL_KEY=` as a blank placeholder. It contains no
key, bearer token, or production endpoint. The service runs as root because
Docker socket access is root-equivalent; its command, loopback manager, and
private paths remain fixed. An operator must review and install these files
through the normal change process; this script never invokes daemon-reload,
restarts a service, removes volumes, or changes an active production gateway.

## Enable LSMDEMO as a second slot

Use this sequence during an approved release. Use the gateway host's loopback
addresses. The existing F006 manager stays on 10041. The LSMDEMO example reserves
10051 for the manager, 10052 for the Java loopback binding, and 6388 for Redis.
Check port availability before allocating the slot. PostgreSQL has no host
port. The Java node listens on 10040 and Redis on 6379 **inside** the new
internal network. The second slot requires one additional Java container
(`-Xmx2g`), one PostgreSQL 17 container with pgvector, one Redis 7 container,
one internal Docker network, and two persistent volumes. Budget an initial
4 GiB of spare RAM, 2 vCPU of available capacity during preparation, and at
least 10 GiB of free private disk for the images, JAR, baseline and data volume.
Confirm actual capacity on the host before enabling both slots concurrently.

1. Verify the current account via `/api/mobile/auth/me`. The rollout inputs
   are `factoryId=LSMDEMO`, `username=lsmdemo_admin`, `id=1765`,
   `roleCode=factory_super_admin`. An authorized operator runs the read-only
   export from Windows using a new directory under the existing private
   export root. Check the resulting manifest's tenant, actor and hashes.

   ```powershell
   python scripts/demo-sandbox/baseline_export.py --factory-id LSMDEMO --actor-id 1765 --actor-username lsmdemo_admin --slot lsmdemo --output-dir "$lsmdemoBaseline"
   ```

   Verify LSMDEMO owns its own approved demo codes (`DEMO-20261105-SUP0`,
   `CUS0`, `M0`, `M5`, `SKU0` with the same prefix, and warehouses
   `WH-RAW`/`WH-WKS`). Verify the product has the published six-process
   workflow with LSMDEMO references and the approved purchasing/approval
   masters. If a code has changed or is missing, resolve the master preset
   before opening the gateway entry.

2. Transfer the private baseline to a root-owned mode-0700 directory, such
   as `/var/lib/cretas/f006-demo-sandbox/baselines/lsmdemo`, and verify artifact
   hashes after transfer. Install the reviewed code in the existing shared
   read-only code directory. From the reviewed checkout on the host, create
   the new private slot from the reviewed Java JAR and the production JWT
   **fingerprint file**. It generates a separate control key, node JWT key and
   database password.

   ```bash
   python3 scripts/demo-sandbox/create_private_config.py \
     --root /var/lib/cretas/f006-demo-sandbox/lsmdemo \
     --jar "$reviewed_jar" --baseline "$lsmdemo_baseline" \
     --production-fingerprint-file "$production_jwt_fingerprint_file" \
     --factory-id LSMDEMO --actor-id 1765 --actor-username lsmdemo_admin --slot lsmdemo \
     --manager-port 10051 --java-port 10052 --redis-port 6388
   runtime=/var/lib/cretas/f006-demo-sandbox/lsmdemo/runtime.private.json
   python3 scripts/demo-sandbox/hooks/sandbox_hook.py provision --config "$runtime"
   python3 scripts/demo-sandbox/hooks/sandbox_hook.py bootstrap --config "$runtime"
   python3 scripts/demo-sandbox/linux_service.py --slot lsmdemo --output-dir "$private_review_dir"
   ```

   Review the physical identity and clean-baseline receipts. Review and
   install the generated `cretas-lsmdemo-demo-sandbox.service` through the
   normal systemd change process. Start the new unit and confirm it listens
   only on 127.0.0.1:10051.

3. Add the following properties to the private configuration loaded by
   both Java gateway colors. Keep the existing F006 values. Inject
   `CRETAS_LSMDEMO_SANDBOX_CONTROL_KEY` from the new slot's own private runtime
   config using the normal secret injection process.

   ```properties
   cretas.demo.sandbox.factories[LSMDEMO].actor-id=1765
   cretas.demo.sandbox.factories[LSMDEMO].actor-username=lsmdemo_admin
   cretas.demo.sandbox.factories[LSMDEMO].manager-base-url=http://127.0.0.1:10051
   cretas.demo.sandbox.factories[LSMDEMO].control-key=${CRETAS_LSMDEMO_SANDBOX_CONTROL_KEY}
   cretas.demo.sandbox.factories[LSMDEMO].slot=lsmdemo
   ```

   Release the matching Java gateway and Web build in order, with the
   capability endpoint live before the Web build uses it. Before enabling the
   new entry, verify both managers have different control keys, loopback ports
   and slot names. Keep the F006 slot on its existing JAR until its separate
   node upgrade is reviewed.

4. Verify capability and session ownership for both demo actors. Confirm
   denied creation for a non-demo super admin and for unlisted factories.
   Confirm both cross-tenant gateway routes and a cross-tenant proxy target
   return 403 before forwarding. Run an isolated LSMDEMO round, then end it,
   run the clean-baseline check and confirm the production business tables
   received zero demo writes. Verify the existing F006 round separately.
   Drain and verify LSMDEMO cleanup before removing its gateway entry during
   rollback, since removal also removes the production write fence for that actor.

## PostgreSQL reset regression

Run the bootstrap and reset regression on a disposable PostgreSQL 17 cluster
with pgvector available. Run this from the repository root as a local user
with permission to use `pg_virtualenv`.

```sh
pg_virtualenv -t sh -c '
  createdb cretas_demo_reset_fixture &&
  CRETAS_DEMO_SANDBOX_PG_TEST=cretas_demo_reset_fixture python3 -m unittest discover -s scripts/demo-sandbox/tests -p test_postgres_restore.py -v
'
```

The fixture verifies committed baseline data, sequence reset, and rollback
when the restored factory is outside the slot.
