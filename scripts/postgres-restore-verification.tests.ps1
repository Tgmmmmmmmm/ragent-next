param(
    [Parameter(Mandatory = $true)]
    [string]$PostgresContainer,

    [string]$SourceDatabase = 'ragent',
    [string]$AppImage = 'ragent-next:dev'
)

$ErrorActionPreference = 'Stop'
$maintenanceScript = Join-Path $PSScriptRoot 'postgres-maintenance.ps1'
$pwsh = (Get-Command pwsh).Source
$suffix = [Guid]::NewGuid().ToString('N').Substring(0, 8)
$databases = [System.Collections.Generic.List[string]]::new()
$files = [System.Collections.Generic.List[string]]::new()
$containerFiles = [System.Collections.Generic.List[string]]::new()
$directories = [System.Collections.Generic.List[string]]::new()
$cleanupFailures = [System.Collections.Generic.List[string]]::new()
$pass = 0
$fail = 0

function Invoke-Docker {
    param([string[]]$Arguments, [switch]$PassThru)
    $output = & docker @Arguments
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) {
        throw (
            "docker $($Arguments -join ' ') failed with exit code $exitCode`: " +
            "$(@($output) -join "`n")"
        )
    }
    if ($PassThru) {
        return $output
    }
}

function Invoke-Sql {
    param([string]$Database, [string]$Sql)
    $process = Start-Command -FileName 'docker' -Arguments @(
        'exec', $PostgresContainer,
        'psql', '-U', 'ragent', '-d', $Database, '-v', 'ON_ERROR_STOP=1', '-Atc', $Sql
    )
    $output = Wait-ForExit -Process $process -TimeoutSeconds 60
    if ($process.ExitCode -ne 0) {
        throw "psql failed for database $Database with exit code $($process.ExitCode): $output".Trim()
    }
    return $output.Trim()
}

function Start-Command {
    param(
        [string]$FileName,
        [string[]]$Arguments,
        [hashtable]$Environment = @{},
        [string]$InputPath
    )
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $FileName
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.RedirectStandardInput = -not [string]::IsNullOrWhiteSpace($InputPath)
    foreach ($argument in $Arguments) {
        [void]$startInfo.ArgumentList.Add($argument)
    }
    foreach ($entry in $Environment.GetEnumerator()) {
        $startInfo.Environment[$entry.Key] = [string]$entry.Value
    }
    $process = [System.Diagnostics.Process]::Start($startInfo)
    $process | Add-Member -NotePropertyName StdoutTask `
        -NotePropertyValue $process.StandardOutput.ReadToEndAsync()
    $process | Add-Member -NotePropertyName StderrTask `
        -NotePropertyValue $process.StandardError.ReadToEndAsync()
    if ($startInfo.RedirectStandardInput) {
        $inputStream = $null
        try {
            $inputStream = [IO.File]::OpenRead($InputPath)
            $inputStream.CopyTo($process.StandardInput.BaseStream)
            $process.StandardInput.Close()
        }
        catch {
            Stop-ProcessStrict -Process $process
            throw
        }
        finally {
            if ($null -ne $inputStream) {
                $inputStream.Dispose()
            }
        }
    }
    return $process
}

function Wait-ForExit {
    param([System.Diagnostics.Process]$Process, [int]$TimeoutSeconds = 60)
    if (-not $Process.WaitForExit($TimeoutSeconds * 1000)) {
        Stop-ProcessStrict -Process $Process
        $timeoutOutput = "$($Process.StdoutTask.GetAwaiter().GetResult())`n" +
            $Process.StderrTask.GetAwaiter().GetResult()
        throw "Process $($Process.Id) timed out: $timeoutOutput"
    }
    return "$($Process.StdoutTask.GetAwaiter().GetResult())`n" +
        $Process.StderrTask.GetAwaiter().GetResult()
}

function Stop-ProcessStrict {
    param([System.Diagnostics.Process]$Process)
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
        throw "Unable to terminate process $($Process.Id)"
    }
}

function New-TempPath {
    $path = Join-Path ([IO.Path]::GetTempPath()) (
        'ragent-restore-test-{0}.dump' -f [Guid]::NewGuid().ToString('N')
    )
    $files.Add($path)
    return $path
}

function New-TestDatabase {
    param([string]$Purpose)
    $name = "ragent_rv_${Purpose}_$suffix"
    Invoke-Docker -Arguments @('exec', $PostgresContainer, 'createdb', '-U', 'ragent', $name)
    $databases.Add($name)
    return $name
}

function New-RestoreDatabaseName {
    param([string]$Purpose)
    $name = "ragent_rv_${Purpose}_$suffix"
    $databases.Add($name)
    return $name
}

function Restore-Backup {
    param([string]$BackupPath, [string]$Database)
    $process = Start-Command -FileName 'docker' -Arguments @(
        'exec', '-i', $PostgresContainer,
        'pg_restore', '-U', 'ragent', '-d', $Database,
        '--exit-on-error', '--no-owner', '--no-privileges'
    ) -InputPath $BackupPath
    $output = Wait-ForExit -Process $process -TimeoutSeconds 60
    if ($process.ExitCode -ne 0) {
        throw "pg_restore failed with exit code $($process.ExitCode): $output".Trim()
    }
}

function Dump-Database {
    param([string]$Database)
    $containerPath = "/tmp/ragent-rv-dump-$([Guid]::NewGuid().ToString('N')).dump"
    $containerFiles.Add($containerPath)
    Invoke-Docker -Arguments @(
        'exec', $PostgresContainer,
        'pg_dump', '-U', 'ragent', '-d', $Database,
        '--format=custom', '--no-owner', '--no-privileges', "--file=$containerPath"
    )
    Invoke-Docker -Arguments @('exec', $PostgresContainer, 'test', '-s', $containerPath)
    $localPath = New-TempPath
    & docker exec $PostgresContainer cat $containerPath > $localPath
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to copy synthetic dump out of PostgreSQL container"
    }
    Invoke-Docker -Arguments @('exec', $PostgresContainer, 'rm', '-f', $containerPath)
    return $localPath
}

function Invoke-Backup {
    param([string]$BackupPath)
    $process = Start-Command -FileName $pwsh -Arguments @(
        '-NoProfile', '-File', $maintenanceScript,
        '-Action', 'Backup',
        '-PostgresContainer', $PostgresContainer,
        '-ConfirmAppStopped',
        '-SourceDatabase', $SourceDatabase,
        '-BackupPath', $BackupPath
    )
    $output = Wait-ForExit -Process $process -TimeoutSeconds 40
    if ($process.ExitCode -ne 0) {
        throw "Baseline backup failed: $output"
    }
    return $output
}

function Invoke-RestoreVerify {
    param(
        [string]$BackupPath,
        [string]$ExpectedSha256,
        [string]$RestoreDatabase,
        [switch]$OmitSha,
        [string]$AppImage
    )
    if ([string]::IsNullOrWhiteSpace($AppImage)) {
        $AppImage = $script:AppImage
    }
    $arguments = New-RestoreVerifyArguments -BackupPath $BackupPath `
        -ExpectedSha256 $ExpectedSha256 -RestoreDatabase $RestoreDatabase `
        -AppImage $AppImage -OmitSha:$OmitSha
    $process = Start-RestoreVerify -Arguments $arguments
    $output = Wait-ForExit -Process $process -TimeoutSeconds 60
    return [pscustomobject]@{
        ExitCode = $process.ExitCode
        Output = $output
    }
}

function New-RestoreVerifyArguments {
    param(
        [string]$BackupPath,
        [string]$ExpectedSha256,
        [string]$RestoreDatabase,
        [string]$AppImage,
        [switch]$OmitSha
    )
    $arguments = @(
        '-NoProfile', '-File', $maintenanceScript,
        '-Action', 'RestoreVerify',
        '-PostgresContainer', $PostgresContainer,
        '-ConfirmAppStopped',
        '-BackupPath', $BackupPath,
        '-RestoreDatabase', $RestoreDatabase,
        '-AppImage', $AppImage
    )
    if (-not $OmitSha) {
        $arguments += @('-ExpectedSha256', $ExpectedSha256)
    }
    return $arguments
}

function Start-RestoreVerify {
    param(
        [string[]]$Arguments,
        [hashtable]$Environment = @{}
    )
    return Start-Command -FileName $pwsh -Arguments $Arguments -Environment $Environment
}

function Wait-ForFile {
    param(
        [string]$Path,
        [int]$TimeoutSeconds = 20
    )
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    while ($watch.Elapsed -lt [TimeSpan]::FromSeconds($TimeoutSeconds)) {
        if (Test-Path -LiteralPath $Path -PathType Leaf) {
            return
        }
        Start-Sleep -Milliseconds 100
    }
    throw "Timed out waiting for test coordination file: $Path"
}

function New-MarkedBackup {
    param(
        [string]$BaselineBackup,
        [string]$Purpose,
        [string]$Marker
    )
    $database = New-TestDatabase -Purpose $Purpose
    Restore-Backup -BackupPath $BaselineBackup -Database $database
    Invoke-Sql -Database $database -Sql @"
insert into account
    (id, username, password_hash, enabled, session_version, created_at, updated_at)
values
    ('$(New-Guid)', '$Marker', 'synthetic-hash', true, 0, now(), now());
"@ | Out-Null
    return Dump-Database -Database $database
}

function Assert-RestoreSuccess {
    param([string]$BackupPath, [string]$Database, [string]$ExpectedSha256)
    $result = Invoke-RestoreVerify -BackupPath $BackupPath `
        -ExpectedSha256 $ExpectedSha256.ToUpperInvariant() -RestoreDatabase $Database
    if ($result.ExitCode -ne 0 -or $result.Output -notmatch 'restoredDatabase=' -or
        $result.Output -notmatch 'flywayVersion=8' -or
        $result.Output -notmatch 'restoreValidation=PASS') {
        throw "V8 restore verification did not pass: $($result.Output)"
    }
}

function Assert-RestoreFailure {
    param(
        [string]$BackupPath,
        [string]$Database,
        [string]$ExpectedSha256,
        [string[]]$ExpectedFailure,
        [string]$DefectSql
    )
    $result = Invoke-RestoreVerify -BackupPath $BackupPath `
        -ExpectedSha256 $ExpectedSha256 -RestoreDatabase $Database
    if ($result.ExitCode -eq 0 -or $result.Output -match 'restoredDatabase=' -or
        $result.Output -match 'restoreValidation=PASS') {
        throw "Invalid restore unexpectedly passed: $($result.Output)"
    }
    $reasonMatched = $ExpectedFailure |
        Where-Object { $result.Output.Contains($_, [StringComparison]::Ordinal) }
    if ($null -eq $reasonMatched) {
        throw (
            "Restore was rejected for an unexpected reason. Expected one of: " +
            "$($ExpectedFailure -join ' | '). Output: $($result.Output)"
        )
    }
    Assert-SqlProbe -Database $Database -Name 'malicious backup payload' -Sql $DefectSql
}

function Assert-SqlProbe {
    param(
        [string]$Database,
        [string]$Name,
        [string]$Sql
    )
    if ([string]::IsNullOrWhiteSpace($Sql)) {
        throw "SQL probe for $Name must not be empty"
    }
    $result = Invoke-Sql -Database $Database -Sql $Sql
    if ($result -ne 't') {
        throw "Fixture probe '$Name' expected true, but returned '$result'"
    }
}

function New-CorruptBackup {
    param(
        [string]$BaselineBackup,
        [string]$Purpose,
        [string]$Mutation,
        [string]$DefectSql
    )
    $database = New-TestDatabase -Purpose $Purpose
    Restore-Backup -BackupPath $BaselineBackup -Database $database
    Invoke-Sql -Database $database -Sql $Mutation | Out-Null
    Assert-SqlProbe -Database $database -Name "$Purpose constructed" -Sql $DefectSql
    return Dump-Database -Database $database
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
        Write-Output "FAIL $Name : $($_.Exception.Message) $($_.ScriptStackTrace)"
    }
}

$primaryFailure = $null
try {
    $baselineBackup = New-TempPath
    Invoke-Backup -BackupPath $baselineBackup | Out-Null
    $baselineSha = (Get-FileHash -LiteralPath $baselineBackup -Algorithm SHA256).Hash

    Test-Case -Name 'normal V8 backup verifies with case-insensitive SHA' -Body {
        Assert-RestoreSuccess -BackupPath $baselineBackup `
            -Database (New-RestoreDatabaseName -Purpose 'pass') `
            -ExpectedSha256 $baselineSha
    }

    Test-Case -Name 'attack fixture harness rejects failed mutations and unchanged databases' -Body {
        $filesBefore = $files.Count
        try {
            New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'bad_mutation' `
                -Mutation 'select true; select * from table_that_does_not_exist' `
                -DefectSql 'select true'
            throw 'Attack fixture harness accepted a failed mutation'
        }
        catch {
            if ($_.Exception.Message -notmatch 'psql failed for database') {
                throw
            }
        }
        if ($files.Count -ne $filesBefore) {
            throw 'Failed mutation unexpectedly produced a backup'
        }

        try {
            New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'bad_probe' `
                -Mutation 'select 1' -DefectSql 'select * from table_that_does_not_exist'
            throw 'Attack fixture harness accepted a failed SQL probe'
        }
        catch {
            if ($_.Exception.Message -notmatch 'psql failed for database') {
                throw
            }
        }
        if ($files.Count -ne $filesBefore) {
            throw 'Failed SQL probe unexpectedly produced a backup'
        }

        try {
            New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'unchanged_fixture' `
                -Mutation 'select 1' `
                -DefectSql "select to_regclass('public.attack_defect') is not null"
            throw 'Attack fixture harness accepted an unchanged database'
        }
        catch {
            if ($_.Exception.Message -notmatch "Fixture probe 'unchanged_fixture constructed'") {
                throw
            }
        }
        if ($files.Count -ne $filesBefore) {
            throw 'Unchanged fixture unexpectedly produced a backup'
        }
    }

    Test-Case -Name 'restore failure assertion rejects a successful restore' -Body {
        try {
            Assert-RestoreFailure -BackupPath $baselineBackup `
                -Database (New-RestoreDatabaseName -Purpose 'negative_failure_assertion') `
                -ExpectedSha256 $baselineSha `
                -ExpectedFailure 'synthetic expected rejection' `
                -DefectSql 'select true'
            throw 'Restore failure assertion accepted a successful restore'
        }
        catch {
            if ($_.Exception.Message -notmatch 'Invalid restore unexpectedly passed') {
                throw
            }
        }
    }

    Test-Case -Name 'missing malformed and wrong SHA never invoke pg_restore' -Body {
        $baselineBefore = (Get-FileHash -LiteralPath $baselineBackup -Algorithm SHA256).Hash
        $cases = @(
            [pscustomobject]@{ Name = 'missing'; Sha = $null; Omit = $true },
            [pscustomobject]@{ Name = 'malformed'; Sha = 'ABC'; Omit = $false },
            [pscustomobject]@{ Name = 'wrong'; Sha = ('0' * 64); Omit = $false }
        )
        foreach ($case in $cases) {
            $database = "ragent_rv_sha_$($case.Name)_$suffix"
            $result = Invoke-RestoreVerify -BackupPath $baselineBackup `
                -ExpectedSha256 $case.Sha -RestoreDatabase $database -OmitSha:$case.Omit
            if ($result.ExitCode -eq 0 -or $result.Output -match 'restoredDatabase=') {
                throw "SHA case $($case.Name) unexpectedly passed"
            }
            $exists = Invoke-Sql -Database 'postgres' `
                -Sql "select count(*) from pg_database where datname = '$database'"
            if ($exists -ne '0') {
                throw "SHA case $($case.Name) created a restore database"
            }
        }
        $baselineAfter = (Get-FileHash -LiteralPath $baselineBackup -Algorithm SHA256).Hash
        if ($baselineBefore -ne $baselineAfter) {
            throw 'Original backup changed during SHA rejection tests'
        }
    }

    Test-Case -Name 'SHA requirement is checked before backup file existence' -Body {
        $missingPath = New-TempPath
        $missingSha = Invoke-RestoreVerify -BackupPath $missingPath `
            -ExpectedSha256 $null -RestoreDatabase "ragent_rv_order_missing_$suffix" -OmitSha
        if ($missingSha.ExitCode -eq 0 -or $missingSha.Output -notmatch 'ExpectedSha256') {
            throw 'Missing ExpectedSha256 was not rejected before reading the backup path'
        }
        $malformedSha = Invoke-RestoreVerify -BackupPath $missingPath `
            -ExpectedSha256 'not-a-sha' -RestoreDatabase "ragent_rv_order_malformed_$suffix"
        if ($malformedSha.ExitCode -eq 0 -or $malformedSha.Output -notmatch 'ExpectedSha256') {
            throw 'Malformed ExpectedSha256 was not rejected before reading the backup path'
        }
    }

    Test-Case -Name 'changed empty and missing backup files fail before restore' -Body {
        $changed = New-TempPath
        [IO.File]::WriteAllBytes($changed, [IO.File]::ReadAllBytes($baselineBackup))
        $stream = [IO.File]::Open($changed, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite)
        try {
            [void]$stream.Seek([Math]::Min(1024, $stream.Length - 1), [IO.SeekOrigin]::Begin)
            $value = $stream.ReadByte()
            $stream.Position--
            $stream.WriteByte([byte](($value + 1) % 256))
        }
        finally {
            $stream.Dispose()
        }
        $changedResult = Invoke-RestoreVerify -BackupPath $changed `
            -ExpectedSha256 $baselineSha -RestoreDatabase "ragent_rv_changed_$suffix"
        if ($changedResult.ExitCode -eq 0 -or $changedResult.Output -match 'restoredDatabase=') {
            throw 'Changed backup unexpectedly passed'
        }

        $empty = New-TempPath
        [IO.File]::WriteAllBytes($empty, [byte[]]@())
        $emptyResult = Invoke-RestoreVerify -BackupPath $empty `
            -ExpectedSha256 $baselineSha -RestoreDatabase "ragent_rv_empty_$suffix"
        if ($emptyResult.ExitCode -eq 0 -or $emptyResult.Output -match 'restoredDatabase=') {
            throw 'Empty backup unexpectedly passed'
        }

        $missingPath = New-TempPath
        $missingResult = Invoke-RestoreVerify -BackupPath $missingPath `
            -ExpectedSha256 $baselineSha -RestoreDatabase "ragent_rv_missing_$suffix"
        if ($missingResult.ExitCode -eq 0 -or $missingResult.Output -match 'restoredDatabase=') {
            throw 'Missing backup unexpectedly passed'
        }
    }

    Test-Case -Name 'verified private snapshot survives post-hash source and snapshot replacement attempts' -Body {
        $backupA = New-MarkedBackup -BaselineBackup $baselineBackup `
            -Purpose 'snapshot_a' -Marker 'snapshot-a-marker'
        $backupB = New-MarkedBackup -BaselineBackup $baselineBackup `
            -Purpose 'snapshot_b' -Marker 'snapshot-b-marker'
        $shaA = (Get-FileHash -LiteralPath $backupA -Algorithm SHA256).Hash
        $shaBBefore = (Get-FileHash -LiteralPath $backupB -Algorithm SHA256).Hash
        $ready = New-TempPath
        $database = New-RestoreDatabaseName -Purpose 'snapshot_race'
        $arguments = New-RestoreVerifyArguments -BackupPath $backupA `
            -ExpectedSha256 $shaA -RestoreDatabase $database
        $process = Start-RestoreVerify -Arguments $arguments -Environment @{
            RAGENT_MAINTENANCE_TEST_BEFORE_RESTORE_PAUSE_MS = '5000'
            RAGENT_MAINTENANCE_TEST_BEFORE_RESTORE_READY_FILE = $ready
        }
        try {
            Wait-ForFile -Path $ready
            $coordination = Get-Content -LiteralPath $ready -Raw | ConvertFrom-Json
            if ($coordination.stage -ne 'verified-snapshot' -or
                $coordination.restoreInput -ne 'stdin') {
                throw 'Restore did not expose the expected verified stdin stage'
            }
            $snapshotWriteRejected = $false
            try {
                [IO.File]::WriteAllBytes(
                    [string]$coordination.snapshotPath,
                    [IO.File]::ReadAllBytes($backupB)
                )
            }
            catch {
                $snapshotWriteRejected = $true
            }
            if (-not $snapshotWriteRejected) {
                throw 'A verified private snapshot was writable after hashing'
            }
            [IO.File]::Copy($backupB, $backupA, $true)
            $output = Wait-ForExit -Process $process -TimeoutSeconds 60
            if ($process.ExitCode -ne 0 -or $output -notmatch 'restoreValidation=PASS' -or
                $output -notmatch 'restoreInput=STDIN' -or
                $output -notmatch "restoreInputSha256=$($shaA.ToLowerInvariant())") {
                throw "Verified snapshot restore failed: $output"
            }
            $markerA = Invoke-Sql -Database $database `
                -Sql "select count(*) from account where username = 'snapshot-a-marker'"
            $markerB = Invoke-Sql -Database $database `
                -Sql "select count(*) from account where username = 'snapshot-b-marker'"
            if ($markerA -ne '1' -or $markerB -ne '0') {
                throw 'Restore used the post-hash replacement instead of verified snapshot A'
            }
            if ((Get-FileHash -LiteralPath $backupB -Algorithm SHA256).Hash -ne $shaBBefore) {
                throw 'Replacement backup B changed during the race probe'
            }
            if (Test-Path -LiteralPath ([string]$coordination.snapshotPath)) {
                throw 'Private restore snapshot was not cleaned up'
            }
            $containerRestoreFiles = @(
                Invoke-Docker -PassThru -Arguments @(
                    'exec', $PostgresContainer, 'sh', '-c',
                    "find /tmp -maxdepth 1 -name 'ragent-restore-*.dump' -print"
                )
            ) -join "`n"
            $containerRestoreFiles = $containerRestoreFiles.Trim()
            if ($containerRestoreFiles -ne '') {
                throw "Restore unexpectedly materialized a container archive: $containerRestoreFiles"
            }
        }
        finally {
            Stop-ProcessStrict -Process $process
        }
    }

    Test-Case -Name 'concurrent source writes during private snapshot are blocked' -Body {
        $backupA = New-MarkedBackup -BaselineBackup $baselineBackup `
            -Purpose 'copy_lock_a' -Marker 'copy-lock-a-marker'
        $backupB = New-MarkedBackup -BaselineBackup $baselineBackup `
            -Purpose 'copy_lock_b' -Marker 'copy-lock-b-marker'
        $shaA = (Get-FileHash -LiteralPath $backupA -Algorithm SHA256).Hash
        $shaABefore = $shaA
        $ready = New-TempPath
        $database = New-RestoreDatabaseName -Purpose 'copy_lock'
        $arguments = New-RestoreVerifyArguments -BackupPath $backupA `
            -ExpectedSha256 $shaA -RestoreDatabase $database
        $process = Start-RestoreVerify -Arguments $arguments -Environment @{
            RAGENT_MAINTENANCE_TEST_SNAPSHOT_COPY_PAUSE_MS = '5000'
            RAGENT_MAINTENANCE_TEST_SNAPSHOT_COPY_READY_FILE = $ready
        }
        try {
            Wait-ForFile -Path $ready
            $writeRejected = $false
            try {
                [IO.File]::Copy($backupB, $backupA, $true)
            }
            catch {
                $writeRejected = $true
            }
            if (-not $writeRejected) {
                throw 'Original backup remained writable during snapshot copying'
            }
            $output = Wait-ForExit -Process $process -TimeoutSeconds 60
            if ($process.ExitCode -ne 0 -or $output -notmatch 'restoreValidation=PASS') {
                throw "Restore failed during concurrent-write attempt: $output"
            }
            if ((Get-FileHash -LiteralPath $backupA -Algorithm SHA256).Hash -ne $shaABefore) {
                throw 'Original backup changed during the protected snapshot copy'
            }
            $markerA = Invoke-Sql -Database $database `
                -Sql "select count(*) from account where username = 'copy-lock-a-marker'"
            $markerB = Invoke-Sql -Database $database `
                -Sql "select count(*) from account where username = 'copy-lock-b-marker'"
            if ($markerA -ne '1' -or $markerB -ne '0') {
                throw 'Concurrent-write probe restored the wrong backup'
            }
        }
        finally {
            Stop-ProcessStrict -Process $process
        }
    }

    Test-Case -Name 'matching SHA of a corrupt archive reports pg_restore failure' -Body {
        $corrupt = New-TempPath
        [IO.File]::WriteAllBytes($corrupt, [Text.Encoding]::UTF8.GetBytes('not-a-pg-archive'))
        $corruptSha = (Get-FileHash -LiteralPath $corrupt -Algorithm SHA256).Hash
        $database = New-RestoreDatabaseName -Purpose 'restore_failure'
        $result = Invoke-RestoreVerify -BackupPath $corrupt `
            -ExpectedSha256 $corruptSha -RestoreDatabase $database
        if ($result.ExitCode -eq 0 -or $result.Output -match 'restoreValidation=PASS') {
            throw 'Corrupt pg_restore input was reported as a successful restore'
        }
        if ($result.Output -notmatch 'pg_restore failed with exit code') {
            throw "Corrupt archive was rejected for the wrong reason: $($result.Output)"
        }
    }

    Test-Case -Name 'symbolic link and Windows reparse backup paths are rejected' -Body {
        $directory = Join-Path ([IO.Path]::GetTempPath()) (
            'ragent-restore-link-{0}' -f [Guid]::NewGuid().ToString('N')
        )
        [void][IO.Directory]::CreateDirectory($directory)
        $directories.Add($directory)
        $target = Join-Path $directory 'target.dump'
        $link = Join-Path $directory 'link.dump'
        [IO.File]::WriteAllBytes($target, [IO.File]::ReadAllBytes($baselineBackup))
        $files.Add($target)
        $files.Add($link)
        Invoke-Docker -Arguments @(
            'run', '--rm', '--volume', "${directory}:/data", 'postgres:17-alpine',
            'sh', '-c', 'ln -s target.dump /data/link.dump'
        )
        $item = Get-Item -LiteralPath $link -Force
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -eq 0) {
            throw 'Symbolic-link probe did not produce a Windows reparse point'
        }
        $database = New-RestoreDatabaseName -Purpose 'reject_link'
        $result = Invoke-RestoreVerify -BackupPath $link `
            -ExpectedSha256 $baselineSha -RestoreDatabase $database
        if ($result.ExitCode -eq 0 -or $result.Output -notmatch 'symbolic link or reparse point' -or
            $result.Output -match 'restoreValidation=PASS') {
            throw "Symbolic-link backup path was not rejected: $($result.Output)"
        }
        $exists = Invoke-Sql -Database 'postgres' `
            -Sql "select count(*) from pg_database where datname = '$database'"
        if ($exists -ne '0') {
            throw 'Symbolic-link rejection created a restore database'
        }
    }

    $v4Backup = New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'v4' `
        -Mutation @'
drop trigger live_grant_revocation_guard on live_grant;
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant drop column rag_allowed;
alter table live_grant drop column revoked_at;
drop table chat_turn_citation;
alter table conversation drop constraint conversation_knowledge_owner_fk;
alter table conversation drop constraint conversation_purpose_valid;
alter table conversation drop constraint conversation_purpose_binding;
drop index conversation_knowledge_base_idx;
alter table conversation drop column knowledge_base_id;
alter table conversation drop column purpose;
drop table knowledge_chunk;
alter table knowledge_document drop constraint knowledge_document_active_version_fk;
drop table knowledge_document_version;
drop table knowledge_document;
drop table knowledge_base;
delete from flyway_schema_history where version in ('5', '6', '7', '8');
'@ `
        -DefectSql @'
select (select max(version) from flyway_schema_history where success) = '4'
    and not exists (
        select 1 from information_schema.columns
        where table_schema = 'public' and table_name = 'live_grant'
            and column_name = 'revoked_at'
    )
    and not exists (
        select 1 from information_schema.columns
        where table_schema = 'public' and table_name = 'live_grant'
            and column_name = 'rag_allowed'
    )
    and not exists (
        select 1 from information_schema.columns
        where table_schema = 'public' and table_name = 'conversation'
            and column_name in ('purpose', 'knowledge_base_id')
    )
    and to_regclass('public.chat_turn_citation') is null
    and to_regclass('public.knowledge_base') is null;
'@
    Test-Case -Name 'V4 backup is rejected instead of reported as V8' -Body {
        Assert-RestoreFailure -BackupPath $v4Backup `
            -Database (New-RestoreDatabaseName -Purpose 'rejectv4') `
            -ExpectedSha256 (Get-FileHash $v4Backup -Algorithm SHA256).Hash `
            -ExpectedFailure @(
                'failed Flyway validation or checksum verification',
                'Restored database Flyway version must be 8'
            ) `
            -DefectSql @'
select (select max(version) from flyway_schema_history where success) = '4'
    and not exists (
        select 1 from information_schema.columns
        where table_schema = 'public' and table_name = 'live_grant'
            and column_name = 'revoked_at'
    )
    and not exists (
        select 1 from information_schema.columns
        where table_schema = 'public' and table_name = 'live_grant'
            and column_name = 'rag_allowed'
    )
    and not exists (
        select 1 from information_schema.columns
        where table_schema = 'public' and table_name = 'conversation'
            and column_name in ('purpose', 'knowledge_base_id')
    )
    and to_regclass('public.chat_turn_citation') is null
    and to_regclass('public.knowledge_base') is null;
'@
    }

    $v3Backup = New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'v3' `
        -Mutation @'
delete from flyway_schema_history where version in ('4', '5', '6', '7', '8');
'@ `
        -DefectSql "select (select max(version) from flyway_schema_history where success) = '3';"
    Test-Case -Name 'V3 history is rejected instead of applying undeclared migrations' -Body {
        Assert-RestoreFailure -BackupPath $v3Backup `
            -Database (New-RestoreDatabaseName -Purpose 'rejectv3') `
            -ExpectedSha256 (Get-FileHash $v3Backup -Algorithm SHA256).Hash `
            -ExpectedFailure @(
                'failed Flyway validation or checksum verification',
                'Restored database Flyway version must be 8'
            ) `
            -DefectSql "select (select max(version) from flyway_schema_history where success) = '3';"
    }

    $structuralCases = @(
        [pscustomobject]@{
            Purpose = 'noguard'
            Mutation = 'drop table product_budget_guard'
            ExpectedFailure = 'table is missing: product_budget_guard'
            DefectSql = "select to_regclass('public.product_budget_guard') is null;"
        },
        [pscustomobject]@{
            Purpose = 'noknowledge'
            Mutation = 'alter table knowledge_base drop column name'
            ExpectedFailure = 'table has an incomplete structure: knowledge_base'
            DefectSql = @'
select not exists (
    select 1 from information_schema.columns
    where table_schema = 'public' and table_name = 'knowledge_base'
        and column_name = 'name'
);
'@
        },
        [pscustomobject]@{
            Purpose = 'nograntfield'
            Mutation = 'alter table live_grant drop column max_calls'
            ExpectedFailure = 'table has an incomplete structure: live_grant'
            DefectSql = @'
select not exists (
    select 1 from information_schema.columns
    where table_schema = 'public' and table_name = 'live_grant'
        and column_name = 'max_calls'
);
'@
        },
        [pscustomobject]@{
            Purpose = 'norevokedat'
            Mutation = @'
drop trigger live_grant_revocation_guard on live_grant;
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant drop column revoked_at
'@
            ExpectedFailure = 'table has an incomplete structure: live_grant'
            DefectSql = @'
select not exists (
    select 1 from information_schema.columns
    where table_schema = 'public' and table_name = 'live_grant'
        and column_name = 'revoked_at'
);
'@
        },
        [pscustomobject]@{
            Purpose = 'notrigger'
            Mutation = 'drop trigger live_grant_revocation_guard on live_grant'
            ExpectedFailure = 'missing the V5 revoked-grant trigger'
            DefectSql = @'
select not exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relname = 'live_grant'
        and t.tgname = 'live_grant_revocation_guard' and not t.tgisinternal
);
'@
        },
        [pscustomobject]@{
            Purpose = 'failed'
            Mutation = "update flyway_schema_history set success = false where version = '5'"
            ExpectedFailure = @(
                'failed Flyway validation or checksum verification',
                'contains failed migrations'
            )
            DefectSql = @'
select exists (
    select 1 from flyway_schema_history
    where version = '5' and not success
);
'@
        },
        [pscustomobject]@{
            Purpose = 'checksum'
            Mutation = "update flyway_schema_history set checksum = -2147483648 where version = '5'"
            ExpectedFailure = 'failed Flyway validation or checksum verification'
            DefectSql = @'
select checksum = -2147483648
from flyway_schema_history
where version = '5';
'@
        },
        [pscustomobject]@{
            Purpose = 'freezefail'
            Mutation = @'
create function reject_guard_update() returns trigger language plpgsql as $$
begin
    raise exception 'synthetic guard update rejection';
end;
$$;
create trigger reject_guard_update before update on product_budget_guard
for each row execute function reject_guard_update()
'@
            ExpectedFailure = 'synthetic guard update rejection'
            DefectSql = @'
select exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relname = 'product_budget_guard'
        and t.tgname = 'reject_guard_update' and not t.tgisinternal
);
'@
        }
    )
    foreach ($case in $structuralCases) {
        $backup = New-CorruptBackup -BaselineBackup $baselineBackup `
            -Purpose $case.Purpose -Mutation $case.Mutation -DefectSql $case.DefectSql
        Test-Case -Name "corrupt structure is rejected: $($case.Purpose)" -Body {
            Assert-RestoreFailure -BackupPath $backup `
                -Database (New-RestoreDatabaseName -Purpose "reject_$($case.Purpose)") `
                -ExpectedSha256 (Get-FileHash $backup -Algorithm SHA256).Hash `
                -ExpectedFailure $case.ExpectedFailure `
                -DefectSql $case.DefectSql
        }
    }

    $semanticCases = @(
        [pscustomobject]@{
            Purpose = 'noopfunction'
            Mutation = @'
create or replace function ragent_guard_live_grant_revocation()
returns trigger language plpgsql as $$ begin return new; end; $$;
'@
            ExpectedFailure = 'trigger function definition is invalid'
            DefectSql = @'
select position('A revoked live grant is terminal' in pg_get_functiondef(
    'public.ragent_guard_live_grant_revocation()'::regprocedure
)) = 0;
'@
        },
        [pscustomobject]@{
            Purpose = 'truecheck'
            Mutation = @'
create or replace function ragent_guard_live_grant_revocation()
returns trigger language plpgsql as $$ begin return new; end; $$;
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant add constraint live_grant_revocation_fact check (true);
'@
            ExpectedFailure = 'trigger function definition is invalid'
            DefectSql = @'
select position('A revoked live grant is terminal' in pg_get_functiondef(
    'public.ragent_guard_live_grant_revocation()'::regprocedure
)) = 0
and exists (
    select 1 from pg_constraint c
    join pg_class t on t.oid = c.conrelid
    join pg_namespace n on n.oid = t.relnamespace
    where n.nspname = 'public' and t.relname = 'live_grant'
        and c.conname = 'live_grant_revocation_fact'
        and pg_get_constraintdef(c.oid, true) = 'CHECK (true)'
);
'@
        },
        [pscustomobject]@{
            Purpose = 'disabledtrigger'
            Mutation = 'alter table live_grant disable trigger live_grant_revocation_guard'
            ExpectedFailure = 'trigger metadata is invalid'
            DefectSql = @'
select exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relname = 'live_grant'
        and t.tgname = 'live_grant_revocation_guard'
        and not t.tgisinternal and t.tgenabled = 'D'
);
'@
        },
        [pscustomobject]@{
            Purpose = 'wrongfunction'
            Mutation = @'
create function wrong_live_grant_guard()
returns trigger language plpgsql as $$ begin return new; end; $$;
drop trigger live_grant_revocation_guard on live_grant;
create trigger live_grant_revocation_guard
before insert or update on live_grant
for each row execute function wrong_live_grant_guard();
'@
            ExpectedFailure = 'trigger metadata is invalid'
            DefectSql = @'
select exists (
    select 1
    from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    join pg_proc p on p.oid = t.tgfoid
    where n.nspname = 'public' and c.relname = 'live_grant'
        and t.tgname = 'live_grant_revocation_guard'
        and not t.tgisinternal and p.proname = 'wrong_live_grant_guard'
);
'@
        },
        [pscustomobject]@{
            Purpose = 'notvalid'
            Mutation = @'
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant add constraint live_grant_revocation_fact
check ((state = 'REVOKED') = (revoked_at is not null)) not valid;
'@
            ExpectedFailure = 'constraint definition is invalid'
            DefectSql = @'
select exists (
    select 1 from pg_constraint c
    join pg_class t on t.oid = c.conrelid
    join pg_namespace n on n.oid = t.relnamespace
    where n.nspname = 'public' and t.relname = 'live_grant'
        and c.conname = 'live_grant_revocation_fact' and not c.convalidated
);
'@
        },
        [pscustomobject]@{
            Purpose = 'wrongcheck'
            Mutation = @'
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant add constraint live_grant_revocation_fact
check (state = 'ACTIVE' or revoked_at is null);
'@
            ExpectedFailure = 'constraint definition is invalid'
            DefectSql = @'
select pg_get_constraintdef(c.oid, true) like '%ACTIVE%'
    and pg_get_constraintdef(c.oid, true) not like '%REVOKED%'
from pg_constraint c
join pg_class t on t.oid = c.conrelid
join pg_namespace n on n.oid = t.relnamespace
where n.nspname = 'public' and t.relname = 'live_grant'
    and c.conname = 'live_grant_revocation_fact';
'@
        },
        [pscustomobject]@{
            Purpose = 'wrongtable'
            Mutation = @'
drop trigger live_grant_revocation_guard on live_grant;
alter table live_grant drop constraint live_grant_revocation_fact;
create table wrong_live_grant (
    state varchar(16) not null,
    revoked_at timestamptz
);
create trigger live_grant_revocation_guard
before insert or update on wrong_live_grant
for each row execute function ragent_guard_live_grant_revocation();
alter table wrong_live_grant add constraint live_grant_revocation_fact
check ((state = 'REVOKED') = (revoked_at is not null));
'@
            ExpectedFailure = 'missing the V5 revoked-grant trigger'
            DefectSql = @'
select not exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relname = 'live_grant'
        and t.tgname = 'live_grant_revocation_guard' and not t.tgisinternal
)
and exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relname = 'wrong_live_grant'
        and t.tgname = 'live_grant_revocation_guard' and not t.tgisinternal
);
'@
        },
        [pscustomobject]@{
            Purpose = 'wrongschema'
            Mutation = @'
drop trigger live_grant_revocation_guard on live_grant;
alter table live_grant drop constraint live_grant_revocation_fact;
drop function ragent_guard_live_grant_revocation();
create schema evil_restore;
create table evil_restore.live_grant (
    state varchar(16) not null,
    revoked_at timestamptz
);
create function evil_restore.ragent_guard_live_grant_revocation()
returns trigger language plpgsql as $$
begin
    if tg_op = 'UPDATE'
            and (old.state = 'REVOKED' or old.revoked_at is not null) then
        raise exception 'A revoked live grant is terminal and cannot be updated'
            using errcode = '23514';
    end if;
    if new.state = 'REVOKED' then
        new.revoked_at := coalesce(new.revoked_at, clock_timestamp());
    elsif new.revoked_at is not null then
        raise exception 'revoked_at requires the REVOKED grant state'
            using errcode = '23514';
    end if;
    return new;
end;
$$;
create trigger live_grant_revocation_guard
before insert or update on evil_restore.live_grant
for each row execute function evil_restore.ragent_guard_live_grant_revocation();
alter table evil_restore.live_grant add constraint live_grant_revocation_fact
check ((state = 'REVOKED') = (revoked_at is not null));
'@
            ExpectedFailure = 'missing the V5 revoked-grant trigger'
            DefectSql = @'
select not exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'public' and c.relname = 'live_grant'
        and t.tgname = 'live_grant_revocation_guard' and not t.tgisinternal
)
and exists (
    select 1 from pg_trigger t
    join pg_class c on c.oid = t.tgrelid
    join pg_namespace n on n.oid = c.relnamespace
    where n.nspname = 'evil_restore' and c.relname = 'live_grant'
        and t.tgname = 'live_grant_revocation_guard' and not t.tgisinternal
);
'@
        }
    )
    foreach ($case in $semanticCases) {
        $backup = New-CorruptBackup -BaselineBackup $baselineBackup `
            -Purpose $case.Purpose -Mutation $case.Mutation -DefectSql $case.DefectSql
        Test-Case -Name "implausible V5 protection is rejected: $($case.Purpose)" -Body {
            Assert-RestoreFailure -BackupPath $backup `
                -Database (New-RestoreDatabaseName -Purpose "reject_semantic_$($case.Purpose)") `
                -ExpectedSha256 (Get-FileHash $backup -Algorithm SHA256).Hash `
                -ExpectedFailure $case.ExpectedFailure `
                -DefectSql $case.DefectSql
        }
    }
}
catch {
    $primaryFailure = $_
}
finally {
    foreach ($database in $databases) {
        try {
            Invoke-Docker -Arguments @(
                'exec', $PostgresContainer, 'dropdb', '-U', 'ragent', '--if-exists', '--force',
                $database
            )
        }
        catch {
            $cleanupFailures.Add("drop database $database failed: $($_.Exception.Message)")
        }
    }
    foreach ($path in $files) {
        if (Test-Path -LiteralPath $path -PathType Leaf) {
            try {
                Remove-Item -LiteralPath $path -ErrorAction Stop
            }
            catch {
                $cleanupFailures.Add("remove file $path failed: $($_.Exception.Message)")
            }
        }
    }
    foreach ($directory in $directories) {
        if ([IO.Directory]::Exists($directory)) {
            try {
                [IO.Directory]::Delete($directory, $false)
            }
            catch {
                $cleanupFailures.Add(
                    "remove directory $directory failed: $($_.Exception.Message)"
                )
            }
        }
    }
    foreach ($path in $containerFiles) {
        try {
            Invoke-Docker -Arguments @('exec', $PostgresContainer, 'rm', '-f', $path)
        }
        catch {
            $cleanupFailures.Add("remove container file $path failed: $($_.Exception.Message)")
        }
    }
}

Write-Output "SUMMARY pass=$pass fail=$fail"
if ($null -ne $primaryFailure) {
    Write-Output "FAIL test setup or execution aborted: $($primaryFailure.Exception.Message)"
}
foreach ($cleanupFailure in $cleanupFailures) {
    Write-Output "FAIL cleanup: $cleanupFailure"
}
if ($fail -ne 0 -or $null -ne $primaryFailure -or $cleanupFailures.Count -ne 0) {
    exit 1
}
