$ErrorActionPreference = 'Stop'

$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$runnerPath = Join-Path $root 'scripts/run-f18-checkpoint-c.ps1'
$composePath = Join-Path $root 'compose.f18-c.yaml'
$dockerfilePath = Join-Path $root 'Dockerfile.f18-c'
$localTestPath = Join-Path $root 'backend/src/test/java/dev/ragent/next/knowledge/AdvancedRagSelectionLocalTests.java'
$rulesPath = Join-Path $root 'backend/src/test/resources/rag/research/f18/selection-v1.1/selection-execution-rules-v1.1.json'
$requestPath = Join-Path $root 'evidence/f18-checkpoint-c-offline/real-run-request.json'
$runner = Get-Content -LiteralPath $runnerPath -Raw
$compose = Get-Content -LiteralPath $composePath -Raw
$localTest = Get-Content -LiteralPath $localTestPath -Raw
$rules = Get-Content -LiteralPath $rulesPath -Raw | ConvertFrom-Json
$request = Get-Content -LiteralPath $requestPath -Raw | ConvertFrom-Json

$tokens = $null
$parseErrors = $null
[void][System.Management.Automation.Language.Parser]::ParseFile(
    $runnerPath, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count -ne 0) {
    throw "Checkpoint C runner has PowerShell parse errors: $($parseErrors -join '; ')"
}

$requiredRunnerText = @(
    "'ragent-f18-c'",
    "'evidence/f18-checkpoint-c'",
    "'compose.f18-c.yaml'",
    "'Dockerfile.f18-c'",
    "'f18-resource-monitor.ps1'",
    "'f18-reconciliation.ps1'",
    "'f18-cleanup-orchestrator.ps1'",
    "'f18-isolation.ps1'",
    "Get-F18ThreeWayReconciliation",
    "local-embedding-report.json",
    "_ollama-data"
)
foreach ($text in $requiredRunnerText) {
    if (-not $runner.Contains($text)) {
        throw "Checkpoint C runner is missing reviewed mechanism: $text"
    }
}

$requiredComposeText = @(
    'name: ragent-f18-c',
    'image: ragent-f18-c-backend-test:local',
    '-Dtest=AdvancedRagSelectionLocalTests',
    'RAGENT_F18_C_ENABLED: "true"',
    'RAGENT_F18_C_MODE: "REAL_LOCAL"',
    'RAGENT_F18_C_REPORT: /workspace/evidence/f18-checkpoint-c/local-embedding-report.json',
    'mem_limit: 512m',
    'mem_limit: 2048m',
    'mem_limit: 768m',
    'internal: true',
    'pull_policy: never',
    'restart: "no"',
    'no-new-privileges:true',
    'com.docker.network.bridge.enable_ip_masquerade: "false"'
)
foreach ($text in $requiredComposeText) {
    if (-not $compose.Contains($text)) {
        throw "Checkpoint C Compose is missing reviewed boundary: $text"
    }
}
if ($compose -match '(?m)^\s*ports:') {
    throw 'Checkpoint C Compose must not publish host ports'
}
if ($compose -match 'RAGENT_(NEXT_KEY|LIVE_GRANT_KEY|FINAL_RAG_EVAL_GRANT_KEY)') {
    throw 'Checkpoint C Compose must not carry Live credentials'
}
if (-not (Test-Path -LiteralPath $dockerfilePath)) {
    throw 'Checkpoint C Dockerfile is missing'
}
foreach ($text in @('@Timeout(1800)', 'RAGENT_F18_C_ENABLED',
        'AdvancedRagSelectionStudy.MAX_EMBED_REQUESTS',
        'productionSearchUncachedNanos', 'bm25ExtraComputeNanos',
        'rrfExtraComputeNanos', 'NOT_RUN_SEALED_NOT_READ')) {
    if (-not $localTest.Contains($text)) {
        throw "Checkpoint C local test is missing required evidence boundary: $text"
    }
}
$configIds = @($rules.configs | ForEach-Object { $_.id }) -join ','
if ($configIds -ne 'C-00,C-01a,C-01b,C-02,C-03') {
    throw "Checkpoint C matrix is not fixed: $configIds"
}
if ($rules.embedding.maximumEmbedRequests -ne 72 -or
        $rules.promotion.denseSaturatedAt -ne 32 -or
        $rules.promotion.alternativeRankingOrCharacterBenefitPath -ne 'NOT_ALLOWED') {
    throw 'Checkpoint C execution rules drifted from the approved budget or promotion boundary'
}
$resourceRoot = Join-Path $root 'backend/src/test/resources/rag/research/f18/selection-v1.1'
$hashChecks = @(
    @('datasetSha256', 'selection-dataset-v1.json'),
    @('manifestSha256', 'selection-manifest.json'),
    @('executionRulesSha256', 'selection-execution-rules-v1.1.json'),
    @('candidateRulesSha256', 'selection-rules-candidate.md'),
    @('staticValidationDetailsSha256', 'static-validation-details.json')
)
foreach ($check in $hashChecks) {
    $hashPath = Join-Path $resourceRoot $check[1]
    $actual = (Get-FileHash -Algorithm SHA256 -LiteralPath $hashPath).Hash.ToLowerInvariant()
    if ($request.inputHashes.($check[0]) -ne $actual) {
        throw "Real-run request hash drift: $($check[1])"
    }
}
if ($request.maximumApplicationCalls.totalEmbedRequests -ne 72 -or
        $request.maximumEmbeddingInput.codePoints -ne 31170 -or
        $request.maximumEmbeddingInput.utf8Bytes -ne 44444 -or
        $request.data.unanswerableQuestions -ne 8 -or
        $request.promotion.denseSaturatedDecision -ne 'KEEP_DENSE') {
    throw 'Real-run request drifted from the fixed Selection v1.1 boundaries'
}

Write-Output 'F18_CHECKPOINT_C_RUNNER_TESTS=PASS (syntax + fixed test + isolation + limits + reconciliation reuse)'
