param(
    [Parameter(Mandatory)][string]$TestRoot,
    [int]$Seed = 9282026,
    [ValidateSet('vanilla', 'tectonic', 'c2me-cpu', 'fullpack-opencl')][string]$Profile = 'vanilla'
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$project = [IO.Path]::GetFullPath((Split-Path $PSScriptRoot -Parent))
$utf8 = [Text.UTF8Encoding]::new($false)
$commit = (& git -C $project rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0) { throw 'Cannot read source commit' }

# 独立执行两轮完整清理构建及发布校验，对比正式包摘要。
# 沿用公共测试根目录和配置参数，证据保存在清理范围外。
$root = [IO.Path]::GetFullPath((Join-Path $project $TestRoot))
$allowedRun = [IO.Path]::GetFullPath((Join-Path $project 'build\run')) + '\'
$allowedFault = [IO.Path]::GetFullPath((Join-Path $project 'build\fault-runs')) + '\'
if (!$root.StartsWith($allowedRun, [StringComparison]::OrdinalIgnoreCase) -and
    !$root.StartsWith($allowedFault, [StringComparison]::OrdinalIgnoreCase)) {
    throw "TestRoot must resolve under build\run\ or build\fault-runs\ (got $root)."
}
# 清理构建会移除 build 下的运行数据。
# 先检查压力日志是否仍在更新，存在活动任务时保留其运行和证据。
$stressLogs = @(Get-ChildItem -LiteralPath (Join-Path $project 'build') -Filter 's5-stress-*.log' -ErrorAction SilentlyContinue)
$liveStress = @($stressLogs | Where-Object { ((Get-Date) - $_.LastWriteTime).TotalMinutes -lt 5 })
if ($liveStress.Count -gt 0) {
    $names = ($liveStress | ForEach-Object { "$($_.Name) (last write $([math]::Round(((Get-Date) - $_.LastWriteTime).TotalMinutes, 1)) min ago)" }) -join '; '
    throw "A stress profile is still running ($names). This script starts with 'clean', which would delete its evidence under build/. Wait for it to finish, then rerun."
}

$id = "s5-release-$Profile-$((Get-Date).ToString('yyyyMMdd'))-$([Guid]::NewGuid().ToString('N').Substring(0,8))"
# 放在 build 外，发布验证调用 Gradle clean 后还需要这些报告。
$evidence = Join-Path $project "test-output\s5\$id"
New-Item -ItemType Directory -Path $evidence -Force | Out-Null

function Invoke-GradleBuild([string]$tag, [string[]]$extraArgs) {
    $destination = Join-Path $evidence $tag
    New-Item -ItemType Directory -Path $destination -Force | Out-Null
    $arguments = @('--offline', '--dependency-verification=strict', 'clean', 'build',
        'verifyReleaseArtifacts') + $extraArgs + @('--console=plain', '--no-daemon')
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $env:ComSpec
    $info.Arguments = '/d /c ""{0}" {1}"' -f (Join-Path $project 'gradlew.bat'), ($arguments -join ' ')
    $info.WorkingDirectory = $project
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.StandardOutputEncoding = $utf8
    $info.StandardErrorEncoding = $utf8
    $info.Environment['JAVA_HOME'] = 'C:\Program Files\Java\jdk-21'
    $start = [DateTime]::UtcNow
    [IO.File]::WriteAllText((Join-Path $destination 'inputs.json'), ([ordered]@{
        sourceCommit = $commit; workspace = $project; tag = $tag
        command = 'gradlew.bat ' + ($arguments -join ' '); startedUtc = $start.ToString('o')
        seed = $Seed; profile = $Profile; javaHome = $info.Environment['JAVA_HOME']
        networkUsed = $false; purpose = 's5-release-two-clean-builds'
    } | ConvertTo-Json -Depth 8), $utf8)
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $info
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $null = $process.Start()
    $stdout = $process.StandardOutput.ReadToEndAsync()
    $stderr = $process.StandardError.ReadToEndAsync()
    $timeout = $false
    while (!$process.WaitForExit(1000)) {
        if ($timer.Elapsed.TotalMinutes -gt 60) { $timeout = $true; $process.Kill($true); $process.WaitForExit(); break }
    }
    $out = $stdout.GetAwaiter().GetResult()
    $err = $stderr.GetAwaiter().GetResult()
    $code = $process.ExitCode
    $process.Dispose()
    [IO.File]::WriteAllText((Join-Path $destination 'stdout.log'), $out, $utf8)
    [IO.File]::WriteAllText((Join-Path $destination 'stderr.log'), $err, $utf8)
    $verify = Join-Path $project 'build\release\verifyReleaseArtifacts.json'
    $verifyCopy = $null
    if (Test-Path -LiteralPath $verify) {
        Copy-Item -LiteralPath $verify -Destination (Join-Path $destination 'verifyReleaseArtifacts.json')
        $verifyCopy = Get-Content -LiteralPath $verify -Raw | ConvertFrom-Json
    }
    $jar = Get-ChildItem -LiteralPath (Join-Path $project 'build\libs') -Filter '*.jar' -ErrorAction SilentlyContinue |
        Sort-Object Name
    $jarHashes = @($jar | ForEach-Object {
        [ordered]@{ name = $_.Name; sha256 = (Get-FileHash -LiteralPath $_.FullName).Hash.ToLowerInvariant() }
    })
    [IO.File]::WriteAllText((Join-Path $destination 'execution.json'), ([ordered]@{
        sourceCommit = $commit; workspace = $project; tag = $tag; startedUtc = $start.ToString('o')
        finishedUtc = [DateTime]::UtcNow.ToString('o'); seconds = $timer.Elapsed.TotalSeconds
        exitCode = $code; timedOut = $timeout; passed = $code -eq 0 -and !$timeout
        verify = $verifyCopy; jars = $jarHashes
    } | ConvertTo-Json -Depth 10), $utf8)
    return [ordered]@{ tag = $tag; exitCode = $code; timedOut = $timeout; jars = $jarHashes; verify = $verifyCopy }
}

$buildA = Invoke-GradleBuild 'build-a' @()
$buildB = Invoke-GradleBuild 'build-b' @()

# 分别提取两轮的正式模组包，对比内容摘要。
$remapA = @($buildA.jars | Where-Object { $_.name -like 'plaincraft-great-wall-*.jar' -and $_.name -notlike '*-sources.jar' -and $_.name -notlike '*-dev.jar' } | Sort-Object name)
$remapB = @($buildB.jars | Where-Object { $_.name -like 'plaincraft-great-wall-*.jar' -and $_.name -notlike '*-sources.jar' -and $_.name -notlike '*-dev.jar' } | Sort-Object name)
$shaMatch = $false
if ($remapA.Count -gt 0 -and $remapB.Count -gt 0) {
    $shaMatch = $remapA[0].sha256 -ceq $remapB[0].sha256
}
$passed = !$buildA.timedOut -and !$buildB.timedOut -and
    $buildA.exitCode -eq 0 -and $buildB.exitCode -eq 0 -and $shaMatch

[IO.File]::WriteAllText((Join-Path $evidence 'execution.json'), ([ordered]@{
    sourceCommit = $commit; workspace = $project; runId = $id; profile = $Profile; seed = $Seed
    buildA = $buildA; buildB = $buildB; remapJarShaMatch = $shaMatch
    remapJarA = $(if ($remapA.Count) { $remapA[0].sha256 } else { $null })
    remapJarB = $(if ($remapB.Count) { $remapB[0].sha256 } else { $null })
    passed = $passed; productionWiring = 'OFF'
} | ConvertTo-Json -Depth 10), $utf8)
Write-Output "RESULT $id passed=$passed shaMatch=$shaMatch evidence=$evidence"
if (!$passed) { throw "S5 release verification did not pass; preserve $evidence." }
