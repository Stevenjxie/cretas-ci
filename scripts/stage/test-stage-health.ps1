# Run with pwsh -NoProfile -File scripts/stage/test-stage-health.ps1 (~1 minute).
$ErrorActionPreference = 'Stop'
$fixture = Join-Path $PSScriptRoot ("../../tmp/health-test-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $fixture -Force | Out-Null
try {
    # Run the real entry through its first exit gate. Never reach the Redis socket or login.
    $source = Get-Content "$PSScriptRoot/stage-health.ps1" -Raw
    $gate = 'if ($bad -or !$redis -or !$pg) { exit 1 }'
    $end = $source.IndexOf($gate, [StringComparison]::Ordinal)
    if ($end -lt 0) { throw 'Stage health gate changed' }
    $entry = Join-Path $fixture 'stage-health.ps1'
    Set-Content $entry ($source.Substring(0, $end + $gate.Length) + "`nexit 0 } catch { throw }")
    $stubs = {
        $StagePorts = @{ python = 1234 }
        $StageHealth = @{ python = 'fake' }
        $StageControl = $PSScriptRoot
        function Get-StageSetting($Name) { $null }
        $receipt = Join-Path $PSScriptRoot 'build.json'
        function Get-StageState { @{ sha = 'a' * 40; processes = @{ python = 1 } } }
        function Get-StageProcess { @{ Id = 1; WorkingSet64 = 0 } }
        function Get-NetTCPConnection {
            if ($case -eq 'missing') { return }
            $owner = if ($case -eq 'foreign') { 2 } else { 1 }
            [pscustomobject]@{ LocalPort = 1234; LocalAddress = '127.0.0.1'; OwningProcess = $owner }
        }
        function Test-StagePort { $true }
        function Test-StageHealth {
            $stats.calls++
            $case -eq 'recover' -and $stats.calls -eq 3
        }
    }
    Set-Content "$fixture/stage-local.ps1" $stubs.ToString()
    Copy-Item "$PSScriptRoot/decision-check.py" "$fixture/decision-check.py"
    Set-Content "$fixture/build.json" (@{ sha = 'a' * 40 } | ConvertTo-Json)
    foreach ($case in 'recover','foreign','missing','dead') {
        $stats = @{ calls = 0 }
        $timer = [Diagnostics.Stopwatch]::StartNew()
        & $entry
        $code = $LASTEXITCODE
        $seconds = $timer.Elapsed.TotalSeconds
        $ok = switch ($case) {
            recover { $code -eq 0 -and $stats.calls -eq 3 -and $seconds -ge 4 -and $seconds -lt 6 }
            dead { $code -eq 1 -and $stats.calls -in 28,29 -and $seconds -ge 54 -and $seconds -le 60 }
            default { $code -eq 1 -and $stats.calls -eq 0 -and $seconds -lt 2 }
        }
        $result = "$case exit=$code probes=$($stats.calls) seconds=$([math]::Round($seconds, 2))"
        if (!$ok) { throw $result }
        Write-Output "PASS $result"
    }
} finally {
    Remove-Item -LiteralPath "$fixture/stage-local.ps1","$fixture/build.json","$fixture/decision-check.py",$entry -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $fixture
}
