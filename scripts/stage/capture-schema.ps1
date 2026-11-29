[CmdletBinding()]
param(
    [ValidateSet('SmartBI', 'Java')][string]$Database = 'SmartBI',
    [switch]$SmartBiLegacySharedLinks
)

. (Join-Path $PSScriptRoot 'common.ps1')
$target = if ($Database -eq 'SmartBI') { 'smartbi_prod_db' } else { 'cretas_prod_db' }
if ($SmartBiLegacySharedLinks -and $Database -ne 'SmartBI') { throw 'The legacy table belongs to SmartBI' }
$hostName = Get-StageSetting CRETAS_PROD_SSH
if (!$hostName) { $hostName = 'root@47.100.235.168' }
if ($hostName -cnotmatch '^[A-Za-z0-9][A-Za-z0-9_.@-]*$') { throw 'Invalid production SSH target' }
$output = Join-Path $StageEvidence 'baseline'
New-Item -ItemType Directory -Force $output | Out-Null
$timestamp = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ')
$path = Join-Path $output $(if ($SmartBiLegacySharedLinks) { 'smartbi-legacy-shared-links.sql' } else { "$target-$timestamp.sql" })
$partial = "$path.$PID.partial"
$log = "$path.$timestamp.stderr.log"

# Follow server-operations' SSH + PostgreSQL peer-authenticated dump path.
# The connection is read-only, the export is streamed directly to this host.
$selection = if ($SmartBiLegacySharedLinks) { '--table=public.smart_bi_shared_links' } else { '--schema=public' }
$remote = "sudo -n -u postgres env PGOPTIONS=-cdefault_transaction_read_only=on pg_dump --schema-only --no-owner --no-privileges --lock-wait-timeout=5s $selection --dbname=$target"
try {
    $dump = Start-Process -FilePath (Get-Command ssh.exe).Source -ArgumentList @('-o', 'BatchMode=yes',
        '-o', 'ConnectTimeout=15', '-o', 'StrictHostKeyChecking=yes', $hostName, $remote) `
        -WindowStyle Hidden -RedirectStandardOutput $partial -RedirectStandardError $log -PassThru -Wait
    if ($dump.ExitCode -ne 0) { throw "Read-only schema export failed ($($dump.ExitCode)). See $log" }
    $sql = [IO.File]::ReadAllText($partial)
    if (!$sql.Contains('PostgreSQL database dump complete') -or $sql -match
        '(?im)^\s*(-- Data for Name:|COPY\b[^\r\n]*\bFROM\s+stdin|INSERT\s+INTO\s+[^\r\n]*\sVALUES\s*\(|SELECT\s+pg_catalog\.setval\s*\()') {
        throw 'Schema export failed the dump footer or data-section check'
    }
    if ($SmartBiLegacySharedLinks) {
        if ($sql -notmatch '(?m)^CREATE TABLE public\.smart_bi_shared_links\b') { throw 'Missing shared-links DDL' }
        $policy = '(?ms)^CREATE POLICY [^\r\n]+? ON public\.smart_bi_shared_links\b.*?;\r?\n'
        $rls = '(?m)^ALTER TABLE (?:ONLY )?public\.smart_bi_shared_links (?:ENABLE|FORCE) ROW LEVEL SECURITY;\r?\n'
        if ([regex]::Matches($sql, $policy).Count -ne 4 -or [regex]::Matches($sql, $rls).Count -lt 1) {
            throw 'Shared-links row security differs from the expected migration boundary'
        }
        [IO.File]::WriteAllText($partial, ($sql -replace $policy, '' -replace $rls, ''), $StageUtf8)
    }
    Move-Item -LiteralPath $partial -Destination $path -Force
    [pscustomobject]@{
        Database = $target
        Path = $path
        Bytes = (Get-Item -LiteralPath $path).Length
        Sha256 = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
    }
} finally {
    if (Test-Path -LiteralPath $partial) { Remove-Item -LiteralPath $partial }
}
