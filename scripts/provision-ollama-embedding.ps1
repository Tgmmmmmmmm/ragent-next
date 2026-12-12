param(
    [string]$Model = 'qwen3-embedding:0.6b',
    [string]$ExpectedDigest = 'ac6da0dfba84a81fdbfbaf330198c33cd77c4cdfc53e8bc50eb581914a15621d'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

docker compose --profile ollama stop ollama
try {
    docker compose --profile ollama-provision up --detach --wait --wait-timeout 180 ollama-provision
    docker compose exec -T ollama-provision ollama pull $Model

    $listed = (docker compose exec -T ollama-provision ollama list) -join "`n"
    if ($listed -notmatch [regex]::Escape($Model)) {
        throw "Expected Ollama model was not provisioned: $Model"
    }
    $prefix = $ExpectedDigest.Substring(0, 12)
    if ($listed -notmatch $prefix) {
        throw "Provisioned Ollama model digest did not match $ExpectedDigest"
    }
}
finally {
    docker compose --profile ollama-provision stop ollama-provision
    docker compose --profile ollama-provision rm --force ollama-provision
}

docker compose --profile ollama up --detach --wait --wait-timeout 180 ollama

Write-Output "OLLAMA_MODEL_READY=$Model"
Write-Output "OLLAMA_MODEL_DIGEST=$ExpectedDigest"
