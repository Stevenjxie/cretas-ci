#requires -Version 7.4
# Run directly with pwsh. No queue access or agent startup.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/common.ps1"
$models = Get-Content "$PSScriptRoot/models.json" -Raw | ConvertFrom-Json -AsHashtable
$astra = 'gpt-6.3-astra'
$sol = 'gpt-6.2-sol'
$cases = [ordered]@{
    control = "$astra / high"
    product = "$astra / high"
    intent = "$astra / high"
    security = "$astra / medium"
    bi = "$astra / high"
    lsmdemo = "$sol / medium"
}
function Assert-DispatchModel($Spec, $Expected) {
    $picked = Get-DispatchModel $Spec $models
    if ("$($picked.model) / $($picked.effort)" -cne $Expected) { throw "Expected $Expected" }
}
Assert-DispatchModel @{tier='routine'} "$sol / medium"
Assert-DispatchModel @{tier='redline'} "$astra / high"
foreach ($key in $cases.Keys) {
    Assert-DispatchModel @{tier='routine'; organizer_profile=$key} $cases[$key]
    Assert-DispatchModel @{tier='redline'; organizer_profile=$key} "$astra / high"
}
foreach ($invalid in @('other','', 'BI', 42, $null)) {
    $failed = $false
    try { Get-DispatchModel @{tier='routine'; organizer_profile=$invalid} $models | Out-Null }
    catch { if ($_.Exception.Message -ne '未知 organizer_profile') { throw }; $failed = $true }
    if (!$failed) { throw 'Invalid profile accepted' }
}
Write-Host 'PASS: legacy tiers, six profiles, redline precedence and invalid profiles'
