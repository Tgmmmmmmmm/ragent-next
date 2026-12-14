$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'f18-reconciliation.ps1')

$lines = @(
    '[GIN] 2026/12/14 - 16:26:18 | 200 | 3.2ms | 127.0.0.1 | GET "/api/tags"',
    '[GIN] 2026/12/14 - 16:26:20 | 200 | 2.1ms | 127.0.0.1 | GET "/api/tags"',
    '[GIN] 2026/12/14 - 16:26:21 | 200 | 5.0ms | 172.33.0.4 | GET "/api/tags"',
    '[GIN] 2026/12/14 - 16:26:22 | 200 | 80ms | 172.33.0.4 | POST "/api/embed"',
    '[GIN] 2026/12/14 - 16:26:23 | 200 | 90ms | 172.33.0.4 | POST "/api/embed"',
    '[GIN] 2026/12/14 - 16:26:24 | 200 | 70ms | 172.33.0.4 | POST "/api/embed"'
)
$audit = Get-F18OllamaServerLogAudit -Lines $lines
if ($audit.embedRequests -ne 3 -or $audit.tagsRequestsApp -ne 1 -or
        $audit.tagsRequestsHealthcheck -ne 2) {
    throw 'Synthetic server log parser produced unexpected counts'
}
$report = [pscustomobject]@{
    callAccounting = [pscustomobject]@{
        delegateEmbedCalls = 3
        embedAttempts = 3
        tagsAttempts = 1
    }
}
$reconciled = Get-F18ThreeWayReconciliation -EmbeddingReport $report -ServerAudit $audit
if ($reconciled.status -ne 'PASS' -or -not $reconciled.embedMatch -or
        -not $reconciled.tagsMatch -or
        -not $reconciled.non2xxMatch -or
        $reconciled.serverHealthcheckTagsRequestsExcluded -ne 2) {
    throw 'Synthetic three-way reconciliation did not pass'
}
$report.callAccounting.embedAttempts = 2
$failed = Get-F18ThreeWayReconciliation -EmbeddingReport $report -ServerAudit $audit
if ($failed.status -ne 'FAIL' -or $failed.embedMatch) {
    throw 'Reconciliation did not detect an application/proxy/server mismatch'
}

$non2xxAudit = Get-F18OllamaServerLogAudit -Lines @(
    '[GIN] 2026/12/14 - 16:26:22 | 500 | 80ms | 172.33.0.4 | POST "/api/embed"'
)
if ($non2xxAudit.embedRequests -ne 1 -or $non2xxAudit.embedNon2xxRequests -ne 1 -or
        $non2xxAudit.embedStatusCounts['500'] -ne 1) {
    throw 'Non-2xx server log request was not counted'
}
$report.callAccounting.embedAttempts = 3
$non2xxResult = Get-F18ThreeWayReconciliation `
    -EmbeddingReport $report -ServerAudit $non2xxAudit
if ($non2xxResult.status -ne 'FAIL' -or $non2xxResult.non2xxMatch) {
    throw 'Non-2xx server-side embedding response must fail reconciliation'
}

$duplicateAudit = Get-F18OllamaServerLogAudit -Lines @(
    '[GIN] 2026/12/14 - 16:26:22 | 200 | 80ms | 172.33.0.4 | POST "/api/embed"',
    '[GIN] 2026/12/14 - 16:26:22 | 200 | 80ms | 172.33.0.4 | POST "/api/embed"',
    '[GIN] 2026/12/14 - 16:26:23 | 200 | 90ms | 172.33.0.4 | POST "/api/embed"'
)
if ($duplicateAudit.embedRequests -ne 3) {
    throw 'Duplicate server log requests must be counted, not deduplicated'
}
$report.callAccounting.embedAttempts = 2
$duplicateResult = Get-F18ThreeWayReconciliation `
    -EmbeddingReport $report -ServerAudit $duplicateAudit
if ($duplicateResult.status -ne 'FAIL' -or $duplicateResult.embedMatch) {
    throw 'Repeated server request must fail the three-way count'
}

Write-Output 'F18_RECONCILIATION_TESTS=PASS (parser + pass/fail + non-2xx + duplicate + healthcheck separation)'
