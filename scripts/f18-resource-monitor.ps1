function New-F18ResourceMonitorState {
    return @{
        PreviousSampleMonotonicSeconds = $null
        PagefileOverSinceMonotonicSeconds = $null
        PagefileOverSeconds = 0.0
        MonitoringGapSeconds = $null
        SamplingFailed = $false
        StopReason = $null
    }
}

function Update-F18ResourceMonitorState {
    param(
        [hashtable]$State,
        [AllowNull()][pscustomobject]$Sample,
        [hashtable]$Thresholds
    )
    if ($State.StopReason) {
        return $State
    }
    if ($null -eq $Sample -or ($Sample.PSObject.Properties['samplingFailed'] -and
            $Sample.samplingFailed)) {
        $State.SamplingFailed = $true
        $State.StopReason = 'MONITORING_GAP_EXCEEDED'
        return $State
    }
    if ($null -ne $State.PreviousSampleMonotonicSeconds) {
        $gap = [double]$Sample.monotonicSeconds -
            [double]$State.PreviousSampleMonotonicSeconds
        $State.MonitoringGapSeconds = $gap
        if ($gap -lt 0 -or $gap -gt [double]$Thresholds.MaximumSampleIntervalSeconds) {
            $State.StopReason = 'MONITORING_GAP_EXCEEDED'
            return $State
        }
    }
    $State.PreviousSampleMonotonicSeconds = [double]$Sample.monotonicSeconds
    if ($Sample.oomKilled) {
        $State.StopReason = 'CONTAINER_OOM_KILLED'
        return $State
    }
    if ($Sample.hostFreeRamBytes -lt $Thresholds.HostMinimumBytes) {
        $State.StopReason = 'HOST_FREE_RAM_BELOW_1GIB'
        return $State
    }
    if ($Sample.dockerAvailableBytes -lt $Thresholds.DockerMinimumBytes) {
        $State.StopReason = 'DOCKER_AVAILABLE_MEMORY_BELOW_256MIB'
        return $State
    }
    $pagefileExcessMb = $Sample.pagefileCurrentUsageMb -
        $Thresholds.PagefileBaselineUsageMb
    if ($pagefileExcessMb -ge $Thresholds.PagefileSustainedDeltaMb) {
        if ($null -eq $State.PagefileOverSinceMonotonicSeconds) {
            $State.PagefileOverSinceMonotonicSeconds = [double]$Sample.monotonicSeconds
        }
        $State.PagefileOverSeconds = [double]$Sample.monotonicSeconds -
            [double]$State.PagefileOverSinceMonotonicSeconds
        if ($State.PagefileOverSeconds -ge $Thresholds.PagefileSustainedSeconds) {
            $State.StopReason = 'SUSTAINED_PAGEFILE_GROWTH'
        }
    }
    else {
        $State.PagefileOverSinceMonotonicSeconds = $null
        $State.PagefileOverSeconds = 0.0
    }
    return $State
}
