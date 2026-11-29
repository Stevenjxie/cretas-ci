function Find-StagePgBin {
    $configured = Get-StageSetting CRETAS_STAGE_PG_BIN
    if ($configured) { return $configured }
    $psql = Get-Command psql.exe -ErrorAction SilentlyContinue
    if ($psql) { return Split-Path $psql.Source }
    $install = Get-ChildItem -LiteralPath "$env:ProgramFiles/PostgreSQL" -Directory -ErrorAction SilentlyContinue |
        Sort-Object { [int]$_.Name } -Descending | Select-Object -First 1
    if (!$install) { throw 'Native PostgreSQL binaries are required (CRETAS_STAGE_PG_BIN)' }
    Join-Path $install.FullName 'bin'
}

function Invoke-StageSql($Database, [string[]]$Arguments, [string]$SqlInput) {
    if ($Database -cnotin @('postgres', 'cretas_stage_db', 'smartbi_stage_db')) {
        throw "Refusing SQL outside the stage cluster: $Database"
    }
    $previous = $env:PGPASSWORD
    $previousEncoding = $env:PGCLIENTENCODING
    $env:PGPASSWORD = $bootstrapPassword
    $env:PGCLIENTENCODING = 'UTF8'
    try {
        $psql = Join-Path $pgBin 'psql.exe'
        $connection = @('-X', '-w', '-h', '127.0.0.1', '-p', "$StagePgPort", '-U', 'stage_bootstrap', '-d', $Database, '-v', 'ON_ERROR_STOP=1')
        if ($SqlInput) { $SqlInput | & $psql @connection @Arguments }
        else { & $psql @connection @Arguments }
        if ($LASTEXITCODE -ne 0) { throw "psql failed ($LASTEXITCODE) for $Database" }
    } finally {
        $env:PGPASSWORD = $previous
        $env:PGCLIENTENCODING = $previousEncoding
    }
}

function Wait-StageDatabaseReady([int]$TimeoutSeconds = 60, [int]$RetrySeconds = 2) {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    $retries = 0
    $previous = $env:PGPASSWORD
    $previousEncoding = $env:PGCLIENTENCODING
    $previousConnectTimeout = $env:PGCONNECT_TIMEOUT
    $env:PGPASSWORD = $bootstrapPassword
    $env:PGCLIENTENCODING = 'UTF8'
    $env:PGCONNECT_TIMEOUT = '2'
    try {
        while ($true) {
            # Capture native stderr even under Windows PowerShell's Stop preference.
            $ErrorActionPreference = 'Continue'
            $PSNativeCommandUseErrorActionPreference = $false
            try {
                $readyOutput = @(& (Join-Path $pgBin 'pg_isready.exe') -h 127.0.0.1 -p "$StagePgPort" 2>&1)
                $readyExit = $LASTEXITCODE
                $sqlOutput = @(& (Join-Path $pgBin 'psql.exe') -X -w -h 127.0.0.1 -p "$StagePgPort" -U stage_bootstrap -d postgres -v ON_ERROR_STOP=1 -tAc 'SELECT 1' 2>&1)
                $sqlExit = $LASTEXITCODE
            } finally { $ErrorActionPreference = 'Stop' }
            if ($readyExit -eq 0 -and $sqlExit -eq 0 -and (($sqlOutput -join "`n").Trim() -eq '1')) {
                Add-Content -LiteralPath (Join-Path $run 'postgres-ready.log') -Value "PostgreSQL ready; retries=$retries"
                return
            }
            $lastError = "pg_isready exit=${readyExit}: $($readyOutput -join ' '); psql exit=${sqlExit}: $($sqlOutput -join ' ')"
            if (($sqlOutput -join ' ') -notmatch '(?i)in recovery mode|starting up|shutting down') {
                throw "PostgreSQL readiness failed: $lastError"
            }
            if ($clock.Elapsed.TotalSeconds -ge $TimeoutSeconds) {
                throw "PostgreSQL readiness timed out after $retries retries: $lastError"
            }
            $retries++
            Add-Content -LiteralPath (Join-Path $run 'postgres-ready.log') -Value "PostgreSQL readiness retry=$retries; $lastError"
            $remaining = $TimeoutSeconds - $clock.Elapsed.TotalSeconds
            if ($remaining -gt 0) { Start-Sleep -Milliseconds ([int][Math]::Ceiling([Math]::Min($RetrySeconds, $remaining) * 1000)) }
            if ($clock.Elapsed.TotalSeconds -ge $TimeoutSeconds) {
                throw "PostgreSQL readiness timed out after $retries retries: $lastError"
            }
        }
    } finally {
        $env:PGPASSWORD = $previous
        $env:PGCLIENTENCODING = $previousEncoding
        $env:PGCONNECT_TIMEOUT = $previousConnectTimeout
    }
}

function Start-StageDatabase {
    $data = Join-Path $StageControl 'pgdata'
    $passwordFile = Join-Path $StageControl 'init-password'
    if (!(Test-Path -LiteralPath (Join-Path $data 'PG_VERSION'))) {
        # DPAPI is persisted for the scheduled task. initdb needs a temporary plaintext file.
        [IO.File]::WriteAllText($passwordFile, "$bootstrapPassword`n", $StageUtf8)
        try {
            Invoke-StageCommand (Join-Path $pgBin 'initdb.exe') @('-D', $data, '--locale=C',
                '--encoding=UTF8', '--username=stage_bootstrap', '--auth=scram-sha-256',
                "--pwfile=$passwordFile") (Join-Path $run 'postgres-init.log')
        } finally { Remove-Item -LiteralPath $passwordFile }
    }
    $state.postgresPrepared = $true
    Write-StageJson $StageState $state
    $log = Join-Path $run 'postgres-server.log'
    $options = '"-h 127.0.0.1 -p ' + $StagePgPort + ' -c shared_buffers=128MB"'
    $pg = Start-Process -FilePath (Join-Path $pgBin 'pg_ctl.exe') -WorkingDirectory $StageControl `
        -ArgumentList @('start', '-D', "`"$data`"", '-l', "`"$log`"", '-o', $options, '-w', '-t', '60') `
        -WindowStyle Hidden -RedirectStandardOutput (Join-Path $run 'postgres-start.stdout.log') `
        -RedirectStandardError (Join-Path $run 'postgres-start.stderr.log') -PassThru
    if (!$pg.WaitForExit(70000) -or $pg.ExitCode -ne 0) { throw "Stage PostgreSQL failed to start. See $log" }
    Wait-StageDatabaseReady
    $identity = Invoke-StageSql postgres @('-tAc', 'show data_directory')
    if ([IO.Path]::GetFullPath($identity) -ne [IO.Path]::GetFullPath($data)) { throw 'PostgreSQL data directory mismatch' }
}

function Reset-StageDatabase {
    foreach ($role in @('cretas_user', 'smartbi_user')) {
        if (!(Invoke-StageSql postgres @('-tAc', "SELECT 1 FROM pg_roles WHERE rolname='$role'"))) {
            Invoke-StageSql postgres @('-q', '-c', "CREATE ROLE $role LOGIN")
        }
        $password = if ($role -eq 'cretas_user') { $appPassword } else { $smartPassword }
        # Passwords are random base64. Send via stdin to keep them out of process arguments.
        Invoke-StageSql postgres @('-q', '-f', '-') "ALTER ROLE $role PASSWORD '$password';"
    }
    foreach ($database in @('cretas_stage_db', 'smartbi_stage_db')) {
        $owner = if ($database -eq 'cretas_stage_db') { 'cretas_user' } else { 'smartbi_user' }
        Invoke-StageSql postgres @('-q', '-c', "DROP DATABASE IF EXISTS $database WITH (FORCE)")
        Invoke-StageSql postgres @('-q', '-c', "CREATE DATABASE $database OWNER $owner")
        Invoke-StageSql $database @('-q', '-c', 'CREATE EXTENSION IF NOT EXISTS vector; CREATE EXTENSION IF NOT EXISTS pgcrypto; CREATE EXTENSION IF NOT EXISTS pg_trgm')
    }
}

function Initialize-StageJavaSchema {
    $baseline = Join-Path $StageRoot 'ops/db-baseline/prod-schema-baseline.sql'
    $sql = [IO.File]::ReadAllText($baseline)
    $version = [regex]::Match($sql, '(?m)^-- [^\r\n]*flyway_schema_history[^\r\n]*: ([0-9.]+)').Groups[1].Value
    if (!$version -or [regex]::Matches($sql, '(?m)^CREATE SCHEMA public;\r?$').Count -ne 1) {
        throw 'Unrecognized Java schema-only baseline'
    }
    $seedFile = Join-Path $run 'java-baseline.sql'
    [IO.File]::WriteAllText($seedFile, ($sql -replace '(?m)^CREATE SCHEMA public;\r?$', ''), $StageUtf8)
    Invoke-StageSql cretas_stage_db @('-q', '-c', 'SET ROLE cretas_user', '-f', $seedFile,
        '-c', 'DROP TABLE public.flyway_schema_history') *> (Join-Path $run 'java-baseline.log')
    $version
}

function Initialize-StageSmartBi {
    $dir = Join-Path $StageRoot 'backend/python/smartbi/database/migrations'
    $bootstrap = Get-StageSetting CRETAS_STAGE_SMARTBI_BASELINE
    $database = 'smartbi_stage_db'
    if ($bootstrap) {
        # Offline schema + runner metadata only. No business rows are part of this input.
        $offlineSchema = [IO.File]::ReadAllText($bootstrap)
        if ($offlineSchema -match '(?im)^\s*(COPY\b|\\c(?:onnect)?\s|INSERT\s+INTO\s+(?!(?:public\.)?smartbi_migrations\b))') {
            throw 'SmartBI baseline contains data loading or changes its database connection'
        }
        Invoke-StageSql $database @('-q', '-f', $bootstrap) *> (Join-Path $run 'smartbi-baseline.log')
    } else {
        $args = @('-q', '-f', (Join-Path $StageRoot 'database/postgres_smartbi_ddl.sql'))
        # These pre-runner schema files are dependencies of the first V migrations.
        $legacy = @('20260408_smartbi_restaurant_dynamic.sql', '20260408_smartbi_restaurant_bom_layer23.sql',
            '20260408_restaurant_reviews.sql', '2026_04_23_field_registry.sql', '2026_04_28_silver_dimensions.sql',
            '2026_04_24_silver_restaurant_ops.sql', '2026_04_24_gold_restaurant_ops.sql',
            '2026_04_24_recipe_product_source_pk.sql',
            '2026_04_29_silver_facts.sql', '2026_05_05_gold_aggregations.sql', '2026_05_20_silver_cost.sql',
            '2026_05_25_agg_discount.sql', '2026_05_27_agent_layer.sql', 'create_dashboard_layouts.sql')
        foreach ($name in $legacy) { $args += @('-f', (Join-Path $dir $name)) }
        foreach ($name in @('database/create_smart_bi_finance_data_pg.sql', 'database/create_smart_bi_query_templates_pg.sql')) {
            $args += @('-f', (Join-Path $StageRoot $name))
        }
        $javaSchema = [IO.File]::ReadAllText((Join-Path $StageRoot 'ops/db-baseline/prod-schema-baseline.sql'))
        $workerDdl = [regex]::Match($javaSchema, '(?ms)^CREATE TABLE public\.worker_daily_efficiency \(.*?^\);').Value
        if (!$workerDdl) { throw 'Missing worker daily efficiency bootstrap DDL' }
        $args += @('-c', $workerDdl)
        $trackingSql = [IO.File]::ReadAllText((Join-Path $StageRoot 'backend/java/cretas-api/scripts/migration_20260130_efficiency_tracking_tables.sql'))
        $recording = [regex]::Match($trackingSql, '(?ms)^CREATE TABLE IF NOT EXISTS recording_analysis_tasks \(.*?^\)').Value
        if (!$recording) { throw 'Missing legacy recording-analysis table definition' }
        $recording = $recording -replace " COMMENT '[^']*'", '' -replace '\bDATETIME\b', 'TIMESTAMP'
        $recording = $recording -replace '(?m)^\s*INDEX [^\r\n]+\r?\n', ''
        $recording = $recording -replace ',\s*\)$', ');'
        $recordingFile = Join-Path $run 'smartbi-recording-schema.sql'
        [IO.File]::WriteAllText($recordingFile, $recording, $StageUtf8)
        $args += @('-f', $recordingFile)
        $args += @('-f', (Join-Path $StageRoot 'backend/java/cretas-api/src/main/resources/db/flyway/V20260418_02__smart_bi_llm_usage.sql'))
        Invoke-StageSql $database $args *> (Join-Path $run 'smartbi-baseline.log')
        $clientDdl = Join-Path $run 'smartbi-client-schema.sql'
        $legacyEnvironment = $env:PYTHONPATH
        $previousUtf8 = $env:PYTHONUTF8
        try {
            $env:PYTHONPATH = Join-Path $StageRoot 'backend/python'
            $env:PYTHONUTF8 = '1'
            Invoke-StageCommand $pythonExe @((Join-Path $PSScriptRoot 'client-schema.py'), $clientDdl) (Join-Path $run 'smartbi-client-schema.log')
        } finally {
            $env:PYTHONPATH = $legacyEnvironment
            $env:PYTHONUTF8 = $previousUtf8
        }
        Invoke-StageSql $database @('-q', '-f', $clientDdl) *>> (Join-Path $run 'smartbi-baseline.log')
    }
    $tracker = Join-Path $dir 'V20260507_01__smartbi_migrations_tracker.sql'
    Invoke-StageSql $database @('-q', '-f', $tracker) *> (Join-Path $run 'smartbi-tracker.log')
    $sharedLinks = Join-Path $StageEvidence 'baseline/smartbi-legacy-shared-links.sql'
    if (!$bootstrap -and (Test-Path -LiteralPath $sharedLinks)) {
        $ddl = [IO.File]::ReadAllText($sharedLinks)
        if ($ddl -notmatch '(?m)^CREATE TABLE public\.smart_bi_shared_links\b' -or
            $ddl -match '(?im)^\s*(-- Data for Name:|COPY\b|INSERT\s+INTO\b|CREATE POLICY\b|\\c(?:onnect)?\s)') {
            throw 'Expected the schema-only, pre-policy shared-links baseline'
        }
        Invoke-StageSql $database @('-q', '-f', $sharedLinks) *> (Join-Path $run 'smartbi-legacy-shared-links.log')
    }
    $version = Invoke-StageSmartBiMigrations $dir
    # These standalone production SQL files are outside the V* runner. Run
    # after the base schema and V migrations, including for offline baselines.
    foreach ($name in @('database/create_smart_bi_share_tokens.sql', 'database/smartbi_retry_migration.sql')) {
        $file = Join-Path $StageRoot $name
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing SmartBI SQL: $name" }
        if ($name -eq 'database/smartbi_retry_migration.sql') {
            # Apply only the original add-column statement. Production retained the
            # unique constraint as verified 11-29; do not run the data repair either.
            $source = [IO.File]::ReadAllText($file)
            $parts = [regex]::Match($source, '(?s)\A\s*-- SmartBI Upload Reliability \+ Retry Migration\s*-- Run on smartbi_db \(both local and remote\)\s*-- Step 1: Add new columns to smart_bi_pg_excel_uploads\s*(ALTER TABLE smart_bi_pg_excel_uploads\s+ADD COLUMN IF NOT EXISTS stored_file_path VARCHAR\(500\),\s+ADD COLUMN IF NOT EXISTS retry_count INTEGER DEFAULT 0,\s+ADD COLUMN IF NOT EXISTS last_error TEXT;)\s*-- Step 2: Drop problematic unique constraint \(causes duplicate column name failures\)\s*ALTER TABLE smart_bi_pg_field_definitions DROP CONSTRAINT IF EXISTS uk_pg_field_upload_name;\s*-- Step 3: Fix stuck PARSING records that have 0 data rows\s*UPDATE smart_bi_pg_excel_uploads\b.*;\s*\z')
            if (!$parts.Success) { throw 'SmartBI retry migration changed; review production alignment before applying' }
            Add-Content -LiteralPath (Join-Path $run 'smartbi-standalone.log') -Value 'Skipping constraint drop and data repair: align with production verification 11-29.'
            Invoke-StageSql $database @('-q', '-f', '-') $parts.Groups[1].Value *>> (Join-Path $run 'smartbi-standalone.log')
        } else {
            Invoke-StageSql $database @('-q', '-f', $file) *>> (Join-Path $run 'smartbi-standalone.log')
        }
    }
    Invoke-StageSql $database @('-q', '-c', 'GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO smartbi_user; GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO smartbi_user')
    Assert-StageSmartBiSchema
    $version
}

function Assert-StageSmartBiSchema {
    $sql = @'
SELECT required.item
FROM (VALUES
    ('table public.smart_bi_pg_excel_uploads', to_regclass('public.smart_bi_pg_excel_uploads') IS NOT NULL),
    ('table public.smart_bi_pg_field_definitions', to_regclass('public.smart_bi_pg_field_definitions') IS NOT NULL),
    ('table public.smart_bi_dynamic_data', to_regclass('public.smart_bi_dynamic_data') IS NOT NULL),
    ('table public.smart_bi_share_tokens', to_regclass('public.smart_bi_share_tokens') IS NOT NULL),
    ('column public.smart_bi_pg_excel_uploads.stored_file_path', EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='smart_bi_pg_excel_uploads' AND column_name='stored_file_path')),
    ('column public.smart_bi_pg_excel_uploads.retry_count', EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='smart_bi_pg_excel_uploads' AND column_name='retry_count')),
    ('column public.smart_bi_pg_excel_uploads.last_error', EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='smart_bi_pg_excel_uploads' AND column_name='last_error')),
    ('constraint public.smart_bi_pg_field_definitions.uk_pg_field_upload_name', EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid=to_regclass('public.smart_bi_pg_field_definitions') AND conname='uk_pg_field_upload_name' AND contype='u'))
) AS required(item, present)
WHERE NOT required.present
ORDER BY required.item;
'@
    $missing = @(Invoke-StageSql smartbi_stage_db @('-tA', '-c', $sql) | Where-Object { $_ -and $_.Trim() })
    if ($missing.Count) { throw "SmartBI schema missing: $($missing -join ', ')" }
}

function Invoke-StageSmartBiMigrations($dir) {
    $database = 'smartbi_stage_db'
    $files = @(Get-ChildItem -LiteralPath $dir -Filter 'V*.sql' -File | Sort-Object Name -CaseSensitive)
    if (!$files.Count) { throw 'No SmartBI migrations found' }
    # The July weather seed refers to the benchmark tables first checked into
    # the October migration. On a new database the prerequisite must run first.
    $benchmark = $files | Where-Object Name -eq 'V20261004_05__external_benchmarks.sql'
    if ($benchmark -and ($files.Name -contains 'V20260709_03__demo_rest_weather_seed.sql')) {
        $files = @(foreach ($file in $files) {
            if ($file.Name -eq 'V20260709_03__demo_rest_weather_seed.sql') { $benchmark }
            if ($file.Name -ne $benchmark.Name) { $file }
        })
    }
    # Native equivalent of apply-smartbi-migrations.sh: lexical order, filename
    # identity, SHA-256 and transactional SQL+tracker insert. No broad backfill.
    $migrationLog = Join-Path $run 'smartbi-migrations.log'
    $plan = [Collections.Generic.List[string]]::new()
    foreach ($file in $files) {
        if ($file.Name -cnotmatch '^(V\d{8}_\d{2})__[a-zA-Z0-9_.-]+\.sql$') {
            throw "Unsupported SmartBI migration name: $($file.Name)"
        }
        $version = $Matches[1]
        # Git Bash's Linux deployment hashes LF checkout bytes. Normalize only
        # git checkout CRLF here so the same tracker works on Windows.
        $source = [IO.File]::ReadAllText($file.FullName).Replace("`r`n", "`n")
        $hash = [Security.Cryptography.SHA256]::Create()
        try { $checksum = [BitConverter]::ToString($hash.ComputeHash($StageUtf8.GetBytes($source))).Replace('-', '').ToLowerInvariant() }
        finally { $hash.Dispose() }
        $plan.Add("SELECT EXISTS (SELECT 1 FROM smartbi_migrations WHERE filename='$($file.Name)') AS present, NOT EXISTS (SELECT 1 FROM smartbi_migrations WHERE filename='$($file.Name)' AND checksum <> '$checksum') AS valid \gset")
        $plan.Add('\if :valid')
        $plan.Add('\else')
        $plan.Add("\echo SmartBI checksum mismatch: $($file.Name)")
        $plan.Add('DO $$ BEGIN RAISE EXCEPTION ''SmartBI migration checksum mismatch''; END $$;')
        $plan.Add('\endif')
        $plan.Add('\if :present')
        $plan.Add('\else')
        $plan.Add("\echo Applying $($file.Name)")
        $plan.Add('BEGIN;')
        $record = "INSERT INTO smartbi_migrations (filename, version, checksum) VALUES ('$($file.Name)', '$version', '$checksum')"
        $plan.Add("\i '$($file.FullName.Replace('\', '/'))'")
        $plan.Add("$record;")
        $plan.Add('COMMIT;')
        $plan.Add('DISCARD ALL;')
        $plan.Add('\endif')
    }
    $planFile = Join-Path $run 'smartbi-migration-plan.sql'
    [IO.File]::WriteAllLines($planFile, $plan, $StageUtf8)
    try { Invoke-StageSql $database @('-q', '-f', $planFile) *> $migrationLog }
    catch { throw "SmartBI migration failed. See $migrationLog" }
    Invoke-StageSql $database @('-q', '-c',
        'GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO smartbi_user; GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO smartbi_user')
    Invoke-StageSql $database @('-tAc', 'SELECT max(version) FROM smartbi_migrations')
}

function Convert-StageFixtureBatchStatuses([string]$Fixture) {
    # The historical F006 fixture predates MaterialBatchStatus.AVAILABLE.
    # Restrict the adaptation to its eight known synthetic batch rows.
    $pattern = "(?m)^(\s*\('MB-F006-TEST-(\d{3})'[^\r\n]*?)'ACTIVE'(, v_wh_(?:log|wks),[^\r\n]*)$"
    $matches = [regex]::Matches($Fixture, $pattern)
    $ids = @($matches | ForEach-Object { $_.Groups[2].Value } | Sort-Object -Unique)
    if ($matches.Count -ne 8 -or ($ids -join ',') -cne '001,002,003,004,005,006,007,008') {
        throw 'F006 material batch fixture changed; refusing status adaptation'
    }
    [regex]::Replace($Fixture, $pattern, '$1''AVAILABLE''$3')
}

function Initialize-StageSeed {
    $fixturePath = Join-Path $StageRoot 'backend/java/cretas-api/src/main/resources/db/flyway/V20260603_01__seed_f006_test_data.sql'
    $fixture = [IO.File]::ReadAllText($fixturePath)
    $oldGuard = "IF current_database() <> 'cretas_db' THEN"
    if ([regex]::Matches($fixture, [regex]::Escape($oldGuard)).Count -ne 1) {
        throw 'F006 test-fixture database guard changed'
    }
    $fixture = $fixture.Replace($oldGuard, "IF current_database() <> 'cretas_stage_db' THEN")
    $fixture = Convert-StageFixtureBatchStatuses $fixture
    # This historical fixture predates main_category becoming required.
    $fixture = $fixture.Replace('min_stock, max_stock, is_abaca_packaging, created_at, updated_at',
        'min_stock, max_stock, is_abaca_packaging, main_category, created_at, updated_at')
    $fixture = $fixture.Replace('500,   false, v_now, v_now', '500,   false, U&''\8F85\6599'', v_now, v_now')
    $fixture = $fixture.Replace('10000, false, v_now, v_now', '10000, false, U&''\5305\6750'', v_now, v_now')
    $fixture = $fixture.Replace('unit_price, tax_rate, received_quantity)', 'unit_price, tax_rate, received_quantity, price_unit)')
    $fixture = $fixture -replace "(?m)(^\s+SELECT 'PO-F006-TEST-\d+'[^\r\n]*, '(kg|[^']+)', \d+\.\d+, \d+\.\d+, \d+)\r?$", '$1, ''$2'''
    $fixtureFile = Join-Path $run 'f006-fixture.sql'
    [IO.File]::WriteAllText($fixtureFile, $fixture, $StageUtf8)
    $password = Get-StageSecret 'f006'
    $finalize = "UPDATE users SET password_hash=crypt('$password', gen_salt('bf', 10)) WHERE factory_id='F006';"
    Invoke-StageSql cretas_stage_db @('-q', '--single-transaction', '-f', (Join-Path $PSScriptRoot 'seed.sql'),
        '-f', $fixtureFile, '-f', (Join-Path $PSScriptRoot 'seed-workflow.sql'), '-f', '-') $finalize *> (Join-Path $run 'f006-seed.log')
    $counts = [ordered]@{}
    foreach ($table in @('users', 'customers', 'suppliers', 'product_types', 'raw_material_types', 'factory_warehouses',
        'bom_recipes', 'material_batches', 'purchase_orders', 'sales_orders', 'work_processes', 'product_work_processes')) {
        $counts[$table] = [int](Invoke-StageSql cretas_stage_db @('-tAc', "SELECT count(*) FROM $table WHERE factory_id='F006'"))
        if (!$counts[$table]) { throw "F006 fixture has no rows in $table" }
    }
    $counts
}
