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
    [string]$ExpectedSha256,
    [string]$RestoreDatabase
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$compose = @('compose', '-p', $ComposeProject)
# Must match ChatDatabase.INSTANCE_LOCK_KEY (0x524147454E4953).
$instanceLockKey = 23152722451515731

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

function Get-PostgresContainerArguments {
    param([string[]]$Command)
    if (-not [string]::IsNullOrWhiteSpace($PostgresContainer)) {
        return @('exec', '-i', $PostgresContainer) + $Command
    }
    return $compose + @('exec', '-T', 'postgres') + $Command
}

function Start-DockerProcess {
    param([string[]]$Arguments)
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = 'docker'
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    foreach ($argument in $Arguments) {
        [void]$startInfo.ArgumentList.Add($argument)
    }
    return [System.Diagnostics.Process]::Start($startInfo)
}

function Read-ProcessLine {
    param(
        [System.Diagnostics.Process]$Process,
        [int]$TimeoutMilliseconds = 5000
    )
    $read = $Process.StandardOutput.ReadLineAsync()
    if (-not $read.Wait($TimeoutMilliseconds)) {
        throw "Timed out waiting for the PostgreSQL lock session"
    }
    if ($null -eq $read.Result) {
        $errorText = ''
        if ($Process.HasExited) {
            $errorText = $Process.StandardError.ReadToEnd().Trim()
        }
        throw "PostgreSQL lock session ended unexpectedly. $errorText".Trim()
    }
    return $read.Result
}

function Invoke-LockSessionSql {
    param(
        [System.Diagnostics.Process]$Process,
        [string]$Sql
    )
    $marker = "RAGENT_LOCK_RESULT_$([Guid]::NewGuid().ToString('N'))"
    $normalizedSql = $Sql.TrimEnd()
    if (-not $normalizedSql.EndsWith(';')) {
        $normalizedSql += ';'
    }
    $Process.StandardInput.WriteLine($normalizedSql)
    $Process.StandardInput.WriteLine("\echo $marker")
    $Process.StandardInput.Flush()
    $result = [System.Collections.Generic.List[string]]::new()
    while ($true) {
        $line = Read-ProcessLine -Process $Process
        if ($line -eq $marker) {
            return (($result -join "`n").Trim())
        }
        $result.Add($line)
    }
}

function Assert-LockSessionAlive {
    param([System.Diagnostics.Process]$Process)
    if ($Process.HasExited) {
        $errorText = $Process.StandardError.ReadToEnd().Trim()
        throw "PostgreSQL lock session terminated before backup completion. $errorText".Trim()
    }
    $healthy = Invoke-LockSessionSql -Process $Process -Sql 'select 1'
    if ($healthy -ne '1') {
        throw "PostgreSQL lock session did not confirm its continued lock ownership"
    }
}

function Start-LockSession {
    param([string]$Database)
    $process = $null
    try {
        $arguments = Get-PostgresContainerArguments -Command @(
            'psql', '-X', '-q', '-A', '-t', '-v', 'ON_ERROR_STOP=1',
            '-U', 'ragent', '-d', $Database
        )
        $process = Start-DockerProcess -Arguments $arguments
        $result = Invoke-LockSessionSql -Process $process `
            -Sql "select case when pg_try_advisory_lock($instanceLockKey) then 'ACQUIRED' else 'BUSY' end"
        if ($result -ne 'ACQUIRED') {
            throw 'A Web runtime still holds the persistent instance advisory lock'
        }
        return $process
    }
    catch {
        if ($null -ne $process) {
            try {
                $process.StandardInput.WriteLine('\q')
                $process.StandardInput.Close()
                [void]$process.WaitForExit(2000)
            }
            finally {
                if (-not $process.HasExited) {
                    $process.Kill($true)
                    [void]$process.WaitForExit(5000)
                }
                $process.Dispose()
            }
        }
        throw
    }
}

function Stop-LockSession {
    param(
        [System.Diagnostics.Process]$Process,
        [bool]$RequireExplicitRelease
    )
    $released = $false
    try {
        if (-not $Process.HasExited) {
            $result = Invoke-LockSessionSql -Process $Process `
                -Sql "select pg_advisory_unlock($instanceLockKey)"
            $released = $result -eq 't'
            $Process.StandardInput.WriteLine('\q')
            $Process.StandardInput.Close()
            if (-not $Process.WaitForExit(5000)) {
                throw 'PostgreSQL lock session did not exit after explicit release'
            }
        }
        if ($RequireExplicitRelease -and -not $released) {
            throw 'PostgreSQL backup lock was not explicitly released'
        }
    }
    finally {
        if (-not $Process.HasExited) {
            $Process.Kill($true)
            [void]$Process.WaitForExit(5000)
        }
        $Process.Dispose()
    }
}

function Assert-Sha256 {
    param([string]$Value)
    if ([string]::IsNullOrWhiteSpace($Value) -or $Value -notmatch '^[0-9A-Fa-f]{64}$') {
        throw 'ExpectedSha256 must be a 64-character hexadecimal SHA-256 value'
    }
}

function Invoke-RestoreValidation {
    param([string]$Database)
    $commonArguments = @(
        '--spring.main.web-application-type=none',
        '--spring.profiles.active=maintenance',
        '--app.maintenance.command=verify-restored-database',
        '--app.maintenance.exit-enabled=true'
    )
    if (-not [string]::IsNullOrWhiteSpace($PostgresContainer)) {
        $version = $env:RAGENT_VERSION
        if ([string]::IsNullOrWhiteSpace($version)) {
            $version = 'dev'
        }
        $arguments = @(
            'run', '--rm',
            '--network', "container:$PostgresContainer",
            '--read-only',
            '--tmpfs', '/tmp:size=32m,mode=1777',
            '-e', "RAGENT_DB_URL=jdbc:postgresql://127.0.0.1:5432/$Database",
            '-e', 'RAGENT_DB_USER=ragent',
            '-e', 'RAGENT_DB_PASSWORD=ragent',
            "ragent-next:$version"
        ) + $commonArguments
    }
    else {
        $arguments = $compose + @(
            'run', '--rm', '--no-deps',
            '-e', "RAGENT_DB_URL=jdbc:postgresql://postgres:5432/$Database",
            'app'
        ) + $commonArguments
    }
    Invoke-Docker -Arguments $arguments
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

    $lockSession = $null
    $backupResult = $null
    $completed = $false
    try {
        $lockSession = Start-LockSession -Database $SourceDatabase
        Assert-LockSessionAlive -Process $lockSession

        $occupancyTable = Invoke-LockSessionSql -Process $lockSession `
            -Sql "select coalesce(to_regclass('ragent_runtime.instance_occupancy')::text, '')"
        $occupancyId = ''
        if ($occupancyTable -ne '') {
            $occupancyCount = Invoke-LockSessionSql -Process $lockSession `
                -Sql 'select count(*) from ragent_runtime.instance_occupancy'
            if ([int]$occupancyCount -ne 0) {
                if (-not $PreserveStoppedOccupancy) {
                    throw 'Persistent instance occupancy exists; use PreserveStoppedOccupancy only after confirming the exact old app is stopped'
                }
                $occupancyId = Invoke-LockSessionSql -Process $lockSession `
                    -Sql 'select instance_id from ragent_runtime.instance_occupancy where id = 1'
                if ([string]::IsNullOrWhiteSpace($ExpectedOccupancyInstanceId) -or
                    $occupancyId -ne $ExpectedOccupancyInstanceId.Trim()) {
                    throw 'ExpectedOccupancyInstanceId must exactly match the preserved stopped occupancy'
                }
            }
        }
        $runningRuns = Invoke-LockSessionSql -Process $lockSession `
            -Sql "select count(*) from chat_run where status = 'RUNNING'"
        if ([int]$runningRuns -ne 0) {
            throw 'Running executions remain; close dispatch and drain all runs before backup'
        }

        $containerPath = "/tmp/ragent-backup-$([Guid]::NewGuid().ToString('N')).dump"
        try {
            $dumpCommand = "PGAPPNAME=ragent-maintenance-backup exec pg_dump -U ragent " +
                "-d $SourceDatabase --format=custom --no-owner --no-privileges " +
                "--file='$containerPath'"
            Invoke-PostgresContainer -Command @('sh', '-c', $dumpCommand)
            Assert-LockSessionAlive -Process $lockSession
            Invoke-PostgresContainer -Command @('test', '-s', $containerPath)
            Invoke-PostgresContainer -Command @('sh', '-c',
                "pg_restore --list '$containerPath' >/dev/null")
            Copy-FromPostgres -ContainerPath $containerPath -LocalPath $BackupPath
            Assert-LockSessionAlive -Process $lockSession
        }
        finally {
            Invoke-PostgresContainer -Command @('rm', '-f', $containerPath)
        }
        $info = Get-Item -LiteralPath $BackupPath
        if ($info.Length -le 0) {
            throw 'Backup is empty'
        }
        if ($env:RAGENT_MAINTENANCE_TEST_FAIL_SHA256 -eq '1') {
            throw 'Synthetic test-only SHA-256 calculation failure'
        }
        $hash = (Get-FileHash -LiteralPath $BackupPath -Algorithm SHA256).Hash.ToLowerInvariant()
        Assert-LockSessionAlive -Process $lockSession
        $backupResult = @(
            "backup=$BackupPath",
            "bytes=$($info.Length)",
            "sha256=$hash"
        )
        if ($occupancyId -ne '') {
            $backupResult += "occupancy=PRESERVED_IN_BACKUP instanceId=$occupancyId"
        }
        $completed = $true
    }
    finally {
        if ($null -ne $lockSession) {
            try {
                Stop-LockSession -Process $lockSession -RequireExplicitRelease $completed
            }
            catch {
                if ($completed) {
                    throw
                }
                Write-Warning "PostgreSQL backup lock cleanup failed: $($_.Exception.Message)"
            }
        }
    }
    $backupResult | Write-Output
    exit 0
}

if ([string]::IsNullOrWhiteSpace($BackupPath)) {
    throw 'BackupPath is required for RestoreVerify'
}
Assert-Sha256 -Value $ExpectedSha256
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
$backupInfo = Get-Item -LiteralPath $BackupPath
if ($backupInfo.Length -le 0) {
    throw 'Backup is empty; refusing RestoreVerify'
}
$actualBackupSha256 = (Get-FileHash -LiteralPath $BackupPath -Algorithm SHA256).Hash
if (-not $actualBackupSha256.Equals($ExpectedSha256.Trim(),
        [StringComparison]::OrdinalIgnoreCase)) {
    throw 'ExpectedSha256 does not match the backup file; pg_restore was not invoked'
}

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

    Invoke-RestoreValidation -Database $RestoreDatabase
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
    Write-Output 'flywayVersion=5'
    Write-Output "sha256=$($actualBackupSha256.ToLowerInvariant())"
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
