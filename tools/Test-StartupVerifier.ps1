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
    '[12:00:07] ROAD_GUARD_SEEDED_FROM_PLANS chunks=4 columns=100 voxels=100 missed=0 fromDisk=0 readFailed=0 inventoryFailed=false'
    '[12:00:07] ROAD_GATE_OPENED success=true'
    '[12:00:08] ROAD_INITIAL_GEN_START path=server-thread rivers=ready wall=ready-or-absent'
)

$roadBeforeGate = @($complete | Where-Object { $_ -notmatch 'ROAD_INITIAL_GEN_START' })
$gateIndex = [array]::FindIndex($roadBeforeGate, [Predicate[object]] { param($line) $line -match 'ROAD_GATE_OPENED' })
$roadBeforeGate = @($roadBeforeGate[0..($gateIndex - 1)]) + '[12:00:07] ROAD_INITIAL_GEN_START' + $roadBeforeGate[$gateIndex]
$midnight = @($complete | ForEach-Object { $_ -replace '\[12:00:0([0-6])\]', '[23:59:5$1]' -replace '\[12:00:07\]', '[23:59:59]' -replace '\[12:00:08\]', '[00:00:01]' })
$newWorld = @('[13:00:00] Starting integrated minecraft server version 1.21.1') + @(
    $complete -replace '\[12:00:', '[13:00:' -replace 'call=1 ', 'call=2 ')

$cases = @(
    @{ Name = 'complete'; Lines = $complete; ExitCode = 0; Verdict = 'VERDICT: PASS' }
    @{ Name = 'missing-compile'; Lines = @($complete | Where-Object { $_ -notmatch 'PLANNING_COMPILE_DONE' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'sampling-runaway'; Lines = @($complete) + '[12:00:04] FINE_SAMPLE_RUNAWAY'; ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'failed-gate'; Lines = @($complete -replace 'success=true', 'success=false'); ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'road-before-gate-same-second'; Lines = $roadBeforeGate; ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'early-runtime-is-not-road-start'; Lines = @('[11:59:00] RoadWeaver runtime phase=idle') + $complete; ExitCode = 0; Verdict = 'VERDICT: PASS' }
    @{ Name = 'missing-formal-road-start'; Lines = @($complete | Where-Object { $_ -notmatch 'ROAD_INITIAL_GEN_START' }) + '[12:00:09] RoadWeaver initial planning timing=10ms'; ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'midnight'; Lines = $midnight; ExitCode = 0; Verdict = 'VERDICT: PASS' }
    @{ Name = 'midnight-since'; Lines = $midnight; Since = '23:59'; ExitCode = 0; Verdict = 'VERDICT: PASS' }
    @{ Name = 'latest-world-only'; Lines = $complete + $newWorld; ExitCode = 0; Verdict = 'VERDICT: PASS' }
    @{ Name = 'new-world-cannot-borrow-old-success'; Lines = $complete + '[13:00:00] Starting integrated minecraft server version 1.21.1'; ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'missing-protection'; Lines = @($complete | Where-Object { $_ -notmatch 'ROAD_GUARD_SEEDED_FROM_PLANS' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'incomplete-protection'; Lines = @($complete -replace 'missed=0', 'missed=1'); ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'wall-before-river'; Lines = @('[11:59:59] ROOT_SEARCH phase=1') + $complete; ExitCode = 1; Verdict = 'VERDICT: FAIL' }
    @{ Name = 'unfinished-sampling'; Lines = @($complete | Where-Object { $_ -notmatch 'FINE_SAMPLE_DONE' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'missing-structure-policy'; Lines = @($complete | Where-Object { $_ -notmatch 'WALL_ORDINARY_STRUCTURES_REPLACED' }); ExitCode = 1; Verdict = 'VERDICT: IN PROGRESS' }
    @{ Name = 'historical-structure-scan'; Lines = @($complete -replace 'WALL_ORDINARY_STRUCTURES_REPLACED', 'structure scan candidates=20 starts=2 emptyCandidates=18 filterWouldSkip=0 elapsedMs=50'); ExitCode = 0; Verdict = 'VERDICT: PASS' }
)

$results = foreach ($case in $cases) {
    $logPath = Join-Path $evidenceDirectory ($case.Name + '.log')
    [IO.File]::WriteAllLines($logPath, [string[]]$case.Lines, [Text.UTF8Encoding]::new($false))
    $arguments = @('-NoProfile', '-NonInteractive', '-File', $verifier, '-Log', $logPath)
    if ($case.Since) { $arguments += @('-Since', $case.Since) }
    $output = & $shellPath @arguments 2>&1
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
