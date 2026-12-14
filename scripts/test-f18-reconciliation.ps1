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
        $reconciled.serverHealthcheckTagsRequestsExcluded -ne 2) {
    throw 'Synthetic three-way reconciliation did not pass'
}
$report.callAccounting.embedAttempts = 2
$failed = Get-F18ThreeWayReconciliation -EmbeddingReport $report -ServerAudit $audit
if ($failed.status -ne 'FAIL' -or $failed.embedMatch) {
    throw 'Reconciliation did not detect an application/proxy/server mismatch'
}

Write-Output 'F18_RECONCILIATION_TESTS=PASS (parser + three-way pass/fail + healthcheck separation)'
