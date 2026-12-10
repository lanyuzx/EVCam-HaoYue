# avd_coexist_scenarios.ps1 - P1 共存（双链路 + 帧源仲裁）台架场景
#
# 前置（脚本会做）：
#   - APK 资产 assets/evs_hook/evs_camera_daemon 必须是 mock_evsource.x86_64
#     （bench-only：git checkout -- app/src/main/assets/evs_hook/evs_camera_daemon 还原）
#   - /data/local/tmp/mock_hook 已 push（同一 mock 二进制，用 --socket evcam_evs_hook）
#   - setprop debug.evcam.hook_share 1（standard 包台架开关）
#
# 场景：
#   P0 基线 M1：hook 在但不出帧（--delay-first-ms）→ daemon 供帧
#   P1 360 进入 + 引擎开始出帧 → 切 hook，录制不断段
#   P2 360 退出（静默 4s）→ hook 仍新鲜，继续用 hook，不起 daemon
#   P3 引擎停帧（M1 常态）→ 回落 daemon（App 自愈拉起）
#   P4 再次 360（hook 已新鲜）→ 让出 daemon、保持 hook，不断段
#   P5 360 期间 hook 死掉 → 无帧但不封段；hook 复活 → 立刻切回
#   P6 360 退出 → 回 hook
#   P7 服务重启 adopt：hook 已存在 → 首帧直达，不再接管引擎
#   P8 关闭共存（legacy 回归）：一次 realistic AVM 循环仍能 pause/resume
#
# Usage:
#   .\tools\avd_coexist_scenarios.ps1
#   .\tools\avd_coexist_scenarios.ps1 -SkipInstall -Serial emulator-5554

param(
    [string]$Serial = "emulator-5554",
    [switch]$SkipInstall
)

$ErrorActionPreference = "Stop"
$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
    $adb = "C:\Users\admin\AppData\Local\Android\Sdk\platform-tools\adb.exe"
}
$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root "app\build\outputs\apk\standard\debug\app-standard-debug.apk"
$pkg = "com.kooo.evcam"

$script:pass = 0
$script:fail = 0

function Sh([string]$Cmd) {
    & $adb -s $Serial shell $Cmd 2>$null
}

function LogDump([string[]]$Tags) {
    $argv = @("-s", $Serial, "logcat", "-d") + ($Tags | ForEach-Object { "${_}:V" })
    & $adb @argv 2>$null
}

function LogClear { & $adb -s $Serial logcat -c 2>$null }

function Restart-HookMock([int]$DelayMs = 0) {
    $d = if ($DelayMs -gt 0) { "--delay-first-ms $DelayMs" } else { "" }
    Sh "kill -9 `$(pidof mock_hook) 2>/dev/null; sleep 1" | Out-Null
    Sh "setsid /data/local/tmp/mock_hook --socket evcam_evs_hook --fps 10 $d >/data/local/tmp/mock_hook.log 2>&1 </dev/null &" | Out-Null
    Start-Sleep -Milliseconds 800
}

function Start-DaemonMock {
    # 以 evs_camera_daemon 进程名运行 mock：这样 App 的 killall/pidof/DAEMON_OK
    # 语义与真车一致（否则 stopDaemon 杀不掉台架 daemon）。
    Sh "cp /data/local/tmp/mock_evsource /data/local/tmp/evs_camera_daemon; chmod 755 /data/local/tmp/evs_camera_daemon; killall evs_camera_daemon 2>/dev/null; setsid /data/local/tmp/evs_camera_daemon --fps 10 >/data/local/tmp/mock_daemon.log 2>&1 </dev/null &" | Out-Null
    Start-Sleep -Milliseconds 800
}

function Start-App {
    Sh "am force-stop $pkg; sleep 1" | Out-Null
    Sh "am start -n $pkg/.MainActivity" | Out-Null
}

function Wait-Log([string]$Tag, [string]$Pattern, [int]$TimeoutSec = 15) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $hit = LogDump @($Tag) | Select-String -Pattern ([regex]::Escape($Pattern))
        if ($hit) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}

function Count-In([string[]]$Tags, [string]$Pattern) {
    $lines = LogDump $Tags | Select-String -Pattern ([regex]::Escape($Pattern))
    if ($null -eq $lines) { return 0 } else { return @($lines).Count }
}

function Check([string]$Name, [bool]$Ok, [string]$Detail = "") {
    if ($Ok) {
        $script:pass++
        Write-Host ("  PASS  {0} {1}" -f $Name, $Detail) -ForegroundColor Green
    } else {
        $script:fail++
        Write-Host ("  FAIL  {0} {1}" -f $Name, $Detail) -ForegroundColor Red
    }
}

$svc = "EvsRecordingService"
$src = "EvsFrameSource"
$gate = "AvmGate"
$mgr = "EvsRecordingManager"
$all = @($svc, $src, $gate, $mgr, "EvsRawClient", "EvsHookShare")

Write-Host "== coexist bench scenarios on $Serial =="
Sh "getprop ro.build.version.sdk" | Out-Null

if (-not $SkipInstall) {
    Write-Host "installing $apk"
    & $adb -s $Serial install -r -d $apk | Out-Null
}

# ---------------- P0: 基线 M1（hook 在但不出帧） ----------------
Write-Host "`n[P0] baseline M1: hook idle (no frames), daemon serves"
Sh "am force-stop $pkg; kill -9 `$(pidof mock_hook) `$(pidof mock_evsource) `$(pidof evs_camera_daemon) 2>/dev/null; sleep 1" | Out-Null
Start-DaemonMock
Restart-HookMock -DelayMs 600000
Sh "setprop VIDEO_REQUEST_AVM 0; setprop debug.evcam.hook_share 1" | Out-Null
Start-Sleep -Milliseconds 1200
LogClear
Start-App
$ok = Wait-Log $src "source none -> daemon (daemon-fresh)" 40
Check "P0-1 daemon 供帧" $ok
Check "P0-2 开段" ((Count-In @($mgr) "EVS recorders started") -ge 1)
Check "P0-3 无 AVM 暂停" ((Count-In @($svc) "AVM foreground, pause EVS recording") -eq 0)
$startupSeg = Count-In @($mgr) "EVS recorders started"

# ---------------- P1: 360 进入 + 引擎出帧 ----------------
Write-Host "`n[P1] AVM enter + engine starts delivering"
LogClear
Sh "setprop VIDEO_REQUEST_AVM 1" | Out-Null
Start-Sleep -Milliseconds 1800
Restart-HookMock
$ok = Wait-Log $src "source none -> hook (hook-fresh)" 20
Check "P1-1 切到 hook" $ok
Check "P1-2 录制保持" ((Count-In @($svc) "recording kept") -ge 1)
Check "P1-3 未封段" ((Count-In @($mgr) "EVS recording stopped") -eq 0)
Check "P1-4 无重启开段" ((Count-In @($mgr) "EVS recorders started") -eq 0)
Check "P1-5 让出 daemon" ((Count-In @($svc) "stopDaemon(avm-") -ge 1)
Check "P1-6 未动原厂引擎" ((Count-In @("EvsHookShare") "stock restore") -eq 0)

# ---------------- P2: 360 退出（静默 4s） ----------------
Write-Host "`n[P2] AVM exit -> SETTLING -> IDLE, stay on hook"
LogClear
Sh "setprop VIDEO_REQUEST_AVM 0" | Out-Null
Start-Sleep -Seconds 10
Check "P2-1 进入 SETTLING" ((Count-In @($gate) "-> SETTLING") -ge 1)
Check "P2-2 回到 IDLE" ((Count-In @($gate) "-> IDLE") -ge 1)
Check "P2-3 仍在 hook" ((Count-In @($svc) "hook still fresh, stay on hook") -ge 1)
Check "P2-4 未封段" ((Count-In @($mgr) "EVS recording stopped") -eq 0)

# ---------------- P3: 引擎停帧 → 回落 daemon ----------------
Write-Host "`n[P3] engine stops frames (M1 idle) -> daemon self-heal"
LogClear
Sh "kill -9 `$(pidof mock_hook) 2>/dev/null" | Out-Null
$ok = Wait-Log $src "source hook -> " 15
Check "P3-1 失去 hook 帧" $ok
$ok = Wait-Log $src "source none -> daemon (daemon-fresh)" 25
Check "P3-2 自动拉起 daemon 并供帧" $ok
Check "P3-3 未封段" ((Count-In @($mgr) "EVS recording stopped") -eq 0)

# ---------------- P4: 再次 360（hook 新鲜） ----------------
Write-Host "`n[P4] AVM enters again, hook fresh immediately"
LogClear
Restart-HookMock -DelayMs 600000   # 先占位不出帧，模拟引擎还没被唤醒
Sh "setprop VIDEO_REQUEST_AVM 1" | Out-Null
Start-Sleep -Milliseconds 1500
Restart-HookMock                   # 360 让引擎开始出帧
$ok = Wait-Log $src "source none -> hook (hook-fresh)" 20
Check "P4-1 切回 hook" $ok
Check "P4-2 录制保持" ((Count-In @($svc) "recording kept") -ge 1)
Check "P4-3 未封段" ((Count-In @($mgr) "EVS recording stopped") -eq 0)

# ---------------- P5: 360 期间 hook 死掉 ----------------
Write-Host "`n[P5] hook dies during AVM: no source, no segment close"
LogClear
Sh "kill -9 `$(pidof mock_hook) 2>/dev/null" | Out-Null
$ok = Wait-Log $src "source hook -> none (avm-active)" 15
Check "P5-1 进入无帧" $ok
Start-Sleep -Seconds 6
Check "P5-2 无帧也未封段" ((Count-In @($mgr) "EVS recording stopped") -eq 0)
Check "P5-3 未重启 daemon" ((Count-In @($svc) "watchdog restart") -eq 0)
Restart-HookMock
$ok = Wait-Log $src "source none -> hook (hook-fresh)" 15
Check "P5-4 hook 复活后切回" $ok

# ---------------- P6: 360 退出 ----------------
Write-Host "`n[P6] AVM exit again"
LogClear
Sh "setprop VIDEO_REQUEST_AVM 0" | Out-Null
Start-Sleep -Seconds 10
Check "P6-1 回到 IDLE" ((Count-In @($gate) "-> IDLE") -ge 1)
Check "P6-2 仍在 hook" ((Count-In @($svc) "hook still fresh, stay on hook") -ge 1)
Check "P6-3 未封段" ((Count-In @($mgr) "EVS recording stopped") -eq 0)

# ---------------- P7: 服务重启 adopt ----------------
Write-Host "`n[P7] service restart adopts running hook"
LogClear
Sh "am force-stop $pkg; sleep 2" | Out-Null
Sh "am start -n $pkg/.MainActivity" | Out-Null
$ok = Wait-Log $src "source none -> hook (hook-fresh)" 40
Check "P7-1 adopt 后直接用 hook" $ok
Check "P7-2 首帧直达" ((Count-In @($svc) "firstFrame=true") -ge 1)
Check "P7-3 新一轮开段" ((Count-In @($mgr) "EVS recorders started") -eq 1)

# ---------------- P8: 关闭共存（legacy 回归） ----------------
Write-Host "`n[P8] coexist off: legacy pause/resume still works"
Sh "setprop debug.evcam.hook_share 0; setprop VIDEO_REQUEST_AVM 0; am force-stop $pkg; sleep 2" | Out-Null
Start-DaemonMock
Start-Sleep -Milliseconds 800
LogClear
Start-App
$ok = Wait-Log $mgr "EVS recorders started" 40
Check "P8-1 legacy 正常开录" $ok
Check "P8-2 legacy 未走仲裁" ((Count-In @($svc) "coexist=on") -eq 0)
Sh "setprop VIDEO_REQUEST_AVM 1" | Out-Null
Start-Sleep -Seconds 6
Sh "setprop VIDEO_REQUEST_AVM 0" | Out-Null
Start-Sleep -Seconds 15
Check "P8-3 legacy pause" ((Count-In @($svc) "AVM foreground, pause EVS recording") -ge 1)
Check "P8-4 legacy resume" ((Count-In @($svc) "AVM left, wait stable then resume") -ge 1)
Check "P8-5 legacy 未碰 hook 引擎" ((Count-In @($svc) "hook engine stopped for AVM") -eq 0)

# ---------------- 清理 ----------------
Write-Host "`n[clean]"
Sh "setprop VIDEO_REQUEST_AVM 0; setprop debug.evcam.hook_share 0; am force-stop $pkg; kill -9 `$(pidof mock_hook) `$(pidof mock_evsource) `$(pidof evs_camera_daemon) 2>/dev/null" | Out-Null

Write-Host ("`n== summary: {0} PASS / {1} FAIL ==" -f $script:pass, $script:fail)
if ($script:fail -gt 0) { exit 1 } else { exit 0 }