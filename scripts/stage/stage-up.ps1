[CmdletBinding()]
param([switch]$Stop, [switch]$NoStageDecision)
. "$PSScriptRoot/stage-local.ps1"
. "$PSScriptRoot/catalog.ps1"
$decisionCheck = Join-Path $PSScriptRoot 'decision-check.py'
$lock = Enter-StageLock
$owned = $started = $false
$rc = 2
try {
    try { $owned = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $owned = $true }
    if (!$owned) { throw 'Stage busy' }
    if ($Stop) { Stop-StageProcesses; Write-Host 'Pinned stage stopped'; exit 0 }
    $expected = Get-Content -Raw $receipt | ConvertFrom-Json
    $commit = $expected.sha
    if ($commit -cnotmatch '^[a-f0-9]{40}$' -or (git -C $repo rev-parse "$commit^{commit}") -cne $commit) {
        throw 'Invalid build SHA'
    }
    $previous = Get-StageState
    if ($previous -and !(@($StagePorts.Values) + $StagePgPort | Where-Object { Test-StagePort $_ }) -and
        !($previous.processes.psobject.Properties | Where-Object { Get-StageProcess $_.Value })) {
        # Reboot left a receipt, with no survivors. pg_ctl checks any stale postmaster.pid.
        $previous = $null
    }
    if ($previous) {
        Write-Host 'Existing runtime. Checking without replacing it.'
        & "$PSScriptRoot/stage-health.ps1"
        exit $LASTEXITCODE
    }
    $build = Get-LocalBuild $commit
    $rc = 1
    foreach ($key in 'jarSha256','webSha256','pythonSha256') {
        if ($build.$key -cne $expected.$key) { throw "Build mismatch: $key" }
    }
    foreach ($port in @($StagePorts.Values) + $StagePgPort) {
        if (Test-StagePort $port) { throw "Port $port already in use" }
    }
    if (!(Test-StagePort 6379)) { throw 'Local Redis 6379 required' }
    $rc = 2
    $os = Get-CimInstance Win32_OperatingSystem
    Write-Host "Starting $commit free commit MiB=$([int]($os.FreeVirtualMemory/1024)) heap=1024MiB"
    if (($os.FreeVirtualMemory * 1KB) -lt 6GB) { throw 'Deferred: less than 6 GiB commit headroom' }
    $javaExe = (Get-Command java.exe).Source
    $nodeExe = (Get-Command node.exe).Source
    $pythonExe = Get-StageSetting CRETAS_STAGE_PYTHON
    if (!$pythonExe) { $pythonExe = (Get-Command python.exe).Source }
    if (Get-ChildItem $pythonSource,"$pythonSource/smartbi" -Filter .env -Force) { throw 'Unexpected dotenv' }
    $fresh = !(Test-Path "$StageControl/pgdata/PG_VERSION")
    $markerFile = "$StageControl/ready.json"
    if (!$fresh -and !(Test-Path $markerFile)) { throw 'Incomplete PG bootstrap. Preserve control directory and rebuild.' }
    if ($fresh) {
        $snapshot = "$StageEvidence/baseline/platform-catalog.json"
        foreach ($path in $snapshot,"$StageEvidence/baseline/smartbi-legacy-shared-links.sql",
            "$StageRoot/ops/db-baseline/prod-schema-baseline.sql","$StageRoot/database/postgres_smartbi_ddl.sql",
            "$StageRoot/backend/java/cretas-api/src/main/resources/ai/factory-intent-catalog.json") {
            if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing offline prerequisite: $path" }
        }
        foreach ($name in 'pg-bootstrap','pg-cretas','pg-smartbi','jwt','python-internal','f006') {
            $null = Get-StageSecret $name
        }
    }
    $bootstrapPassword = Read-LocalSecret pg-bootstrap
    $appPassword = Read-LocalSecret pg-cretas
    $smartPassword = Read-LocalSecret pg-smartbi
    $jwtSecret = Read-LocalSecret jwt
    $internalSecret = Read-LocalSecret python-internal
    $state = [ordered]@{ sha = $commit; pgBin = $pgBin; processes = @{}; build = $build }
    $rc = 1
    $started = $true
    Start-StageDatabase
    if ($fresh) {
        # Only a cluster just created by initdb can reach the reset helper.
        Reset-StageDatabase
        $baselineVersion = Initialize-StageJavaSchema
        $seed = Invoke-StageCatalogTool $pythonExe @("$PSScriptRoot/catalog.py",'seed',$snapshot,'--local-stage') $PSScriptRoot @{
            STAGE_CATALOG_PG_PASSWORD = $bootstrapPassword
        }
        if ($seed.ExitCode) { throw 'Stage offline catalog seed failed' }
        $version = Initialize-StageSmartBi
        Write-Host "New stage PG baseline=$baselineVersion SmartBI=$version"
    } else {
        $ready = Get-Content -Raw $markerFile | ConvertFrom-Json
        if ($ready.sha -cne $commit) { throw 'PG belongs to another build. Archive and rebuild.' }
        $baselineVersion = $ready.baseline
        Test-LocalDatabase
    }
    $javaEnvironment = @{
        SPRING_DATASOURCE_PASSWORD = $appPassword; SMARTBI_POSTGRES_PASSWORD = $smartPassword
        JWT_SECRET = $jwtSecret; CRETAS_JWT_SECRET = $jwtSecret
        INTERNAL_API_SECRET = $internalSecret
    }
    $javaArguments = @('-Xmx1024m', '-Xms128m', '-XX:ActiveProcessorCount=2', '-jar', $build.jar, '--spring.profiles.active=pg', '--server.address=127.0.0.1',
        '--server.port=11010', '--management.server.port=11010',
        "--spring.datasource.url=jdbc:postgresql://127.0.0.1:$StagePgPort/cretas_stage_db?stringtype=unspecified",
        '--spring.datasource.username=cretas_user', '--spring.flyway.enabled=true', '--spring.flyway.validate-on-migrate=true',
        "--spring.flyway.baseline-version=$baselineVersion", '--spring.jpa.hibernate.ddl-auto=none',
        '--spring.jpa.show-sql=false', '--logging.level.org.hibernate.SQL=WARN',
        '--logging.level.root=WARN', '--logging.level.com.cretas.aims=INFO',
        '--smartbi.postgres.enabled=true', "--smartbi.postgres.url=jdbc:postgresql://127.0.0.1:$StagePgPort/smartbi_stage_db",
        '--smartbi.postgres.username=smartbi_user', '--python-smartbi.url=http://127.0.0.1:18083',
        '--cretas.python.base-url=http://127.0.0.1:18083',
        '--ai.use-python-matcher=true', '--ai.python-matcher-factories=F006',
        '--python-classifier.url=http://127.0.0.1:18083', '--python-error-analysis.url=http://127.0.0.1:18083',
        '--spring.data.redis.host=127.0.0.1', '--spring.data.redis.port=6379', '--spring.data.redis.database=15')
    $decisionEnvironment = @{}
    $state.decisionModel = 'none'
    $counter = Join-Path $StageControl 'decision-calls.sqlite3'
    $cKey = Get-StageSetting LLM_ALIYUN_C_API_KEY
    if (!$NoStageDecision -and $cKey) {
        try {
            $oldPythonPath = $env:PYTHONPATH
            $env:PYTHONPATH = $pythonSource
            & $pythonExe $decisionCheck assert
            if ($LASTEXITCODE -ne 0) { throw 'registry assertion failed' }
            $decisionEnvironment.LLM_ALIYUN_C_API_KEY = $cKey
            $decisionEnvironment.AI_DECISION_GLM_ENABLED = '1'
            $decisionEnvironment.STAGE_DECISION_PROVIDER = 'aliyun_c_vl/glm-5.4'
            $decisionEnvironment.STAGE_DECISION_CAP = '60'
            $decisionEnvironment.STAGE_DECISION_COUNTER = $counter
            $decisionTimeout = Get-StageSetting STAGE_DECISION_TIMEOUT_S
            if ($decisionTimeout) { $decisionEnvironment.STAGE_DECISION_TIMEOUT_S = $decisionTimeout }
            $turnBudget = Get-StageSetting STAGE_DECISION_TURN_BUDGET_S
            if ($turnBudget) { $decisionEnvironment.STAGE_DECISION_TURN_BUDGET_S = $turnBudget }
            $state.decisionModel = 'aliyun_c_vl/glm-5.4'
        } catch { $decisionEnvironment.Clear(); Write-Warning 'Stage decision disabled: registry assertion could not be established.' }
        finally { $env:PYTHONPATH = $oldPythonPath }
    } elseif (!$NoStageDecision) { Write-Warning 'Stage decision disabled: C account key unavailable.' }
    if ($decisionEnvironment.STAGE_DECISION_PROVIDER) {
        $javaArguments += "--cretas.stage.decision-provider=$($decisionEnvironment.STAGE_DECISION_PROVIDER)"
    }
    Start-StageProcess java $javaExe $javaArguments $StageRoot $run $state $javaEnvironment
    Wait-StageComponent java $commit $state 1200

    if ($fresh) {
        $canonical = "$StageRoot/backend/java/cretas-api/src/main/resources/ai/factory-intent-catalog.json"
        $check = Invoke-StageCatalogTool $pythonExe @("$PSScriptRoot/catalog.py",'verify',$snapshot,'--canonical',$canonical,'--local-stage') $PSScriptRoot @{
            STAGE_CATALOG_PG_PASSWORD = $bootstrapPassword
        }
        if ($check.ExitCode -or $check.Data.status -cne 'ready') { throw 'Stage catalog readback failed' }
        $null = Initialize-StageSeed
        Test-LocalDatabase
        Write-StageJson $markerFile @{ sha=$commit; baseline=$baselineVersion }
    }
    $pythonEnvironment = @{
        JWT_SECRET = $jwtSecret; INTERNAL_API_SECRET = $internalSecret
        POSTGRES_ENABLED = 'true'; POSTGRES_HOST = '127.0.0.1'
        POSTGRES_PORT = $StagePgPort; POSTGRES_DB = 'smartbi_stage_db'; POSTGRES_USER = 'smartbi_user'
        POSTGRES_PASSWORD = $smartPassword; POSTGRES_POOL_SIZE = 4; POSTGRES_MAX_OVERFLOW = 2
        FOOD_KB_POSTGRES_HOST = '127.0.0.1'; FOOD_KB_POSTGRES_PORT = $StagePgPort; FOOD_KB_POSTGRES_DB = 'cretas_stage_db'
        FOOD_KB_POSTGRES_USER = 'cretas_user'; FOOD_KB_POSTGRES_PASSWORD = $appPassword
        JAVA_API_BASE_URL = 'http://127.0.0.1:11010'; BACKEND_BASE_URL = 'http://127.0.0.1:11010'
        AI_DECISION_LAYER_BUSINESS_TYPES = 'FACTORY'
        SMARTBI_ANALYSIS_REDIS_URL = 'redis://127.0.0.1:6379/15'; PYTHONUNBUFFERED = '1'; PYTHONUTF8 = '1'
    }

    $pythonEnvironment.LLM_ALIYUN_ENABLED = '0'
    $pythonEnvironment.LLM_ALIYUN_DECISION_ENABLED = '0'
    $pythonEnvironment += $decisionEnvironment
    $count = & $pythonExe $decisionCheck count $counter
    if ($LASTEXITCODE -ne 0) { $count = 'unknown' }
    Write-Host "stage decision model=$($state.decisionModel) callsToday=$count/60"
    # Local CHAT requires 27B. providers_ready() checks only the key, so verify
    # the tunnel and the proxy's allowlist before passing it to Python.
    $canadaKey = Get-StageSetting LLM_LOCAL_CANADA_API_KEY
    $canadaUrl = (Get-StageSetting LLM_LOCAL_CANADA_BASE_URL) ?? 'http://127.0.0.1:11437/v1'
    $canadaModel = 'qwen3.8:27b-cretas16k'
    if ($canadaKey -and $canadaUrl -cmatch '\Ahttp://127\.0\.0\.1:[0-9]{2,5}/v1/?\z') {
        $canadaUrl = $canadaUrl.TrimEnd('/')
        try {
            $models = Invoke-RestMethod -Uri "$canadaUrl/models" -NoProxy -MaximumRedirection 0 -TimeoutSec 5 `
                -Headers @{ Authorization = "Bearer $canadaKey" }
            if ($models.data.id -ccontains $canadaModel) {
                $pythonEnvironment.LLM_LOCAL_CANADA_API_KEY = $canadaKey
                $pythonEnvironment.LLM_LOCAL_CANADA_BASE_URL = $canadaUrl
                $pythonEnvironment.LLM_LOCAL_27B_MODEL = $canadaModel
            }
        } catch { Write-Warning 'Canada model probe failed. Check tunnel and bearer.' }
    }
    if (!$pythonEnvironment.LLM_LOCAL_CANADA_API_KEY) {
        Write-Warning 'Stage AI unavailable. Check Canada settings and 27B availability.'
    }
    $pythonEnvironment.OPENBLAS_NUM_THREADS = '1'
    $pythonEnvironment.OMP_NUM_THREADS = '1'
    $pythonEnvironment.STAGE_ASK_OBSERVATIONS = Join-Path $run 'ask-models.jsonl'
    Start-StageProcess python $pythonExe @("$PSScriptRoot/run-python.py") $pythonSource $run $state $pythonEnvironment
    Wait-StageComponent python $commit $state 600
    Start-StageProcess web $nodeExe @("$PSScriptRoot/web.mjs", "$web/dist", $commit) $web $run $state
    Wait-StageComponent web $commit $state 180
    $started = $false
    & "$PSScriptRoot/stage-health.ps1"
    $rc = $LASTEXITCODE
} catch {
    Write-Host "Stage: $($_.Exception.Message)"
    if ($started) { Stop-StageProcesses }
} finally {
    if ($owned) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
exit $rc
