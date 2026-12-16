# Resource-limited, pinned Windows stage. Never share state with follow-main.
. "$PSScriptRoot/common.ps1"
. "$PSScriptRoot/database.ps1"
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$StageRoot = Join-Path $repo 'tmp/stage'
if ($StageRoot -notlike 'B:\*' -or $PSVersionTable.PSVersion -lt [version]'7.4') {
    throw 'This stage requires PowerShell 7.4+ and a B: checkout'
}
$StageControl = Join-Path $StageRoot 'control'
$StageEvidence = Join-Path $StageRoot 'logs'
$StageState = Join-Path $StageControl 'runtime.json'
$run = $StageEvidence
$receipt = Join-Path $StageRoot 'build.json'
$pythonSource = Join-Path $StageRoot 'backend/python'
$web = Join-Path $StageRoot 'web-admin'
$env:TMP = $env:TEMP = $StageRoot
$env:PGCONNECT_TIMEOUT = '4'
$env:PGOPTIONS = $null
$env:PGSERVICE = $env:PGHOSTADDR = $null
$pgBin = Find-StagePgBin

function Get-LocalBuild($Sha) {
    $identity = Get-StageBuildIdentity $Sha
    if (!$identity) { throw 'Missing stage JAR or web dist' }
    $files = Get-ChildItem $pythonSource -Recurse -File -Filter '*.py' | Sort-Object FullName
    if (!$files -or !(Test-Path "$pythonSource/main.py")) { throw 'Missing Python source' }
    $lines = foreach ($file in $files) {
        "$($file.FullName.Substring($pythonSource.Length))=$((Get-FileHash -LiteralPath $file.FullName).Hash)"
    }
    $hash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($StageUtf8.GetBytes(($lines -join '|'))))
    $identity | Add-Member pythonSha256 $hash -PassThru
}

function Read-LocalSecret($Name) {
    if (!(Test-Path "$StageControl/$Name.dpapi")) { throw "Missing private stage file for $Name" }
    Get-StageSecret $Name
}

function Test-LocalDatabase {
    $directory = Invoke-StageSql cretas_stage_db @('-tAc','SHOW data_directory')
    if ([IO.Path]::GetFullPath($directory) -ne "$StageControl\pgdata") { throw 'Wrong PG data directory' }
    $marker = Invoke-StageSql cretas_stage_db @('-tAc',
        "SELECT current_database(),id,name FROM factories WHERE id='F006'")
    if ($marker -cne 'cretas_stage_db|F006|F006 Local Stage') { throw 'Missing local F006 marker' }
    $version = Invoke-StageSql smartbi_stage_db @('-tAc','SELECT max(version) FROM smartbi_migrations')
    if (!$version) { throw 'SmartBI tracker empty' }
    Write-Host "PG 127.0.0.1:15436 $marker smartbi_stage_db=$version data=$directory"
}
