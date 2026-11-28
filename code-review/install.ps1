$ErrorActionPreference = 'Stop'

$src = Join-Path $PSScriptRoot 'skills'
$dst = Join-Path $env:USERPROFILE '.codebuddy\skills'

New-Item -ItemType Directory -Force -Path $dst | Out-Null
Copy-Item -Path (Join-Path $src '*') -Destination $dst -Recurse -Force

Write-Host "Open Code Review skills installed to: $dst"
