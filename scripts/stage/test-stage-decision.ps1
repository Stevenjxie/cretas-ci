$ErrorActionPreference = 'Stop'
$source = Get-Content -Raw "$PSScriptRoot/stage-up.ps1"
$health = Get-Content -Raw "$PSScriptRoot/stage-health.ps1"
if ($source -notmatch '\[switch\]\$NoStageDecision' -or
    $source -notmatch 'if \(!\$NoStageDecision -and \$cKey\)' -or
    $source -notmatch "STAGE_DECISION_CAP = '60'" -or
    $source -notmatch 'Get-StageSetting STAGE_DECISION_TIMEOUT_S' -or
    $source -notmatch '\$decisionEnvironment\.STAGE_DECISION_TIMEOUT_S = \$decisionTimeout' -or
    $source -notmatch 'Get-StageSetting STAGE_DECISION_TURN_BUDGET_S' -or
    $source -notmatch '\$decisionEnvironment\.STAGE_DECISION_TURN_BUDGET_S = \$turnBudget' -or
    $source -notmatch '\$pythonEnvironment \+= \$decisionEnvironment' -or
    $source -notmatch '--cretas.stage.decision-provider=\$\(\$decisionEnvironment.STAGE_DECISION_PROVIDER\)' -or
    $health -notmatch '6 reservations per turn.*read_set.*SmartBI upload auto-select shares the 60/day' -or
    $source -notmatch 'stage decision model=' -or $health -notmatch 'stage decision model=') {
    throw 'Stage decision undo or visibility contract missing'
}
$counter = Join-Path ([IO.Path]::GetTempPath()) ("stage-decision-missing-" + [guid]::NewGuid())
$count = & python "$PSScriptRoot/decision-check.py" count $counter
if ($LASTEXITCODE -ne 0 -or $count -cne '0') { throw 'Empty counter readout failed' }
'PASS stage decision visibility and undo contract'
