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
$pass = 0
$fail = 0

function Invoke-Sql {
    param([string]$Database, [string]$Sql)
    return (& docker exec $PostgresContainer psql -U ragent -d $Database `
        -v ON_ERROR_STOP=1 -Atc $Sql).Trim()
}

function Start-Command {
    param([string]$FileName, [string[]]$Arguments)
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

function Wait-ForExit {
    param([System.Diagnostics.Process]$Process, [int]$TimeoutSeconds = 60)
    $stdoutTask = $Process.StandardOutput.ReadToEndAsync()
    $stderrTask = $Process.StandardError.ReadToEndAsync()
    if (-not $Process.WaitForExit($TimeoutSeconds * 1000)) {
        $Process.Kill($true)
        [void]$Process.WaitForExit(5000)
        $timeoutOutput = "$($stdoutTask.GetAwaiter().GetResult())`n" +
            $stderrTask.GetAwaiter().GetResult()
        throw "Process $($Process.Id) timed out: $timeoutOutput"
    }
    return "$($stdoutTask.GetAwaiter().GetResult())`n" +
        $stderrTask.GetAwaiter().GetResult()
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
    & docker exec $PostgresContainer createdb -U ragent $name
    if ($LASTEXITCODE -ne 0) {
        throw "Unable to create test database $name"
    }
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
    $containerPath = "/tmp/ragent-rv-$([Guid]::NewGuid().ToString('N')).dump"
    $containerFiles.Add($containerPath)
    & docker cp $BackupPath "$($PostgresContainer):$containerPath"
    if ($LASTEXITCODE -ne 0) {
        throw 'Unable to copy backup into PostgreSQL container'
    }
    & docker exec $PostgresContainer pg_restore -U ragent -d $Database `
        --exit-on-error --no-owner --no-privileges $containerPath
    if ($LASTEXITCODE -ne 0) {
        throw "pg_restore failed for $Database"
    }
    & docker exec $PostgresContainer rm -f $containerPath
}

function Dump-Database {
    param([string]$Database)
    $containerPath = "/tmp/ragent-rv-dump-$([Guid]::NewGuid().ToString('N')).dump"
    $containerFiles.Add($containerPath)
    & docker exec $PostgresContainer pg_dump -U ragent -d $Database `
        --format=custom --no-owner --no-privileges --file=$containerPath
    if ($LASTEXITCODE -ne 0) {
        throw "pg_dump failed for $Database"
    }
    $localPath = New-TempPath
    & docker cp "$($PostgresContainer):$containerPath" $localPath
    if ($LASTEXITCODE -ne 0) {
        throw 'Unable to copy corrupted backup out of PostgreSQL container'
    }
    & docker exec $PostgresContainer rm -f $containerPath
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
        [switch]$OmitSha
    )
    $arguments = @(
        '-NoProfile', '-File', $maintenanceScript,
        '-Action', 'RestoreVerify',
        '-PostgresContainer', $PostgresContainer,
        '-ConfirmAppStopped',
        '-BackupPath', $BackupPath,
        '-RestoreDatabase', $RestoreDatabase
    )
    if (-not $OmitSha) {
        $arguments += @('-ExpectedSha256', $ExpectedSha256)
    }
    $process = Start-Command -FileName $pwsh -Arguments $arguments
    $output = Wait-ForExit -Process $process -TimeoutSeconds 60
    return [pscustomobject]@{
        ExitCode = $process.ExitCode
        Output = $output
    }
}

function Assert-RestoreSuccess {
    param([string]$BackupPath, [string]$Database, [string]$ExpectedSha256)
    $result = Invoke-RestoreVerify -BackupPath $BackupPath `
        -ExpectedSha256 $ExpectedSha256.ToUpperInvariant() -RestoreDatabase $Database
    if ($result.ExitCode -ne 0 -or $result.Output -notmatch 'restoredDatabase=' -or
        $result.Output -notmatch 'flywayVersion=5' -or
        $result.Output -notmatch 'restoreValidation=PASS') {
        throw "V5 restore verification did not pass: $($result.Output)"
    }
}

function Assert-RestoreFailure {
    param([string]$BackupPath, [string]$Database, [string]$ExpectedSha256)
    $result = Invoke-RestoreVerify -BackupPath $BackupPath `
        -ExpectedSha256 $ExpectedSha256 -RestoreDatabase $Database
    if ($result.ExitCode -eq 0 -or $result.Output -match 'restoredDatabase=' -or
        $result.Output -match 'restoreValidation=PASS') {
        throw "Invalid restore unexpectedly passed: $($result.Output)"
    }
}

function New-CorruptBackup {
    param(
        [string]$BaselineBackup,
        [string]$Purpose,
        [string]$Mutation
    )
    $database = New-TestDatabase -Purpose $Purpose
    Restore-Backup -BackupPath $BaselineBackup -Database $database
    Invoke-Sql -Database $database -Sql $Mutation | Out-Null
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
        Write-Output "FAIL $Name : $($_.Exception.Message)"
    }
}

try {
    $baselineBackup = New-TempPath
    Invoke-Backup -BackupPath $baselineBackup | Out-Null
    $baselineSha = (Get-FileHash -LiteralPath $baselineBackup -Algorithm SHA256).Hash

    Test-Case -Name 'normal V5 backup verifies with case-insensitive SHA' -Body {
        Assert-RestoreSuccess -BackupPath $baselineBackup `
            -Database (New-RestoreDatabaseName -Purpose 'pass') `
            -ExpectedSha256 $baselineSha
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

    $v4Backup = New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'v4' `
        -Mutation @'
drop trigger live_grant_revocation_guard on live_grant;
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant drop column revoked_at;
delete from flyway_schema_history where version = '5';
'@
    Test-Case -Name 'V4 backup is rejected instead of reported as V5' -Body {
        Assert-RestoreFailure -BackupPath $v4Backup `
            -Database (New-RestoreDatabaseName -Purpose 'rejectv4') `
            -ExpectedSha256 (Get-FileHash $v4Backup -Algorithm SHA256).Hash
    }

    $v3Backup = New-CorruptBackup -BaselineBackup $baselineBackup -Purpose 'v3' `
        -Mutation @'
delete from flyway_schema_history where version in ('4', '5');
'@
    Test-Case -Name 'V3 history is rejected instead of applying undeclared migrations' -Body {
        Assert-RestoreFailure -BackupPath $v3Backup `
            -Database (New-RestoreDatabaseName -Purpose 'rejectv3') `
            -ExpectedSha256 (Get-FileHash $v3Backup -Algorithm SHA256).Hash
    }

    $structuralCases = @(
        [pscustomobject]@{
            Purpose = 'noguard'
            Mutation = 'drop table product_budget_guard'
        },
        [pscustomobject]@{
            Purpose = 'nograntfield'
            Mutation = 'alter table live_grant drop column max_calls'
        },
        [pscustomobject]@{
            Purpose = 'norevokedat'
            Mutation = @'
drop trigger live_grant_revocation_guard on live_grant;
alter table live_grant drop constraint live_grant_revocation_fact;
alter table live_grant drop column revoked_at
'@
        },
        [pscustomobject]@{
            Purpose = 'notrigger'
            Mutation = 'drop trigger live_grant_revocation_guard on live_grant'
        },
        [pscustomobject]@{
            Purpose = 'failed'
            Mutation = "update flyway_schema_history set success = false where version = '5'"
        },
        [pscustomobject]@{
            Purpose = 'checksum'
            Mutation = "update flyway_schema_history set checksum = checksum + 1 where version = '5'"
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
        }
    )
    foreach ($case in $structuralCases) {
        $backup = New-CorruptBackup -BaselineBackup $baselineBackup `
            -Purpose $case.Purpose -Mutation $case.Mutation
        Test-Case -Name "corrupt structure is rejected: $($case.Purpose)" -Body {
            Assert-RestoreFailure -BackupPath $backup `
                -Database (New-RestoreDatabaseName -Purpose "reject_$($case.Purpose)") `
                -ExpectedSha256 (Get-FileHash $backup -Algorithm SHA256).Hash
        }.GetNewClosure()
    }
}
finally {
    foreach ($database in $databases) {
        & docker exec $PostgresContainer dropdb -U ragent --if-exists $database
    }
    foreach ($path in $files) {
        if (Test-Path -LiteralPath $path -PathType Leaf) {
            Remove-Item -LiteralPath $path
        }
    }
    foreach ($path in $containerFiles) {
        & docker exec $PostgresContainer rm -f $path
    }
}

Write-Output "SUMMARY pass=$pass fail=$fail"
if ($fail -ne 0) {
    exit 1
}
