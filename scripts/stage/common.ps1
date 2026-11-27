$ErrorActionPreference = 'Stop'
# Native tools are checked by exit code. PostgreSQL emits normal NOTICEs on stderr.
$PSNativeCommandUseErrorActionPreference = $false
$StageRoot = 'C:/Users/Steve/cretas-stage'
$StageControl = 'C:/Users/Steve/cretas-stage-control'
$StageEvidence = 'D:/Temp/stage'
$StagePgPort = 15436
$StagePorts = [ordered]@{ java = 11010; python = 18083; web = 13010 }
$StageHealth = [ordered]@{
    java = 'http://127.0.0.1:11010/api/mobile/health'
    python = 'http://127.0.0.1:18083/health'
    web = 'http://127.0.0.1:13010/_stage/health'
}
$StageState = Join-Path $StageControl 'runtime.json'
$StageUtf8 = [Text.UTF8Encoding]::new($false)

function Write-StageJson($Path, $Value) {
    $temporary = "$Path.$PID.tmp"
    [IO.File]::WriteAllText($temporary, ($Value | ConvertTo-Json -Depth 12), $StageUtf8)
    if (Test-Path -LiteralPath $Path) {
        $backup = "$Path.$PID.previous"
        [IO.File]::Replace($temporary, $Path, $backup)
        Remove-Item -LiteralPath $backup
    } else {
        [IO.File]::Move($temporary, $Path)
    }
}

function Enter-StageLock {
    New-Item -Type Directory -Force $StageControl, $StageEvidence | Out-Null
    [Threading.Mutex]::new($false, 'Global\CretasLocalStage')
}

function Invoke-StageCommand($Program, [string[]]$Arguments, $Log) {
    & $Program @Arguments *> $Log
    if ($LASTEXITCODE -ne 0) { throw "Command failed ($LASTEXITCODE). See $Log" }
}

function Get-StageSetting($Name) {
    $value = [Environment]::GetEnvironmentVariable($Name, 'Process')
    if (!$value) { $value = [Environment]::GetEnvironmentVariable($Name, 'User') }
    $value
}

function Get-StageSecret($Name) {
    $path = Join-Path $StageControl "$Name.dpapi"
    if (!(Test-Path -LiteralPath $path)) {
        $bytes = New-Object byte[] 48
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $secret = ConvertTo-SecureString ([Convert]::ToBase64String($bytes)) -AsPlainText -Force
        [IO.File]::WriteAllText($path, ($secret | ConvertFrom-SecureString))
    }
    [Net.NetworkCredential]::new('', (Get-Content -Raw -LiteralPath $path | ConvertTo-SecureString)).Password
}

function Test-StagePort($Port) {
    $client = [Net.Sockets.TcpClient]::new()
    try {
        $connect = $client.ConnectAsync('127.0.0.1', $Port)
        $connect.Wait(500) -and $client.Connected
    } catch { $false } finally { $client.Dispose() }
}

function Test-StageHealth($Component, $Sha) {
    try {
        $reply = Invoke-RestMethod -Uri $StageHealth[$Component] -TimeoutSec 4 -MaximumRedirection 0
        switch ($Component) {
            web { $reply.sha -eq $Sha }
            python { $reply.service -eq 'python-services' -and $reply.status -eq 'healthy' -and $reply.postgres -eq 'connected' }
            java { $reply.success -eq $true -or $reply.status -in @('ok', 'healthy', 'up') }
        }
    } catch { $false }
}

function Get-StageState {
    if (Test-Path -LiteralPath $StageState) {
        Get-Content -Raw -LiteralPath $StageState | ConvertFrom-Json
    }
}

function Get-StageProcess($Entry) {
    $process = Get-Process -Id $Entry.pid -ErrorAction SilentlyContinue
    if ($process -and $process.StartTime.ToUniversalTime().Ticks.ToString() -eq $Entry.started -and $process.Path -eq $Entry.exe) {
        $process
    }
}

function Start-StageProcess($Name, $Executable, [string[]]$Arguments, $Working, $Run, $State, $Environment = @{}) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $Executable
    # All stage command arguments are controlled literals or paths. Quoted
    # Windows arguments cannot end in a backslash or contain an embedded quote.
    $info.Arguments = ($Arguments | ForEach-Object {
        if ($_ -match '["\r\n]|\\$') { throw 'Invalid stage process argument' }
        '"{0}"' -f $_
    }) -join ' '
    $info.WorkingDirectory = $Working
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    foreach ($key in @($info.EnvironmentVariables.Keys)) {
        if ($key -match '^(SPRING_|VITE_|PG|POSTGRES_|FOOD_KB_|DB_|JWT_|CRETAS_|JAVA_TOOL_OPTIONS$|JDK_JAVA_OPTIONS$|_JAVA_OPTIONS$|PYTHON|UVICORN_|SMARTBI_|REDIS|LLM_|DASHSCOPE_|OPENAI_|ANTHROPIC_|AWS_|OSS_|ALIYUN_|HTTP_PROXY$|HTTPS_PROXY$|ALL_PROXY$)') {
            $info.EnvironmentVariables.Remove($key)
        }
    }
    foreach ($key in $Environment.Keys) { $info.EnvironmentVariables[$key] = [string]$Environment[$key] }
    # Use PowerShell as a log supervisor so redirected handles remain valid after up exits.
    $info.EnvironmentVariables['STAGE_CHILD_EXE'] = $info.FileName
    $info.EnvironmentVariables['STAGE_CHILD_ARGS'] = $info.Arguments
    $info.EnvironmentVariables['STAGE_CHILD_OUT'] = Join-Path $Run "$Name.stdout.log"
    $info.EnvironmentVariables['STAGE_CHILD_ERR'] = Join-Path $Run "$Name.stderr.log"
    $info.EnvironmentVariables['STAGE_CHILD_PID_FILE'] = Join-Path $Run "$Name.pid"
    Remove-Item -LiteralPath $info.EnvironmentVariables['STAGE_CHILD_PID_FILE'] -ErrorAction SilentlyContinue
    $info.FileName = (Get-Command powershell.exe).Source
    $info.Arguments = '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + (Join-Path $PSScriptRoot 'process.ps1') + '"'
    $supervisor = [Diagnostics.Process]::Start($info)
    $State.processes[$Name] = @{ pid = $supervisor.Id; started = $supervisor.StartTime.ToUniversalTime().Ticks.ToString(); exe = $supervisor.Path }
    Write-StageJson $StageState $State
}

function Stop-StageProcesses {
    $state = Get-StageState
    if (!$state) { return }
    foreach ($name in @('web', 'python', 'java', 'postgres')) {
        $entry = $state.processes.$name
        if (!$entry) { continue }
        $process = Get-StageProcess $entry
        if ($process) {
            if ($name -eq 'postgres' -and (Test-StagePort $StagePgPort)) {
                $pgCtl = Join-Path $state.pgBin 'pg_ctl.exe'
                $log = Join-Path $StageEvidence 'postgres-stop.log'
                Invoke-StageCommand $pgCtl @('stop', '-D', (Join-Path $StageControl 'pgdata'), '-m', 'fast', '-w') $log
                if ($process.WaitForExit(15000)) { continue }
            }
            & taskkill.exe /PID $process.Id /T /F *> $null
            if (!$process.WaitForExit(15000)) { throw "Stage $name did not stop" }
        }
    }
    foreach ($port in @($StagePorts.Values) + $StagePgPort) {
        if (Test-StagePort $port) { throw "Port $port still has a listener. Runtime state preserved." }
    }
    Remove-Item -LiteralPath $StageState
}

function Wait-StageComponent($Component, $Sha, $State, $Seconds) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        if (!(Get-StageProcess $State.processes[$Component])) { throw "Stage $Component exited. See its logs." }
        if (Test-StageHealth $Component $Sha) { return }
        Start-Sleep -Seconds 2
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Stage $Component health timed out"
}
