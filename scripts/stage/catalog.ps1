function Invoke-StageCatalogTool($Executable, [string[]]$Arguments, $Working, $Environment = @{}) {
    $start = [Diagnostics.ProcessStartInfo]::new($Executable)
    $start.WorkingDirectory = $Working
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.Environment['PYTHONUTF8'] = '1'
    foreach ($argument in $Arguments) { $start.ArgumentList.Add($argument) }
    foreach ($key in $Environment.Keys) { $start.Environment[$key] = [string]$Environment[$key] }
    $process = [Diagnostics.Process]::Start($start)
    try {
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $process.WaitForExit()
        # The helper's stdout is a fixed schema. Never forward exception text or driver stderr.
        $payload = $stdout.GetAwaiter().GetResult()
        [void]$stderr.GetAwaiter().GetResult()
        $data = if ($payload) { $payload | ConvertFrom-Json -AsHashtable }
        [pscustomobject]@{ ExitCode = $process.ExitCode; Data = $data }
    } finally { $process.Dispose() }
}

function Get-StageRetrievalEnvironment {
    $settings = @{
        AI_EMBEDDING_GRPC_ENDPOINT = '127.0.0.1:9090'
        AI_RERANK_URL = Get-StageSetting AI_RERANK_URL
        AI_RERANK_KEY = Get-StageSetting AI_RERANK_KEY
        AI_RERANK_TIMEOUT_MS = (Get-StageSetting AI_RERANK_TIMEOUT_MS) ?? '1500'
        NO_PROXY = '127.0.0.1,localhost'
    }
    return $settings
}

function Open-StageRetrievalTunnel([int]$Port) {
    if (Test-StagePort $Port) {
        return @{ status = 'ready'; port = $Port; action = 'reused' }
    }
    $ssh = Get-Command ssh.exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$ssh) { return @{ status = 'missing'; port = $Port; issue = 'ssh_client_missing' } }
    try {
        $forward = '127.0.0.1:{0}:127.0.0.1:{0}' -f $Port
        $process = Start-Process -FilePath $ssh.Source -ArgumentList @(
            '-q', '-n', '-N', '-T', '-o', 'BatchMode=yes', '-o', 'ExitOnForwardFailure=yes',
            '-o', 'ServerAliveInterval=30', '-o', 'ConnectTimeout=8', '-L', $forward, 'aliyun-new'
        ) -WindowStyle Hidden -PassThru
    } catch {
        return @{ status = 'unmeasured'; port = $Port; issue = 'ssh_start_failed' }
    }
    try {
        $deadline = [DateTime]::UtcNow.AddSeconds(12)
        do {
            if ($process.HasExited) {
                # A forward may have appeared between the check and the attempted bind.
                if (Test-StagePort $Port) { return @{ status = 'ready'; port = $Port; action = 'reused' } }
                return @{ status = 'missing'; port = $Port; issue = 'ssh_forward_exited'; sshExitCode = $process.ExitCode }
            }
            if (Test-StagePort $Port) {
                return @{ status = 'ready'; port = $Port; action = 'started'; pid = $process.Id }
            }
            Start-Sleep -Milliseconds 250
        } while ([DateTime]::UtcNow -lt $deadline)
        return @{ status = 'unmeasured'; port = $Port; issue = 'ssh_forward_timeout'; pid = $process.Id }
    } finally { $process.Dispose() }
}

function Open-StageRetrievalTunnels {
    @{
        embedding = Open-StageRetrievalTunnel 9090
        rerank = Open-StageRetrievalTunnel 18191
    }
}

function Measure-StageRetrieval($Python, $Source, $Settings) {
    $url = [string]$Settings.AI_RERANK_URL
    $validUrl = !$url -or $url -match '^http://127\.0\.0\.1:18191/rerank$'
    $validTimeout = [string]$Settings.AI_RERANK_TIMEOUT_MS -match '^[1-9][0-9]{1,3}$'
    $probeEnvironment = $Settings.Clone()
    if (!$validUrl -or !$validTimeout) { $probeEnvironment.AI_RERANK_URL = '' }
    $probe = Invoke-StageCatalogTool $Python @((Join-Path $PSScriptRoot 'retrieval-probe.py')) $Source $probeEnvironment
    if ($probe.ExitCode -ne 0 -or !$probe.Data) {
        return @{
            embedding = @{ status = 'unmeasured'; issue = 'probe_process' }
            rerank = @{ status = 'unmeasured'; issue = 'probe_process' }
        }
    }
    if (!$validUrl) { $probe.Data.rerank = @{ status = 'missing'; issue = 'unapproved_rerank_route' } }
    if (!$validTimeout) { $probe.Data.rerank = @{ status = 'missing'; issue = 'invalid_rerank_timeout' } }
    return $probe.Data
}

function Get-StageRetrievalExit($Measurement) {
    $states = @($Measurement.embedding.status, $Measurement.rerank.status)
    if ('missing' -in $states) { return 1 }
    if (@($states | Where-Object { $_ -cne 'ready' }).Count) { return 2 }
    return 0
}
