# avd_t01_avm_cycle.ps1 - T01 baseline case from docs/台架手册_模拟器验证_20261209.md
# Drives N simulated AVM (360) enter/exit cycles on the emulator via the
# VIDEO_REQUEST_AVM system property edge, then prints PASS/FAIL assertions.
#
# Prereqs: emulator booted (adb root), mock_evsource running, app installed
# and recording started once.
#
# Usage:
#   .\tools\avd_t01_avm_cycle.ps1                 # 20 cycles
#   .\tools\avd_t01_avm_cycle.ps1 -Cycles 3      # quick smoke

param(
    [int]$Cycles = 20,
    [string]$Serial = "emulator-5554",
    # Cycle pacing: hold = AVM on (360 visible), gap = AVM off before next cycle.
    # Burst mode (gap < ~8s): app stays paused through the whole burst by design
    # (settle 4s + recheck 1.5s), expect 1 pause total. Realistic mode (gap >= 15s):
    # every cycle pauses, resumes and opens a new segment.
    [int]$HoldSec = 6,
    [int]$GapSec = 4
)

$ErrorActionPreference = "Stop"
$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
    $adb = "C:\Users\admin\AppData\Local\Android\Sdk\platform-tools\adb.exe"
}

function Adb-Sh {
    param([string]$Cmd)
    & $adb -s $Serial shell $Cmd 2>$null
}

function Count-Log {
    param([string]$Tag, [string]$Pattern)
    $lines = & $adb -s $Serial logcat -d -s "$Tag`:V" |
        Select-String -Pattern ([regex]::Escape($Pattern))
    if ($null -eq $lines) { return 0 } else { return @($lines).Count }
}

function Count-Mp4 {
    $n = Adb-Sh 'ls /storage/emulated/0/DCIM/EVCam_Video 2>/dev/null | grep -c ".mp4"'
    if ($null -eq $n -or $n -match '\D') { return 0 } else { return [int]$n }
}

Write-Host "== T01 baseline: $Cycles AVM cycles on $Serial (hold=${HoldSec}s gap=${GapSec}s) =="
Write-Host "(AVM enter = setprop 1, hold $HoldSec s, exit = setprop 0, gap $GapSec s)"

$burst = ($GapSec -lt 8)
$expectedPause = if ($burst) { 1 } else { $Cycles }

$before = Count-Mp4
Write-Host "mp4 groups before: $before"

& $adb -s $Serial logcat -c

for ($i = 1; $i -le $Cycles; $i++) {
    Adb-Sh 'setprop VIDEO_REQUEST_AVM 0' | Out-Null
    Start-Sleep -Milliseconds 1200          # let the app observe 0 (poll = 100 ms)
    Adb-Sh 'setprop VIDEO_REQUEST_AVM 1' | Out-Null   # edge -> pauseForAvm
    Start-Sleep -Seconds $HoldSec            # hold 360
    Adb-Sh 'setprop VIDEO_REQUEST_AVM 0' | Out-Null   # exit -> settle 4 s + resume
    Start-Sleep -Seconds $GapSec
    Write-Host ("  cycle {0}/{1} done" -f $i, $Cycles)
}

Start-Sleep -Seconds 10   # last resume attempt (settle + recheck + restart)

# ---------------- assertions ----------------
$pause   = Count-Log "EvsRecordingService" "AVM foreground, pause EVS recording"
$left    = Count-Log "EvsRecordingService" "AVM left, wait stable then resume EVS"
$hookStp = Count-Log "EvsRecordingService" "hook engine stopped for AVM"
$watch   = Count-Log "EvsRecordingService" "watchdog restart"
$after   = Count-Mp4

Write-Host ""
Write-Host "== assertions (baseline expectations for standard build, mode: $(if ($burst) { 'burst' } else { 'realistic' })) =="
Write-Host ("pause events      : {0}  (expect {1})  {2}" -f $pause, $expectedPause, $(if ($pause -ge $expectedPause -and $pause -le $Cycles) { "PASS" } else { "FAIL" }))
Write-Host ("resume events     : {0}  (expect >= {1})  {2}" -f $left, $(if ($burst) { 1 } else { $Cycles - 2 }), $(if ($left -ge $(if ($burst) { 1 } else { $Cycles - 2 })) { "PASS" } else { "FAIL" }))
Write-Host ("hook engine stops : {0}  (expect 0, standard build has no hook)  {1}" -f $hookStp, $(if ($hookStp -eq 0) { "PASS" } else { "FAIL" }))
Write-Host ("watchdog restarts : {0}  (expect 0)  {1}" -f $watch, $(if ($watch -eq 0) { "PASS" } else { "FAIL" }))
$expectedDelta = if ($burst) { 1 } else { $Cycles - 2 }
Write-Host ("mp4 groups        : before={0} after={1} delta={2} (expect >= {3})  {4}" -f $before, $after, ($after - $before), $expectedDelta, $(if (($after - $before) -ge $expectedDelta) { "PASS" } else { "FAIL" }))

Write-Host ""
Write-Host "raw evidence:"
& $adb -s $Serial logcat -d -s "EvsRecordingService:V" | Select-String 'AVM|watchdog' | ForEach-Object { "  $_" }
