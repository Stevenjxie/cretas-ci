$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'database.ps1')
$path = Join-Path $PSScriptRoot '../../backend/java/cretas-api/src/main/resources/db/flyway/V20260603_01__seed_f006_test_data.sql'
$fixture = [IO.File]::ReadAllText((Resolve-Path -LiteralPath $path))
$converted = Convert-StageFixtureBatchStatuses $fixture
$rows = [regex]::Matches($converted, "(?m)^\s*\('MB-F006-TEST-\d{3}'[^\r\n]*'AVAILABLE'")
if ($rows.Count -ne 8) { throw 'Expected eight AVAILABLE fixture batches' }
if ($converted.Replace("'AVAILABLE'", "'ACTIVE'") -cne $fixture) {
    throw 'Conversion changed unexpected fixture content'
}
foreach ($bad in @(
    $fixture.Replace("'MB-F006-TEST-008'", "'MB-F006-OTHER-008'"),
    $fixture.Replace("'MB-F006-TEST-008'", "'MB-F006-TEST-001'")
)) {
    $rejected = $false
    try { Convert-StageFixtureBatchStatuses $bad | Out-Null }
    catch { $rejected = $_.Exception.Message -eq 'F006 material batch fixture changed; refusing status adaptation' }
    if (!$rejected) { throw 'Changed fixture was not rejected' }
}
Write-Host 'Fixture conversion: positive and two negative controls passed'
