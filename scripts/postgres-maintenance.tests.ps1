param(
    [Parameter(Mandatory = $true)]
    [string]$PostgresContainer,

    [string]$SourceDatabase = 'ragent',
    [string]$AppImage = 'ragent-next:dev',

    [ValidateRange(0, 30)]
    [int]$AppStartupDelaySeconds = 0
)

$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot 'postgres-maintenance.ps1'
$pwsh = (Get-Command pwsh).Source
$instanceLockKey = 23152722451515731
$tempFiles = [System.Collections.Generic.List[string]]::new()
$cleanupFailures = [System.Collections.Generic.List[string]]::new()
$pass = 0
$fail = 0

function Invoke-Docker {
    param([string[]]$Arguments)
    & docker @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "docker $($Arguments -join ' ') failed with exit code $LASTEXITCODE"
    }
}

function Invoke-Sql {
    param([string]$Database, [string]$Sql)
    $process = Start-Command -FileName 'docker' -Arguments @(
        'exec', $PostgresContainer,
        'psql', '-U', 'ragent', '-d', $Database, '-v', 'ON_ERROR_STOP=1', '-Atc', $Sql
    )
    Wait-ForExit -Process $process -TimeoutSeconds 60
    $output = Get-Output -Process $process
    if ($process.ExitCode -ne 0) {
        throw "psql failed for database $Database with exit code $($process.ExitCode): $output".Trim()
    }
    return $output.Trim()
}

function Start-Command {
    param(
        [string]$FileName,
        [string[]]$Arguments
    )
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $FileName
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    foreach ($argument in $Arguments) {
        [void]$startInfo.ArgumentList.Add($argument)
    }
    $process = [System.Diagnostics.Process]::Start($startInfo)
    $process | Add-Member -NotePropertyName StdoutTask `
        -NotePropertyValue $process.StandardOutput.ReadToEndAsync()
    $process | Add-Member -NotePropertyName StderrTask `
        -NotePropertyValue $process.StandardError.ReadToEndAsync()
    return $process
}

function Wait-For {
    param(
        [scriptblock]$Condition,
        [int]$TimeoutSeconds = 20,
        [string]$Failure
    )
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    while ($watch.Elapsed -lt [TimeSpan]::FromSeconds($TimeoutSeconds)) {
        if (& $Condition) {
            return
        }
        Start-Sleep -Milliseconds 100
    }
    throw $Failure
}

function Wait-ForExit {
    param(
        [System.Diagnostics.Process]$Process,
        [int]$TimeoutSeconds = 30
    )
    if (-not $Process.WaitForExit($TimeoutSeconds * 1000)) {
        $Process.Kill($true)
        throw "Process $($Process.Id) did not exit within $TimeoutSeconds seconds"
    }
}

function Stop-ProcessStrict {
    param(
        [System.Diagnostics.Process]$Process,
        [string]$Description = "process $($Process.Id)"
    )
    if ($Process.HasExited) {
        return
    }
    try {
        $Process.Kill($true)
    }
    catch {
        if ($Process.HasExited) {
            return
        }
        throw
    }
    if (-not $Process.WaitForExit(5000)) {
        throw "Unable to terminate $Description"
    }
}

function Get-Output {
    param([System.Diagnostics.Process]$Process)
    $standardOutput = $Process.StdoutTask.GetAwaiter().GetResult()
    $standardError = $Process.StderrTask.GetAwaiter().GetResult()
    return "$standardOutput`n$standardError"
}

function Get-TestContainerState {
    param([string]$ContainerName)
    $containerNames = @(& docker container ls --all `
        --filter "name=^/$ContainerName$" --format '{{.Names}}')
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to list test container $ContainerName"
    }
    if ($containerNames -notcontains $ContainerName) {
        return $null
    }
    $state = & docker container inspect --format '{{.State.Status}}' $ContainerName
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to inspect test container $ContainerName"
    }
    return (($state -join '').Trim())
}

function Get-TestContainerExitCode {
    param([string]$ContainerName)
    $exitCode = & docker container inspect --format '{{.State.ExitCode}}' $ContainerName
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to inspect exit code for test container $ContainerName"
    }
    return [int](($exitCode -join '').Trim())
}

function Get-TestContainerLogs {
    param([string]$ContainerName)
    $logs = & docker logs $ContainerName 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to read logs for test container $ContainerName"
    }
    return (($logs | ForEach-Object { $_.ToString() }) -join "`n")
}

function Remove-TestContainer {
    param([string]$ContainerName)
    if ($null -eq (Get-TestContainerState -ContainerName $ContainerName)) {
        return
    }
    & docker rm --force $ContainerName | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to remove test container $ContainerName"
    }
}

function Start-ConflictingApp {
    param([string]$ContainerName)
    $arguments = @(
        'run', '--name', $ContainerName,
        '--network', "container:$PostgresContainer",
        '--read-only', '--tmpfs', '/tmp:size=32m,mode=1777',
        '-e', "RAGENT_DB_URL=jdbc:postgresql://127.0.0.1:5432/$SourceDatabase",
        '-e', 'RAGENT_DB_USER=ragent',
        '-e', 'RAGENT_DB_PASSWORD=ragent'
    )
    if ($AppStartupDelaySeconds -gt 0) {
        $arguments += @(
            '-e', "RAGENT_TEST_APP_START_DELAY_SECONDS=$AppStartupDelaySeconds",
            '--entrypoint', 'sh',
            $AppImage,
            '-c',
            'sleep "$RAGENT_TEST_APP_START_DELAY_SECONDS"; exec java -XX:MaxRAMPercentage=75 -jar /app/app.jar "$@"',
            'sh',
            '--server.port=0'
        )
    }
    else {
        $arguments += @($AppImage, '--server.port=0')
    }
    return Start-Command -FileName 'docker' -Arguments $arguments
}

function Wait-ForStartupRejection {
    param(
        [System.Diagnostics.Process]$Process,
        [string]$ContainerName,
        [string]$ExpectedOutput,
        [int]$TimeoutSeconds = 120
    )
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $containerObserved = $false
    $rejectionObserved = $false
    $lastState = 'not-created'
    $containerOutput = ''
    $timedOut = $false
    while ($watch.Elapsed -lt [TimeSpan]::FromSeconds($TimeoutSeconds)) {
        $state = Get-TestContainerState -ContainerName $ContainerName
        if ($null -ne $state) {
            $containerObserved = $true
            $lastState = $state
            $containerOutput = Get-TestContainerLogs -ContainerName $ContainerName
            $rejectionObserved = $rejectionObserved -or $containerOutput.Contains(
                $ExpectedOutput,
                [StringComparison]::Ordinal
            )
        }
        if ($lastState -eq 'exited') {
            break
        }
        Start-Sleep -Milliseconds 100
    }
    if ($lastState -ne 'exited') {
        $timedOut = $true
        if ($containerObserved) {
            & docker kill $ContainerName 2>$null | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "Unable to stop timed-out test container $ContainerName"
            }
        }
    }
    [void]$Process.WaitForExit(5000)
    if (-not $Process.HasExited) {
        Stop-ProcessStrict -Process $Process -Description "docker run process $($Process.Id)"
    }
    $commandOutput = Get-Output -Process $Process
    if ($containerObserved) {
        $containerOutput = Get-TestContainerLogs -ContainerName $ContainerName
        $rejectionObserved = $rejectionObserved -or $containerOutput.Contains(
            $ExpectedOutput,
            [StringComparison]::Ordinal
        )
    }
    $processExitCode = if ($Process.HasExited) { $Process.ExitCode } else { 'not-exited' }
    $containerExitCode = if ($containerObserved) {
        Get-TestContainerExitCode -ContainerName $ContainerName
    }
    else {
        $null
    }
    $diagnostics = @"
container=$ContainerName
containerObserved=$containerObserved
containerState=$lastState
containerExitCode=$containerExitCode
rejectionObserved=$rejectionObserved
processExited=$($Process.HasExited)
processExitCode=$processExitCode
timedOut=$timedOut
elapsed=$($watch.Elapsed)
expected=$ExpectedOutput
docker-run-output:
$commandOutput
container-logs:
$containerOutput
"@
    if (-not $containerObserved) {
        throw "Conflicting app container was never created. $diagnostics"
    }
    if (-not $rejectionObserved) {
        throw "Conflicting app did not emit the expected ownership rejection. $diagnostics"
    }
    if ($timedOut) {
        throw "Conflicting app emitted the rejection but did not exit before the deadline. $diagnostics"
    }
    if ($containerExitCode -eq 0) {
        throw "Conflicting app exited successfully instead of rejecting ownership. $diagnostics"
    }
    return $containerOutput
}

function New-BackupPath {
    $path = Join-Path ([IO.Path]::GetTempPath()) (
        'ragent-maintenance-test-{0}.dump' -f [Guid]::NewGuid().ToString('N')
    )
    $tempFiles.Add($path)
    return $path
}

function Start-Backup {
    param(
        [string]$BackupPath,
        [string[]]$AdditionalArguments = @()
    )
    $arguments = @(
        '-NoProfile', '-File', $scriptPath,
        '-Action', 'Backup',
        '-PostgresContainer', $PostgresContainer,
        '-ConfirmAppStopped',
        '-SourceDatabase', $SourceDatabase,
        '-BackupPath', $BackupPath
    ) + $AdditionalArguments
    return Start-Command -FileName $pwsh -Arguments $arguments
}

function Start-ProbeBlocker {
    Invoke-Sql -Database $SourceDatabase `
        -Sql 'create table if not exists ragent_backup_probe (id integer primary key, payload text)' | Out-Null
    Invoke-Sql -Database $SourceDatabase `
        -Sql 'insert into ragent_backup_probe values (1, ''synthetic'') on conflict do nothing' | Out-Null
    $sql = 'begin; lock table ragent_backup_probe in access exclusive mode; ' +
        'select pg_sleep(120); commit'
    $process = Start-Command -FileName 'docker' -Arguments @(
        'exec', '-e', 'PGAPPNAME=ragent-lock-blocker',
        $PostgresContainer,
        'psql', '-U', 'ragent', '-d', $SourceDatabase,
        '-v', 'ON_ERROR_STOP=1', '-c', $sql
    )
    Wait-For -TimeoutSeconds 10 -Failure 'Probe blocker did not become visible' -Condition {
        [int](Invoke-Sql -Database 'postgres' -Sql (
            "select count(*) from pg_stat_activity where application_name = 'ragent-lock-blocker'"
        )) -gt 0
    }
    return $process
}

function Stop-ProbeBlocker {
    Invoke-Sql -Database 'postgres' -Sql @'
select count(*) from (
    select pg_terminate_backend(pid)
    from pg_stat_activity
    where application_name = 'ragent-lock-blocker'
) terminated
'@ | Out-Null
}

function Wait-ForBackupLock {
    param(
        [System.Diagnostics.Process]$BackupProcess,
        [int]$TimeoutSeconds = 20
    )
    Wait-For -TimeoutSeconds $TimeoutSeconds -Failure 'Backup did not acquire the advisory lock' `
        -Condition {
            if ($BackupProcess.HasExited) {
                throw "Backup exited before acquiring the lock: $(Get-Output $BackupProcess)"
            }
            [int](Invoke-Sql -Database 'postgres' -Sql @"
select count(*) from pg_locks
where locktype = 'advisory' and granted
    and ((classid::bigint << 32) + objid::bigint) = $instanceLockKey
"@) -gt 0
        }
}

function Assert-LockFree {
    $result = Invoke-Sql -Database $SourceDatabase -Sql @"
select pg_try_advisory_lock($instanceLockKey);
select pg_advisory_unlock($instanceLockKey);
"@
    $lines = $result -split "`r?`n"
    if ($lines[0] -ne 't') {
        throw 'Advisory lock remained held after the operation'
    }
    if ($lines[1] -ne 't') {
        throw 'Unable to release the verification advisory lock'
    }
}

function Assert-BackupSuccess {
    param(
        [System.Diagnostics.Process]$Process,
        [string]$BackupPath
    )
    Wait-ForExit -Process $Process -TimeoutSeconds 40
    $output = Get-Output -Process $Process
    if ($Process.ExitCode -ne 0) {
        throw "Backup failed: $output"
    }
    if (-not (Test-Path -LiteralPath $BackupPath -PathType Leaf)) {
        throw 'Successful backup file is missing'
    }
    if ((Get-Item -LiteralPath $BackupPath).Length -le 0) {
        throw 'Successful backup file is empty'
    }
    if ($output -notmatch 'sha256=[0-9a-f]{64}') {
        throw 'Successful backup did not report a SHA-256'
    }
}

function Test-Case {
    param([string]$Name, [scriptblock]$Body)
    $bodyFailure = $null
    $cleanupFailure = $null
    try {
        & $Body
    }
    catch {
        $bodyFailure = $_
    }
    try {
        Stop-ProbeBlocker
    }
    catch {
        $cleanupFailure = $_
    }
    if ($null -eq $bodyFailure -and $null -eq $cleanupFailure) {
        $script:pass++
        Write-Output "PASS $Name"
    }
    else {
        $script:fail++
        $messages = @()
        if ($null -ne $bodyFailure) {
            $messages += "$($bodyFailure.Exception.Message) $($bodyFailure.ScriptStackTrace)"
        }
        if ($null -ne $cleanupFailure) {
            $messages += "cleanup failed: $($cleanupFailure.Exception.Message)"
        }
        Write-Output "FAIL $Name : $($messages -join ' | ')"
    }
}

try {
    Invoke-Sql -Database $SourceDatabase `
        -Sql 'create table if not exists ragent_backup_probe (id integer primary key, payload text)' | Out-Null

    Test-Case -Name 'backup holds the real lock through a blocked pg_dump and blocks a second runtime' -Body {
        $blocker = Start-ProbeBlocker
        $path = New-BackupPath
        $backup = Start-Backup -BackupPath $path
        $app = $null
        $appContainer = $null
        $repeat = $null
        try {
            Wait-ForBackupLock -BackupProcess $backup
            $secondLock = Invoke-Sql -Database $SourceDatabase `
                -Sql "select pg_try_advisory_lock($instanceLockKey)"
            if ($secondLock -ne 'f') {
                throw 'A second session acquired the advisory lock during backup'
            }

            $appContainer = "ragent-backup-startup-$([Guid]::NewGuid().ToString('N'))"
            $app = Start-ConflictingApp -ContainerName $appContainer
            Wait-ForStartupRejection -Process $app -ContainerName $appContainer `
                -ExpectedOutput 'already owns the database runtime lock' | Out-Null

            Stop-ProbeBlocker
            Assert-BackupSuccess -Process $backup -BackupPath $path
            Assert-LockFree
            $repeatPath = New-BackupPath
            $repeat = Start-Backup -BackupPath $repeatPath
            Assert-BackupSuccess -Process $repeat -BackupPath $repeatPath
        }
        finally {
            Stop-ProbeBlocker
            Stop-ProcessStrict -Process $backup -Description "backup process $($backup.Id)"
            if ($null -ne $repeat) {
                Stop-ProcessStrict -Process $repeat `
                    -Description "repeated backup process $($repeat.Id)"
            }
            if ($null -ne $app) {
                Stop-ProcessStrict -Process $app `
                    -Description "conflicting app process $($app.Id)"
            }
            if (-not [string]::IsNullOrWhiteSpace($appContainer)) {
                Remove-TestContainer -ContainerName $appContainer
            }
        }
    }

    Test-Case -Name 'pg_dump failure returns failure and releases the lock' -Body {
        $null = Start-ProbeBlocker
        $path = New-BackupPath
        $backup = Start-Backup -BackupPath $path
        try {
            Wait-ForBackupLock -BackupProcess $backup
            Wait-For -TimeoutSeconds 15 -Failure 'pg_dump backend did not appear' -Condition {
                [int](Invoke-Sql -Database 'postgres' -Sql (
                    "select count(*) from pg_stat_activity where application_name = 'ragent-maintenance-backup'"
                )) -gt 0
            }
            Invoke-Sql -Database 'postgres' -Sql @'
select count(*) from (
    select pg_terminate_backend(pid)
    from pg_stat_activity
    where application_name = 'ragent-maintenance-backup'
) terminated
'@ | Out-Null
            Stop-ProbeBlocker
            Wait-ForExit -Process $backup -TimeoutSeconds 30
            $output = Get-Output -Process $backup
            if ($backup.ExitCode -eq 0 -or $output -match 'backup=') {
                throw 'pg_dump failure was reported as a successful backup'
            }
            Assert-LockFree
        }
        finally {
            Stop-ProbeBlocker
            Stop-ProcessStrict -Process $backup -Description "backup process $($backup.Id)"
        }
    }

    Test-Case -Name 'lock-session disconnect fails the backup and PostgreSQL releases the lock' -Body {
        $null = Start-ProbeBlocker
        $backup = Start-Backup -BackupPath (New-BackupPath)
        try {
            Wait-ForBackupLock -BackupProcess $backup
            Invoke-Sql -Database 'postgres' -Sql @"
select count(*) from (
    select pg_terminate_backend(pid)
    from pg_locks
    where locktype = 'advisory' and granted
        and ((classid::bigint << 32) + objid::bigint) = $instanceLockKey
) terminated
"@ | Out-Null
            Stop-ProbeBlocker
            Wait-ForExit -Process $backup -TimeoutSeconds 30
            $output = Get-Output -Process $backup
            if ($backup.ExitCode -eq 0 -or $output -match 'backup=') {
                throw 'Disconnected lock session was reported as a successful backup'
            }
            Assert-LockFree
        }
        finally {
            Stop-ProbeBlocker
            Stop-ProcessStrict -Process $backup -Description "backup process $($backup.Id)"
        }
    }

    Test-Case -Name 'local backup write failure returns failure and releases the lock' -Body {
        $null = Start-ProbeBlocker
        $path = New-BackupPath
        $backup = Start-Backup -BackupPath $path
        try {
            Wait-ForBackupLock -BackupProcess $backup
            New-Item -ItemType Directory -Path $path | Out-Null
            Stop-ProbeBlocker
            Wait-ForExit -Process $backup -TimeoutSeconds 30
            $output = Get-Output -Process $backup
            if ($backup.ExitCode -eq 0 -or $output -match 'backup=') {
                throw 'Local write failure was reported as a successful backup'
            }
            Assert-LockFree
        }
        finally {
            Stop-ProbeBlocker
            Stop-ProcessStrict -Process $backup -Description "backup process $($backup.Id)"
            if (Test-Path -LiteralPath $path) {
                Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
            }
        }
    }

    Test-Case -Name 'two concurrent backups cannot overlap' -Body {
        $null = Start-ProbeBlocker
        $firstPath = New-BackupPath
        $first = Start-Backup -BackupPath $firstPath
        try {
            Wait-ForBackupLock -BackupProcess $first
            $second = Start-Backup -BackupPath (New-BackupPath)
            Wait-ForExit -Process $second -TimeoutSeconds 20
            $secondOutput = Get-Output -Process $second
            if ($second.ExitCode -eq 0 -or $secondOutput -notmatch 'still holds') {
                throw 'A second backup overlapped the first'
            }
            Stop-ProbeBlocker
            Wait-ForExit -Process $first -TimeoutSeconds 40
            if ($first.ExitCode -ne 0) {
                throw "The first backup failed: $(Get-Output $first)"
            }
            if (-not (Test-Path -LiteralPath $firstPath -PathType Leaf)) {
                throw 'The first concurrent backup file is missing'
            }
            Assert-LockFree
        }
        finally {
            Stop-ProbeBlocker
            Stop-ProcessStrict -Process $first -Description "backup process $($first.Id)"
        }
    }

    Test-Case -Name 'PowerShell maintenance exception releases the lock' -Body {
        $instanceId = [Guid]::NewGuid()
        $otherId = [Guid]::NewGuid()
        Invoke-Sql -Database $SourceDatabase -Sql @"
create schema if not exists ragent_runtime;
create table if not exists ragent_runtime.instance_occupancy (
    id smallint primary key,
    instance_id uuid not null,
    acquired_at timestamptz not null,
    constraint instance_occupancy_singleton check (id = 1)
);
delete from ragent_runtime.instance_occupancy;
insert into ragent_runtime.instance_occupancy values (1, '$instanceId', now());
"@ | Out-Null
        try {
            $path = New-BackupPath
            $backup = Start-Backup -BackupPath $path -AdditionalArguments @(
                '-PreserveStoppedOccupancy',
                '-ExpectedOccupancyInstanceId', $otherId.ToString()
            )
            Wait-ForExit -Process $backup -TimeoutSeconds 20
            if ($backup.ExitCode -eq 0) {
                throw 'Maintenance validation exception was reported as success'
            }
            Assert-LockFree
        }
        finally {
            Invoke-Sql -Database $SourceDatabase `
                -Sql 'delete from ragent_runtime.instance_occupancy' | Out-Null
        }
    }

    Test-Case -Name 'SHA-256 calculation failure returns failure and releases the lock' -Body {
        $path = New-BackupPath
        $env:RAGENT_MAINTENANCE_TEST_FAIL_SHA256 = '1'
        try {
            $backup = Start-Backup -BackupPath $path
            Wait-ForExit -Process $backup -TimeoutSeconds 40
            $output = Get-Output -Process $backup
            if ($backup.ExitCode -eq 0 -or $output -match 'backup=') {
                throw 'SHA-256 calculation failure was reported as success'
            }
            Assert-LockFree
        }
        finally {
            Remove-Item Env:RAGENT_MAINTENANCE_TEST_FAIL_SHA256 -ErrorAction SilentlyContinue
        }
    }

    Test-Case -Name 'terminated backup process does not retain the advisory lock' -Body {
        $null = Start-ProbeBlocker
        $backup = Start-Backup -BackupPath (New-BackupPath)
        Wait-ForBackupLock -BackupProcess $backup
        Stop-ProcessStrict -Process $backup -Description "backup process $($backup.Id)"
        Stop-ProbeBlocker
        Wait-For -TimeoutSeconds 15 -Failure 'Advisory lock remained after backup process termination' `
            -Condition {
                [int](Invoke-Sql -Database 'postgres' -Sql @"
select count(*) from pg_locks
where locktype = 'advisory' and granted
    and ((classid::bigint << 32) + objid::bigint) = $instanceLockKey
"@) -eq 0
            }
        Assert-LockFree
    }
}
finally {
    try {
        Stop-ProbeBlocker
    }
    catch {
        $cleanupFailures.Add("stop probe blocker failed: $($_.Exception.Message)")
    }
    try {
        Invoke-Sql -Database $SourceDatabase `
            -Sql 'drop table if exists ragent_backup_probe' | Out-Null
    }
    catch {
        $cleanupFailures.Add("drop backup probe table failed: $($_.Exception.Message)")
    }
    foreach ($path in $tempFiles) {
        if (Test-Path -LiteralPath $path) {
            try {
                Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
            }
            catch {
                $cleanupFailures.Add("remove test path $path failed: $($_.Exception.Message)")
            }
        }
    }
}

Write-Output "SUMMARY pass=$pass fail=$fail"
foreach ($cleanupFailure in $cleanupFailures) {
    Write-Output "FAIL cleanup: $cleanupFailure"
}
if ($fail -ne 0 -or $cleanupFailures.Count -ne 0) {
    exit 1
}
