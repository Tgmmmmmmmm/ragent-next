function Get-F18OllamaServerLogAudit {
    param([string[]]$Lines)
    $audit = [ordered]@{
        embedRequests = 0
        embedRequestsFromLoopback = 0
        embedNon2xxRequests = 0
        tagsRequestsApp = 0
        tagsRequestsHealthcheck = 0
        tagsRequestsOther = 0
        embedStatusCounts = @{}
    }
    foreach ($line in $Lines) {
        if ($line -notmatch '\|\s*(\d{3})\s*\|.*\|\s*([0-9A-Fa-f:.]+)\s*\|\s*([A-Z]+)\s+"([^"]+)"') {
            continue
        }
        $status = [int]$Matches[1]
        $client = $Matches[2]
        $method = $Matches[3]
        $path = $Matches[4]
        $loopback = $client -in @('127.0.0.1', '::1', 'localhost')
        if ($method -eq 'POST' -and $path -eq '/api/embed') {
            $audit.embedRequests++
            if ($loopback) {
                $audit.embedRequestsFromLoopback++
            }
            if ($status -lt 200 -or $status -ge 300) {
                $audit.embedNon2xxRequests++
            }
            $key = [string]$status
            if (-not $audit.embedStatusCounts.ContainsKey($key)) {
                $audit.embedStatusCounts[$key] = 0
            }
            $audit.embedStatusCounts[$key]++
        }
        elseif ($method -eq 'GET' -and $path -eq '/api/tags') {
            if ($loopback) {
                $audit.tagsRequestsHealthcheck++
            }
            elseif ($client -match '^\d{1,3}(\.\d{1,3}){3}$') {
                $audit.tagsRequestsApp++
            }
            else {
                $audit.tagsRequestsOther++
            }
        }
    }
    return [pscustomobject]$audit
}

function Get-F18ThreeWayReconciliation {
    param(
        [pscustomobject]$EmbeddingReport,
        [pscustomobject]$ServerAudit
    )
    $applicationEmbeds = [int]$EmbeddingReport.callAccounting.delegateEmbedCalls
    $proxyEmbedAttempts = [int]$EmbeddingReport.callAccounting.embedAttempts
    $serverEmbeds = [int]$ServerAudit.embedRequests
    $serverEmbedNon2xx = [int]$ServerAudit.embedNon2xxRequests
    $proxyTags = [int]$EmbeddingReport.callAccounting.tagsAttempts
    $serverAppTags = [int]$ServerAudit.tagsRequestsApp
    $serverHealthTags = [int]$ServerAudit.tagsRequestsHealthcheck
    $embedMatch = ($applicationEmbeds -eq $proxyEmbedAttempts) -and
        ($proxyEmbedAttempts -eq $serverEmbeds)
    $tagsMatch = ($proxyTags -eq $serverAppTags)
    $non2xxMatch = ($serverEmbedNon2xx -eq 0)
    $status = if ($embedMatch -and $tagsMatch -and $non2xxMatch) { 'PASS' } else { 'FAIL' }
    return [ordered]@{
        status = $status
        applicationEmbedCalls = $applicationEmbeds
        proxyEmbedAttempts = $proxyEmbedAttempts
        serverEmbedRequests = $serverEmbeds
        serverEmbedNon2xxRequests = $serverEmbedNon2xx
        embedMatch = $embedMatch
        non2xxMatch = $non2xxMatch
        proxyApplicationTagsAttempts = $proxyTags
        serverApplicationTagsRequests = $serverAppTags
        serverHealthcheckTagsRequestsExcluded = $serverHealthTags
        tagsMatch = $tagsMatch
        healthcheckTrafficExcludedFromApplicationBudget = $true
    }
}
