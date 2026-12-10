param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Backup', 'RestoreVerify')]
    [string]$Action,

    [string]$ComposeProject = 'ragent-next',
    [string]$PostgresContainer,
    [switch]$ConfirmAppStopped,
    [switch]$PreserveStoppedOccupancy,
    [string]$ExpectedOccupancyInstanceId,
    [string]$SourceDatabase = 'ragent',
    [string]$BackupPath,
    [string]$RestoreDatabase
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$compose = @('compose', '-p', $ComposeProject)

function Invoke-Docker {
    param([string[]]$Arguments)
    & docker @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "docker $($Arguments -join ' ') failed with exit code $LASTEXITCODE"
    }
}

function Invoke-PostgresContainer {
    param([string[]]$Command)
    if (-not [string]::IsNullOrWhiteSpace($PostgresContainer)) {
        Invoke-Docker -Arguments (@('exec', '-i', $PostgresContainer) + $Command)
    }
    else {
        Invoke-Docker -Arguments ($compose + @('exec', '-T', 'postgres') + $Command)
    }
}

function Copy-ToPostgres {
    param([string]$LocalPath, [string]$ContainerPath)
    if (-not [string]::IsNullOrWhiteSpace($PostgresContainer)) {
        Get-Content -LiteralPath $LocalPath -AsByteStream |
            & docker exec -i $PostgresContainer sh -c "cat > '$ContainerPath'"
    }
    else {
        Get-Content -LiteralPath $LocalPath -AsByteStream |
            & docker @compose exec -T postgres sh -c "cat > '$ContainerPath'"
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to copy backup into PostgreSQL container"
    }
}

function Copy-FromPostgres {
    param([string]$ContainerPath, [string]$LocalPath)
    if (-not [string]::IsNullOrWhiteSpace($PostgresContainer)) {
        & docker exec $PostgresContainer cat $ContainerPath > $LocalPath
    }
    else {
        & docker @compose exec -T postgres cat $ContainerPath > $LocalPath
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to copy backup out of PostgreSQL container"
    }
}

function Invoke-Postgres {
    param([string]$Database, [string]$Sql)
    Invoke-PostgresContainer -Command @('psql', '-U', 'ragent', '-d', $Database,
        '-v', 'ON_ERROR_STOP=1', '-Atc', $Sql)
}

function Assert-TextValue {
    param([string]$Name, [string]$Value)
    if ([string]::IsNullOrWhiteSpace($Value) -or $Value -notmatch '^[A-Za-z0-9_.-]+$') {
        throw "$Name must contain only letters, digits, underscore, dot or hyphen"
    }
}

Assert-TextValue -Name 'SourceDatabase' -Value $SourceDatabase

if ($Action -eq 'Backup') {
    if (-not [string]::IsNullOrWhiteSpace($PostgresContainer) -and -not $ConfirmAppStopped) {
        throw 'ConfirmAppStopped is required when using a direct PostgreSQL container'
    }
    if ([string]::IsNullOrWhiteSpace($BackupPath)) {
        $backupDirectory = Join-Path $repoRoot 'backups'
        New-Item -ItemType Directory -Path $backupDirectory -Force | Out-Null
        $BackupPath = Join-Path $backupDirectory (
            'ragent-{0}.dump' -f (Get-Date -Format 'yyyyMMdd-HHmmss')
        )
    }
    $BackupPath = [IO.Path]::GetFullPath($BackupPath)
    $backupParent = Split-Path -Parent $BackupPath
    if (-not [string]::IsNullOrWhiteSpace($backupParent)) {
        New-Item -ItemType Directory -Path $backupParent -Force | Out-Null
    }
    if (Test-Path -LiteralPath $BackupPath) {
        throw "Backup path already exists: $BackupPath"
    }
    if (-not $ConfirmAppStopped) {
        throw 'ConfirmAppStopped is required before a maintenance backup'
    }

    $lockAvailable = (Invoke-Postgres -Database $SourceDatabase `
        -Sql 'select pg_try_advisory_lock(23152722451515731)').Trim()
    if ($lockAvailable -ne 't') {
        throw 'A Web runtime still holds the persistent instance advisory lock'
    }

    $occupancyTable = (Invoke-Postgres -Database $SourceDatabase `
        -Sql "select coalesce(to_regclass('ragent_runtime.instance_occupancy')::text, '')").Trim()
    $occupancyId = ''
    if ($occupancyTable -ne '') {
        $occupancyCount = (Invoke-Postgres -Database $SourceDatabase `
            -Sql 'select count(*) from ragent_runtime.instance_occupancy').Trim()
        if ([int]$occupancyCount -ne 0) {
            if (-not $PreserveStoppedOccupancy) {
                throw 'Persistent instance occupancy exists; use PreserveStoppedOccupancy only after confirming the exact old app is stopped'
            }
            $occupancyId = (Invoke-Postgres -Database $SourceDatabase `
                -Sql 'select instance_id from ragent_runtime.instance_occupancy where id = 1').Trim()
            if ([string]::IsNullOrWhiteSpace($ExpectedOccupancyInstanceId) -or
                $occupancyId -ne $ExpectedOccupancyInstanceId.Trim()) {
                throw 'ExpectedOccupancyInstanceId must exactly match the preserved stopped occupancy'
            }
        }
    }
    $runningRuns = (Invoke-Postgres -Database $SourceDatabase `
        -Sql "select count(*) from chat_run where status = 'RUNNING'").Trim()
    if ([int]$runningRuns -ne 0) {
        throw 'Running executions remain; close dispatch and drain all runs before backup'
    }

    $containerPath = "/tmp/ragent-backup-$([Guid]::NewGuid().ToString('N')).dump"
    try {
        $dumpCommand = "exec pg_dump -U ragent -d $SourceDatabase --format=custom " +
            "--no-owner --no-privileges --file='$containerPath'"
        Invoke-PostgresContainer -Command @('sh', '-c', $dumpCommand)
        Invoke-PostgresContainer -Command @('test', '-s', $containerPath)
        Copy-FromPostgres -ContainerPath $containerPath -LocalPath $BackupPath
    }
    finally {
        Invoke-PostgresContainer -Command @('rm', '-f', $containerPath)
    }
    $info = Get-Item -LiteralPath $BackupPath
    if ($info.Length -le 0) {
        throw 'Backup is empty'
    }
    $hash = (Get-FileHash -LiteralPath $BackupPath -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Output "backup=$BackupPath"
    Write-Output "bytes=$($info.Length)"
    Write-Output "sha256=$hash"
    if ($occupancyId -ne '') {
        Write-Output "occupancy=PRESERVED_IN_BACKUP instanceId=$occupancyId"
    }
    exit 0
}

if ([string]::IsNullOrWhiteSpace($BackupPath)) {
    throw 'BackupPath is required for RestoreVerify'
}
$BackupPath = [IO.Path]::GetFullPath($BackupPath)
if (-not (Test-Path -LiteralPath $BackupPath -PathType Leaf)) {
    throw "Backup file does not exist: $BackupPath"
}
if (-not [string]::IsNullOrWhiteSpace($PostgresContainer) -and -not $ConfirmAppStopped) {
    throw 'ConfirmAppStopped is required when using a direct PostgreSQL container'
}
if ([string]::IsNullOrWhiteSpace($RestoreDatabase)) {
    $RestoreDatabase = 'ragent_restore_{0}' -f (Get-Date -Format 'yyyyMMddHHmmss')
}
Assert-TextValue -Name 'RestoreDatabase' -Value $RestoreDatabase

$containerPath = "/tmp/ragent-restore-$([Guid]::NewGuid().ToString('N')).dump"
try {
    Copy-ToPostgres -LocalPath $BackupPath -ContainerPath $containerPath
    Invoke-PostgresContainer -Command @('createdb', '-U', 'ragent', $RestoreDatabase)
    Invoke-PostgresContainer -Command @('pg_restore', '-U', 'ragent', '-d',
        $RestoreDatabase, '--exit-on-error', '--no-owner', '--no-privileges',
        $containerPath)

    Invoke-Postgres -Database $RestoreDatabase -Sql @'
update model_attempt a
set provider_result = 'UNKNOWN', dispatch_state = 'FINISHED',
    settled_at = coalesce(settled_at, now()), updated_at = now()
from chat_run r
where r.id = a.run_id and r.status = 'RUNNING' and a.provider_result is null;
update chat_run r
set status = 'FAILED',
    failure_code = case when exists
        (select 1 from model_attempt a where a.run_id = r.id)
        then 'restore_after_possible_dispatch'
        else 'restore_before_dispatch' end,
    ended_at = now(), recovered_at = now()
where r.status = 'RUNNING';
update chat_run set recovered_at = now()
where status <> 'RUNNING' and worker_exited_at is null and recovered_at is null;
update live_grant
set state = 'FROZEN',
    state_reason = 'Restored backup requires explicit authorization review',
    updated_at = now()
where environment = 'PRODUCT' and state = 'ACTIVE';

do $$
begin
    if to_regclass('product_budget_guard') is not null then
        update product_budget_guard
        set state = 'FROZEN',
            state_reason = 'Restored backup requires explicit fee and authorization review',
            updated_at = now()
        where id = 1;
    end if;
end
$$;
'@

    $failedMigrations = (Invoke-Postgres -Database $RestoreDatabase `
        -Sql 'select count(*) from flyway_schema_history where success = false').Trim()
    if ([int]$failedMigrations -ne 0) {
        throw 'Restored Flyway history contains failed migrations'
    }
    $latestVersion = (Invoke-Postgres -Database $RestoreDatabase `
        -Sql 'select version from flyway_schema_history where success order by installed_rank desc limit 1').Trim()
    $occupancyTable = (Invoke-Postgres -Database $RestoreDatabase `
        -Sql "select coalesce(to_regclass('ragent_runtime.instance_occupancy')::text, '')").Trim()
    $restoredOccupancyId = ''
    if ($occupancyTable -ne '') {
        $occupancyCount = (Invoke-Postgres -Database $RestoreDatabase `
            -Sql 'select count(*) from ragent_runtime.instance_occupancy').Trim()
        if ([int]$occupancyCount -ne 0) {
            $restoredOccupancyId = (Invoke-Postgres -Database $RestoreDatabase `
                -Sql 'select instance_id from ragent_runtime.instance_occupancy where id = 1').Trim()
        }
    }
    Write-Output "restoredDatabase=$RestoreDatabase"
    Write-Output "flywayVersion=$latestVersion"
    Write-Output 'productGrants=FROZEN'
    if ($restoredOccupancyId -ne '') {
        Write-Output "occupancy=PRESERVED instanceId=$restoredOccupancyId webStartup=BLOCKED"
    }
    else {
        Write-Output 'occupancy=ABSENT'
    }
}
finally {
    try {
        Invoke-PostgresContainer -Command @('rm', '-f', $containerPath)
    }
    catch {
        Write-Warning 'Temporary restore file cleanup failed'
    }
}
