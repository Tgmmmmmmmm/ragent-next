function New-F18ResourceMonitorState {
    return @{
        PagefileOverSinceMonotonicSeconds = $null
        PagefileOverSeconds = 0.0
        StopReason = $null
    }
}

function Update-F18ResourceMonitorState {
    param(
        [hashtable]$State,
        [pscustomobject]$Sample,
        [hashtable]$Thresholds
    )
    if ($State.StopReason) {
        return $State
    }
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
