param(
    [switch]$ReuseFakeOnlyNetwork
)

$ErrorActionPreference = 'Stop'

$projectName = 'ragent-next-egress-verify'
$temporaryRoot = Join-Path ([IO.Path]::GetTempPath()) "ragent-egress-$([Guid]::NewGuid().ToString('N'))"
$temporaryRootResolved = [IO.Path]::GetFullPath($temporaryRoot)
$systemTempResolved = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())

if (-not $temporaryRootResolved.StartsWith($systemTempResolved, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'Temporary verification directory is outside the system temporary directory'
}

New-Item -ItemType Directory -Path $temporaryRootResolved | Out-Null
$composeFiles = @('-f', 'compose.yaml', '-f', 'compose.live.yaml')
if ($ReuseFakeOnlyNetwork) {
    $overridePath = Join-Path $temporaryRootResolved 'reuse-fake-only-network.yaml'
    @'
networks:
  fake-only:
    external: true
    name: ragent-next_fake-only
'@ | Set-Content -Encoding utf8 -LiteralPath $overridePath
    $composeFiles += @('-f', $overridePath)
}
$dockerCompose = @('compose') + $composeFiles + @(
    '--profile', 'verify',
    '--profile', 'egress-verify',
    '-p', $projectName
)

function Invoke-Compose {
    & docker @dockerCompose @Args
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose $($Args -join ' ') failed with exit code $LASTEXITCODE"
    }
}

function Invoke-ProbeSuccess {
    param([string]$Name, [string]$Script)
    & docker @dockerCompose exec -T egress-probe sh -c $Script
    if ($LASTEXITCODE -ne 0) {
        throw "$Name unexpectedly failed"
    }
    Write-Output "$Name=PASS"
}

function Invoke-ProbeFailure {
    param([string]$Name, [string]$Script)
    & docker @dockerCompose exec -T egress-probe sh -c $Script
    if ($LASTEXITCODE -eq 0) {
        throw "$Name unexpectedly succeeded"
    }
    Write-Output "$Name=PASS_DENIED"
}

function Get-GatewayLog {
    $lines = & docker @dockerCompose exec -T egress-gateway sh -c `
        'if [ -f /tmp/egress-access.log ]; then cat /tmp/egress-access.log; fi'
    if ($LASTEXITCODE -ne 0) {
        throw 'Gateway access log could not be read'
    }
    return @($lines | Where-Object { $_ -match '\|' })
}

function Get-SniCount {
    param([string[]]$Lines, [string]$ServerName)
    $count = 0
    foreach ($line in $Lines) {
        $parts = $line -split '\|', 8
        if ($parts.Count -ge 3 -and $parts[2] -ceq $ServerName) {
            $count++
        }
    }
    return $count
}

$dummyKey = Join-Path $temporaryRootResolved 'unused-empty-key'
New-Item -ItemType File -Path $dummyKey | Out-Null
$env:RAGENT_LIVE_GRANT_KEY = 'unused-product-grant'
$env:RAGENT_LIVE_API_KEY_FILE = $dummyKey

try {
    $configJson = & docker @dockerCompose config --format json
    if ($LASTEXITCODE -ne 0) {
        throw 'Compose configuration is invalid'
    }
    $config = $configJson | ConvertFrom-Json

    $appNetworks = @($config.services.app.networks.PSObject.Properties.Name | Sort-Object)
    if (($appNetworks -join ',') -ne 'fake-only') {
        throw "App networks are not internal-only: $($appNetworks -join ',')"
    }
    $gatewayNetworks = @($config.services.'egress-gateway'.networks.PSObject.Properties.Name | Sort-Object)
    if (($gatewayNetworks -join ',') -ne 'fake-only,provider-egress') {
        throw "Gateway networks are unexpected: $($gatewayNetworks -join ',')"
    }
    $probeNetworks = @($config.services.'egress-probe'.networks.PSObject.Properties.Name | Sort-Object)
    if (($probeNetworks -join ',') -ne 'fake-only') {
        throw "Probe networks are not internal-only: $($probeNetworks -join ',')"
    }
    $providerEgressServices = @(
        $config.services.PSObject.Properties |
            Where-Object { $_.Value.networks.PSObject.Properties.Name -contains 'provider-egress' } |
            ForEach-Object { $_.Name } |
            Sort-Object
    )
    if (($providerEgressServices -join ',') -ne 'egress-gateway') {
        throw "Provider egress is not gateway-only: $($providerEgressServices -join ',')"
    }
    $expectedNginxImage = 'nginxinc/nginx-unprivileged:stable-alpine@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03'
    foreach ($serviceName in @('egress-gateway', 'egress-probe')) {
        $service = $config.services.$serviceName
        if ($service.image -ne $expectedNginxImage) {
            throw "$serviceName does not use the approved Nginx image"
        }
        if ($service.read_only -ne $true) {
            throw "$serviceName does not use a read-only root filesystem"
        }
        if (($service.cap_drop -join ',') -ne 'ALL') {
            throw "$serviceName does not drop all capabilities"
        }
        if (($service.security_opt -join ',') -notmatch 'no-new-privileges:true') {
            throw "$serviceName does not disable privilege escalation"
        }
    }
    if (($config.services.'egress-gateway'.cap_add -join ',') -ne 'NET_BIND_SERVICE') {
        throw 'Gateway capabilities differ from the single required bind capability'
    }
    if ($config.services.'egress-gateway'.secrets -or $config.services.'egress-gateway'.environment) {
        throw 'Gateway unexpectedly receives application secrets or environment'
    }
    $appHosts = [string]($config.services.app.extra_hosts -join ',')
    if ($appHosts -notmatch 'api\.deepseek\.com[=:]172\.28\.0\.10') {
        throw 'App does not map api.deepseek.com to the dedicated gateway'
    }
    Write-Output 'COMPOSE_TOPOLOGY=PASS'

    Invoke-Compose down --remove-orphans
    Invoke-Compose up --detach --wait egress-gateway egress-probe canary-target
    $gatewayUid = (& docker @dockerCompose exec -T egress-gateway id -u) -join ''
    if ($LASTEXITCODE -ne 0 -or $gatewayUid.Trim() -ne '101') {
        throw "Gateway is not running as the expected unprivileged uid: $gatewayUid"
    }
    Invoke-Compose run --rm canary-control
    Write-Output 'CONTROL_CANARY=PASS'

    $gatewayConfig = & docker @dockerCompose exec -T egress-gateway nginx -T 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw 'Gateway configuration could not be inspected'
    }
    $gatewayConfigText = $gatewayConfig -join "`n"
    foreach ($required in @(
            'api.deepseek.com api.deepseek.com:443;',
            'default 127.0.0.1:1;',
            'proxy_next_upstream off;',
            'listen 443;',
            'ssl_preread on;')) {
        if (-not $gatewayConfigText.Contains($required)) {
            throw "Gateway configuration is missing: $required"
        }
    }
    Write-Output 'GATEWAY_POLICY_CONFIG=PASS'

    $probeResolution = & docker @dockerCompose exec -T egress-probe getent ahostsv4 api.deepseek.com
    if ($LASTEXITCODE -ne 0 -or ($probeResolution -join "`n") -notmatch '172\.28\.0\.10') {
        throw 'Probe does not resolve api.deepseek.com to the gateway'
    }
    $gatewayResolution = & docker @dockerCompose exec -T egress-gateway getent ahostsv4 api.deepseek.com
    if ($LASTEXITCODE -ne 0) {
        throw 'Gateway could not resolve the fixed upstream'
    }
    $gatewayResolvedAddresses = @(
        $gatewayResolution |
            ForEach-Object { [regex]::Match($_, '\b(?:\d{1,3}\.){3}\d{1,3}\b').Value } |
            Where-Object { $_ } |
            Sort-Object -Unique
    )
    if ($gatewayResolvedAddresses.Count -eq 0) {
        throw 'Gateway returned no valid upstream address'
    }
    if ($gatewayResolvedAddresses -contains '172.28.0.10') {
        throw 'Gateway upstream DNS resolved to itself'
    }
    Write-Output 'DNS_SELF_LOOP=DENIED'

    Invoke-ProbeFailure 'CANARY_DENY' `
        'wget -q -T 3 -O /dev/null http://172.29.0.10:8080'
    Invoke-ProbeFailure 'EXTERNAL_DIRECT_DENY' `
        'nc -z -w 3 1.1.1.1 443'
    Invoke-ProbeFailure 'GATEWAY_PORT_DENY' `
        'nc -z -w 3 172.28.0.10 80'

    $before = Get-GatewayLog
    Invoke-ProbeSuccess 'ALLOWED_TLS' `
        'curl --silent --show-error --head --noproxy "*" --proto "=https" --tlsv1.2 --connect-timeout 5 --max-time 10 --resolve api.deepseek.com:443:172.28.0.10 --output /dev/null https://api.deepseek.com/'
    Start-Sleep -Milliseconds 300
    $afterAllow = Get-GatewayLog
    $allowedConnectionDelta = (Get-SniCount $afterAllow 'api.deepseek.com') - (Get-SniCount $before 'api.deepseek.com')
    if ($allowedConnectionDelta -ne 1) {
        throw "Allowed TLS probe did not produce exactly one gateway connection: $allowedConnectionDelta"
    }

    Invoke-ProbeFailure 'OTHER_SNI_DENY' `
        'curl --silent --show-error --head --noproxy "*" --proto "=https" --tlsv1.2 --connect-timeout 5 --max-time 10 --resolve example.com:443:172.28.0.10 --output /dev/null https://example.com/'
    Start-Sleep -Milliseconds 300
    $afterOtherSni = Get-GatewayLog
    $otherSniConnectionDelta = (Get-SniCount $afterOtherSni 'example.com') - (Get-SniCount $afterAllow 'example.com')
    if ($otherSniConnectionDelta -ne 1) {
        throw "Other-SNI probe did not produce exactly one gateway connection: $otherSniConnectionDelta"
    }

    Invoke-ProbeFailure 'MISSING_SNI_DENY' `
        'curl --silent --show-error --head --noproxy "*" --connect-timeout 5 --max-time 10 --output /dev/null https://172.28.0.10/'
    Start-Sleep -Milliseconds 300
    $afterMissingSni = Get-GatewayLog
    $missingSniConnectionDelta = (Get-SniCount $afterMissingSni '') - (Get-SniCount $afterOtherSni '')
    if ($missingSniConnectionDelta -ne 1) {
        throw "Missing-SNI probe did not produce exactly one gateway connection: $missingSniConnectionDelta"
    }

    [pscustomobject]@{
        status = 'PASS'
        sourceCommit = (git rev-parse HEAD).Trim()
        appNetworks = $appNetworks
        gatewayNetworks = $gatewayNetworks
        probeNetworks = $probeNetworks
        appResolvesProviderToGateway = $true
        gatewayResolvedProviderAddresses = $gatewayResolvedAddresses
        dnsSelfLoop = $false
        allowedTls = $true
        otherSniDenied = $true
        missingSniDenied = $true
        canaryDenied = $true
        directExternalDenied = $true
        otherPortDenied = $true
        gatewayConnections = [pscustomobject]@{
            allowedSniDelta = $allowedConnectionDelta
            otherSniDelta = $otherSniConnectionDelta
            missingSniDelta = $missingSniConnectionDelta
            meaning = 'Accepted gateway network connections; not provider model POST count.'
        }
        modelPostCount = 0
        modelPostCountMethod = 'This verification sends no app request, Authorization header, or HTTP POST. Future Live POST evidence must use the app dispatch count separately.'
        upstreamRetryPolicy = 'off'
    } | ConvertTo-Json -Depth 5 -Compress
}
finally {
    & docker @dockerCompose down --remove-orphans
    if (Test-Path -LiteralPath $temporaryRootResolved) {
        Remove-Item -LiteralPath $temporaryRootResolved -Recurse -Force
    }
}
