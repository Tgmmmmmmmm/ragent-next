param(
    [Parameter(Mandatory)]
    [string]$GrantKey,
    [Parameter(Mandatory)]
    [string]$ReportPath,
    [string]$DatasetResource = '/rag/eval/f17-final-v2.json',
    [string]$DatasetSha256 = '8f718dd50f48ceb6a09820879e42fac9b4527c0e7c6169936c3eafccd3005de2',
    [string]$SafetyResource = '/rag/eval/f17-final-v2-safety.json',
    [string]$SafetySha256 = '84c7ceb2ce729383454e238881533d82176eb0e4d1d7c46b2ea595749a5f1493',
    [string]$EvalAccount = 'knowledge-f17-final-v2-eval',
    [string]$ProjectName = 'ragent-final-eval-live',
    [switch]$ConfirmLiveEvaluation
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

if (-not $ConfirmLiveEvaluation) {
    throw 'Explicit -ConfirmLiveEvaluation is required for the irreversible Live Eval.'
}
if (-not (Test-Path Env:RAGENT_NEXT_KEY)) {
    throw 'RAGENT_NEXT_KEY is required for a separately authorized Live Eval.'
}

$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
if ((git -C $root status --porcelain)) {
    throw 'RAG final Eval requires a clean checkout.'
}
$sourceSha = (git -C $root rev-parse HEAD).Trim()
$sourceTree = (git -C $root rev-parse 'HEAD^{tree}').Trim()
$report = [System.IO.Path]::GetFullPath($ReportPath)
if (Test-Path -LiteralPath $report) {
    throw "RAG final Eval report already exists: $report"
}
$reportDirectory = Split-Path -Parent $report
$reportFile = Split-Path -Leaf $report
$sidecarStem = [IO.Path]::GetFileNameWithoutExtension($reportFile)
$manualReview = Join-Path $reportDirectory "$sidecarStem.manual-fact-review.json"
$manualSafetyReview = Join-Path $reportDirectory "$sidecarStem.manual-safety-review.json"
foreach ($existing in @($manualReview, $manualSafetyReview)) {
    if (Test-Path -LiteralPath $existing) {
        throw "RAG final Eval sidecar already exists: $existing"
    }
}
New-Item -ItemType Directory -Path $reportDirectory -Force | Out-Null

$env:RAGENT_FINAL_RAG_EVAL_CANDIDATE_SHA = $sourceSha
$env:RAGENT_FINAL_RAG_EVAL_CANDIDATE_TREE = $sourceTree
$env:RAGENT_LIVE_GRANT_KEY = $GrantKey
$env:RAGENT_LIVE_EGRESS_IP = '172.31.0.10'

$compose = @(
    'compose',
    '-p', $ProjectName,
    '-f', 'compose.yaml',
    '-f', 'compose.stub.yaml',
    '-f', 'compose.live.yaml',
    '-f', 'compose.f17-eval.yaml',
    '-f', 'compose.f17-live-eval.yaml'
)

try {
    docker @compose --profile ollama up --detach --wait --wait-timeout 180 `
        postgres ollama egress-gateway
    docker @compose build backend-test
    docker @compose run --rm --no-deps `
        --volume "${reportDirectory}:/workspace/backend/target/rag-final-eval" `
        -e RAGENT_FINAL_RAG_EVAL_ENABLED=true `
        -e RAGENT_FINAL_RAG_EVAL_MODE=LIVE `
        -e RAGENT_FINAL_RAG_EVAL_GRANT_KEY=$GrantKey `
        -e RAGENT_FINAL_RAG_EVAL_DATASET_RESOURCE=$DatasetResource `
        -e RAGENT_FINAL_RAG_EVAL_DATASET_SHA256=$DatasetSha256 `
        -e RAGENT_FINAL_RAG_EVAL_SAFETY_RESOURCE=$SafetyResource `
        -e RAGENT_FINAL_RAG_EVAL_SAFETY_SHA256=$SafetySha256 `
        -e RAGENT_FINAL_RAG_EVAL_ACCOUNT=$EvalAccount `
        -e "RAGENT_FINAL_RAG_EVAL_REPORT=/workspace/backend/target/rag-final-eval/$reportFile" `
        backend-test ./mvnw --offline --batch-mode --no-transfer-progress `
        -Dtest=FinalRagEvaluationAcceptanceTests test
}
finally {
    docker @compose --profile ollama down
}
