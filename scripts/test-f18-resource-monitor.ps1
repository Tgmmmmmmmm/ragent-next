$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'f18-resource-monitor.ps1')

$thresholds = @{
    HostMinimumBytes = 1GB
    DockerMinimumBytes = 256MB
    PagefileBaselineUsageMb = 1000.0
    PagefileSustainedDeltaMb = 512.0
    PagefileSustainedSeconds = 15.0
    MaximumSampleIntervalSeconds = 12.0
}

function New-Sample {
    param([double]$Seconds, [double]$Pagefile = 1000, [bool]$Oom = $false,
        [int64]$HostFree = 4GB, [int64]$DockerAvailable = 2GB)
    return [pscustomobject]@{
        monotonicSeconds = $Seconds
        pagefileCurrentUsageMb = $Pagefile
        hostFreeRamBytes = $HostFree
        dockerAvailableBytes = $DockerAvailable
        oomKilled = $Oom
    }
}

function Assert-Equal {
    param($Actual, $Expected, [string]$Message)
    if ($Actual -ne $Expected) {
        throw "$Message (expected=$Expected actual=$Actual)"
    }
}

$state = New-F18ResourceMonitorState
$state = Update-F18ResourceMonitorState $state (New-Sample 0 1600) $thresholds
Assert-Equal $state.PagefileOverSeconds 0 'Initial over-threshold sample must only start the monotonic timer'
$state = Update-F18ResourceMonitorState $state (New-Sample 10 1600) $thresholds
Assert-Equal $state.PagefileOverSeconds 10 'Over-threshold duration must use monotonic sample time'
Assert-Equal $state.StopReason $null 'Ten seconds must not stop before the 15-second threshold'
$state = Update-F18ResourceMonitorState $state (New-Sample 15 1600) $thresholds
Assert-Equal $state.StopReason 'SUSTAINED_PAGEFILE_GROWTH' 'Fifteen monotonic seconds must stop'

$reset = New-F18ResourceMonitorState
$reset = Update-F18ResourceMonitorState $reset (New-Sample 0 1600) $thresholds
$reset = Update-F18ResourceMonitorState $reset (New-Sample 6 1000) $thresholds
Assert-Equal $reset.PagefileOverSeconds 0 'Under-threshold sample must reset duration'
$reset = Update-F18ResourceMonitorState $reset (New-Sample 12 1600) $thresholds
Assert-Equal $reset.PagefileOverSeconds 0 'New over-threshold period restarts at zero'

$oom = New-F18ResourceMonitorState
$oom = Update-F18ResourceMonitorState $oom (New-Sample 0 1000 $true) $thresholds
Assert-Equal $oom.StopReason 'CONTAINER_OOM_KILLED' 'OOM must stop immediately'

$hostStop = New-F18ResourceMonitorState
$hostStop = Update-F18ResourceMonitorState $hostStop (New-Sample 0 1000 $false 512MB 2GB) $thresholds
Assert-Equal $hostStop.StopReason 'HOST_FREE_RAM_BELOW_1GIB' 'Host free-RAM breach must stop immediately'

$dockerStop = New-F18ResourceMonitorState
$dockerStop = Update-F18ResourceMonitorState $dockerStop (New-Sample 0 1000 $false 4GB 128MB) $thresholds
Assert-Equal $dockerStop.StopReason 'DOCKER_AVAILABLE_MEMORY_BELOW_256MIB' 'Docker available-memory breach must stop immediately'

$gap = New-F18ResourceMonitorState
$gap = Update-F18ResourceMonitorState $gap (New-Sample 0 1600) $thresholds
$gap = Update-F18ResourceMonitorState $gap (New-Sample 13 1600) $thresholds
Assert-Equal $gap.StopReason 'MONITORING_GAP_EXCEEDED' 'Long sampling gap must stop'
Assert-Equal $gap.PagefileOverSeconds 0 'Unobserved gap time must not accumulate into the pagefile threshold'

$samplingFailure = New-F18ResourceMonitorState
$samplingFailure = Update-F18ResourceMonitorState $samplingFailure $null $thresholds
Assert-Equal $samplingFailure.StopReason 'MONITORING_GAP_EXCEEDED' 'Sampling failure must stop as a monitoring gap'
Assert-Equal $samplingFailure.SamplingFailed $true 'Sampling failure must be recorded'

$atLimit = New-F18ResourceMonitorState
$atLimit = Update-F18ResourceMonitorState $atLimit (New-Sample 0 1000) $thresholds
$atLimit = Update-F18ResourceMonitorState $atLimit (New-Sample 12 1000) $thresholds
Assert-Equal $atLimit.StopReason $null 'Exactly 12 seconds must remain within the admitted sampling interval'

Write-Output 'F18_RESOURCE_MONITOR_TESTS=PASS (10 assertions)'
