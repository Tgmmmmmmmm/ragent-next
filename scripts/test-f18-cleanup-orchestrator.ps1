$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'f18-cleanup-orchestrator.ps1')

$events = [System.Collections.ArrayList]::new()
$steps = @(
    @{
        Name = 'collectionFailure'
        Action = {
            [void]$events.Add('collectionFailure')
            throw 'simulated collection failure'
        }
    },
    @{
        Name = 'cleanupComposeDown'
        Action = {
            [void]$events.Add('cleanupComposeDown')
            'down-attempted'
        }
    },
    @{
        Name = 'cleanupPreparedVolume'
        Action = {
            [void]$events.Add('cleanupPreparedVolume')
            throw 'simulated cleanup failure'
        }
    }
)
$batch = Invoke-F18StepBatch -Steps $steps
if ($batch.results.Count -ne 3) {
    throw 'All steps must be attempted'
}
if ($events -notcontains 'cleanupComposeDown' -or
        $events -notcontains 'cleanupPreparedVolume') {
    throw 'Cleanup steps did not run after collection failure'
}
if ($batch.errors.Count -ne 2 -or
        ($batch.results | Where-Object name -eq 'cleanupComposeDown').status -ne 'PASS') {
    throw 'Collection and cleanup errors were not preserved independently'
}

Write-Output 'F18_CLEANUP_ORCHESTRATOR_TESTS=PASS (collection failure, both cleanup attempts, error retention)'
