function Invoke-F18StepBatch {
    param([object[]]$Steps)
    $results = @()
    $errors = @()
    foreach ($step in $Steps) {
        try {
            $value = & $step.Action
            $results += [pscustomobject]@{
                name = [string]$step.Name
                status = 'PASS'
                value = $value
                error = $null
            }
        }
        catch {
            $message = $_.Exception.Message
            $results += [pscustomobject]@{
                name = [string]$step.Name
                status = 'FAILED'
                value = $null
                error = $message
            }
            $errors += "$($step.Name): $message"
        }
    }
    return [pscustomobject]@{
        results = $results
        errors = $errors
    }
}
