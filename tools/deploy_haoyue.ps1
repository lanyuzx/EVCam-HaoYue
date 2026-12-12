#Requires -Version 5.1
<#
  deploy_haoyue.ps1 —— Windows 版一键部署（对应 tools/deploy_haoyue.sh）
  场景：对方电脑连着车机热点，你用向日葵远程对方电脑，双击 deploy_haoyue.bat。

  流程与 bash 版一致：
    1. 连上 Wi-Fi ADB（车机热点网关即车机 IP）
    2. install -r -d
    3. 启动一次，让 App 生成自己的 adb 公钥
    4. adb root（失败则退回 su -c）→ 把公钥写进 /data/misc/adb/adb_keys
    5. setprop persist.adb.tcp.port 5555
    6. 可选重启 → 再启动 → 验证 daemon / socket / 录像目录

  用法：
    deploy_haoyue.bat                         装最新包 + 授权 + 设 5555（不重启）
    deploy_haoyue.bat -Reboot                 同上，装完重启并验证
    deploy_haoyue.bat -DetectOnly             只看设备状态
    powershell -File tools\deploy_haoyue.ps1 -Apk "D:\x\EVCam-standard-release.apk" -Ip 192.168.43.1
#>
param(
    [string]$Apk = "",
    [string]$Ip = "",
    [string]$Serial = "",
    [string]$Pkg = "com.kooo.evcam",
    [string]$Activity = "com.kooo.evcam/.MainActivity",
    [switch]$Reboot,
    [switch]$DetectOnly,
    [switch]$SkipKey,
    [int]$LaunchWait = 10
)

$ErrorActionPreference = "Continue"
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch {}
try { chcp 65001 > $null } catch {}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot  = Split-Path $ScriptDir -Parent
$LogPath   = Join-Path ([Environment]::GetFolderPath("Desktop")) ("deploy_haoyue_" + (Get-Date -Format "yyyyMMdd_HHmmss") + ".txt")
$script:Logs = New-Object System.Collections.ArrayList

function Say([string]$m, [string]$c = "Gray") {
    Write-Host $m -ForegroundColor $c
    [void]$script:Logs.Add($m)
}
function Head([string]$m) {
    Say ""
    Say ("=" * 52) "DarkCyan"
    Say $m "Cyan"
    Say ("=" * 52) "DarkCyan"
}
function Save-Log { try { $script:Logs -join "`r`n" | Out-File -FilePath $LogPath -Encoding UTF8 } catch {} }

function Find-Adb {
    $cands = @(
        (Join-Path $ScriptDir "platform-tools\adb.exe"),
        (Join-Path $RepoRoot "tools\platform-tools\adb.exe"),
        (Join-Path $ScriptDir "adb.exe")
    )
    $g = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($g) { $cands += $g.Source }
    $cands += (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    $cands += "C:\platform-tools\adb.exe"
    foreach ($c in $cands) { if ($c -and (Test-Path -LiteralPath $c)) { return $c } }
    return $null
}

function Get-GatewayIp {
    try {
        $r = Get-NetRoute -DestinationPrefix "0.0.0.0/0" -ErrorAction Stop |
             Where-Object { $_.NextHop -ne "0.0.0.0" } | Sort-Object RouteMetric | Select-Object -First 1
        if ($r -and $r.NextHop) { return $r.NextHop }
    } catch {}
    try {
        foreach ($ln in (route print 0.0.0.0 2>$null)) {
            if ($ln -match "^\s*0\.0\.0\.0\s+0\.0\.0\.0\s+(\d+\.\d+\.\d+\.\d+)") { return $Matches[1] }
        }
    } catch {}
    return $null
}

function Find-Apk {
    if ($Apk -and (Test-Path -LiteralPath $Apk)) { return (Resolve-Path -LiteralPath $Apk).Path }
    $rel = Join-Path $RepoRoot "release"
    if (Test-Path -LiteralPath $rel) {
        $h = Get-ChildItem -LiteralPath $rel -Recurse -Filter "EVCam-*.apk" -File -ErrorAction SilentlyContinue |
             Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($h) { return $h.FullName }
    }
    $gout = Join-Path $RepoRoot "app\build\outputs\apk\standard\release"
    if (Test-Path -LiteralPath $gout) {
        $h = Get-ChildItem -LiteralPath $gout -Filter "*.apk" -File -ErrorAction SilentlyContinue |
             Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($h) { return $h.FullName }
    }
    try {
        Add-Type -AssemblyName System.Windows.Forms | Out-Null
        $d = New-Object System.Windows.Forms.OpenFileDialog
        $d.Title = "选择要部署的 EVCam APK"
        $d.Filter = "APK 文件 (*.apk)|*.apk"
        if ($d.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { return $d.FileName }
    } catch {}
    return $null
}

# 车机端授权脚本（避免在 Windows 侧拼引号）
$AuthScript = @'
KEY=$(cat /data/data/com.kooo.evcam/files/adb/adbkey.pub 2>/dev/null | tr -d '\r')
if [ -z "$KEY" ]; then
  echo "AUTH|nokey"
  exit 0
fi
echo "AUTH|keylen|${#KEY}"
grep -qF "$KEY" /data/misc/adb/adb_keys 2>/dev/null || echo "$KEY" >> /data/misc/adb/adb_keys
setprop persist.adb.tcp.port 5555
echo "AUTH|port|$(getprop persist.adb.tcp.port)"
echo "AUTH|done"
'@

$VerifyScript = @'
echo "VERIFY|pid|$(pidof evs_camera_daemon com.kooo.evcam 2>/dev/null)"
echo "VERIFY|sock|$(ss -xlnp 2>/dev/null | grep -c evcam)"
echo "VERIFY|dcim|$(ls /sdcard/DCIM/EVCam_Video 2>/dev/null | wc -l)"
'@

# ================= main =================
Say "deploy_haoyue.ps1   $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
Say "repo: $RepoRoot"
Say "pkg : $Pkg"

$adb = Find-Adb
if (-not $adb) {
    Say "找不到 adb。把 platform-tools 放到 tools\ 下，或装 Android SDK。`n  下载: https://dl.google.com/android/repository/platform-tools-latest-windows.zip" "Red"
    Save-Log; Read-Host "按回车退出" | Out-Null; exit 1
}
Say "adb : $adb"
& $adb start-server 2>&1 | Out-Null

# ---- 找设备 ----
Head "1. 连接设备"
if (-not $Serial) {
    $existing = @(& $adb devices 2>&1 | Where-Object { $_ -match "\sdevice$" })
    if ($existing.Count -ge 1) {
        $Serial = ($existing[0] -split "\s+")[0]
        Say "  已有连接: $Serial"
    }
}
if (-not $Serial) {
    if (-not $Ip) { $Ip = Get-GatewayIp }
    if (-not $Ip) {
        Say "  取不到车机 IP。用 -Ip 指定（车机 WiFi 设置里看网关）。" "Red"
        Save-Log; Read-Host "按回车退出" | Out-Null; exit 1
    }
    Say "  车机 IP: $Ip （连车机热点时网关即车机）"
    foreach ($p in @(5555, 5578, 5557)) {
        $r = & $adb connect "$Ip`:$p" 2>&1
        Say ("  connect $Ip`:$p → " + (($r | Out-String).Trim()))
        Start-Sleep -Milliseconds 600
    }
    for ($i = 0; $i -lt 10 -and -not $Serial; $i++) {
        foreach ($ln in (& $adb devices 2>&1)) {
            if ($ln -match "^($([regex]::Escape($Ip))):(\d+)\s+(\S+)") {
                if ($Matches[3] -eq "device") { $Serial = "$($Matches[1]):$($Matches[2])" }
                elseif ($Matches[3] -eq "unauthorized") { Say "  车机在等授权，去车机屏幕点【允许】。" "Yellow" }
            }
        }
        if (-not $Serial) { Start-Sleep -Seconds 3 }
    }
}
if (-not $Serial) {
    Say "  连不上。检查：车机【网络 ADB 调试】是否开、IP/端口是否正确。" "Red"
    Save-Log; Read-Host "按回车退出" | Out-Null; exit 1
}
Say "  使用设备: $Serial" "Green"

$A = @($adb, "-s", $Serial)

Head "2. 设备信息"
Say ("  型号   : " + ((& $A shell "getprop ro.product.model") -join "").Trim())
Say ("  Android: " + ((& $A shell "getprop ro.build.version.release") -join "").Trim() + "  SDK " + ((& $A shell "getprop ro.build.version.sdk") -join "").Trim())
$v = ((& $A shell "dumpsys package $Pkg | grep -m1 versionName") -join "").Trim()
Say ("  已装   : " + $(if ($v) { $v } else { "未安装" }))

if ($DetectOnly) {
    Say ""
    Say "DetectOnly 结束，未做改动。日志: $LogPath" "Cyan"
    Save-Log; Read-Host "按回车退出" | Out-Null; exit 0
}

# ---- 安装 ----
Head "3. 安装 APK"
$apkPath = Find-Apk
if (-not $apkPath) {
    Say "  没找到 APK。用 -Apk 指定，或先把包放到 release\ 下。" "Red"
    Save-Log; Read-Host "按回车退出" | Out-Null; exit 1
}
$fi = Get-Item -LiteralPath $apkPath
Say ("  " + $fi.FullName)
Say ("  " + [math]::Round($fi.Length/1MB,1) + " MB  " + $fi.LastWriteTime)

$inst = (& $adb -s $Serial install -r -d $apkPath 2>&1) | Out-String
Say ("  " + $inst.Trim())
if ($inst -notmatch "Success") {
    Say ""
    Say "  安装失败。处理建议：" "Red"
    Say "    · 签名冲突（UPDATE_INCOMPATIBLE）→ 先卸载：adb -s $Serial uninstall $Pkg" "Red"
    Say "    · 版本降级（VERSION_DOWNGRADE）→ 确认 versionCode" "Red"
    Say "    · SHARED_USER_INCOMPATIBLE → 用了 platform flavor，换 standard" "Red"
    Save-Log; Read-Host "按回车退出" | Out-Null; exit 1
}

# ---- 启动一次，生成 app 自己的 adb key ----
Head "4. 启动一次（生成 adbkey.pub）"
& $A shell "am force-stop $Pkg" 2>&1 | Out-Null
$startOut = (& $A shell "am start -n $Activity" 2>&1) | Out-String
Say ("  " + $startOut.Trim())
Say "  等 $LaunchWait 秒…"
Start-Sleep -Seconds $LaunchWait

if ($SkipKey) {
    Say "  -SkipKey：跳过 adb_keys 授权与 5555 设置。" "Yellow"
} else {
    # ---- 取 root ----
    Head "5. 获取 root（adb root，失败退回 su）"
    $isRoot = $false
    & $adb -s $Serial root 2>&1 | ForEach-Object { Say ("  " + $_) }
    Start-Sleep -Seconds 2
    & $adb -s $Serial wait-for-device 2>&1 | Out-Null
    $id = ((& $A shell "id") -join "").Trim()
    if ($id -match "uid=0") { $isRoot = $true; Say "  adb root 成功" "Green" }
    else {
        Say "  adb root 不可用，尝试 su" "Yellow"
        $suId = ((& $A shell "su -c id") -join "").Trim()
        if ($suId -match "uid=0") { $isRoot = $true; Say "  su 可用" "Green" }
        else { Say "  拿不到 root：$suId" "Red" }
    }
    if (-not $isRoot) {
        Say "  这车没法提权，adb_keys 写不进去。装包已完成，其余手动处理。" "Red"
    } else {
        Head "6. 写 adb_keys + 设 persist.adb.tcp.port"
        $tmp = Join-Path $env:TEMP "evcam_auth.sh"
        [IO.File]::WriteAllText($tmp, $AuthScript, (New-Object Text.UTF8Encoding($false)))
        & $adb -s $Serial push $tmp /data/local/tmp/evcam_auth.sh 2>&1 | Out-Null
        $useSu = -not ($id -match "uid=0")
        $authOut = if ($useSu) { (& $A shell "su -c 'sh /data/local/tmp/evcam_auth.sh'" 2>&1) }
                   else      { (& $A shell "sh /data/local/tmp/evcam_auth.sh" 2>&1) }
        $authText = ($authOut | Out-String)
        foreach ($ln in $authOut) { Say ("  " + $ln) }
        if ($authText -match "AUTH\|nokey") {
            Say "  App 还没生成 adbkey.pub。把 App 打开停 10 秒再重跑。" "Yellow"
        } elseif ($authText -match "AUTH\|done") {
            Say "  授权完成，端口已写 5555" "Green"
        }
        & $A shell "rm -f /data/local/tmp/evcam_auth.sh" 2>&1 | Out-Null
    }
}

# ---- 重启并验证 ----
if ($Reboot) {
    Head "7. 重启并验证"
    & $A reboot 2>&1 | Out-Null
    Say "  已下发重启，等待回连…"
    & $adb disconnect $Serial 2>&1 | Out-Null
    Start-Sleep -Seconds 15
    $ok = $false
    $deadline = (Get-Date).AddMinutes(5)
    while (-not $ok -and (Get-Date) -lt $deadline) {
        & $adb connect $Serial 2>&1 | Out-Null
        Start-Sleep -Seconds 3
        $boot = ((& $adb -s $Serial shell "getprop sys.boot_completed") -join "").Trim()
        if ($boot -eq "1") { $ok = $true }
    }
    if (-not $ok) {
        Say "  等不到回连。手动确认车机开机后重跑（不带 -Reboot）。" "Yellow"
        Save-Log; Read-Host "按回车退出" | Out-Null; exit 1
    }
    Say "  已回连，重新启动 App…" "Green"
    & $adb -s $Serial shell "am force-stop $Pkg" 2>&1 | Out-Null
    & $adb -s $Serial shell "am start -n $Activity" 2>&1 | Out-Null
    Start-Sleep -Seconds 15

    $tmp2 = Join-Path $env:TEMP "evcam_verify.sh"
    [IO.File]::WriteAllText($tmp2, $VerifyScript, (New-Object Text.UTF8Encoding($false)))
    & $adb -s $Serial push $tmp2 /data/local/tmp/evcam_verify.sh 2>&1 | Out-Null
    $vf = (& $adb -s $Serial shell "sh /data/local/tmp/evcam_verify.sh" 2>&1) | Out-String
    foreach ($ln in ($vf -split "`n")) { if ($ln.Trim()) { Say ("  " + $ln.Trim()) } }
    & $adb -s $Serial shell "rm -f /data/local/tmp/evcam_verify.sh" 2>&1 | Out-Null
    Say "  期望：pid 非空、sock >= 1、dcim 持续增长、界面出现「EVS 出流中」" "Green"
}

Head "完成"
Say "APK : $apkPath"
Say "版本: " + (((& $A shell "dumpsys package $Pkg | grep -m1 versionName") -join "").Trim())
Say "日志: $LogPath"
Save-Log
Read-Host "按回车退出" | Out-Null
