$ErrorActionPreference = 'Stop'
# Run only the launcher's Python environment setup, never stage lifecycle code.
$source = Get-Content -Raw "$PSScriptRoot/stage-up.ps1"
$start = $source.IndexOf('$pythonEnvironment = @{')
$end = $source.IndexOf('Start-StageProcess python ', $start)
$setup = [scriptblock]::Create($source.Substring($start, $end - $start))
$run = $PSScriptRoot
$state = @{}
$StageControl = $PSScriptRoot
$NoStageDecision = $true
$pythonExe = (Get-Command python).Source
$decisionCheck = Join-Path $PSScriptRoot 'decision-check.py'
function Get-StageSetting($Name) { $settings[$Name] }
function Invoke-RestMethod($Uri, $Headers, [switch]$NoProxy, $MaximumRedirection, $TimeoutSec) {
    $script:probes++
    if ($Uri -cne "$expectedUrl/models" -or $Headers.Authorization -cne 'Bearer fixture' -or
        !$NoProxy -or $MaximumRedirection -ne 0) { throw 'Unsafe model probe' }
    @{ data = @(@{ id = $available }) }
}
$probes = 0
$settings = @{ LLM_LOCAL_CANADA_API_KEY = 'fixture'; LLM_ALIYUN_ENABLED = '1'; LLM_ALIYUN_DECISION_ENABLED = '1' }
$expectedUrl = 'http://127.0.0.1:11437/v1'
$available = 'qwen3.8:27b-cretas16k'
. $setup
if ($pythonEnvironment.LLM_LOCAL_CANADA_API_KEY -cne 'fixture' -or
    $pythonEnvironment.LLM_LOCAL_CANADA_BASE_URL -cne $expectedUrl -or
    $pythonEnvironment.LLM_LOCAL_27B_MODEL -cne $available -or $probes -ne 1 -or
    $pythonEnvironment.LLM_ALIYUN_ENABLED -cne '0' -or $pythonEnvironment.LLM_ALIYUN_DECISION_ENABLED -cne '0') {
    throw 'Canada CHAT path missing or cloud enabled'
}
$expectedUrl = 'http://127.0.0.1:21437/v1'
$settings.LLM_LOCAL_CANADA_BASE_URL = "$expectedUrl/"
. $setup
if ($pythonEnvironment.LLM_LOCAL_CANADA_BASE_URL -cne $expectedUrl -or $probes -ne 2) { throw 'Tunnel override ignored' }
$available = 'qwen3:8b'
. $setup
if ($pythonEnvironment.ContainsKey('LLM_LOCAL_CANADA_API_KEY') -or $probes -ne 3) { throw '8B alone cannot serve CHAT' }
$settings.LLM_LOCAL_CANADA_BASE_URL = 'http://example.invalid/v1'
. $setup
if ($pythonEnvironment.ContainsKey('LLM_LOCAL_CANADA_API_KEY') -or $probes -ne 3) { throw 'Unsafe endpoint accepted' }
$settings.Clear()
. $setup
if ($pythonEnvironment.ContainsKey('LLM_LOCAL_CANADA_API_KEY') -or $probes -ne 3) { throw 'Missing credential accepted' }
'PASS pinned stage local models'
