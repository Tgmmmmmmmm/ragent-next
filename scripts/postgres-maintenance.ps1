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
    [string]$RestoreDatabase,
    [string]$AppImage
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

function Assert-RegularFileNotReparsePoint {
    param([string]$Path)
    $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 -or
        -not [string]::IsNullOrWhiteSpace($item.LinkTarget)) {
        throw 'Backup path must not be a symbolic link or reparse point'
    }
}

function Open-BackupReadHandle {
    param([string]$Path)
    Assert-RegularFileNotReparsePoint -Path $Path
    $options = [IO.FileOptions]::SequentialScan
    if ($IsWindows) {
        $options = $options -bor [IO.FileOptions]::OpenReparsePoint
    }
    $stream = [IO.FileStream]::new(
        $Path,
        [IO.FileMode]::Open,
        [IO.FileAccess]::Read,
        [IO.FileShare]::Read,
        131072,
        $options
    )
    if ($stream.Length -le 0) {
        $stream.Dispose()
        throw 'Backup is empty; refusing RestoreVerify'
    }
    # Re-check after the handle is open. FileShare.Read prevents later writes or replacement.
    Assert-RegularFileNotReparsePoint -Path $Path
    return $stream
}

function New-PrivateSnapshotDirectory {
    $path = Join-Path ([IO.Path]::GetTempPath()) (
        'ragent-restore-snapshot-{0}' -f [Guid]::NewGuid().ToString('N')
    )
    [void][IO.Directory]::CreateDirectory($path)
    if ($IsWindows) {
        $identity = [Security.Principal.WindowsIdentity]::GetCurrent().User
        $rule = [Security.AccessControl.FileSystemAccessRule]::new(
            $identity,
            [Security.AccessControl.FileSystemRights]::FullControl,
            [Security.AccessControl.InheritanceFlags]'ContainerInherit, ObjectInherit',
            [Security.AccessControl.PropagationFlags]::None,
            [Security.AccessControl.AccessControlType]::Allow
        )
        $acl = Get-Acl -LiteralPath $path
        $acl.SetAccessRuleProtection($true, $false)
        $acl.AddAccessRule($rule)
        Set-Acl -LiteralPath $path -AclObject $acl
    }
    else {
        $mode = [IO.UnixFileMode]::UserRead -bor [IO.UnixFileMode]::UserWrite -bor
            [IO.UnixFileMode]::UserExecute
        [IO.File]::SetUnixFileMode($path, $mode)
    }
    return $path
}

function Invoke-RestoreTestPause {
    param(
        [string]$PauseVariable,
        [string]$MarkerVariable,
        [string]$Stage,
        [string]$SnapshotPath
    )
    $rawPause = [Environment]::GetEnvironmentVariable($PauseVariable)
    if ([string]::IsNullOrWhiteSpace($rawPause)) {
        return
    }
    $pauseMilliseconds = 0
    if (-not [int]::TryParse($rawPause, [ref]$pauseMilliseconds) -or
        $pauseMilliseconds -lt 1 -or $pauseMilliseconds -gt 30000) {
        throw "$PauseVariable must be an integer from 1 to 30000"
    }
    $markerPath = [Environment]::GetEnvironmentVariable($MarkerVariable)
    if (-not [string]::IsNullOrWhiteSpace($markerPath)) {
        $marker = [ordered]@{
            stage = $Stage
            snapshotPath = $SnapshotPath
            restoreInput = 'stdin'
        } | ConvertTo-Json -Compress
        [IO.File]::WriteAllText([IO.Path]::GetFullPath($markerPath), $marker)
    }
    Start-Sleep -Milliseconds $pauseMilliseconds
}

function New-PrivateBackupSnapshot {
    param([IO.FileStream]$Source)
    $directory = New-PrivateSnapshotDirectory
    $snapshotPath = Join-Path $directory 'restore.dump'
    $writer = $null
    $reader = $null
    try {
        $writer = [IO.FileStream]::new(
            $snapshotPath,
            [IO.FileMode]::CreateNew,
            [IO.FileAccess]::ReadWrite,
            [IO.FileShare]::Read,
            131072,
            [IO.FileOptions]::SequentialScan
        )
        $Source.Position = 0
        $buffer = [byte[]]::new(131072)
        $copied = 0
        while (($read = $Source.Read($buffer, 0, $buffer.Length)) -gt 0) {
            $writer.Write($buffer, 0, $read)
            $copied += $read
            if ($copied -eq $read) {
                Invoke-RestoreTestPause -PauseVariable 'RAGENT_MAINTENANCE_TEST_SNAPSHOT_COPY_PAUSE_MS' `
                    -MarkerVariable 'RAGENT_MAINTENANCE_TEST_SNAPSHOT_COPY_READY_FILE' `
                    -Stage 'snapshot-copying' -SnapshotPath $snapshotPath
            }
        }
        $writer.Flush($true)
        if ($copied -ne $Source.Length) {
            throw 'Private backup snapshot length does not match the opened source handle'
        }
        if (-not $IsWindows) {
            [IO.File]::SetUnixFileMode($snapshotPath, [IO.UnixFileMode]::UserRead)
        }
        $writer.Position = 0
        Invoke-RestoreTestPause -PauseVariable 'RAGENT_MAINTENANCE_TEST_AFTER_SNAPSHOT_PAUSE_MS' `
            -MarkerVariable 'RAGENT_MAINTENANCE_TEST_AFTER_SNAPSHOT_READY_FILE' `
            -Stage 'snapshot-ready' -SnapshotPath $snapshotPath
        return [pscustomobject]@{
            Directory = $directory
            Path = $snapshotPath
            Stream = $writer
        }
    }
    catch {
        if ($null -ne $reader) {
            $reader.Dispose()
        }
        if ($null -ne $writer) {
            $writer.Dispose()
        }
        [IO.Directory]::Delete($directory, $true)
        throw
    }
}

function Get-StreamSha256 {
    param([IO.Stream]$Stream)
    $hash = [Security.Cryptography.IncrementalHash]::CreateHash(
        [Security.Cryptography.HashAlgorithmName]::SHA256
    )
    try {
        $Stream.Position = 0
        $buffer = [byte[]]::new(131072)
        while (($read = $Stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
            $hash.AppendData($buffer, 0, $read)
        }
        return [Convert]::ToHexString($hash.GetHashAndReset())
    }
    finally {
        $hash.Dispose()
    }
}

function Invoke-PostgresRestoreFromStream {
    param(
        [string]$Database,
        [IO.Stream]$Stream
    )
    $arguments = Get-PostgresContainerArguments -Command @(
        'pg_restore', '-U', 'ragent', '-d', $Database, '--exit-on-error',
        '--no-owner', '--no-privileges'
    )
    $process = Start-DockerProcess -Arguments $arguments
    $stdoutTask = $process.StandardOutput.ReadToEndAsync()
    $stderrTask = $process.StandardError.ReadToEndAsync()
    $hash = [Security.Cryptography.IncrementalHash]::CreateHash(
        [Security.Cryptography.HashAlgorithmName]::SHA256
    )
    try {
        $Stream.Position = 0
        $buffer = [byte[]]::new(131072)
        while (($read = $Stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
            $hash.AppendData($buffer, 0, $read)
            $process.StandardInput.BaseStream.Write($buffer, 0, $read)
        }
        $process.StandardInput.BaseStream.Flush()
        $process.StandardInput.Close()
        if (-not $process.WaitForExit(300000)) {
            $process.Kill($true)
            throw 'pg_restore did not finish within 300 seconds'
        }
        $standardOutput = $stdoutTask.GetAwaiter().GetResult()
        $standardError = $stderrTask.GetAwaiter().GetResult()
        if ($process.ExitCode -ne 0) {
            throw "pg_restore failed with exit code $($process.ExitCode): $standardError".Trim()
        }
        if (-not [string]::IsNullOrWhiteSpace($standardOutput)) {
            Write-Verbose $standardOutput
        }
        return [Convert]::ToHexString($hash.GetHashAndReset())
    }
    catch {
        if (-not $process.HasExited) {
            $process.Kill($true)
        }
        throw
    }
    finally {
        $hash.Dispose()
        $process.Dispose()
    }
}

function Remove-PrivateBackupSnapshot {
    param([string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path) -or -not [IO.Directory]::Exists($Path)) {
        return
    }
    $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd(
        [IO.Path]::DirectorySeparatorChar
    ) + [IO.Path]::DirectorySeparatorChar
    $resolved = [IO.Path]::GetFullPath($Path).TrimEnd([IO.Path]::DirectorySeparatorChar)
    $leaf = [IO.Path]::GetFileName($resolved)
    if (-not $resolved.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase) -or
        -not $leaf.StartsWith('ragent-restore-snapshot-', [StringComparison]::Ordinal)) {
        throw "Refusing to remove an unexpected private snapshot path: $resolved"
    }
    [IO.Directory]::Delete($resolved, $true)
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
        $image = $AppImage
        if ([string]::IsNullOrWhiteSpace($image)) {
            $version = $env:RAGENT_VERSION
            if ([string]::IsNullOrWhiteSpace($version)) {
                $version = 'dev'
            }
            $image = "ragent-next:$version"
        }
        $arguments = @(
            'run', '--rm',
            '--network', "container:$PostgresContainer",
            '--read-only',
            '--tmpfs', '/tmp:size=32m,mode=1777',
            '-e', "RAGENT_DB_URL=jdbc:postgresql://127.0.0.1:5432/$Database",
            '-e', 'RAGENT_DB_USER=ragent',
            '-e', 'RAGENT_DB_PASSWORD=ragent',
            $image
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
Assert-RegularFileNotReparsePoint -Path $BackupPath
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
$sourceStream = $null
$snapshot = $null
$cleanupFailure = $null
$summary = $null
try {
    $sourceStream = Open-BackupReadHandle -Path $BackupPath
    $snapshot = New-PrivateBackupSnapshot -Source $sourceStream
    $sourceStream.Dispose()
    $sourceStream = $null

    $actualBackupSha256 = Get-StreamSha256 -Stream $snapshot.Stream
    if (-not $actualBackupSha256.Equals($ExpectedSha256.Trim(),
            [StringComparison]::OrdinalIgnoreCase)) {
        throw 'ExpectedSha256 does not match the private backup snapshot; pg_restore was not invoked'
    }

    Invoke-RestoreTestPause -PauseVariable 'RAGENT_MAINTENANCE_TEST_BEFORE_RESTORE_PAUSE_MS' `
        -MarkerVariable 'RAGENT_MAINTENANCE_TEST_BEFORE_RESTORE_READY_FILE' `
        -Stage 'verified-snapshot' -SnapshotPath $snapshot.Path

    Invoke-PostgresContainer -Command @('createdb', '-U', 'ragent', $RestoreDatabase)
    $restoreInputSha256 = Invoke-PostgresRestoreFromStream `
        -Database $RestoreDatabase -Stream $snapshot.Stream
    if (-not $restoreInputSha256.Equals($actualBackupSha256,
            [StringComparison]::OrdinalIgnoreCase)) {
        throw 'The bytes delivered to pg_restore did not match the verified private snapshot'
    }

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
    $summary = @(
        "restoredDatabase=$RestoreDatabase",
        'flywayVersion=6',
        "sha256=$($actualBackupSha256.ToLowerInvariant())",
        "restoreInputSha256=$($restoreInputSha256.ToLowerInvariant())",
        'restoreInput=STDIN',
        'productGrants=FROZEN'
    )
    if ($restoredOccupancyId -ne '') {
        $summary += "occupancy=PRESERVED instanceId=$restoredOccupancyId webStartup=BLOCKED"
    }
    else {
        $summary += 'occupancy=ABSENT'
    }
}
finally {
    if ($null -ne $sourceStream) {
        $sourceStream.Dispose()
    }
    if ($null -ne $snapshot) {
        $snapshot.Stream.Dispose()
        try {
            Remove-PrivateBackupSnapshot -Path $snapshot.Directory
        }
        catch {
            $cleanupFailure = $_
        }
    }
}
if ($null -ne $cleanupFailure) {
    throw "Private restore snapshot cleanup failed: $($cleanupFailure.Exception.Message)"
}
$summary | Write-Output
