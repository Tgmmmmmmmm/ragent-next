function Get-F18IsolationViolations {
    param(
        [bool]$NetworkInternal,
        [object[]]$Inspections
    )
    $violations = @()
    if (-not $NetworkInternal) {
        $violations += 'NETWORK_NOT_INTERNAL'
    }
    foreach ($inspection in $Inspections) {
        if (@($inspection.publishedPorts).Count -gt 0) {
            $violations += "HOST_PORT_PUBLISHED:$($inspection.name):$(
                @($inspection.publishedPorts) -join ',')"
        }
        if ([int]$inspection.gpuNamedDevices -gt 0 -or
                [int]$inspection.gpuDeviceRequests -gt 0) {
            $violations += "GPU_DEVICE_PRESENT:$($inspection.name)"
        }
        if (@($inspection.liveSecretEnvironmentNames).Count -gt 0) {
            $violations += "LIVE_SECRET_ENV_PRESENT:$($inspection.name):$(
                @($inspection.liveSecretEnvironmentNames) -join ',')"
        }
    }
    return $violations
}
