$ErrorActionPreference = 'Stop'

if (-not (Test-Path Env:RAGENT_NEXT_KEY)) {
    throw 'RAGENT_NEXT_KEY is required for a separately authorized Live run.'
}

Write-Output 'RAGENT_NEXT_KEY_PRESENT=true'
