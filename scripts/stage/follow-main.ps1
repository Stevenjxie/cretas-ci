[CmdletBinding()]
param(
    [switch]$Register,
    [switch]$Retry,
    [string]$Repository = (Join-Path $PSScriptRoot '../..')
)

. (Join-Path $PSScriptRoot 'common.ps1')
$taskName = 'CretasLocalStageFollowMain'
$description = 'Cretas local stage: track origin/main and record headed F006 acceptance.'

# The stage scripts need PowerShell 7 (they use `??`); a 5.1 registration broke every run
# 2026-12-12 06:46-09:55. The running pwsh's own path is versioned under WindowsApps
# (Microsoft.PowerShell_7.x.y.0_...) and disappears on the next Store update, so the task
# is registered with a stable launcher instead: the user's App Execution Alias, or a
# machine-wide MSI install.
function Resolve-StableStageHost {
    if ($PSVersionTable.PSVersion.Major -lt 7) {
        throw "Register under PowerShell 7 (pwsh), not $($PSVersionTable.PSVersion): the stage scripts use PowerShell 7 syntax"
    }
    $candidates = @(
        (Join-Path $env:LOCALAPPDATA 'Microsoft\WindowsApps\pwsh.exe'),
        (Join-Path $env:ProgramFiles 'PowerShell\7\pwsh.exe')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    throw "No stable pwsh launcher found (looked at: $($candidates -join '; ')); a versioned WindowsApps path would break on the next update"
}

if ($Register) {
    $hostExe = Resolve-StableStageHost
    $gitDir = & git -C $Repository rev-parse --path-format=absolute --git-common-dir
    if ($LASTEXITCODE) { throw 'Cannot identify repository to follow' }
    $repositoryRoot = Split-Path $gitDir
    $runner = Join-Path $StageControl 'runner'
    New-Item -ItemType Directory -Force $runner | Out-Null
    $existing = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    if ($existing -and $existing.Description -ne $description) { throw 'Scheduled task name belongs to another owner' }
    $lock = Enter-StageLock
    $acquired = $false
    try {
        try { $acquired = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $acquired = $true }
        if (!$acquired) { throw 'Stage is busy' }
        Get-ChildItem -LiteralPath $PSScriptRoot -File | Where-Object Extension -in @('.ps1', '.mjs', '.py', '.sql', '.vbs', '.json') |
            Copy-Item -Destination $runner
        foreach ($required in @('follow-main.ps1', 'follow-main.vbs', 'common.ps1')) {
            if (!(Test-Path -LiteralPath (Join-Path $runner $required))) { throw "Runner is missing $required" }
        }
        $launcher = Join-Path $runner 'follow-main.vbs'
        $script = Join-Path $runner 'follow-main.ps1'
        $action = New-ScheduledTaskAction -Execute "$env:WINDIR\System32\wscript.exe" `
            -Argument "//B //Nologo `"$launcher`" `"$hostExe`" `"$script`" `"$repositoryRoot`"" -WorkingDirectory $runner
        $trigger = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(10) -RepetitionInterval (New-TimeSpan -Minutes 10)
        $principal = New-ScheduledTaskPrincipal -UserId ([Security.Principal.WindowsIdentity]::GetCurrent().Name) `
            -LogonType Interactive -RunLevel Limited
        $settings = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew -StartWhenAvailable `
            -ExecutionTimeLimit (New-TimeSpan -Hours 2) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
        Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Principal $principal `
            -Settings $settings -Description $description -Force | Out-Null
        Get-ScheduledTask -TaskName $taskName | Select-Object TaskName, State
    } finally {
        if ($acquired) { $lock.ReleaseMutex() }
        $lock.Dispose()
    }
    exit 0
}

function Install-StageSource($Sha) {
    # Stage scripts come from the exact SHA under test, never from the runner copy
    # (that copy only refreshes on -Register and drifted two weeks on 2026-12-12).
    # git archive -> zip file -> .NET extract: no pipeline, so no re-encoding of bytes.
    $sourceRoot = Join-Path $StageControl 'runner-src'
    $target = Join-Path $sourceRoot $Sha
    $stage = Join-Path $target 'scripts/stage'
    if (!(Test-Path -LiteralPath (Join-Path $stage 'up.ps1'))) {
        New-Item -ItemType Directory -Force $sourceRoot | Out-Null
        $work = Join-Path $sourceRoot "$Sha.tmp-$PID"
        $zip = "$work.zip"
        try {
            & git -C $Repository archive --format=zip -o $zip $Sha scripts/stage
            if ($LASTEXITCODE) { throw "git archive failed for scripts/stage at $Sha" }
            Add-Type -AssemblyName System.IO.Compression.FileSystem
            [IO.Compression.ZipFile]::ExtractToDirectory($zip, $work)
            if (!(Test-Path -LiteralPath (Join-Path $work 'scripts/stage/up.ps1')) -or
                !(Test-Path -LiteralPath (Join-Path $work 'scripts/stage/smoke.ps1'))) {
                throw "scripts/stage at $Sha has no up.ps1/smoke.ps1"
            }
            if (Test-Path -LiteralPath $target) { Remove-Item -Recurse -Force -LiteralPath $target }
            Move-Item -LiteralPath $work -Destination $target
        } catch {
            throw "Cannot materialize scripts/stage at ${Sha}: $($_.Exception.Message)"
        } finally {
            Remove-Item -Recurse -Force -LiteralPath $work -ErrorAction SilentlyContinue
            Remove-Item -Force -LiteralPath $zip -ErrorAction SilentlyContinue
        }
    }
    # Keep the newest 3 per-SHA dirs (the current one is always the newest after this touch).
    (Get-Item -LiteralPath $target).LastWriteTime = Get-Date
    Get-ChildItem -LiteralPath $sourceRoot -Directory | Sort-Object LastWriteTime -Descending |
        Select-Object -Skip 3 | ForEach-Object {
            try { Remove-Item -Recurse -Force -LiteralPath $_.FullName } catch { Write-Host "prune skipped: $($_.FullName)" }
        }
    return $stage
}

function Add-StageLedger($Phase) {
    $ledger = Join-Path $StageEvidence 'ledger.tsv'
    $ledgerLock = [Threading.Mutex]::new($false, 'Global\CretasLocalStageLedger')
    try {
        try { [void]$ledgerLock.WaitOne() } catch [Threading.AbandonedMutexException] {}
        if (!(Test-Path -LiteralPath $ledger)) {
            [IO.File]::WriteAllText($ledger, "time_utc`tsha`tup`tsmoke`tseconds`tphase`n", $StageUtf8)
        }
        $elapsed = $timer.Elapsed.TotalSeconds.ToString('0.0', [Globalization.CultureInfo]::InvariantCulture)
        $line = @([DateTime]::UtcNow.ToString('o'), $sha, $up, $smoke, $elapsed, $Phase) -join "`t"
        [IO.File]::AppendAllText($ledger, "$line`n", $StageUtf8)
    } finally {
        $ledgerLock.ReleaseMutex()
        $ledgerLock.Dispose()
    }
}

$lock = Enter-StageLock
$acquired = $false
$timer = [Diagnostics.Stopwatch]::StartNew()
$sha = '-'
$up = 2
$smoke = 2
$phase = 'deferred'
$reason = $null
try {
    try { $acquired = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $acquired = $true }
    if (!$acquired) { throw 'Stage is busy' }
    Invoke-StageCommand git @('-C', $Repository, 'fetch', '--no-tags', 'origin', 'refs/heads/main:refs/remotes/origin/main') `
        (Join-Path $StageEvidence 'follow-fetch.log')
    $sha = & git -C $Repository rev-parse --verify refs/remotes/origin/main
    if ($LASTEXITCODE -or $sha -cnotmatch '^[a-f0-9]{40}$') { $sha = '-'; throw 'Cannot resolve origin/main' }
    $decisionPath = Join-Path $StageControl 'follow-result.json'
    $previous = if (Test-Path -LiteralPath $decisionPath) { Get-Content -Raw -LiteralPath $decisionPath | ConvertFrom-Json }
    $state = Get-StageState
    $healthy = $state -and $state.sha -ceq $sha -and !(@($StageHealth.Keys | Where-Object {
        !(Get-StageProcess $state.processes.$_) -or !(Test-StageHealth $_ $sha)
    }).Count)
    $usablePrevious = $previous -and $previous.sha -ceq $sha -and
        (($previous.up -eq 0 -and $healthy -and $previous.date -eq (Get-Date -Format yyyy-MM-dd)) -or $previous.up -eq 1)
    if (!$Retry -and $usablePrevious) {
        $up = $previous.up
        $smoke = $previous.smoke
        $phase = 'unchanged'
    } else {
        # A failure here stays up=2 (not measured) with the reason in the alert; no fallback to runner copies.
        $stageSource = Install-StageSource $sha
        # A power loss or Task Scheduler termination leaves this 2/2 as the last row.
        Add-StageLedger 'running'
        & (Join-Path $stageSource 'up.ps1') -Sha $sha -Repository $Repository
        $up = $LASTEXITCODE
        if ($up -eq 0) {
            & (Join-Path $stageSource 'smoke.ps1') -Sha $sha
            $smoke = $LASTEXITCODE
        }
        $phase = 'completed'
        Write-StageJson $decisionPath @{ sha = $sha; up = $up; smoke = $smoke; date = (Get-Date -Format yyyy-MM-dd) }
    }
} catch {
    $reason = $_.Exception.Message
    Write-Host $reason
} finally {
    try {
        Add-StageLedger $phase
        if ($phase -ne 'unchanged' -and ($up -ne 0 -or $smoke -ne 0)) {
            $outbox = 'C:/Users/Steve/agent-queue/outbox'
            $alertSha = if ($sha -match '^[a-f0-9]{40}$') { $sha } else { 'UNKNOWN' }
            New-Item -ItemType Directory -Force $outbox | Out-Null
            $alert = "# Local stage $alertSha`n`nUTC $([DateTime]::UtcNow.ToString('o'))`n`nup=$up smoke=$smoke phase=$phase`n`n$reason`n`nEvidence: D:/Temp/stage/$alertSha (ledger.tsv records the latest result).`n"
            [IO.File]::WriteAllText((Join-Path $outbox "STAGE-RED-$alertSha.md"), $alert, $StageUtf8)
        }
    } finally {
        if ($acquired) { $lock.ReleaseMutex() }
        $lock.Dispose()
    }
}
if ($up -eq 1 -or $smoke -eq 1) { exit 1 }
if ($up -eq 0 -and $smoke -eq 0) { exit 0 }
exit 2
