param(
    [Parameter(Mandatory = $true)]
    [string]$PostgresContainer,

    [string]$SourceDatabase = 'ragent',
    [string]$AppImage = 'ragent-next:dev'
)

$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot 'postgres-maintenance.ps1'
$pwsh = (Get-Command pwsh).Source
$instanceLockKey = 23152722451515731
$tempFiles = [System.Collections.Generic.List[string]]::new()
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
    return (& docker exec $PostgresContainer psql -U ragent -d $Database `
        -v ON_ERROR_STOP=1 -Atc $Sql).Trim()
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
    return [System.Diagnostics.Process]::Start($startInfo)
}

function Wait-For {
    param(
        [scriptblock]$Condition,
        [int]$TimeoutSeconds = 20,
        [string]$Failure
    )
    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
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
    if ($null -eq $Process.PSObject.Properties['StdoutTask']) {
        $Process | Add-Member -NotePropertyName StdoutTask `
            -NotePropertyValue $Process.StandardOutput.ReadToEndAsync()
        $Process | Add-Member -NotePropertyName StderrTask `
            -NotePropertyValue $Process.StandardError.ReadToEndAsync()
    }
    if (-not $Process.WaitForExit($TimeoutSeconds * 1000)) {
        $Process.Kill($true)
        throw "Process $($Process.Id) did not exit within $TimeoutSeconds seconds"
    }
}

function Get-Output {
    param([System.Diagnostics.Process]$Process)
    if ($null -eq $Process.PSObject.Properties['StdoutTask']) {
        $Process | Add-Member -NotePropertyName StdoutTask `
            -NotePropertyValue $Process.StandardOutput.ReadToEndAsync()
        $Process | Add-Member -NotePropertyName StderrTask `
            -NotePropertyValue $Process.StandardError.ReadToEndAsync()
    }
    $standardOutput = $Process.StdoutTask.GetAwaiter().GetResult()
    $standardError = $Process.StderrTask.GetAwaiter().GetResult()
    return "$standardOutput`n$standardError"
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
    try {
        & $Body
        $script:pass++
        Write-Output "PASS $Name"
    }
    catch {
        $script:fail++
        Write-Output "FAIL $Name : $($_.Exception.Message)"
    }
    finally {
        Stop-ProbeBlocker
    }
}

try {
    Invoke-Sql -Database $SourceDatabase `
        -Sql 'create table if not exists ragent_backup_probe (id integer primary key, payload text)' | Out-Null

    Test-Case -Name 'backup holds the real lock through a blocked pg_dump and blocks a second runtime' -Body {
        $blocker = Start-ProbeBlocker
        $path = New-BackupPath
        $backup = Start-Backup -BackupPath $path
        try {
            Wait-ForBackupLock -BackupProcess $backup
            $secondLock = Invoke-Sql -Database $SourceDatabase `
                -Sql "select pg_try_advisory_lock($instanceLockKey)"
            if ($secondLock -ne 'f') {
                throw 'A second session acquired the advisory lock during backup'
            }

            $app = Start-Command -FileName 'docker' -Arguments @(
                'run', '--rm', '--name', "ragent-backup-startup-$([Guid]::NewGuid().ToString('N'))",
                '--network', "container:$PostgresContainer",
                '--read-only', '--tmpfs', '/tmp:size=32m,mode=1777',
                '-e', "RAGENT_DB_URL=jdbc:postgresql://127.0.0.1:5432/$SourceDatabase",
                '-e', 'RAGENT_DB_USER=ragent',
                '-e', 'RAGENT_DB_PASSWORD=ragent',
                $AppImage, '--server.port=0'
            )
            Wait-ForExit -Process $app -TimeoutSeconds 35
            $appOutput = Get-Output -Process $app
            if ($app.ExitCode -eq 0 -or $appOutput -notmatch 'already owns the database runtime lock') {
                throw "Second Web runtime was not blocked by the backup lock: $appOutput"
            }

            Stop-ProbeBlocker
            Assert-BackupSuccess -Process $backup -BackupPath $path
            Assert-LockFree
            $repeatPath = New-BackupPath
            $repeat = Start-Backup -BackupPath $repeatPath
            Assert-BackupSuccess -Process $repeat -BackupPath $repeatPath
        }
        finally {
            Stop-ProbeBlocker
            if (-not $backup.HasExited) {
                $backup.Kill($true)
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
            if (-not $backup.HasExited) {
                $backup.Kill($true)
            }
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
            if (-not $backup.HasExited) {
                $backup.Kill($true)
            }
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
            if (-not $backup.HasExited) {
                $backup.Kill($true)
            }
            if (Test-Path -LiteralPath $path -PathType Container) {
                Remove-Item -LiteralPath $path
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
            if (-not $first.HasExited) {
                $first.Kill($true)
            }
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
        $backup.Kill($true)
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
    Stop-ProbeBlocker
    Invoke-Sql -Database $SourceDatabase `
        -Sql 'drop table if exists ragent_backup_probe' | Out-Null
    foreach ($path in $tempFiles) {
        if (Test-Path -LiteralPath $path -PathType Leaf) {
            Remove-Item -LiteralPath $path
        }
    }
}

Write-Output "SUMMARY pass=$pass fail=$fail"
if ($fail -ne 0) {
    exit 1
}
