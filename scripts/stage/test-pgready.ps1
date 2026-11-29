$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'database.ps1')
$pgBin = 'fake-bin'
$StagePgPort = 15436
$bootstrapPassword = 'fixture-only'
$run = Join-Path ([IO.Path]::GetTempPath()) ("stage-pgready-test-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $run | Out-Null

function Join-Path {
    param($Path, $ChildPath)
    if ($Path -eq 'fake-bin' -and $ChildPath -eq 'pg_isready.exe') { return 'Fake-PgIsReady' }
    if ($Path -eq 'fake-bin' -and $ChildPath -eq 'psql.exe') { return 'Fake-Psql' }
    Microsoft.PowerShell.Management\Join-Path $Path $ChildPath
}
function Fake-PgIsReady { $global:LASTEXITCODE = 0; 'accepting connections' }
function Fake-Psql {
    $script:calls++
    if ($script:scenario -eq 'password') { $global:LASTEXITCODE = 2; Write-Error 'FATAL: password authentication failed'; return }
    if ($script:scenario -eq 'always' -or $script:calls -le 2) { $global:LASTEXITCODE = 2; Write-Error 'FATAL: the database system is in recovery mode'; return }
    $global:LASTEXITCODE = 0
    '1'
}
function Assert-True($Condition, $Message) { if (!$Condition) { throw $Message } }
try {
    $script:scenario = 'eventual'; $script:calls = 0
    Wait-StageDatabaseReady -TimeoutSeconds 1 -RetrySeconds 0
    Assert-True ($script:calls -eq 3) "expected 3 psql attempts, got $script:calls"
    Assert-True ((Get-Content (Join-Path $run 'postgres-ready.log') -Raw) -match 'ready; retries=2') 'missing retry count'
    Write-Output 'PASS recovery twice then success'

    $script:scenario = 'always'; $script:calls = 0; $message = ''
    try { Wait-StageDatabaseReady -TimeoutSeconds 0 -RetrySeconds 0 } catch { $message = $_.Exception.Message }
    Assert-True ($message -match 'timed out.*in recovery mode') "timeout lost original error: $message"
    Assert-True ($script:calls -eq 1) 'timeout did not fail'
    Write-Output 'PASS recovery timeout retains error'

    $script:scenario = 'password'; $script:calls = 0; $message = ''
    try { Wait-StageDatabaseReady -TimeoutSeconds 1 -RetrySeconds 0 } catch { $message = $_.Exception.Message }
    Assert-True ($message -match 'password authentication failed') "password error lost: $message"
    Assert-True ($script:calls -eq 1) "password error retried $script:calls times"
    Write-Output 'PASS password failure is immediate'

    $source = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'database.ps1'))
    $start = [regex]::Match($source, '(?s)function Start-StageDatabase \{(.*?)\n\}').Groups[1].Value
    Assert-True ($start -match '(?s)WaitForExit.*Wait-StageDatabaseReady\s+\$identity = Invoke-StageSql') 'startup does not call readiness before identity SQL'
    Write-Output 'PASS startup wiring'
    Write-Output '4 tests passed'
} finally {
    Remove-Item -LiteralPath $run -Recurse -Force
}
