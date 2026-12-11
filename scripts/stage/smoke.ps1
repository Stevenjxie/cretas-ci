[CmdletBinding()]
param([ValidatePattern('^[a-fA-F0-9]{40}$')][string]$Sha)

. (Join-Path $PSScriptRoot 'common.ps1')
$lock = Enter-StageLock
$acquired = $false
$timer = [Diagnostics.Stopwatch]::StartNew()
$result = 2
$report = [ordered]@{ sha = $Sha; status = 2; executed = 0; health = [ordered]@{}; reason = $null }
$previousPassword = $env:STAGE_SMOKE_PASSWORD
try {
    try { $acquired = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $acquired = $true }
    if (!$acquired) { throw 'Stage is busy' }
    $state = Get-StageState
    if (!$Sha -and $state) { $Sha = $state.sha }
    if (!$Sha -and (Test-Path -LiteralPath $StageRoot)) {
        $Sha = & git -C $StageRoot rev-parse HEAD
    }
    if ($Sha -cnotmatch '^[a-f0-9]{40}$') { throw 'No exact stage SHA to measure' }
    $report.sha = $Sha
    $run = Join-Path $StageEvidence $Sha
    $shots = Join-Path $run ('shots/' + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ'))
    New-Item -Type Directory -Force $shots | Out-Null
    foreach ($component in $StageHealth.Keys) { $report.health[$component] = Test-StageHealth $component $Sha }
    $missing = @($StageHealth.Keys | Where-Object { !$report.health[$_] })
    if ($missing.Count) { throw "Unreachable stage services: $($missing -join ', ')" }
    if (!$state -or $state.sha -cne $Sha) { throw 'Running stage does not match requested SHA' }
    # A deferred attempt for the same SHA can supersede manifest.json while
    # leaving the previous verified live services in place.
    $manifest = $state.manifest
    if ($manifest.sha -cne $Sha -or $manifest.status -ne 0) { throw 'Stage startup manifest is not green' }
    foreach ($name in $StageHealth.Keys) {
        if (!(Get-StageProcess $state.processes.$name)) { throw "Stage-owned $name process is absent" }
    }
    $python = Invoke-RestMethod -Uri $StageHealth.python -TimeoutSec 4 -MaximumRedirection 0
    # run-python.py writes the router-derived allowed set at startup; missing/unreadable/empty = not measured.
    $allowedFile = Join-Path $run 'ask-allowed-models.json'
    $configuredModels = @()
    if (Test-Path -LiteralPath $allowedFile) {
        try { $configuredModels = @((Get-Content -Raw -LiteralPath $allowedFile | ConvertFrom-Json) | ForEach-Object { "$($_.account)/$($_.model)" }) } catch { $configuredModels = @() }
    }
    $report.askConfiguration = [ordered]@{
        ready = [bool]($manifest.llmConfigured -and $python.llmProvidersReady -eq $true -and $configuredModels.Count -gt 0)
        configuredModels = $configuredModels
        missingEnvironment = @($manifest.askMissingEnvironment | Where-Object { $_ })
        issue = $manifest.askConfigurationIssue
        observations = Join-Path $run 'ask-models.jsonl'
    }
    if (!$report.askConfiguration.ready -and !$report.askConfiguration.issue) {
        $report.askConfiguration.issue = if (!$configuredModels.Count) { 'model_set_unavailable' } else { 'model_router_not_ready' }
    }
    $askConfigPath = Join-Path $shots 'ask-config.json'
    Write-StageJson $askConfigPath $report.askConfiguration
    $env:STAGE_SMOKE_PASSWORD = Get-StageSecret 'f006'
    & node.exe (Join-Path $PSScriptRoot 'smoke.mjs') $StageRoot $shots $askConfigPath *> (Join-Path $shots 'runner.log')
    $nodeExit = $LASTEXITCODE
    $detailPath = Join-Path $shots 'result.json'
    if (!(Test-Path -LiteralPath $detailPath)) { throw "Headed runner produced no result (exit $nodeExit). See $shots" }
    $detail = Get-Content -Raw -LiteralPath $detailPath | ConvertFrom-Json
    if ($nodeExit -notin @(0, 1, 2) -or $detail.status -ne $nodeExit -or $detail.cases.Count -ne 8) {
        throw 'Headed runner result is incomplete'
    }
    $report.executed = @($detail.cases | Where-Object status -in @(0, 1)).Count
    $report.cases = $detail.cases
    $result = if ($nodeExit -eq 0 -and $report.executed -ne 8) { 2 } else { $nodeExit }
} catch {
    $report.reason = $_.Exception.Message
    Write-Host $report.reason
} finally {
    $env:STAGE_SMOKE_PASSWORD = $previousPassword
    if ($shots) {
        $report.status = $result
        $report.shots = $shots
        $report.durationSeconds = [math]::Round($timer.Elapsed.TotalSeconds, 1)
        Write-StageJson (Join-Path $run 'smoke.json') $report
        Write-Host "SMOKE_EXIT=$result SMOKE_EXECUTED=$($report.executed) SHOTS=$shots"
    }
    if ($acquired) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
exit $result
