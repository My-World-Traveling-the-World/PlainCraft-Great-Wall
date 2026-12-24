# 从客户端日志提取河流、长城和道路的启动检查点，逐项输出判定。
# 调用示例
#   pwsh -File tools/verify-startup.ps1
#   pwsh -File tools/verify-startup.ps1 -Log "D:\path\to\latest.log" -Since 13:00
# 全部必需检查点通过时返回零，其余情况返回一。

[CmdletBinding()]
param(
    [string]$Log = "D:\minecraft\Plain Craft Launcher 2\.minecraft\versions\【云游四海】WAYFARING\logs\latest.log",
    [string]$Since = "",
    [switch]$Full
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Log)) {
    Write-Host "LOG MISSING: $Log" -ForegroundColor Red
    exit 1
}

# 与游戏共享读取当前打开的日志文件。
$stream = [IO.File]::Open($Log, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
try {
    $reader = New-Object IO.StreamReader($stream, [Text.Encoding]::UTF8)
    $text = $reader.ReadToEnd()
    $reader.Dispose()
} finally {
    $stream.Dispose()
}

$lines = $text -split "`r?`n"
# 同一客户端可连续创建多个世界，只核对最近一次服务端启动之后的证据。
$sessionStart = 0
for ($i = 0; $i -lt $lines.Count; $i++) {
    if ($lines[$i] -match 'Starting (integrated minecraft server|minecraft server version)') { $sessionStart = $i }
}
$lines = @($lines | Select-Object -Skip $sessionStart)
if ($Since) {
    # 找到起点后保留完整后缀，跨午夜的 00 点日志仍属于同一次启动。
    $sinceIndex = -1
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match '^\[(\d\d:\d\d:\d\d)\]' -and $Matches[1] -ge $Since) { $sinceIndex = $i; break }
    }
    $lines = if ($sinceIndex -lt 0) { @() } else { @($lines | Select-Object -Skip $sinceIndex) }
}

function First-Index([string]$pattern) {
    for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i] -match $pattern) { return $i } }
    return -1
}
function Last-Index([string]$pattern) {
    for ($i = $lines.Count - 1; $i -ge 0; $i--) { if ($lines[$i] -match $pattern) { return $i } }
    return -1
}
function First-Line([string]$pattern) {
    foreach ($line in $lines) { if ($line -match $pattern) { return $line.Trim() } }
    return $null
}
function Last-Line([string]$pattern) {
    $hit = $null
    foreach ($line in $lines) { if ($line -match $pattern) { $hit = $line.Trim() } }
    return $hit
}
function Count-Line([string]$pattern) {
    $n = 0
    foreach ($line in $lines) { if ($line -match $pattern) { $n++ } }
    return $n
}
function Field([string]$line, [string]$name) {
    if (-not $line) { return $null }
    $m = [regex]::Match($line, [regex]::Escape($name) + '=([^\s]+)')
    if ($m.Success) { return $m.Groups[1].Value }
    return $null
}
function Stamp([string]$line) {
    if (-not $line) { return '--:--:--' }
    $m = [regex]::Match($line, '^\[(\d\d:\d\d:\d\d)\]')
    if ($m.Success) { return $m.Groups[1].Value }
    return '--:--:--'
}

$rows = New-Object System.Collections.Generic.List[object]
function Add-Row([string]$check, [string]$verdict, [string]$when, [string]$detail) {
    $rows.Add([pscustomobject]@{ Check = $check; Verdict = $verdict; At = $when; Detail = $detail })
}

# 河流预热完成后，长城才能开始。
$streams = Last-Line 'Streams startup prewarm complete'
$streamsIndex = Last-Index 'Streams startup prewarm complete'
$wallIndex = First-Index 'ROOT_SEARCH(?:_DONE)? |ROOT_CACHE_HIT|FINE_SAMPLE_CALL'
if ($streams -and $wallIndex -ge 0 -and $streamsIndex -ge $wallIndex) {
    Add-Row 'streams-prewarm' 'FAIL' (Stamp $streams) 'wall work precedes river completion'
}
elseif ($streams) { Add-Row 'streams-prewarm' 'ok' (Stamp $streams) ('elapsedMs=' + (Field $streams 'elapsedMs')) }
else { Add-Row 'streams-prewarm' 'WAIT' '--:--:--' 'not finished (or Streams absent)' }

# 根选址完成或复用缓存均须留下明确标记。
$rootDone = Last-Line 'ROOT_SEARCH_DONE'
if ($rootDone) {
    $cols = Field $rootDone 'columns'
    Add-Row 'root-search' 'ok' (Stamp $rootDone) ("columns=$cols elapsedMs=" + (Field $rootDone 'elapsedMs') +
        " over40msBatches=" + (Field $rootDone 'over40msBatches'))
} elseif (Last-Line 'ROOT_CACHE_HIT') {
    Add-Row 'root-search' 'ok' (Stamp (Last-Line 'ROOT_CACHE_HIT')) 'cached axis reused'
} else {
    Add-Row 'root-search' 'WAIT' '--:--:--' 'no ROOT_SEARCH_DONE yet'
}

# 现行规则允许覆盖普通建筑；历史日志继续显示原扫描账本。
$replacement = Last-Line 'WALL_ORDINARY_STRUCTURES_REPLACED'
$scan = Last-Line 'structure scan'
if ($replacement) {
    Add-Row 'structure-policy' 'ok' (Stamp $replacement) 'ordinary buildings replaced using frozen terrain'
} elseif ($scan) {
    Add-Row 'structure-scan' 'ok' (Stamp $scan) ("candidates=" + (Field $scan 'candidates') +
        " starts=" + (Field $scan 'starts') + " empty=" + (Field $scan 'emptyCandidates') +
        " filterWouldSkip=" + (Field $scan 'filterWouldSkip') + " elapsedMs=" + (Field $scan 'elapsedMs'))
} else {
    Add-Row 'structure-policy' 'WAIT' '--:--:--' 'no structure policy evidence'
}

# 精采样须实际执行并完成，重复调用单独报告。
$call = Last-Line 'FINE_SAMPLE_CALL'
if ($call) {
    $callCount = Field $call 'call'
    $verdict = if ((Count-Line 'FINE_SAMPLE_CALL') -eq 1) { 'ok' } else { 'FAIL' }
    Add-Row 'fine-sample-call' $verdict (Stamp $call) ("call=$callCount segments=" + (Field $call 'segments') +
        " slices=" + (Field $call 'slicesPerSegment'))
} else {
    Add-Row 'fine-sample-call' 'WAIT' '--:--:--' 'stage never started'
}

$runaway = Count-Line 'FINE_SAMPLE_RUNAWAY'
if ($runaway -gt 0) { Add-Row 'fine-sample-runaway' 'FAIL' (Stamp (Last-Line 'FINE_SAMPLE_RUNAWAY')) "$runaway occurrence(s)" }
else { Add-Row 'fine-sample-runaway' 'ok' '' 'none' }

$sampleDone = Last-Line 'FINE_SAMPLE_DONE'
if ($sampleDone) {
    $repeated = Field $sampleDone 'repeatedPct'
    $verdict = if ($repeated -eq '0') { 'ok' } else { 'FAIL' }
    Add-Row 'fine-sample-done' $verdict (Stamp $sampleDone) ("columns=" + (Field $sampleDone 'columns') +
        " repeatedPct=$repeated sections=" + (Field $sampleDone 'sections') +
        " blocksPerColumn=" + (Field $sampleDone 'blocksPerColumn'))
} else {
    Add-Row 'fine-sample-done' 'WAIT' '--:--:--' 'sample not finished'
}

# 记录预热段数和实际耗时。
$prewarmDone = Last-Line 'PREWARM_COMPLETE'
if ($prewarmDone) {
    Add-Row 'prewarm' 'ok' (Stamp $prewarmDone) ("segments=" + (Field $prewarmDone 'segments') +
        " totalMs=" + (Field $prewarmDone 'totalMs'))
} else {
    Add-Row 'prewarm' 'WAIT' '--:--:--' 'PREWARM_COMPLETE absent (a failure would say PREWARM_ABORTED)'
}

# 编译须产生计划并成功发布。
$compileDone = Last-Line 'PLANNING_COMPILE_DONE'
$ownerFailed = Count-Line 'PLANNING_COMPILE_OWNER_FAILED'
if ($compileDone) {
    $failed = Field $compileDone 'failed'
    $plans = Field $compileDone 'plans'
    $verdict = if ($failed -eq '0' -and [int]$plans -gt 0) { 'ok' } else { 'FAIL' }
    Add-Row 'compile' $verdict (Stamp $compileDone) ("owners=" + (Field $compileDone 'owners') +
        " plans=$plans failed=$failed elapsedMs=" + (Field $compileDone 'elapsedMs'))
} elseif (Last-Line 'PLANNING_COMPILE_WAIT_FOR_SAMPLE') {
    Add-Row 'compile' 'WAIT' (Stamp (Last-Line 'PLANNING_COMPILE_WAIT_FOR_SAMPLE')) 'deferred until the sample publishes'
} else {
    Add-Row 'compile' 'MISSING' '--:--:--' 'compile never ran'
}
if ($ownerFailed -gt 0) {
    Add-Row 'compile-owner-failed' 'FAIL' (Stamp (First-Line 'PLANNING_COMPILE_OWNER_FAILED')) "$ownerFailed occurrence(s)"
}

# 长城成功发布后开启道路门，且应早于道路启动。
$gate = Last-Line 'ROAD_GATE_OPENED'
$gateIndex = Last-Index 'ROAD_GATE_OPENED'
$road = First-Line '\bROAD_INITIAL_GEN_START\b'
$roadIndex = First-Index '\bROAD_INITIAL_GEN_START\b'
$guard = Last-Line 'ROAD_GUARD_SEEDED_FROM_PLANS'
$guardIndex = Last-Index 'ROAD_GUARD_SEEDED_FROM_PLANS'
if (-not $guard) {
    Add-Row 'road-protection' 'WAIT' '--:--:--' 'no complete protection receipt'
} elseif ((Field $guard 'missed') -ne '0' -or (Field $guard 'readFailed') -ne '0' -or
        (Field $guard 'inventoryFailed') -ne 'false') {
    Add-Row 'road-protection' 'FAIL' (Stamp $guard) 'protection receipt contains missing or failed input'
} else {
    Add-Row 'road-protection' 'ok' (Stamp $guard) 'complete protection receipt'
}
if ($gate) {
    $success = Field $gate 'success'
    if ($success -eq $null) {
        Add-Row 'road-gate' 'info' (Stamp $gate) 'released (old build: no success field)'
    } elseif ($success -eq 'true') {
        if ($roadIndex -ge 0 -and $roadIndex -le $gateIndex) {
            Add-Row 'road-gate' 'FAIL' (Stamp $gate) 'formal road start precedes the wall gate'
        } elseif ($guardIndex -ge $gateIndex -or (Last-Index 'PLANNING_COMPILE_DONE') -ge $gateIndex) {
            Add-Row 'road-gate' 'FAIL' (Stamp $gate) 'compile/protection receipt follows the wall gate'
        } else {
            Add-Row 'road-gate' 'ok' (Stamp $gate) 'success=true, ordered by lines in this server session'
        }
    } else {
        Add-Row 'road-gate' 'FAIL' (Stamp $gate) 'released with success=false (the wall gave up)'
    }
} else {
    Add-Row 'road-gate' 'WAIT' '--:--:--' 'not released yet'
}

$kept = Count-Line 'PUMP_TASK_FAILED_GATE_KEPT'
$released = Count-Line 'PUMP_TASK_FAILED the wall releases'
if ($kept -gt 0) { Add-Row 'pump-failures' 'info' '' "$kept task failure(s), gates kept" }
if ($released -gt 0) { Add-Row 'pump-failures' 'FAIL' (Stamp (Last-Line 'PUMP_TASK_FAILED the wall releases')) "$released fatal release(s)" }

# 记录道路是否启动及其编译结果。
if ($road) { Add-Row 'road-start' 'ok' (Stamp $road) ($road.Substring(0, [Math]::Min(110, $road.Length))) }
else { Add-Row 'road-start' 'WAIT' '--:--:--' 'roads have not started' }

# 汇总各检查点。
Write-Host ''
Write-Host ('{0,-22} {1,-8} {2,-10} {3}' -f 'CHECK', 'VERDICT', 'AT', 'DETAIL') -ForegroundColor Cyan
Write-Host ('-' * 110) -ForegroundColor DarkGray
foreach ($row in $rows) {
    $colour = switch ($row.Verdict) {
        'ok' { 'Green' }
        'info' { 'Gray' }
        'WAIT' { 'Yellow' }
        default { 'Red' }
    }
    Write-Host ('{0,-22} {1,-8} {2,-10} {3}' -f $row.Check, $row.Verdict, $row.At, $row.Detail) -ForegroundColor $colour
}
Write-Host ('-' * 110) -ForegroundColor DarkGray

$failures = @($rows | Where-Object { $_.Verdict -eq 'FAIL' })
$waiting = @($rows | Where-Object { $_.Verdict -eq 'WAIT' -or $_.Verdict -eq 'MISSING' })
if ($failures.Count -gt 0) {
    Write-Host "VERDICT: FAIL - $($failures.Count) checkpoint(s) failed: $($failures[0].Check)" -ForegroundColor Red
    exit 1
}
if ($waiting.Count -gt 0) {
    Write-Host "VERDICT: IN PROGRESS - still waiting on: $(($waiting | ForEach-Object { $_.Check }) -join ', ')" -ForegroundColor Yellow
    exit 1
}
Write-Host 'VERDICT: PASS - every checkpoint met' -ForegroundColor Green
exit 0
