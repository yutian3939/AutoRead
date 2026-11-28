$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$src = Join-Path $repoRoot '.agents\skills'
$dst = Join-Path $env:USERPROFILE '.codebuddy\skills'

New-Item -ItemType Directory -Force -Path $dst | Out-Null
Copy-Item -Path (Join-Path $src '*') -Destination $dst -Recurse -Force

Write-Host "Open Code Review skills installed to: $dst"

if (-not (Get-Command ocr -ErrorAction SilentlyContinue)) {
    Write-Warning "ocr CLI 未安装。两种模式都需要它，请先执行："
    Write-Host "  npm install -g @alibaba-group/open-code-review"
}
