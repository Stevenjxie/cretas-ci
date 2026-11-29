param([string]$DatabaseScript = (Join-Path $PSScriptRoot 'database.ps1'))
$ErrorActionPreference = 'Stop'
. $DatabaseScript
$StageRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$StageUtf8 = [Text.UTF8Encoding]::new($false)
$pgBin = if ($env:CRETAS_STAGE_PG_BIN) { $env:CRETAS_STAGE_PG_BIN } else { 'C:/Program Files/PostgreSQL/17/bin' }
$run = Join-Path ([IO.Path]::GetTempPath()) ('smartbi-mig-test-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $run | Out-Null
$StageEvidence = $run
$data = Join-Path $run 'data'
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$listener.Start(); $StagePgPort = $listener.LocalEndpoint.Port; $listener.Stop()
$bootstrapPassword = 'unused-test-password'
$started = $false
function Get-StageSetting($Name) { if ($Name -eq 'CRETAS_STAGE_SMARTBI_BASELINE') { Join-Path $StageRoot 'database/postgres_smartbi_ddl.sql' } }
# Only the unrelated V* runner is stubbed; the standalone SQL and self-check
# execute through the real stage psql function against this disposable cluster.
function Invoke-StageSmartBiMigrations($dir) { 'test-version' }
try {
    & (Join-Path $pgBin 'initdb.exe') -D $data -U stage_bootstrap -A trust -E UTF8 *> (Join-Path $run 'init.log')
    if ($LASTEXITCODE) { throw 'initdb failed' }
    $pg = Start-Process -FilePath (Join-Path $pgBin 'pg_ctl.exe') -ArgumentList @('start', '-D', "`"$data`"", '-l', "`"$(Join-Path $run 'server.log')`"", '-o', "`"-h 127.0.0.1 -p $StagePgPort`"", '-w') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $run 'start.log') -RedirectStandardError (Join-Path $run 'start-error.log') -PassThru
    if (!$pg.WaitForExit(70000) -or $pg.ExitCode -ne 0) { throw 'temporary PostgreSQL failed to start' }
    $started = $true
    Invoke-StageSql postgres @('-q', '-c', 'CREATE ROLE smartbi_user LOGIN', '-c', 'CREATE DATABASE smartbi_stage_db OWNER smartbi_user')
    Invoke-StageSql smartbi_stage_db @('-q', '-f', (Join-Path $StageRoot 'database/postgres_smartbi_ddl.sql'))
    $message = ''
    try { Assert-StageSmartBiSchema } catch { $message = $_.Exception.Message }
    if ($message -notmatch 'last_error' -or $message -notmatch 'smart_bi_share_tokens') { throw "Missing-schema check failed: $message" }
    Write-Output 'PASS missing migration and table fail with names'
    $version = Initialize-StageSmartBi
    if ($version -cne 'test-version') { throw "Unexpected version: $version" }
    Assert-StageSmartBiSchema
    Write-Output 'PASS initialization applies original SQL and schema check'
    $version = Initialize-StageSmartBi
    if ($version -cne 'test-version') { throw 'Second initialization failed' }
    Assert-StageSmartBiSchema
    Write-Output 'PASS repeated initialization is idempotent'
    $constraint = Invoke-StageSql smartbi_stage_db @('-tAc', "SELECT count(*) FROM pg_constraint WHERE conrelid='public.smart_bi_pg_field_definitions'::regclass AND conname='uk_pg_field_upload_name' AND contype='u'")
    if ($constraint.Trim() -ne '1') { throw 'Production unique constraint missing' }
    Write-Output 'PASS retry columns exist and production unique constraint remains'
    Write-Output '4 tests passed'
} finally {
    if ($started) {
        & (Join-Path $pgBin 'pg_ctl.exe') stop -D $data -m fast -w *> (Join-Path $run 'stop.log')
        if ($LASTEXITCODE) { throw "Temporary PostgreSQL stop failed; files retained at $run" }
    }
    Remove-Item -LiteralPath $run -Recurse -Force
}
