param([switch]$PrepareOnly)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$node = (Get-Command node.exe -ErrorAction SilentlyContinue).Source
if (!$node) { throw '请先安装 Node.js 24 LTS，再次双击启动。' }
& $node -e "require('node:sqlite').DatabaseSync || process.exit(1)"
if ($LASTEXITCODE -ne 0) { throw '需要 Node.js 24 LTS（或支持 node:sqlite 的 22.13+）。' }
if (!(Test-Path -LiteralPath (Join-Path $PSScriptRoot 'node_modules\xlsx\package.json'))) {
    & npm.cmd ci --ignore-scripts --no-audit --no-fund
    if ($LASTEXITCODE -ne 0) { throw '安装 Excel 读取组件失败，请检查网络并重试。' }
}
if (!$env:TRADE_STATE_DIR) { $env:TRADE_STATE_DIR = Join-Path $env:LOCALAPPDATA 'TradeReviewAssistant' }
if (!$env:TRADE_HISTORY_DIR) { $env:TRADE_HISTORY_DIR = Join-Path (Split-Path -Parent $PSScriptRoot) '成交记录' }
[IO.Directory]::CreateDirectory($env:TRADE_STATE_DIR) | Out-Null
[IO.Directory]::CreateDirectory($env:TRADE_HISTORY_DIR) | Out-Null
$pfxPath = Join-Path $env:TRADE_STATE_DIR 'server.pfx'
$cerPath = Join-Path $env:TRADE_STATE_DIR 'server.cer'
if (!(Test-Path -LiteralPath $pfxPath)) {
    $rsa = [Security.Cryptography.RSACng]::new(2048)
    try {
        $req = [Security.Cryptography.X509Certificates.CertificateRequest]::new('CN=TradeCheck Personal', $rsa,
            [Security.Cryptography.HashAlgorithmName]::SHA256, [Security.Cryptography.RSASignaturePadding]::Pkcs1)
        $cert = $req.CreateSelfSigned([DateTimeOffset]::UtcNow.AddMinutes(-10), [DateTimeOffset]::UtcNow.AddYears(3))
        try {
            [IO.File]::WriteAllBytes($pfxPath, $cert.Export([Security.Cryptography.X509Certificates.X509ContentType]::Pfx, ''))
            [IO.File]::WriteAllBytes($cerPath, $cert.RawData)
        } finally { $cert.Dispose() }
    } finally { $rsa.Dispose() }
}
if (!(Test-Path -LiteralPath $cerPath)) {
    $cert = [Security.Cryptography.X509Certificates.X509Certificate2]::new($pfxPath,'')
    try { [IO.File]::WriteAllBytes($cerPath, $cert.RawData) } finally { $cert.Dispose() }
}
if ($PrepareOnly) { return }
if (!$env:OPENAI_API_KEY) {
    $secret = Read-Host '请输入自己的 OpenAI API Key（输入隐藏，仅本次运行使用）' -AsSecureString
    try { $env:OPENAI_API_KEY = [Net.NetworkCredential]::new('', $secret).Password }
    finally { $secret.Dispose() }
}
if ([string]::IsNullOrWhiteSpace($env:OPENAI_API_KEY)) { throw '需要有效的 OpenAI API Key 才能生成 GPT 建议。' }
$env:NODE_USE_ENV_PROXY='1'
& $node (Join-Path $PSScriptRoot 'start.mjs')
exit $LASTEXITCODE
