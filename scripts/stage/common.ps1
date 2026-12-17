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

function Get-StageMavenCount {
    @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object CommandLine -match 'org\.codehaus\.plexus\.classworlds\.launcher\.Launcher').Count
}

function Get-StageBuildIdentity($Sha) {
    $target = Join-Path $StageRoot 'backend/java/cretas-api/target'
    $dist = Join-Path $StageRoot 'web-admin/dist'
    if (!(Test-Path -LiteralPath (Join-Path $dist 'index.html')) -or !(Test-Path -LiteralPath $target)) { return }
    $jars = @(Get-ChildItem -LiteralPath $target -Filter '*.jar' -File |
        Where-Object Name -notmatch '(-sources|-javadoc|-tests)\.jar$')
    if ($jars.Count -ne 1) { return }
    $webFiles = @(Get-ChildItem -LiteralPath $dist -Recurse -File | Sort-Object FullName | ForEach-Object {
        "$($_.FullName.Substring($dist.Length + 1))=$((Get-FileHash -LiteralPath $_.FullName).Hash)"
    })
    $digest = [Security.Cryptography.SHA256]::Create()
    try { $webHash = [BitConverter]::ToString($digest.ComputeHash($StageUtf8.GetBytes(($webFiles -join "`n")))).Replace('-', '') }
    finally { $digest.Dispose() }
    [pscustomobject]@{ sha = $Sha; jar = $jars[0].FullName; jarSha256 = (Get-FileHash -LiteralPath $jars[0].FullName).Hash; webSha256 = $webHash }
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
    # All stage command arguments are controlled literals or paths. Quoted
    # Windows arguments cannot end in a backslash or contain an embedded quote.
    $argumentLine = ($Arguments | ForEach-Object {
        if ($_ -match '["\r\n]|\\$') { throw 'Invalid stage process argument' }
        '"{0}"' -f $_
    }) -join ' '
    $childEnvironment = @{}
    foreach ($key in [Environment]::GetEnvironmentVariables('Process').Keys) {
        if ($key -match '^(STAGE_DECISION_|SPRING_|VITE_|PG|POSTGRES_|FOOD_KB_|DB_|JWT_|CRETAS_|INTERNAL_API_SECRET$|JAVA_TOOL_OPTIONS$|JDK_JAVA_OPTIONS$|_JAVA_OPTIONS$|PYTHON|UVICORN_|SMARTBI_|REDIS|LLM_|DASHSCOPE_|OPENAI_|ANTHROPIC_|AI_DECISION_|AI_EMBEDDING_|AI_RERANK_|AWS_|OSS_|ALIYUN_|HTTP_PROXY$|HTTPS_PROXY$|ALL_PROXY$)') {
            $childEnvironment[$key] = $null
        }
    }
    foreach ($key in $Environment.Keys) { $childEnvironment[$key] = [string]$Environment[$key] }
    $process = Start-Process -FilePath $Executable -ArgumentList $argumentLine -WorkingDirectory $Working `
        -Environment $childEnvironment -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $Run "$Name.stdout.log") -RedirectStandardError (Join-Path $Run "$Name.stderr.log")
    $State.processes[$Name] = @{ pid = $process.Id; started = $process.StartTime.ToUniversalTime().Ticks.ToString(); exe = $Executable }
    Write-StageJson $StageState $State
}

function Stop-StagePostgres($State) {
    $data = Join-Path $StageControl 'pgdata'
    $pidPath = Join-Path $data 'postmaster.pid'
    if (!(Test-Path -LiteralPath $pidPath)) { return }
    $lines = @(Get-Content -LiteralPath $pidPath -TotalCount 4)
    if ($lines.Count -ne 4 -or $lines[0] -notmatch '^\d+$' -or
        [IO.Path]::GetFullPath($lines[1]) -ne [IO.Path]::GetFullPath($data) -or $lines[3] -ne "$StagePgPort") {
        throw 'Stage PostgreSQL postmaster identity mismatch'
    }
    $server = Get-CimInstance Win32_Process -Filter "ProcessId = $($lines[0])"
    if (!$server -or $server.Name -ne 'postgres.exe' -or $server.CommandLine.Replace('\','/') -notlike "*$($data.Replace('\','/'))*") {
        throw 'PostgreSQL process is not owned by stage'
    }
    $pgCtl = Join-Path $State.pgBin 'pg_ctl.exe'
    $log = Join-Path $StageEvidence 'postgres-stop.log'
    Invoke-StageCommand $pgCtl @('stop', '-D', $data, '-m', 'fast', '-w') $log
}

function Stop-StageProcesses([ValidateSet('all', 'python')][string]$Component = 'all') {
    $state = Get-StageState
    if (!$state) {
        if ($Component -eq 'python') { throw 'An owned stage Python process is required' }
        return
    }
    $names = if ($Component -eq 'python') { @('python') } else { @('web', 'python', 'java') }
    if ($Component -eq 'python' -and (!$state.processes.python -or !(Get-StageProcess $state.processes.python) -or
        !(Test-StageHealth python $state.sha))) { throw 'Stage Python must be healthy before the negative control' }
    foreach ($name in $names) {
        $entry = $state.processes.$name
        if (!$entry) { continue }
        $process = Get-StageProcess $entry
        if ($process) {
            & taskkill.exe /PID $process.Id /T /F *> $null
            if (!$process.WaitForExit(15000)) { throw "Stage $name did not stop" }
        }
    }
    if ($Component -eq 'all' -and ($state.postgresPrepared -or $state.processes.postgres)) { Stop-StagePostgres $state }
    $ports = if ($Component -eq 'python') { @($StagePorts.python) } else { @($StagePorts.Values) + $StagePgPort }
    foreach ($port in $ports) {
        if (Test-StagePort $port) { throw "Port $port still has a listener. Runtime state preserved." }
    }
    if ($Component -eq 'all') { Remove-Item -LiteralPath $StageState }
}

function Wait-StageComponent($Component, $Sha, $State, $Seconds) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    $entry = $State.processes[$Component]
    do {
        if (!(Get-Process -Id $entry.pid -ErrorAction SilentlyContinue)) { throw "Stage $Component exited. See its logs." }
        if (Test-StageHealth $Component $Sha) {
            if (!(Get-StageProcess $entry)) { throw "Stage $Component health process identity mismatch" }
            return
        }
        Start-Sleep -Seconds 2
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Stage $Component health timed out"
}
