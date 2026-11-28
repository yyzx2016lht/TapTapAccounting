# 递增 version.properties 中的语义化版本号，并打印 versionName / versionCode。
# 用法：
#   .\tools\bump-version.ps1            # patch +1（默认）
#   .\tools\bump-version.ps1 minor      # minor +1，patch 归 0
#   .\tools\bump-version.ps1 major      # major +1，minor / patch 归 0

[CmdletBinding()]
param(
    [ValidateSet('patch', 'minor', 'major')]
    [string]$Part = 'patch'
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$versionFile = Join-Path $repoRoot 'version.properties'
if (-not (Test-Path -LiteralPath $versionFile)) {
    throw "找不到版本文件：$versionFile"
}

$values = @{}
Get-Content -LiteralPath $versionFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
        $pair = $line.Split('=', 2)
        $values[$pair[0].Trim()] = $pair[1].Trim()
    }
}

function Read-VersionPart([string]$name) {
    $raw = $values[$name]
    $parsed = 0
    if (-not [int]::TryParse($raw, [ref]$parsed) -or $parsed -lt 0) {
        throw "version.properties 中 $name 不是有效数字：$raw"
    }
    return $parsed
}

$major = Read-VersionPart 'VERSION_MAJOR'
$minor = Read-VersionPart 'VERSION_MINOR'
$patch = Read-VersionPart 'VERSION_PATCH'

$beforeName = "$major.$minor.$patch"
$beforeCode = $major * 10000 + $minor * 100 + $patch

switch ($Part) {
    'major' {
        $major += 1
        $minor = 0
        $patch = 0
    }
    'minor' {
        $minor += 1
        $patch = 0
    }
    default {
        $patch += 1
    }
}

$afterName = "$major.$minor.$patch"
$afterCode = $major * 10000 + $minor * 100 + $patch

@(
    "VERSION_MAJOR=$major"
    "VERSION_MINOR=$minor"
    "VERSION_PATCH=$patch"
) | Set-Content -LiteralPath $versionFile -Encoding ASCII

Write-Host "versionName: $beforeName -> $afterName"
Write-Host "versionCode: $beforeCode -> $afterCode"
Write-Host "已更新 $versionFile"
