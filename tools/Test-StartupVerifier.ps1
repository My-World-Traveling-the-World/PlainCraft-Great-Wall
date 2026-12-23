# 用合成日志验证启动检查脚本的成功、等待和失败判定。
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$verifier = Join-Path $PSScriptRoot 'verify-startup.ps1'
$shellPath = (Get-Process -Id $PID).Path
$evidenceDirectory = Join-Path $repository ('build/startup-verifier-tests/' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $evidenceDirectory -Force | Out-Null

# 完整启动日志只包含现役生产检查点。
$complete = @(
    '[12:00:00] Streams startup prewarm complete elapsedMs=100'
    '[12:00:01] ROOT_SEARCH_DONE columns=100 elapsedMs=50 over40msBatches=0'
    '[12:00:02] WALL_ORDINARY_STRUCTURES_REPLACED'
    '[12:00:03] FINE_SAMPLE_CALL call=1 segments=4 slicesPerSegment=2'
    '[12:00:04] FINE_SAMPLE_DONE columns=100 repeatedPct=0 sections=10 blocksPerColumn=100'
    '[12:00:05] PREWARM_COMPLETE segments=4 totalMs=500'
    '[12:00:06] PLANNING_COMPILE_DONE owners=4 plans=4 failed=0 elapsedMs=50'
    '[12:00:07] ROAD_GATE_OPENED success=true'
    '[12:00:08] RoadWeaver initial planning timing=10ms'
)

$cases = @(
    @{ Name = 'complete'; Lines = $complete; ExitCode = 0; Verdict = 'VERDICT: PASS' }
    @{ Name = 'missing-compile'; Lines = @($complete | Where-Object { $_ -notmatch 'PLANNING_COMPILE_DONE' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'sampling-runaway'; Lines = @($complete) + '[12:00:04] FINE_SAMPLE_RUNAWAY'; ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'failed-gate'; Lines = @($complete -replace 'success=true', 'success=false'); ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'road-before-gate'; Lines = @($complete -replace '\[12:00:08\] RoadWeaver', '[12:00:06] RoadWeaver'); ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'unfinished-sampling'; Lines = @($complete | Where-Object { $_ -notmatch 'FINE_SAMPLE_DONE' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'missing-structure-policy'; Lines = @($complete | Where-Object { $_ -notmatch 'WALL_ORDINARY_STRUCTURES_REPLACED' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'historical-structure-scan'; Lines = @($complete -replace 'WALL_ORDINARY_STRUCTURES_REPLACED', 'structure scan candidates=20 starts=2 emptyCandidates=18 filterWouldSkip=0 elapsedMs=50'); ExitCode = 0; Verdict = 'VERDICT: PASS' }
)

$results = foreach ($case in $cases) {
    $logPath = Join-Path $evidenceDirectory ($case.Name + '.log')
    [IO.File]::WriteAllLines($logPath, [string[]]$case.Lines, [Text.UTF8Encoding]::new($false))
    $output = & $shellPath -NoProfile -NonInteractive -File $verifier -Log $logPath 2>&1
    $actualExitCode = $LASTEXITCODE
    $rendered = $output -join [Environment]::NewLine
    [IO.File]::WriteAllText(($logPath + '.result.txt'), $rendered, [Text.UTF8Encoding]::new($false))
    if ($actualExitCode -ne $case.ExitCode -or -not $rendered.Contains($case.Verdict)) {
        throw "启动检查回归失败 $($case.Name)，退出码 $actualExitCode，输出 $rendered"
    }
    [pscustomobject]@{ Case = $case.Name; ExitCode = $actualExitCode; Passed = $true }
}

$results | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $evidenceDirectory 'results.json') -Encoding utf8
Write-Host "PASS startup-verifier tests=$($results.Count) evidence=$evidenceDirectory"
