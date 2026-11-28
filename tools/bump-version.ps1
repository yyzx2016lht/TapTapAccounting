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

# versionCode = major * 10000 + minor * 100 + patch，
# minor / patch 必须落在 0..99，否则低位会向高位进位（如 0.100.x 与 1.0.x 撞号）。
if ($minor -gt 99 -or $patch -gt 99) {
    throw ("version.properties 已超出可表示范围：$major.$minor.$patch。" +
        "versionCode 规则要求 minor / patch 均为 0..99；" +
        "请先人工修正 version.properties，再重新递增。")
}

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

# 递增后再校验一次：超范围立即报错，拒绝写入 version.properties。
if ($minor -ge 100) {
    throw ("拒绝写入：VERSION_MINOR=$minor 超出 0..99，versionCode 会进位串号。" +
        "minor 已满 99，请改用 '.\tools\bump-version.ps1 major'（major +1，minor / patch 归 0）。")
}
if ($patch -ge 100) {
    throw ("拒绝写入：VERSION_PATCH=$patch 超出 0..99，versionCode 会进位串号。" +
        "patch 已满 99，请改用 '.\tools\bump-version.ps1 minor'（minor +1，patch 归 0）。")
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
