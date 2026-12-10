param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Backup', 'RestoreVerify')]
    [string]$Action,

    [string]$ComposeProject = 'ragent-next',
    [string]$PostgresContainer,
    [switch]$ConfirmAppStopped,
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

    $occupancyTable = (Invoke-Postgres -Database $SourceDatabase `
        -Sql "select coalesce(to_regclass('ragent_runtime.instance_occupancy')::text, '')").Trim()
    if ($occupancyTable -ne '') {
        $occupancyCount = (Invoke-Postgres -Database $SourceDatabase `
            -Sql 'select count(*) from ragent_runtime.instance_occupancy').Trim()
        if ([int]$occupancyCount -ne 0) {
            throw 'Persistent instance occupancy is still active; stop the app cleanly and resolve abnormal ownership before backup'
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
    if ($occupancyTable -ne '') {
        $occupancyCount = (Invoke-Postgres -Database $RestoreDatabase `
            -Sql 'select count(*) from ragent_runtime.instance_occupancy').Trim()
        if ([int]$occupancyCount -ne 0) {
            throw 'Restored occupancy still exists; do not start the restored app until its exact old instance is confirmed stopped and explicitly released'
        }
    }
    Write-Output "restoredDatabase=$RestoreDatabase"
    Write-Output "flywayVersion=$latestVersion"
    Write-Output 'productGrants=FROZEN'
    Write-Output 'occupancy=PRESERVED_IF_PRESENT'
}
finally {
    try {
        Invoke-PostgresContainer -Command @('rm', '-f', $containerPath)
    }
    catch {
        Write-Warning 'Temporary restore file cleanup failed'
    }
}
