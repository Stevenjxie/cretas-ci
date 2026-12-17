[CmdletBinding()]
param([ValidatePattern('^[0-9a-f]{40}$')][string]$Sha)
. "$PSScriptRoot/stage-local.ps1"
$rc = 2
try {
    $state = Get-StageState
    $decisionModel = if ($state.decisionModel) { $state.decisionModel } else { 'none' }
    $counter = Join-Path $StageControl 'decision-calls.sqlite3'
    $pythonExe = Get-StageSetting CRETAS_STAGE_PYTHON
    if (!$pythonExe) { $pythonExe = (Get-Command python.exe).Source }
    $count = & $pythonExe "$PSScriptRoot/decision-check.py" count $counter
    if ($LASTEXITCODE -ne 0) { $count = 'unknown' }
    Write-Host "stage decision model=$decisionModel callsToday=$count/60"
    Write-Host 'Up to 6 reservations per turn (shortlist, purpose, write-purpose, intent, act, read_set). SmartBI upload auto-select shares the 60/day limit.'
    $expected = Get-Content -Raw $receipt | ConvertFrom-Json
    if (!$Sha) { $Sha = $expected.sha }
    Write-Host "expected=$Sha running=$($state.sha)"
    $listeners = Get-NetTCPConnection -State Listen
    $bad = !$state -or $state.sha -cne $Sha -or $expected.sha -cne $Sha
    foreach ($name in $StagePorts.Keys) {
        $port = $StagePorts[$name]
        $timer = [Diagnostics.Stopwatch]::StartNew()
        $probes = 0
        $componentListeners = $listeners
        while ($true) {
            $process = if ($state.processes.$name) { Get-StageProcess $state.processes.$name }
            $owners = @($componentListeners | Where-Object LocalPort -eq $port)
            $owned = $process -and $owners.Count -eq 1 -and $owners[0].LocalAddress -eq '127.0.0.1' -and
                $owners[0].OwningProcess -eq $process.Id
            $healthy = $false
            if (!$owned) { break }
            # Reserve the full 4s Test-StageHealth timeout within the 60s warmup budget.
            if ($probes -gt 0 -and $timer.Elapsed.TotalSeconds -gt 56) { break }
            $probes++
            $healthy = Test-StageHealth $name $Sha
            if ($healthy -or $name -ne 'python' -or $timer.Elapsed.TotalSeconds + 2 -gt 56) { break }
            Start-Sleep -Seconds 2
            $componentListeners = Get-NetTCPConnection -State Listen
        }
        if ($name -eq 'python') {
            Write-Host "python probes=$probes elapsedMs=$($timer.ElapsedMilliseconds)"
        }
        Write-Host "$name $($StageHealth[$name]) listenerOwned=$owned health=$healthy pid=$($process.Id) RSSMiB=$([int]($process.WorkingSet64/1MB))"
        if (!$healthy) { $bad = $true }
    }
    $redis = Test-StagePort 6379
    $pg = Test-StagePort 15436
    Write-Host "Redis 127.0.0.1:6379/15 listening=$redis PG 127.0.0.1:15436 listening=$pg"
    if ($bad -or !$redis -or !$pg) { exit 1 }
    $rc = 1
    $client = [Net.Sockets.TcpClient]::new()
    try {
        $client.ReceiveTimeout = $client.SendTimeout = 3000
        $client.Connect('127.0.0.1',6379)
        $stream = $client.GetStream()
        $bytes = [Text.Encoding]::ASCII.GetBytes("SELECT 15`r`nPING`r`n")
        $stream.Write($bytes,0,$bytes.Length)
        $reader = [IO.StreamReader]::new($stream)
        if ($reader.ReadLine() -cne '+OK' -or $reader.ReadLine() -cne '+PONG') { exit 1 }
        Write-Host 'Redis DB 15 PONG'
    } finally { $client.Dispose() }
    $rc = 2
    $actual = Get-LocalBuild $Sha
    foreach ($key in 'jarSha256','webSha256','pythonSha256') {
        $match = $actual.$key -ceq $expected.$key -and $state.build.$key -ceq $expected.$key
        Write-Host "$key=$($actual.$key) match=$match"
        if (!$match) { exit 1 }
    }
    $bootstrapPassword = Read-LocalSecret pg-bootstrap
    $env:PGOPTIONS = '-c statement_timeout=5000'
    $rc = 1
    Test-LocalDatabase
    $rc = 2
    $password = Read-LocalSecret f006
    $body = @{ username='f006_admin'; password=$password } | ConvertTo-Json
    $options = @{ TimeoutSec=20; MaximumRedirection=0; NoProxy=$true; SkipHttpErrorCheck=$true }
    $origin = 'http://127.0.0.1:13010/api/mobile'
    $rc = 1
    $login = Invoke-RestMethod @options -Uri "$origin/auth/unified-login" -Method Post -ContentType 'application/json' -Body $body -StatusCodeVariable code
    $token = $login.data.accessToken
    if (!$token) { $token = $login.data.token }
    $ok = $code -eq 200 -and $login.success -eq $true -and $login.data.factoryId -ceq 'F006' -and !!$token
    Write-Host "Stage login HTTP $code F006=$ok"
    if (!$ok) { exit 1 }
    $result = Invoke-RestMethod @options -Uri "$origin/F006/ai/agent/rules" -Headers @{ Authorization="Bearer $token" } -StatusCodeVariable code
    Write-Host "GET /api/mobile/F006/ai/agent/rules HTTP $code success=$($result.success)"
    if ($code -ne 200 -or $result.success -ne $true) { exit 1 }
    exit 0
} catch {
    # Never emit API responses, headers or credentials.
    Write-Host "Stage check failed at line $($_.InvocationInfo.ScriptLineNumber) ($($_.Exception.GetType().Name))"
    exit $rc
}
