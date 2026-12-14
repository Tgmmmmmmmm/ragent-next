$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'f18-isolation.ps1')

$clean = [pscustomobject]@{
    name = 'ollama'
    publishedPorts = @()
    gpuNamedDevices = 0
    gpuDeviceRequests = 0
    liveSecretEnvironmentNames = @()
}
$violations = @(Get-F18IsolationViolations -NetworkInternal $true -Inspections @($clean))
if ($violations.Count -ne 0) {
    throw 'Clean synthetic isolation result must pass'
}

$bad = [pscustomobject]@{
    name = 'backend-test'
    publishedPorts = @('8080/tcp')
    gpuNamedDevices = 1
    gpuDeviceRequests = 1
    liveSecretEnvironmentNames = @('RAGENT_NEXT_KEY')
}
$violations = @(Get-F18IsolationViolations -NetworkInternal $false -Inspections @($bad))
foreach ($expected in @('NETWORK_NOT_INTERNAL', 'HOST_PORT_PUBLISHED',
        'GPU_DEVICE_PRESENT', 'LIVE_SECRET_ENV_PRESENT')) {
    if (-not ($violations | Where-Object { $_ -like "$expected*" })) {
        throw "Expected isolation violation missing: $expected"
    }
}

Write-Output 'F18_ISOLATION_TESTS=PASS (clean pass + internal/port/GPU/Live-secret violations)'
