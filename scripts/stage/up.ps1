[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{7,40}$')][string]$Sha,
    [string]$Repository = (Join-Path $PSScriptRoot '../..')
)

. (Join-Path $PSScriptRoot 'common.ps1')
. (Join-Path $PSScriptRoot 'database.ps1')
. (Join-Path $PSScriptRoot 'catalog.ps1')

$lock = Enter-StageLock
$acquired = $false
$mutating = $false
$result = 2
$manifest = $null
$timer = [Diagnostics.Stopwatch]::StartNew()
try {
    try { $acquired = $lock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $acquired = $true }
    if (!$acquired) { throw 'Stage is busy' }
    $commit = & git -C $Repository rev-parse --verify "$Sha^{commit}"
    if ($LASTEXITCODE -or $commit -cnotmatch '^[a-f0-9]{40}$') { throw 'Stage commit is unavailable locally' }
    $run = Join-Path $StageEvidence $commit
    New-Item -ItemType Directory -Force $run | Out-Null
    $manifest = [ordered]@{
        sha = $commit; startedAt = [DateTime]::UtcNow.ToString('o'); status = 2; ports = $StagePorts
        postgresPort = $StagePgPort; health = [ordered]@{ java = $false; python = $false; web = $false }
        flywayMaxVersion = $null; smartbiMaxVersion = $null; seedRows = $null
        catalog = @{ status = 'unmeasured' }
        retrieval = @{ embedding = @{ status = 'unmeasured' }; rerank = @{ status = 'unmeasured' } }
        retrievalTunnels = @{ embedding = @{ status = 'unmeasured' }; rerank = @{ status = 'unmeasured' } }
    }
    $freeMiB = (Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory / 1024
    if ($freeMiB -lt 8192) { throw "Stage deferred for host memory (free MiB=$([int]$freeMiB))" }
    $pgBin = Find-StagePgBin
    $pythonExe = Get-StageSetting CRETAS_STAGE_PYTHON
    if (!$pythonExe) { $pythonExe = (Get-Command python.exe).Source }
    $javaExe = (Get-Command java.exe).Source
    $nodeExe = (Get-Command node.exe).Source
    $catalogTool = Join-Path $PSScriptRoot 'catalog.py'
    $catalogSnapshot = Get-StageSetting CRETAS_STAGE_CATALOG_SNAPSHOT
    if (!$catalogSnapshot) { $catalogSnapshot = Join-Path $StageEvidence 'baseline/platform-catalog.json' }
    $catalogSnapshot = [IO.Path]::GetFullPath($catalogSnapshot)
    $inspect = Invoke-StageCatalogTool $pythonExe @($catalogTool, 'inspect', $catalogSnapshot) $PSScriptRoot
    if ($inspect.Data) { $manifest.catalog = $inspect.Data }
    $manifest.catalog.status = if ($inspect.ExitCode -eq 0) { 'unmeasured' } elseif ($inspect.ExitCode -eq 1) { 'missing' } else { 'unmeasured' }
    $retrievalEnvironment = Get-StageRetrievalEnvironment
    $missingRerank = @('AI_RERANK_URL', 'AI_RERANK_KEY' | Where-Object {
        [string]::IsNullOrWhiteSpace($retrievalEnvironment[$_])
    })
    if ($missingRerank.Count) {
        $manifest.retrieval.rerank = @{ status = 'missing'; issue = 'rerank_environment'; missingEnvironment = $missingRerank }
    }
    $manifest.retrievalTunnels = Open-StageRetrievalTunnels
    $tunnelExit = Get-StageRetrievalExit $manifest.retrievalTunnels
    if ($tunnelExit) {
        $result = if ($tunnelExit -eq 1 -or $inspect.ExitCode -eq 1 -or $missingRerank.Count) { 1 } else { 2 }
        throw 'Stage retrieval tunnel prerequisite failed. See manifest.json.'
    }
    if (Test-Path -LiteralPath (Join-Path $StageRoot 'backend/python/main.py')) {
        $manifest.retrievalProbeSha = & git -C $StageRoot rev-parse HEAD
        $manifest.retrieval = Measure-StageRetrieval $pythonExe (Join-Path $StageRoot 'backend/python') $retrievalEnvironment
    }
    $probeExit = Get-StageRetrievalExit $manifest.retrieval
    if ($inspect.ExitCode -or $probeExit -eq 1 -or ($manifest.retrievalProbeSha -ceq $commit -and $probeExit)) {
        $result = if ($inspect.ExitCode -eq 1 -or $probeExit -eq 1) { 1 } else { 2 }
        throw 'Stage catalog or retrieval prerequisite failed. See manifest.json.'
    }
    if (!(Test-StagePort 6379)) { throw 'Local Redis 6379 is unavailable' }
    $gitCommon = & git -C $Repository rev-parse --path-format=absolute --git-common-dir
    if ($LASTEXITCODE) { throw 'Cannot identify repository' }
    if (Test-Path -LiteralPath $StageRoot) {
        $stageCommon = & git -C $StageRoot rev-parse --path-format=absolute --git-common-dir
        if ($LASTEXITCODE -or !(Test-Path -LiteralPath (Join-Path $StageRoot '.git') -PathType Leaf) -or $stageCommon -ne $gitCommon) {
            throw 'Stage path is not a linked worktree of this repository'
        }
        $branch = & git -C $StageRoot symbolic-ref -q HEAD
        if ($branch) { throw 'Stage worktree must be detached' }
        $dirty = & git -C $StageRoot status --porcelain
        if ($LASTEXITCODE -or $dirty) { throw 'Stage worktree contains local changes' }
    }
    $buildReceipt = Join-Path $run 'build.json'
    $build = $null
    if ((Test-Path -LiteralPath $buildReceipt) -and (Test-Path -LiteralPath $StageRoot) -and
        (& git -C $StageRoot rev-parse HEAD) -ceq $commit) {
        $prior = Get-Content -Raw -LiteralPath $buildReceipt | ConvertFrom-Json
        $actual = Get-StageBuildIdentity $commit
        if ($actual -and $prior.sha -ceq $commit -and $actual.jarSha256 -ceq $prior.jarSha256 -and
            $actual.webSha256 -ceq $prior.webSha256 -and (Test-Path -LiteralPath (Join-Path $StageRoot 'web-admin/node_modules/@playwright/test'))) {
            $build = $actual
        }
    }
    if (!$build -and (Get-StageMavenCount) -ge 2) { throw 'Stage deferred because both Maven slots are occupied' }
    Stop-StageProcesses
    foreach ($port in @($StagePorts.Values) + $StagePgPort) {
        if (Test-StagePort $port) { throw "Stage port $port is already occupied" }
    }
    $mutating = $true
    $result = 1
    if (Test-Path -LiteralPath $StageRoot) {
        Invoke-StageCommand git @('-C', $StageRoot, 'checkout', '--detach', $commit) (Join-Path $run 'checkout.log')
    } else {
        $trees = @(& git -C $Repository worktree list --porcelain | Where-Object { $_ -like 'worktree *' })
        if ($trees.Count -ge 50) { $result = 2; throw 'Worktree capacity reached' }
        Invoke-StageCommand git @('-C', $Repository, 'worktree', 'add', '--detach', $StageRoot, $commit) (Join-Path $run 'checkout.log')
    }
    $resolved = & git -C $StageRoot rev-parse HEAD
    if ($LASTEXITCODE -or $resolved -cne $commit) { throw 'Stage checkout SHA mismatch' }
    if ($manifest.retrievalProbeSha -cne $commit) {
        $manifest.retrievalProbeSha = $commit
        $manifest.retrieval = Measure-StageRetrieval $pythonExe (Join-Path $StageRoot 'backend/python') $retrievalEnvironment
        $probeExit = Get-StageRetrievalExit $manifest.retrieval
        if ($probeExit) {
            $result = $probeExit
            throw 'Stage retrieval prerequisite failed. See manifest.json.'
        }
    }
    $web = Join-Path $StageRoot 'web-admin'
    foreach ($relative in @('web-admin/node_modules', 'node_modules', 'backend/java/cretas-api/target', 'web-admin/dist')) {
        $item = Get-Item -LiteralPath (Join-Path $StageRoot $relative) -Force -ErrorAction SilentlyContinue
        if ($item -and ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Stage requires independent files: $relative"
        }
    }
    foreach ($relative in @('backend/python/.env', 'backend/python/smartbi/.env', 'web-admin/.env.local', 'web-admin/.env.production.local')) {
        if (Test-Path -LiteralPath (Join-Path $StageRoot $relative)) { throw "Unexpected stage config override: $relative" }
    }
    $state = [ordered]@{ sha = $commit; pgBin = $pgBin; processes = @{} }
    $bootstrapPassword = Get-StageSecret 'pg-bootstrap'
    $appPassword = Get-StageSecret 'pg-cretas'
    $smartPassword = Get-StageSecret 'pg-smartbi'
    $jwtSecret = Get-StageSecret 'jwt'
    $internalSecret = Get-StageSecret 'python-internal'
    Start-StageDatabase
    Reset-StageDatabase
    $baselineVersion = Initialize-StageJavaSchema
    $catalogEnvironment = @{ STAGE_CATALOG_PG_PASSWORD = $bootstrapPassword }
    $catalogSeed = Invoke-StageCatalogTool $pythonExe @($catalogTool, 'seed', $catalogSnapshot) $PSScriptRoot $catalogEnvironment
    if ($catalogSeed.ExitCode) {
        $manifest.catalog.issue = $catalogSeed.Data.issue
        $result = $catalogSeed.ExitCode
        throw 'Stage platform catalog seed failed. See manifest.json.'
    }
    if ($catalogSeed.Data.version -cne $manifest.catalog.version) { throw 'Platform catalog snapshot changed during startup' }
    $manifest.smartbiMaxVersion = Initialize-StageSmartBi
    if (!$manifest.smartbiMaxVersion) { throw 'SmartBI migration tracker is empty' }

    $javaPath = Join-Path $StageRoot 'backend/java/cretas-api'
    $manifest.reusedBuild = $null -ne $build
    if (!$build) {
        if ((Get-StageMavenCount) -ge 2) { $result = 2; throw 'Stage deferred because both Maven slots became occupied' }
        Push-Location $javaPath
        try {
            $oldOpts = $env:MAVEN_OPTS
            $env:MAVEN_OPTS = '-Xmx2g'
            Invoke-StageCommand mvn.cmd @('-B', '-Dmaven.test.skip=true', 'clean', 'package') (Join-Path $run 'java-build.log')
        } finally { $env:MAVEN_OPTS = $oldOpts; Pop-Location }
        Push-Location $web
        try {
            Invoke-StageCommand npm.cmd @('ci', '--prefer-offline', '--no-audit', '--no-fund') (Join-Path $run 'web-install.log')
            Invoke-StageCommand npm.cmd @('run', 'build') (Join-Path $run 'web-build.log')
        } finally { Pop-Location }
        $build = Get-StageBuildIdentity $commit
        if (!$build) { throw 'Expected one Spring Boot JAR and a built Web index' }
        Write-StageJson $buildReceipt $build
    }

    $javaEnvironment = @{
        SPRING_DATASOURCE_PASSWORD = $appPassword; SMARTBI_POSTGRES_PASSWORD = $smartPassword
        JWT_SECRET = $jwtSecret; CRETAS_JWT_SECRET = $jwtSecret
        INTERNAL_API_SECRET = $internalSecret
    }
    $javaArguments = @('-Xmx2g', '-jar', $build.jar, '--spring.profiles.active=pg', '--server.address=127.0.0.1',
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
    Start-StageProcess java $javaExe $javaArguments $javaPath $run $state $javaEnvironment
    Wait-StageComponent java $commit $state 1200
    $manifest.health.java = $true
    $manifest.flywayMaxVersion = Invoke-StageSql cretas_stage_db @('-tAc',
        "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY string_to_array(version,'.')::int[] DESC LIMIT 1")
    if (!$manifest.flywayMaxVersion) { throw 'Flyway history is empty' }
    $canonical = Join-Path $javaPath 'src/main/resources/ai/factory-intent-catalog.json'
    $catalogReadback = Invoke-StageCatalogTool $pythonExe @($catalogTool, 'verify', $catalogSnapshot, '--canonical', $canonical) $PSScriptRoot $catalogEnvironment
    if ($catalogReadback.Data.version -ceq $manifest.catalog.version) {
        $manifest.catalog = $catalogReadback.Data
    }
    if ($catalogReadback.ExitCode) {
        $manifest.catalog.status = if ($catalogReadback.ExitCode -eq 1) { 'missing' } else { 'unmeasured' }
        if ($catalogReadback.Data.issue) { $manifest.catalog.issue = $catalogReadback.Data.issue }
        $result = $catalogReadback.ExitCode
        throw 'Stage platform catalog verification failed. See manifest.json.'
    }
    if ($manifest.catalog.status -cne 'ready') { throw 'Platform catalog snapshot changed during startup' }
    $manifest.seedRows = Initialize-StageSeed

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
    foreach ($key in $retrievalEnvironment.Keys) { $pythonEnvironment[$key] = $retrievalEnvironment[$key] }
    $ask = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'ask-models.json') | ConvertFrom-Json
    # The worker environment is scrubbed by Start-StageProcess. Pass the
    # two switches explicitly. Never forward cloud credentials without daily approval.
    $aliyun = $env:LLM_ALIYUN_ENABLED -ceq '1'
    $pythonEnvironment.LLM_ALIYUN_ENABLED = if ($aliyun) { '1' } else { '0' }
    $decisionCloud = $env:LLM_ALIYUN_DECISION_ENABLED -cne '0'
    $pythonEnvironment.LLM_ALIYUN_DECISION_ENABLED = if ($decisionCloud) { '1' } else { '0' }
    $needsCloud = $aliyun -or $decisionCloud
    $needsLocal = !$aliyun -or !$decisionCloud
    $requiredSettings = @()
    if ($needsCloud) { $requiredSettings += $ask.environment }
    if ($needsLocal) { $requiredSettings += 'LLM_LOCAL_CANADA_API_KEY' }
    $localSettings = @{}
    $missing = @(
        foreach ($name in $requiredSettings) {
            $value = Get-StageSetting $name
            if ([string]::IsNullOrWhiteSpace($value)) { $name } else { $localSettings[$name] = $value.Trim() }
        }
    )
    $approved = (Get-StageSetting CRETAS_STAGE_LLM_APPROVED_DATE) -eq (Get-Date -Format 'yyyy-MM-dd')
    $decisionUrl = $null
    $safeEndpoint = [uri]::TryCreate([string]$localSettings['LLM_ALIYUN_C_DECISION_URL'], [UriKind]::Absolute, [ref]$decisionUrl) -and
        $decisionUrl.Scheme -eq 'https' -and
        ($decisionUrl.Host -eq 'dashscope.aliyuncs.com' -or $decisionUrl.Host -match '^ws-[a-z0-9]+\.cn-beijing\.maas\.aliyuncs\.com$') -and
        $decisionUrl.IsDefaultPort -and !$decisionUrl.UserInfo -and !$decisionUrl.Query -and !$decisionUrl.Fragment
    if ($needsLocal) {
        if ($localSettings.ContainsKey('LLM_LOCAL_CANADA_API_KEY')) {
            $pythonEnvironment.LLM_LOCAL_CANADA_API_KEY = $localSettings.LLM_LOCAL_CANADA_API_KEY
        }
        $localModel = Get-StageSetting LLM_LOCAL_27B_MODEL
        if ($localModel) { $pythonEnvironment.LLM_LOCAL_27B_MODEL = $localModel }
        $localUrl = Get-StageSetting LLM_LOCAL_CANADA_BASE_URL
        if ($localUrl) {
            if ($localUrl -notmatch '^http://127\.0\.0\.1:\d{2,5}/v1/?$') { throw 'Stage local model needs a loopback tunnel' }
            $pythonEnvironment.LLM_LOCAL_CANADA_BASE_URL = $localUrl
        }
    }
    if ($needsCloud -and !$missing.Count -and $approved -and $safeEndpoint) {
        foreach ($name in $ask.environment) { $pythonEnvironment[$name] = $localSettings[$name] }
        $bUrl = Get-StageSetting LLM_ALIYUN_DECISION_URL
        if ($decisionCloud -and $bUrl) {
            $endpoint = [uri]$bUrl
            if ($endpoint.Scheme -ne 'https' -or !$endpoint.IsDefaultPort -or $endpoint.UserInfo -or
                $endpoint.Query -or $endpoint.Fragment -or
                $endpoint.Host -notmatch '^(dashscope|ws-[a-z0-9]+\.cn-beijing\.maas)\.aliyuncs\.com$') {
                throw 'Stage requires a valid B decision endpoint'
            }
            $pythonEnvironment.LLM_ALIYUN_DECISION_URL = $bUrl
        }
    }
    # Production decides intent with Luna first (OpenAI Decisions API via LLM_EGRESS_PROXY), then the A/C chain.
    # Luna is enabled only when its key is present and the proxy is a loopback SOCKS endpoint.
    $choiceSettings = @{}
    foreach ($name in $ask.choiceEnvironment) {
        $value = Get-StageSetting $name
        if (![string]::IsNullOrWhiteSpace($value)) { $choiceSettings[$name] = $value.Trim() }
    }
    $loopbackProxy = [string]$choiceSettings['LLM_EGRESS_PROXY'] -match '^socks5h://127\.0\.0\.1:\d{2,5}$'
    $manifest.choiceConfigured = $false
    # Luna/OpenAI is opt-in per stage run: the daily approval alone never enables it (the OpenAI key is paused).
    $allowChoice = (Get-StageSetting CRETAS_STAGE_ALLOW_CHOICE_MODEL) -eq '1'
    if ($approved -and $allowChoice -and $choiceSettings.Count -eq @($ask.choiceEnvironment).Count -and $loopbackProxy) {
        foreach ($name in $ask.choiceEnvironment) { $pythonEnvironment[$name] = $choiceSettings[$name] }
        $manifest.choiceConfigured = $true
    }
    foreach ($option in $ask.decisionOptions.PSObject.Properties) { $pythonEnvironment[$option.Name] = [string]$option.Value }
    $manifest.llmConfigured = (!$needsCloud -or $pythonEnvironment.ContainsKey('LLM_ALIYUN_C_API_KEY')) -and
        (!$needsLocal -or $pythonEnvironment.ContainsKey('LLM_LOCAL_CANADA_API_KEY'))
    # The approved model set is derived from the router when run-python.py starts; there is no static list to record here.
    $manifest.askModels = @()
    $manifest.askMissingEnvironment = $missing
    $manifest.askConfigurationIssue = if ($missing.Count) { 'missing_local_environment' }
        elseif (!$needsCloud) { $null }
        elseif (!$approved) { 'model_quota_approval_missing' }
        elseif (!$safeEndpoint) { 'invalid_c_decision_endpoint' }
    $pythonSource = Join-Path $StageRoot 'backend/python'
    # Builds and migrations can outlive the connection used by the preflight.
    $manifest.retrievalTunnelRecheck = Open-StageRetrievalTunnels
    $tunnelExit = Get-StageRetrievalExit $manifest.retrievalTunnelRecheck
    if ($tunnelExit) {
        $result = $tunnelExit
        throw 'Stage retrieval tunnel unavailable before Python startup. See manifest.json.'
    }
    $manifest.retrieval = Measure-StageRetrieval $pythonExe $pythonSource $retrievalEnvironment
    $probeExit = Get-StageRetrievalExit $manifest.retrieval
    if ($probeExit) {
        $result = $probeExit
        throw 'Stage retrieval became unavailable before Python startup. See manifest.json.'
    }
    $pythonEnvironment.STAGE_ASK_OBSERVATIONS = Join-Path $run 'ask-models.jsonl'
    $pythonEnvironment.STAGE_ASK_MODELS_FILE = Join-Path $run 'ask-allowed-models.json'
    [IO.File]::WriteAllText($pythonEnvironment.STAGE_ASK_OBSERVATIONS, '', $StageUtf8)
    Start-StageProcess python $pythonExe @((Join-Path $PSScriptRoot 'run-python.py')) $pythonSource $run $state $pythonEnvironment
    Wait-StageComponent python $commit $state 600
    $manifest.health.python = $true
    Start-StageProcess web $nodeExe @((Join-Path $PSScriptRoot 'web.mjs'), (Join-Path $web 'dist'), $commit) $web $run $state
    Wait-StageComponent web $commit $state 180
    $manifest.health.web = $true
    $result = 0
} catch {
    Write-Host $_.Exception.Message
    if ($manifest) { $manifest.error = $_.Exception.Message }
    if ($mutating) {
        if ($state -and $state.postgresPrepared -and !$manifest.smartbiMaxVersion -and (Test-StagePort $StagePgPort)) {
            try { $manifest.smartbiMaxVersion = Invoke-StageSql smartbi_stage_db @('-tAc', 'SELECT max(version) FROM smartbi_migrations') }
            catch { Write-Host 'No SmartBI tracker readback available' }
        }
        try { Stop-StageProcesses } catch { Write-Host "Stage cleanup failed: $($_.Exception.Message)" }
    }
} finally {
    if ($manifest) {
        $manifest.status = $result
        $manifest.durationSeconds = [math]::Round($timer.Elapsed.TotalSeconds, 1)
        if ($result -eq 0) {
            $state.manifest = $manifest
            Write-StageJson $StageState $state
        }
        Write-StageJson (Join-Path $run 'manifest.json') $manifest
    }
    if ($acquired) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
exit $result
