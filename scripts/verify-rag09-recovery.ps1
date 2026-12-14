param(
    [string]$ProjectName = 'ragent-f17c-rag09',
    [string]$EvidencePath = 'evidence/f17c/rag09-recovery.json',
    [string]$OllamaVolume = 'ragent-f17-eval_ollama-data',
    [string]$Model = 'qwen3-embedding:0.6b',
    [string]$ExpectedModelDigest = 'ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$evidence = [IO.Path]::GetFullPath((Join-Path $root $EvidencePath))
if (Test-Path -LiteralPath $evidence) {
    throw "RAG-09 evidence already exists: $evidence"
}
if ((& git -C $root status --porcelain)) {
    throw 'RAG-09 verification requires a clean checkout'
}
$temporaryRoot = Join-Path ([IO.Path]::GetTempPath()) "ragent-rag09-$([Guid]::NewGuid().ToString('N'))"
$temporaryRoot = [IO.Path]::GetFullPath($temporaryRoot)
if (-not $temporaryRoot.StartsWith(
        [IO.Path]::GetFullPath([IO.Path]::GetTempPath()),
        [StringComparison]::OrdinalIgnoreCase)) {
    throw 'Temporary RAG-09 directory is outside the system temporary directory'
}
New-Item -ItemType Directory -Path $temporaryRoot | Out-Null

$overridePath = Join-Path $temporaryRoot 'compose.rag09.yaml'
@"
services:
  app:
    environment:
      APP_KNOWLEDGE_EMBEDDING_MODE: ollama
      APP_KNOWLEDGE_EMBEDDING_TIMEOUT: 1s

volumes:
  ollama-data:
    external: true
    name: $OllamaVolume

networks:
  fake-only:
    internal: true
    ipam:
      config:
        - subnet: 172.28.0.0/24
"@ | Set-Content -Encoding utf8 -LiteralPath $overridePath

$compose = @(
    'compose',
    '-p', $ProjectName,
    '-f', 'compose.yaml',
    '-f', $overridePath
)

function Invoke-Compose {
    & docker @compose @Args
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose $($Args -join ' ') failed with exit code $LASTEXITCODE"
    }
}

function Invoke-JsonRequest {
    param(
        [string]$Uri,
        [string]$Method,
        [Microsoft.PowerShell.Commands.WebRequestSession]$Session,
        [hashtable]$Headers,
        [object]$Body
    )
    $request = @{
        Uri = $Uri
        Method = $Method
        WebSession = $Session
        Headers = $Headers
        SkipHttpErrorCheck = $true
    }
    if ($null -ne $Body) {
        $request.ContentType = 'application/json'
        $request.Body = $Body | ConvertTo-Json -Compress
    }
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $response = Invoke-WebRequest @request
    $timer.Stop()
    $bodyText = if ($response.Content -is [byte[]]) {
        [Text.Encoding]::UTF8.GetString($response.Content)
    }
    else {
        [string]$response.Content
    }
    [pscustomobject]@{
        Status = [int]$response.StatusCode
        ElapsedMs = $timer.Elapsed.TotalMilliseconds
        Body = $bodyText
    }
}

function Login-And-OpenBase {
    param([string]$BaseUri)
    $originHeaders = @{ Origin = $BaseUri }
    $loginNonce = Invoke-RestMethod -Uri "$BaseUri/api/chat/nonce" -Method Get `
        -Headers $originHeaders -SessionVariable session
    $loginHeaders = @{ Origin = $BaseUri }
    $loginHeaders[$loginNonce.headerName] = $loginNonce.token
    $login = Invoke-WebRequest -Uri "$BaseUri/api/auth/login" -Method Post `
        -WebSession $session -Headers $loginHeaders `
        -ContentType 'application/x-www-form-urlencoded' `
        -Body @{ username = 'e2e-user'; password = 'synthetic-e2e-password' }
    if ([int]$login.StatusCode -ne 200) {
        throw "Synthetic account login failed with HTTP $([int]$login.StatusCode)"
    }
    $me = Invoke-RestMethod -Uri "$BaseUri/api/auth/me" -Method Get `
        -WebSession $session -Headers $originHeaders
    if ($me.username -ne 'e2e-user') {
        throw 'Synthetic account session identity did not match'
    }
    $nonce = Invoke-RestMethod -Uri "$BaseUri/api/chat/nonce" -Method Get `
        -Headers $originHeaders -WebSession $session
    $headers = @{ Origin = $BaseUri }
    $headers[$nonce.headerName] = $nonce.token
    [pscustomobject]@{
        Session = $session
        Headers = $headers
        OriginHeaders = $originHeaders
    }
}

function Get-KnowledgeBaseId {
    param(
        [string]$BaseUri,
        $Auth,
        [string]$Name
    )
    $page = Invoke-RestMethod -Uri "$BaseUri/api/knowledge-bases?page=0&size=20" `
        -Method Get -WebSession $Auth.Session -Headers $Auth.OriginHeaders
    $match = @($page.items | Where-Object { $_.name -eq $Name })
    if ($match.Count -ne 1) {
        throw "Expected one synthetic knowledge base named $Name"
    }
    return $match[0].id
}

function Count-EmbedRequests {
    param([string]$ContainerId)
    $lines = & docker logs $ContainerId 2>&1
    return @($lines | Where-Object { $_ -match 'POST\s+"/api/embed"' }).Count
}

$scriptSha256 = (Get-FileHash -Algorithm SHA256 -LiteralPath $PSCommandPath).Hash.ToLowerInvariant()
$result = [ordered]@{
    status = 'FAIL'
    sourceSha = (& git -C $root rev-parse HEAD).Trim()
    sourceTree = (& git -C $root rev-parse 'HEAD^{tree}').Trim()
    checkoutClean = $true
    scriptSha256 = $scriptSha256
    projectName = $ProjectName
    ollamaVolume = $OllamaVolume
    model = $Model
    expectedModelDigest = $ExpectedModelDigest
}

$baseUri = 'http://127.0.0.1:8080'
$baseName = "RAG09 synthetic $([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())"

try {
    Invoke-Compose --profile ollama up --detach --wait --wait-timeout 180 postgres ollama
    Invoke-Compose up --detach --wait --wait-timeout 180 app proxy
    Invoke-Compose --profile verify run --rm account-init

    $ollamaId = (Invoke-Compose ps -q ollama).Trim()
    if (-not $ollamaId) {
        throw 'Ollama container identity was unavailable'
    }
    $result.ollamaContainerId = $ollamaId
    $result.ollamaImage = (& docker inspect $ollamaId --format '{{.Config.Image}}').Trim()
    $appId = (Invoke-Compose ps -q app).Trim()
    $appImage = (& docker inspect $appId --format '{{.Config.Image}}').Trim()
    $result.appImage = $appImage
    $result.appImageId = (& docker image inspect $appImage --format '{{.Id}}').Trim()
    $tags = & docker exec -T $appId curl --silent --show-error --max-time 10 `
        http://ollama:11434/api/tags | ConvertFrom-Json
    $runtimeModel = @($tags.models | Where-Object {
            $_.name -eq $Model -or $_.model -eq $Model
        })
    if ($runtimeModel.Count -ne 1) {
        throw 'Runtime Ollama model identity was unavailable'
    }
    $result.modelDigest = $runtimeModel[0].digest
    if (($result.modelDigest -replace '^sha256:', '') -ne $ExpectedModelDigest) {
        throw 'Runtime Ollama model digest did not match'
    }

    $auth = Login-And-OpenBase $baseUri
    $created = Invoke-JsonRequest -Uri "$baseUri/api/knowledge-bases" -Method Post `
        -Session $auth.Session -Headers $auth.Headers `
        -Body @{ name = $baseName }
    if ($created.Status -ne 201) {
        throw "Knowledge base creation failed with HTTP $($created.Status)"
    }
    $knowledgeBaseId = ($created.Body | ConvertFrom-Json).id

    $before = Count-EmbedRequests $ollamaId
    $longQuery = ('synthetic RAG-09 alpine observatory cancellation ' + `
        ('lantern timetable weather closed open deck passenger evidence ' * 30)).Substring(0, 1900)
    $first = Invoke-JsonRequest -Uri "$baseUri/api/knowledge-bases/$knowledgeBaseId/search" `
        -Method Post -Session $auth.Session -Headers $auth.Headers `
        -Body @{ query = $longQuery; limit = 5 }
    $afterFirst = Count-EmbedRequests $ollamaId

    $second = Invoke-JsonRequest -Uri "$baseUri/api/knowledge-bases/$knowledgeBaseId/search" `
        -Method Post -Session $auth.Session -Headers $auth.Headers `
        -Body @{ query = 'synthetic second request must not dispatch'; limit = 5 }
    $afterSecond = Count-EmbedRequests $ollamaId

    $result.uncertainty = [ordered]@{
        firstStatus = $first.Status
        firstElapsedMs = $first.ElapsedMs
        firstBody = $first.Body
        secondStatus = $second.Status
        secondElapsedMs = $second.ElapsedMs
        secondBody = $second.Body
        ollamaEmbedRequestsBeforeFirst = $before
        ollamaEmbedRequestsAfterFirst = $afterFirst
        ollamaEmbedRequestsAfterSecond = $afterSecond
    }
    if ($first.Status -ne 503 -or $first.Body -notmatch 'inference_unavailable') {
        throw 'The real Ollama request did not enter the expected uncertain state'
    }
    if ($second.Status -ne 503 -or $second.Body -notmatch 'inference_unavailable') {
        throw 'The poisoned Gate did not reject the second request'
    }
    if ($afterFirst -ne $before + 1 -or $afterSecond -ne $afterFirst) {
        throw 'The uncertain second request was not blocked before Ollama dispatch'
    }

    $beforeStop = & docker inspect $ollamaId --format '{{json .State}}' | ConvertFrom-Json
    & docker stop $ollamaId | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw 'Controlled Ollama stop failed'
    }
    $afterStop = & docker inspect $ollamaId --format '{{json .State}}' | ConvertFrom-Json
    $result.oldProcessExit = [ordered]@{
        beforeStatus = $beforeStop.Status
        afterStatus = $afterStop.Status
        exitCode = $afterStop.ExitCode
        oomKilled = $afterStop.OOMKilled
        finishedAt = $afterStop.FinishedAt
    }
    if ($beforeStop.Status -ne 'running' -or $afterStop.Status -ne 'exited' -or $afterStop.OOMKilled) {
        throw 'The controlled old Ollama process exit was not confirmed'
    }

    Invoke-Compose --profile ollama up --detach --wait --wait-timeout 180 ollama
    $ollamaId = (Invoke-Compose ps -q ollama).Trim()
    $appId = (Invoke-Compose ps -q app).Trim()
    $warmBody = @{
        model = $Model
        input = @('Synthetic RAG-09 post-restart warmup')
        truncate = $false
    } | ConvertTo-Json -Compress
    $warm = & docker exec -i $appId curl --silent --show-error --max-time 60 `
        -H 'Content-Type: application/json' -d $warmBody `
        http://ollama:11434/api/embed
    if ($LASTEXITCODE -ne 0) {
        throw 'Post-restart Ollama warmup failed'
    }
    Invoke-Compose up --detach --force-recreate --wait --wait-timeout 180 app proxy

    $recoveredAuth = Login-And-OpenBase $baseUri
    $recoveredBaseId = Get-KnowledgeBaseId $baseUri $recoveredAuth $baseName
    $probe = Invoke-JsonRequest `
        -Uri "$baseUri/api/knowledge-bases/$recoveredBaseId/search" `
        -Method Post -Session $recoveredAuth.Session -Headers $recoveredAuth.Headers `
        -Body @{ query = 'synthetic post restart capacity probe'; limit = 5 }
    $result.recovery = [ordered]@{
        status = $probe.Status
        elapsedMs = $probe.ElapsedMs
        body = $probe.Body
        restartedOllamaContainerId = $ollamaId
    }
    if ($probe.Status -ne 200) {
        throw "Post-restart search failed with HTTP $($probe.Status)"
    }

    $result.contractInterpretation = @(
        'The client timeout entered an uncertain transport state.'
        'The Gate remained closed and rejected a second request before Ollama dispatch.'
        'Capacity was restored only after the old Ollama process exited and both Ollama and app were restarted.'
    ) -join ' '
    $result.verificationChecks = 'PASS'
}
catch {
    $failure = $_
    $result.error = $failure.Exception.Message
}
finally {
    $cleanupFailure = $null
    try {
        & docker @compose --profile ollama down
        if ($LASTEXITCODE -ne 0) {
            throw "docker compose down failed with exit code $LASTEXITCODE"
        }
        $result.cleanup = 'PASS'
    }
    catch {
        $cleanupFailure = $_
        $result.cleanup = 'FAIL'
        $result.cleanupError = $cleanupFailure.Exception.Message
    }
    if (Test-Path -LiteralPath $temporaryRoot) {
        try {
            Remove-Item -LiteralPath $temporaryRoot -Recurse -Force
        }
        catch {
            $cleanupFailure = $_
            $result.cleanup = 'FAIL'
            $result.cleanupError = $cleanupFailure.Exception.Message
        }
    }
    $result.completedAt = [DateTimeOffset]::UtcNow.ToString('o')
    $result.status = if ($null -eq $failure -and $null -eq $cleanupFailure -and
            $result.verificationChecks -eq 'PASS' -and $result.cleanup -eq 'PASS') {
        'PASS'
    }
    else {
        'FAIL'
    }
    $evidenceDirectory = Split-Path -Parent $evidence
    New-Item -ItemType Directory -Path $evidenceDirectory -Force | Out-Null
    $result | ConvertTo-Json -Depth 10 | Set-Content -Encoding utf8 -LiteralPath $evidence
}
if ($null -ne $failure) {
    throw $failure
}
if ($null -ne $cleanupFailure) {
    throw $cleanupFailure
}
