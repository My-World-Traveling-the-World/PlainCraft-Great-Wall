# 长城构建入口（离线）。用法：.\build.ps1 [test] [remapJar] [compileServerSmokeJava] ...
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Tasks = @('test', 'remapJar')
)
$ErrorActionPreference = 'Stop'

if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21' }

Push-Location $PSScriptRoot
try {
    & .\gradlew.bat --offline --no-daemon --dependency-verification=strict @Tasks
    if ($LASTEXITCODE -ne 0) { throw "gradle failed: $($Tasks -join ' ')" }
    if ($Tasks -contains 'remapJar' -or $Tasks -contains 'build') {
        $props = Get-Content -LiteralPath 'gradle.properties' -Raw | ConvertFrom-StringData
        $jar = Join-Path $PSScriptRoot "build\libs\$($props.archives_base_name)-$($props.mod_version).jar"
        $sha = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash
        $size = (Get-Item $jar).Length
        Write-Host "jar=$jar size=$size sha256=$sha"
    }
} finally {
    Pop-Location
}
