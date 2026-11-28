[CmdletBinding()]
param([ValidateSet('all', 'python')][string]$Component = 'all')

. (Join-Path $PSScriptRoot 'common.ps1')
$lock = Enter-StageLock
$acquired = $false
try {
    try { $acquired = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $acquired = $true }
    if (!$acquired) { exit 2 }
    Stop-StageProcesses $Component
    exit 0
} catch {
    Write-Host $_.Exception.Message
    exit 1
} finally {
    if ($acquired) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
