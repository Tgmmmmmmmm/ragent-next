param(
    [string]$ProjectName = 'ragent-f18-b',
    [string]$EvidenceDirectory = 'evidence/f18-checkpoint-b',
    [string]$PreparedModelVolume = 'ragent-f17-eval_ollama-data'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$evidence = [IO.Path]::GetFullPath((Join-Path $root $EvidenceDirectory))
$standardOutput = Join-Path $evidence 'test-console.out.log'
$standardError = Join-Path $evidence 'test-console.err.log'
$environmentReport = Join-Path $evidence 'environment-report.json'
$hostPreRunMinBytes = 3GB
$hostRuntimeMinBytes = 1GB
$dockerRuntimeMinBytes = 256MB
$memoryCapsMib = 512 + 2048 + 768
$dockerCapacityMinBytes = ($memoryCapsMib + 256) * 1MB
$pagefileSustainedDeltaMb = 512
$pagefileSamplesRequired = 3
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
            envNames = @($inspect.Config.Env | ForEach-Object { ($_ -split '=', 2)[0] })
        }
    }
    return $items
}

function Get-RuntimeSample {
    param([int64]$DockerMemTotalBytes)
    $dockerUsed = Get-DockerUsedBytes
    $oom = $false
    foreach ($item in Get-ProjectInspections) {
        if ($item.oomKilled) {
            $oom = $true
        }
    }
    return [ordered]@{
        at = [DateTime]::UtcNow.ToString('o')
        hostFreeRamBytes = Get-HostFreeRamBytes
        pagefileCurrentUsageMb = Get-PagefileUsageMb
        dockerUsedBytes = $dockerUsed
        dockerAvailableBytes = $DockerMemTotalBytes - $dockerUsed
        oomKilled = $oom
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
$samples = @()
$observedLimits = @()
$containerOom = $false
$hostMayRun = $false
$preflight = [ordered]@{}
$resourceSampling = [ordered]@{
    intervalsSeconds = 2
    hostMinimumFreeRamBytes = $hostRuntimeMinBytes
    dockerMinimumAvailableBytes = $dockerRuntimeMinBytes
    pagefileSustainedDeltaMb = $pagefileSustainedDeltaMb
    pagefileSamplesRequired = $pagefileSamplesRequired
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

    $runArgs = $composeArgs + @(
        'run', '--rm', '--no-deps', '--pull', 'never', 'backend-test'
    )
    $testProcess = Start-Process -FilePath 'docker' -ArgumentList $runArgs `
        -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput $standardOutput -RedirectStandardError $standardError
    $pagefileHighSamples = 0
    while (-not $testProcess.HasExited) {
        $sample = Get-RuntimeSample $dockerMemTotal
        $samples += $sample
        $currentInspections = @(Get-ProjectInspections)
        if ($currentInspections.Count -ge $observedLimits.Count) {
            $observedLimits = $currentInspections
        }
        if ($sample.hostFreeRamBytes -lt $hostRuntimeMinBytes) {
            $stopReason = 'HOST_FREE_RAM_BELOW_1GIB'
            break
        }
        if ($sample.dockerAvailableBytes -lt $dockerRuntimeMinBytes) {
            $stopReason = 'DOCKER_AVAILABLE_MEMORY_BELOW_256MIB'
            break
        }
        if ($sample.oomKilled) {
            $containerOom = $true
            $stopReason = 'CONTAINER_OOM_KILLED'
            break
        }
        if (($sample.pagefileCurrentUsageMb - $pagefileBaseline) -ge $pagefileSustainedDeltaMb) {
            $pagefileHighSamples++
            if ($pagefileHighSamples -ge $pagefileSamplesRequired) {
                $stopReason = 'SUSTAINED_PAGEFILE_GROWTH'
                break
            }
        }
        else {
            $pagefileHighSamples = 0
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
    $finalSample = Get-RuntimeSample $dockerMemTotal
    $samples += $finalSample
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
    }
}
catch {
    $failure = $_.Exception.Message
}
finally {
    try {
        if ($composeStarted) {
            & docker @composeArgs down --volumes --remove-orphans *> (Join-Path $evidence 'cleanup.log')
            if ($LASTEXITCODE -ne 0) {
                throw "Compose cleanup failed with exit code $LASTEXITCODE"
            }
            $remainingVolumes = @(& docker volume ls -q --filter "name=^${ProjectName}_ollama-data$")
            foreach ($remaining in $remainingVolumes) {
                Invoke-Docker -Arguments @('volume', 'rm', $remaining) |
                    Add-Content -LiteralPath (Join-Path $evidence 'cleanup.log')
            }
            $cleanup = 'PASS'
        }
        elseif ($volumeCreated) {
            & docker volume rm "${ProjectName}_ollama-data" *> (Join-Path $evidence 'cleanup.log')
            if ($LASTEXITCODE -ne 0) {
                throw "Volume cleanup failed with exit code $LASTEXITCODE"
            }
            $cleanup = 'PASS'
        }
        else {
            $cleanup = 'NOT_CREATED'
        }
    }
    catch {
        $cleanup = "FAILED: $($_.Exception.Message)"
    }
}

if ($null -eq $failure -and $cleanup -notin @('PASS', 'NOT_CREATED')) {
    $failure = "Cleanup did not complete: $cleanup"
}
$completed = ($null -eq $failure) -and ($null -eq $stopReason) -and
    ($testExitCode -eq 0) -and ($cleanup -eq 'PASS') -and
    (Test-Path -LiteralPath (Join-Path $evidence 'local-embedding-report.json'))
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
