param(
    [string]$ProjectName = 'ragent-f18-b',
    [string]$EvidenceDirectory = 'evidence/f18-checkpoint-b',
    [string]$PreparedModelVolume = 'ragent-f17-eval_ollama-data'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
. (Join-Path $PSScriptRoot 'f18-resource-monitor.ps1')
. (Join-Path $PSScriptRoot 'f18-reconciliation.ps1')
. (Join-Path $PSScriptRoot 'f18-cleanup-orchestrator.ps1')
. (Join-Path $PSScriptRoot 'f18-isolation.ps1')
$evidence = [IO.Path]::GetFullPath((Join-Path $root $EvidenceDirectory))
$standardOutput = Join-Path $evidence 'test-console.out.log'
$standardError = Join-Path $evidence 'test-console.err.log'
$environmentReport = Join-Path $evidence 'environment-report.json'
$ollamaServerLog = Join-Path $evidence 'ollama-server.log'
$ollamaListLog = Join-Path $evidence 'ollama-list.txt'
$cleanupLogPath = Join-Path $evidence 'cleanup.log'
$hostPreRunMinBytes = 3GB
$hostRuntimeMinBytes = 1GB
$dockerRuntimeMinBytes = 256MB
$memoryCapsMib = 512 + 2048 + 768
$dockerCapacityMinBytes = ($memoryCapsMib + 256) * 1MB
$pagefileSustainedDeltaMb = 512
$pagefileSustainedSeconds = 15
$maxSampleIntervalSeconds = 12
$pgImage = 'pgvector/pgvector:pg17@sha256:5b07d56d9dff59b4dcfa6bb385f1870c9c4a2f30389bab4444e8d361e0739061'
$ollamaImage = 'ollama/ollama:0.40.22@sha256:d7edb5650ebf7affccf385e66c64dd65c73bb4d49b8d56f9d1250f5873ffcc06'
$busyboxImage = 'busybox:1.37.0@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec'
$baseTestImage = 'ragent-f17-eval-backend-test:latest'
$f18TestImage = 'ragent-f18-b-backend-test:local'

if ((& git -C $root rev-parse --abbrev-ref HEAD).Trim() -ne 'f-18/advanced-rag-research-eval') {
    throw 'F-18 B run requires branch f-18/advanced-rag-research-eval'
}
if (& git -C $root status --porcelain) {
    throw 'F-18 B run requires a clean checkout'
}
if (Test-Path -LiteralPath $evidence) {
    throw "F-18 B evidence directory already exists: $evidence"
}
$sourceSha = (& git -C $root rev-parse HEAD).Trim()
$sourceTree = (& git -C $root rev-parse 'HEAD^{tree}').Trim()

function Invoke-Docker {
    param([string[]]$Arguments)
    & docker @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "docker $($Arguments -join ' ') failed with exit code $LASTEXITCODE"
    }
}

function Get-HostFreeRamBytes {
    $os = Get-CimInstance Win32_OperatingSystem
    return [int64]$os.FreePhysicalMemory * 1024
}

function Get-HostTotalRamBytes {
    $os = Get-CimInstance Win32_OperatingSystem
    return [int64]$os.TotalVisibleMemorySize * 1024
}

function Get-PagefileUsageMb {
    $total = (Get-CimInstance Win32_PageFileUsage |
        Measure-Object -Property CurrentUsage -Sum).Sum
    if ($null -eq $total) {
        return 0
    }
    return [double]$total
}

function Get-DockerMemTotalBytes {
    return [int64](& docker info --format '{{.MemTotal}}').Trim()
}

function Convert-ToBytes {
    param([string]$Value)
    if ($Value -notmatch '^\s*([0-9.]+)\s*([KMG]i?B|B)\s*$') {
        throw "Unrecognized Docker memory value: $Value"
    }
    $number = [double]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
    switch ($Matches[2]) {
        'B' { return [int64]$number }
        'KiB' { return [int64]($number * 1KB) }
        'KB' { return [int64]($number * 1KB) }
        'MiB' { return [int64]($number * 1MB) }
        'MB' { return [int64]($number * 1MB) }
        'GiB' { return [int64]($number * 1GB) }
        'GB' { return [int64]($number * 1GB) }
        default { throw "Unrecognized Docker memory unit: $($Matches[2])" }
    }
}

function Get-DockerUsedBytes {
    $lines = & docker stats --no-stream --format '{{.Name}}|{{.MemUsage}}'
    if ($LASTEXITCODE -ne 0) {
        throw "docker stats failed with exit code $LASTEXITCODE"
    }
    [int64]$total = 0
    foreach ($line in @($lines)) {
        if ([string]::IsNullOrWhiteSpace($line)) {
            continue
        }
        $parts = $line -split '\|', 2
        $usage = $parts[1] -split ' / ', 2
        $total += Convert-ToBytes $usage[0]
    }
    return $total
}

function Get-ProjectContainerIds {
    return @(& docker ps -aq --filter "label=com.docker.compose.project=$ProjectName")
}

function Get-ProjectInspections {
    $items = @()
    foreach ($id in Get-ProjectContainerIds) {
        $raw = & docker inspect $id
        if ($LASTEXITCODE -ne 0) {
            throw "docker inspect failed for $id"
        }
        $inspect = $raw | ConvertFrom-Json
        $publishedPorts = @()
        if ($null -ne $inspect.NetworkSettings.Ports) {
            foreach ($port in $inspect.NetworkSettings.Ports.PSObject.Properties) {
                if ($null -ne $port.Value) {
                    $publishedPorts += $port.Name
                }
            }
        }
        $gpuNamedDevices = if ($null -eq $inspect.HostConfig.Devices) {
            0
        }
        else {
            @($inspect.HostConfig.Devices).Count
        }
        $gpuDeviceRequests = if ($null -eq $inspect.HostConfig.DeviceRequests) {
            0
        }
        else {
            @($inspect.HostConfig.DeviceRequests).Count
        }
        $envNames = @($inspect.Config.Env | ForEach-Object { ($_ -split '=', 2)[0] })
        $liveSecretNames = @($envNames | Where-Object {
            $_ -in @('RAGENT_NEXT_KEY', 'RAGENT_LIVE_GRANT_KEY',
                'RAGENT_FINAL_RAG_EVAL_GRANT_KEY')
        })
        $items += [ordered]@{
            id = $id
            name = $inspect.Name.TrimStart('/')
            image = $inspect.Config.Image
            service = $inspect.Config.Labels.'com.docker.compose.service'
            status = $inspect.State.Status
            oomKilled = [bool]$inspect.State.OOMKilled
            exitCode = [int]$inspect.State.ExitCode
            memoryLimitBytes = [int64]$inspect.HostConfig.Memory
            memorySwapLimitBytes = [int64]$inspect.HostConfig.MemorySwap
            nanoCpus = [int64]$inspect.HostConfig.NanoCpus
            pidsLimit = if ($null -eq $inspect.HostConfig.PidsLimit) { 0 } else { [int64]$inspect.HostConfig.PidsLimit }
            publishedPorts = $publishedPorts
            gpuNamedDevices = $gpuNamedDevices
            gpuDeviceRequests = $gpuDeviceRequests
            liveSecretEnvironmentNames = $liveSecretNames
            envNames = $envNames
        }
    }
    return $items
}

function Get-RuntimeSample {
    param([int64]$DockerMemTotalBytes, [double]$MonotonicSeconds)
    $dockerUsed = Get-DockerUsedBytes
    $oom = $false
    foreach ($item in Get-ProjectInspections) {
        if ($item.oomKilled) {
            $oom = $true
        }
    }
    return [ordered]@{
        at = [DateTime]::UtcNow.ToString('o')
        monotonicSeconds = $MonotonicSeconds
        hostFreeRamBytes = Get-HostFreeRamBytes
        pagefileCurrentUsageMb = Get-PagefileUsageMb
        dockerUsedBytes = $dockerUsed
        dockerAvailableBytes = $DockerMemTotalBytes - $dockerUsed
        oomKilled = $oom
        pagefileOverThresholdSeconds = 0.0
    }
}

$startedAt = [DateTime]::UtcNow
$failure = $null
$stopReason = $null
$testExitCode = $null
$buildCompleted = $false
$builtTestImageId = $null
$sourceVolumeCopied = $false
$volumeCreated = $false
$composeStarted = $false
$cleanup = 'NOT_RUN'
$networkInternal = $null
$isolationAdmission = 'NOT_RUN'
$isolationViolations = @()
$composePsCapture = 'NOT_RUN'
$serverLogCapture = 'NOT_RUN'
$ollamaListCapture = 'NOT_RUN'
$serverLogAudit = $null
$serverReconciliation = $null
$modelIdentity = $null
$collectionErrors = @()
$cleanupErrors = @()
$evidenceCollectionResults = @()
$cleanupStepResults = @()
$samples = @()
$observedLimits = @()
$containerOom = $false
$hostMayRun = $false
$preflight = [ordered]@{}
$resourceSampling = [ordered]@{
    sleepSeconds = 2
    actualSamplePeriodSeconds = $null
    clock = 'System.Diagnostics.Stopwatch monotonic'
    hostMinimumFreeRamBytes = $hostRuntimeMinBytes
    dockerMinimumAvailableBytes = $dockerRuntimeMinBytes
    pagefileSustainedDeltaMb = $pagefileSustainedDeltaMb
    pagefileSustainedSeconds = $pagefileSustainedSeconds
    maxSampleIntervalSeconds = $maxSampleIntervalSeconds
    kernelHardLimits = 'Container mem_limit/memswap_limit are enforced continuously by Docker; sampled thresholds can stop only at the next completed sample'
}
$composeArgs = @(
    'compose', '-p', $ProjectName, '--project-directory', $root,
    '-f', (Join-Path $root 'compose.f18-b.yaml')
)

try {
    New-Item -ItemType Directory -Path $evidence | Out-Null
    $imageBefore = [ordered]@{}
    foreach ($name in @($pgImage, $ollamaImage, $busyboxImage, $baseTestImage)) {
        $id = & docker image inspect $name --format '{{.Id}}' 2>$null
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($id)) {
            throw "Required local image is missing (no pull permitted): $name"
        }
        $imageBefore[$name] = $id.Trim()
    }
    $sourceVolume = & docker volume inspect $PreparedModelVolume --format '{{.Mountpoint}}' 2>$null
    if ($LASTEXITCODE -ne 0) {
        throw "Prepared model volume is missing: $PreparedModelVolume"
    }
    $volumeUsers = @(& docker ps -q --filter "volume=$PreparedModelVolume")
    if ($volumeUsers.Count -ne 0) {
        throw "Prepared model volume is in use: $PreparedModelVolume"
    }
    $existingProjectContainers = @(& docker ps -aq --filter "label=com.docker.compose.project=$ProjectName")
    if ($existingProjectContainers.Count -ne 0) {
        throw "Compose project already has containers: $ProjectName"
    }
    $existingProjectVolumes = @(& docker volume ls -q --filter "label=com.docker.compose.project=$ProjectName")
    if ($existingProjectVolumes.Count -ne 0) {
        throw "Compose project already has labeled volumes: $ProjectName"
    }
    $destinationVolumes = @(& docker volume ls -q --filter "name=^${ProjectName}_ollama-data$")
    if ($destinationVolumes.Count -ne 0) {
        throw 'Destination model volume already exists'
    }

    $hostFree = Get-HostFreeRamBytes
    $hostTotal = Get-HostTotalRamBytes
    $pagefileBaseline = Get-PagefileUsageMb
    $dockerMemTotal = Get-DockerMemTotalBytes
    $dockerNcpu = [int](& docker info --format '{{.NCPU}}').Trim()
    $dockerUsedBefore = Get-DockerUsedBytes
    $dockerAvailableBefore = $dockerMemTotal - $dockerUsedBefore
    $preflight = [ordered]@{
        sourceSha = $sourceSha
        sourceTree = $sourceTree
        hostTotalRamBytes = $hostTotal
        hostFreeRamBytes = $hostFree
        hostMinimumRequiredBytes = $hostPreRunMinBytes
        pagefileCurrentUsageMb = $pagefileBaseline
        dockerNcpu = $dockerNcpu
        dockerMemTotalBytes = $dockerMemTotal
        dockerUsedBytesBefore = $dockerUsedBefore
        dockerAvailableBytesBefore = $dockerAvailableBefore
        dockerMinimumCapacityBytes = $dockerCapacityMinBytes
        preparedModelVolume = $PreparedModelVolume
        preparedModelVolumeMountpoint = $sourceVolume.Trim()
        imageIds = $imageBefore
    }
    if ($hostFree -lt $hostPreRunMinBytes) {
        throw "Host free RAM is below 3 GiB: $hostFree bytes"
    }
    if ($dockerMemTotal -lt $dockerCapacityMinBytes -or $dockerAvailableBefore -lt $dockerCapacityMinBytes) {
        throw "Docker capacity is below the required memory caps plus 256 MiB"
    }
    $hostMayRun = $true

    $buildLog = Join-Path $evidence 'image-build.log'
    & docker build --pull=false --network=none -f (Join-Path $root 'Dockerfile.f18-b') `
        -t $f18TestImage $root *> $buildLog
    if ($LASTEXITCODE -ne 0) {
        throw "F-18 test image build failed with exit code $LASTEXITCODE"
    }
    $buildCompleted = $true
    $builtTestImageId = (& docker image inspect $f18TestImage --format '{{.Id}}').Trim()

    Invoke-Docker -Arguments @('volume', 'create', "${ProjectName}_ollama-data") | Out-Host
    $volumeCreated = $true
    $copyLog = Join-Path $evidence 'model-volume-copy.log'
    & docker run --rm --network none --pull never `
        -v "${PreparedModelVolume}:/from:ro" `
        -v "${ProjectName}_ollama-data:/to" `
        $busyboxImage sh -c 'cp -a /from/. /to/' *> $copyLog
    if ($LASTEXITCODE -ne 0) {
        throw "Prepared model volume copy failed with exit code $LASTEXITCODE"
    }
    $sourceVolumeCopied = $true

    $env:RAGENT_F18_SOURCE_COMMIT = $sourceSha
    $env:RAGENT_F18_SOURCE_TREE = $sourceTree
    $composeStarted = $true
    Invoke-Docker -Arguments ($composeArgs + @(
        'up', '--detach', '--wait', '--wait-timeout', '180',
        '--pull', 'never', '--no-build', 'postgres', 'ollama'
    )) | Out-Host

    $internal = (& docker network inspect "${ProjectName}_f18-internal" `
        --format '{{.Internal}}').Trim()
    if ($internal -ne 'true') {
        throw "F-18 network is not internal: $internal"
    }
    $networkInternal = $true
    $admissionInspections = @(Get-ProjectInspections)
    $isolationViolations = @(Get-F18IsolationViolations `
        -NetworkInternal $true -Inspections $admissionInspections)
    if ($isolationViolations.Count -gt 0) {
        $isolationAdmission = 'FAILED'
        throw "ISOLATION_ADMISSION_FAILED: $($isolationViolations -join '; ')"
    }
    $isolationAdmission = 'PASS'

    $runArgs = $composeArgs + @(
        'run', '--rm', '--no-deps', '--pull', 'never', 'backend-test'
    )
    $testProcess = Start-Process -FilePath 'docker' -ArgumentList $runArgs `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput $standardOutput -RedirectStandardError $standardError
    $samplingClock = [Diagnostics.Stopwatch]::StartNew()
    $monitorState = New-F18ResourceMonitorState
    $monitorThresholds = @{
        HostMinimumBytes = $hostRuntimeMinBytes
        DockerMinimumBytes = $dockerRuntimeMinBytes
        PagefileBaselineUsageMb = $pagefileBaseline
        PagefileSustainedDeltaMb = $pagefileSustainedDeltaMb
        PagefileSustainedSeconds = $pagefileSustainedSeconds
        MaximumSampleIntervalSeconds = $maxSampleIntervalSeconds
    }
    while (-not $testProcess.HasExited) {
        $monotonicSeconds = $samplingClock.Elapsed.TotalSeconds
        $sample = $null
        $samplingError = $null
        try {
            $sample = Get-RuntimeSample $dockerMemTotal $monotonicSeconds
            $currentInspections = @(Get-ProjectInspections)
        }
        catch {
            $samplingError = $_.Exception.Message
            $sample = $null
        }
        $monitorState = Update-F18ResourceMonitorState `
            -State $monitorState -Sample $sample -Thresholds $monitorThresholds
        if ($null -eq $sample) {
            $samples += [ordered]@{
                at = [DateTime]::UtcNow.ToString('o')
                monotonicSeconds = $monotonicSeconds
                samplingFailed = $true
                samplingError = $samplingError
                pagefileOverThresholdSeconds = $monitorState.PagefileOverSeconds
            }
            $stopReason = $monitorState.StopReason
            break
        }
        $sample.pagefileOverThresholdSeconds = $monitorState.PagefileOverSeconds
        $samples += $sample
        if ($currentInspections.Count -ge $observedLimits.Count) {
            $observedLimits = $currentInspections
        }
        $isolationViolations = @(Get-F18IsolationViolations `
            -NetworkInternal ([bool]$networkInternal) -Inspections $currentInspections)
        if ($isolationViolations.Count -gt 0) {
            $isolationAdmission = 'FAILED'
            $stopReason = 'ISOLATION_ADMISSION_FAILED'
            break
        }
        if ($monitorState.StopReason) {
            $stopReason = $monitorState.StopReason
            if ($stopReason -eq 'CONTAINER_OOM_KILLED') {
                $containerOom = $true
            }
            break
        }
        Start-Sleep -Seconds 2
    }
    if ($null -ne $stopReason) {
        & docker @composeArgs kill 2>$null | Out-Null
        if (-not $testProcess.WaitForExit(30000)) {
            Stop-Process -Id $testProcess.Id -Force -ErrorAction SilentlyContinue
        }
    }
    $testProcess.WaitForExit()
    $testExitCode = $testProcess.ExitCode
    if ($testExitCode -ne 0 -and $null -eq $stopReason) {
        $stopReason = "TEST_PROCESS_EXIT_$testExitCode"
    }

    $finalInspections = @(Get-ProjectInspections)
    if ($observedLimits.Count -eq 0) {
        $observedLimits = $finalInspections
    }
    foreach ($item in $finalInspections) {
        if ($item.oomKilled) {
            $containerOom = $true
        }
    }
    $finalIsolationViolations = @(Get-F18IsolationViolations `
        -NetworkInternal ([bool]$networkInternal) -Inspections $finalInspections)
    if ($finalIsolationViolations.Count -gt 0) {
        $isolationAdmission = 'FAILED'
        $isolationViolations = $finalIsolationViolations
        if ($null -eq $stopReason) {
            $stopReason = 'ISOLATION_ADMISSION_FAILED'
        }
    }
    $finalMonotonicSeconds = $samplingClock.Elapsed.TotalSeconds
    $finalSample = $null
    $finalSamplingError = $null
    try {
        $finalSample = Get-RuntimeSample $dockerMemTotal $finalMonotonicSeconds
    }
    catch {
        $finalSamplingError = $_.Exception.Message
    }
    $monitorState = Update-F18ResourceMonitorState `
        -State $monitorState -Sample $finalSample -Thresholds $monitorThresholds
    if ($null -eq $finalSample) {
        $samples += [ordered]@{
            at = [DateTime]::UtcNow.ToString('o')
            monotonicSeconds = $finalMonotonicSeconds
            samplingFailed = $true
            samplingError = $finalSamplingError
            pagefileOverThresholdSeconds = $monitorState.PagefileOverSeconds
        }
    }
    else {
        $finalSample.pagefileOverThresholdSeconds = $monitorState.PagefileOverSeconds
        $samples += $finalSample
    }
    if ($null -eq $stopReason -and $monitorState.StopReason) {
        $stopReason = $monitorState.StopReason
        if ($stopReason -eq 'CONTAINER_OOM_KILLED') {
            $containerOom = $true
        }
    }
    if ($samples.Count -gt 0) {
        $minHostFree = ($samples | ForEach-Object { $_.hostFreeRamBytes } |
            Measure-Object -Minimum).Minimum
        $maxPagefile = ($samples | ForEach-Object { $_.pagefileCurrentUsageMb } |
            Measure-Object -Maximum).Maximum
        $minDockerAvailable = ($samples | ForEach-Object { $_.dockerAvailableBytes } |
            Measure-Object -Minimum).Minimum
        $resourceSampling['minimumHostFreeRamBytes'] = $minHostFree
        $resourceSampling['maximumPagefileUsageMb'] = $maxPagefile
        $resourceSampling['minimumDockerAvailableBytes'] = $minDockerAvailable
        $periods = @()
        for ($index = 1; $index -lt $samples.Count; $index++) {
            $periods += ([double]$samples[$index].monotonicSeconds -
                [double]$samples[$index - 1].monotonicSeconds)
        }
        if ($periods.Count -gt 0) {
            $periodsSorted = @($periods | Sort-Object)
            $middle = [int][Math]::Floor($periodsSorted.Count / 2)
            $median = if ($periodsSorted.Count % 2 -eq 1) {
                $periodsSorted[$middle]
            }
            else {
                ($periodsSorted[$middle - 1] + $periodsSorted[$middle]) / 2
            }
            $resourceSampling['actualSamplePeriodSeconds'] = [ordered]@{
                count = $periods.Count
                min = [Math]::Round(($periods | Measure-Object -Minimum).Minimum, 3)
                median = [Math]::Round($median, 3)
                max = [Math]::Round(($periods | Measure-Object -Maximum).Maximum, 3)
            }
        }
        $resourceSampling['maximumPagefileOverThresholdSeconds'] =
            ($samples | ForEach-Object { $_.pagefileOverThresholdSeconds } |
                Measure-Object -Maximum).Maximum
    }
}
catch {
    $failure = $_.Exception.Message
}
finally {
    try {
        $ollamaContainerName = "${ProjectName}-ollama-1"
        $evidenceSteps = @()
        if ($composeStarted) {
            $evidenceSteps += @{
                Name = 'composePs'
                Action = { & docker @composeArgs ps -q ollama }
            }
            $evidenceSteps += @{
                Name = 'ollamaLogs'
                Action = {
                    & docker logs --timestamps $ollamaContainerName *> $ollamaServerLog
                    if ($LASTEXITCODE -ne 0) {
                        throw "docker logs failed with exit code $LASTEXITCODE"
                    }
                    'captured'
                }
            }
            $evidenceSteps += @{
                Name = 'ollamaList'
                Action = {
                    & docker exec $ollamaContainerName ollama list *> $ollamaListLog
                    if ($LASTEXITCODE -ne 0) {
                        throw "ollama list failed with exit code $LASTEXITCODE"
                    }
                    'captured'
                }
            }
        }
        if ($evidenceSteps.Count -gt 0) {
            $evidenceBatch = Invoke-F18StepBatch -Steps $evidenceSteps
            $evidenceCollectionResults = @($evidenceBatch.results)
            $collectionErrors = @($evidenceBatch.errors)
            foreach ($result in $evidenceCollectionResults) {
                switch ($result.name) {
                    'composePs' {
                        $composePsCapture = $result.status
                    }
                    'ollamaLogs' {
                        $serverLogCapture = if ($result.status -eq 'PASS') {
                            'PASS'
                        }
                        else {
                            "FAILED: $($result.error)"
                        }
                    }
                    'ollamaList' {
                        $ollamaListCapture = if ($result.status -eq 'PASS') {
                            'PASS'
                        }
                        else {
                            "FAILED: $($result.error)"
                        }
                    }
                }
            }
        }
    }
    catch {
        $collectionErrors += "Evidence collection orchestrator failed: $($_.Exception.Message)"
    }
    try {
        $cleanupSteps = @()
        if ($composeStarted) {
            $cleanupSteps += @{
                Name = 'composeDown'
                Action = {
                    & docker @composeArgs down --volumes --remove-orphans *> $cleanupLogPath
                    if ($LASTEXITCODE -ne 0) {
                        throw "Compose down failed with exit code $LASTEXITCODE"
                    }
                    'completed'
                }
            }
        }
        if ($volumeCreated) {
            $cleanupSteps += @{
                Name = 'removePreparedVolume'
                Action = {
                    $remainingVolumes = @(& docker volume ls -q `
                        --filter "name=^${ProjectName}_ollama-data$")
                    foreach ($remaining in $remainingVolumes) {
                        & docker volume rm $remaining *>> $cleanupLogPath
                        if ($LASTEXITCODE -ne 0) {
                            throw "Volume removal failed for $remaining with exit code $LASTEXITCODE"
                        }
                    }
                    'completed'
                }
            }
        }
        if ($cleanupSteps.Count -gt 0) {
            $cleanupBatch = Invoke-F18StepBatch -Steps $cleanupSteps
            $cleanupStepResults = @($cleanupBatch.results)
            $cleanupErrors = @($cleanupBatch.errors)
            if ($cleanupErrors.Count -eq 0) {
                $cleanup = 'PASS'
            }
            else {
                $cleanup = "FAILED: $($cleanupErrors -join '; ')"
            }
        }
        elseif (-not $composeStarted -and -not $volumeCreated) {
            $cleanup = 'NOT_CREATED'
        }
    }
    catch {
        $cleanupErrors += "Cleanup orchestrator failed: $($_.Exception.Message)"
        $cleanup = "FAILED: $($cleanupErrors -join '; ')"
    }
}

if ($null -eq $failure -and $collectionErrors.Count -gt 0) {
    $failure = "Evidence collection errors: $($collectionErrors -join '; ')"
}
elseif ($null -eq $failure -and $composePsCapture -eq 'FAILED') {
    $failure = 'Compose evidence container lookup failed'
}
if ($serverLogCapture -eq 'PASS' -and
        (Test-Path -LiteralPath (Join-Path $evidence 'local-embedding-report.json'))) {
    $embeddingReport = Get-Content -LiteralPath (Join-Path $evidence 'local-embedding-report.json') `
        -Raw -Encoding UTF8 | ConvertFrom-Json
    $modelIdentity = $embeddingReport.modelIdentity
    $serverLines = Get-Content -LiteralPath $ollamaServerLog -Encoding UTF8
    $serverLogAudit = Get-F18OllamaServerLogAudit -Lines $serverLines
    $serverReconciliation = Get-F18ThreeWayReconciliation `
        -EmbeddingReport $embeddingReport -ServerAudit $serverLogAudit
}
if ($null -eq $failure -and $serverLogCapture -ne 'PASS') {
    $failure = "Server log capture did not complete: $serverLogCapture"
}
elseif ($null -eq $failure -and $null -eq $serverReconciliation) {
    $failure = 'Server-side three-way reconciliation was not produced'
}
elseif ($null -eq $failure -and $serverReconciliation.status -ne 'PASS') {
    $failure = 'Server-side three-way reconciliation failed'
}
if ($null -eq $failure -and $cleanup -notin @('PASS', 'NOT_CREATED')) {
    $failure = "Cleanup did not complete: $cleanup"
}
$completed = ($null -eq $failure) -and ($null -eq $stopReason) -and
    ($testExitCode -eq 0) -and ($cleanup -eq 'PASS') -and
    ($collectionErrors.Count -eq 0) -and ($cleanupErrors.Count -eq 0) -and
    ($isolationAdmission -eq 'PASS') -and
    ($serverLogCapture -eq 'PASS') -and
    ($null -ne $serverReconciliation) -and
    ($serverReconciliation.status -eq 'PASS') -and
    (Test-Path -LiteralPath (Join-Path $evidence 'local-embedding-report.json'))
$publishedPorts = @($observedLimits | ForEach-Object { $_.publishedPorts } |
    Where-Object { $_ })
$liveSecretNames = @($observedLimits | ForEach-Object {
    $_.liveSecretEnvironmentNames
} | Where-Object { $_ } | Select-Object -Unique)
$gpuNamedDevices = ($observedLimits | ForEach-Object { $_.gpuNamedDevices } |
    Measure-Object -Maximum).Maximum
$gpuDeviceRequests = ($observedLimits | ForEach-Object { $_.gpuDeviceRequests } |
    Measure-Object -Maximum).Maximum
$environment = [ordered]@{
    schemaVersion = 1
    study = 'F-18 checkpoint B environment'
    status = if ($completed) { 'COMPLETED' } else { 'FAILED' }
    startedAt = $startedAt.ToString('o')
    endedAt = [DateTime]::UtcNow.ToString('o')
    sourceSha = $sourceSha
    sourceTree = $sourceTree
    projectName = $ProjectName
    preflight = $preflight
    hostMayRun = $hostMayRun
    buildCompleted = $buildCompleted
    builtTestImageId = $builtTestImageId
    sourceVolumeCopied = $sourceVolumeCopied
    composeStarted = $composeStarted
    testExitCode = $testExitCode
    stopReason = $stopReason
    failure = $failure
    containerOomKilled = $containerOom
    cleanup = $cleanup
    isolationAdmission = $isolationAdmission
    isolationViolations = $isolationViolations
    networkChecks = [ordered]@{
        internal = $networkInternal
        publishedPorts = $publishedPorts
        gpuNamedDevices = $gpuNamedDevices
        gpuDeviceRequests = $gpuDeviceRequests
        liveSecretEnvironmentNames = $liveSecretNames
    }
    serverLogCapture = $serverLogCapture
    ollamaListCapture = $ollamaListCapture
    composePsCapture = $composePsCapture
    evidenceCollectionResults = $evidenceCollectionResults
    collectionErrors = $collectionErrors
    cleanupStepResults = $cleanupStepResults
    cleanupErrors = $cleanupErrors
    modelIdentity = $modelIdentity
    serverLogAudit = $serverLogAudit
    serverReconciliation = $serverReconciliation
    resourceSampling = $resourceSampling
    observedContainerLimits = $observedLimits
    samples = $samples
    testConsole = [ordered]@{
        stdout = 'test-console.out.log'
        stderr = 'test-console.err.log'
    }
}
$json = $environment | ConvertTo-Json -Depth 10
[IO.File]::WriteAllText($environmentReport, $json + [Environment]::NewLine,
    [Text.UTF8Encoding]::new($false))

if (-not $completed) {
    $failureMessage = "F-18 B run failed with test exit code $testExitCode"
    if ($failure) {
        $failureMessage = $failure
    }
    elseif ($stopReason) {
        $failureMessage = $stopReason
    }
    throw $failureMessage
}
