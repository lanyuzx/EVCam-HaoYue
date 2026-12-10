# run_car_probe.ps1 - PC-side one-shot runner for tools/car_probe_kit.sh (W5)
# Usage:
#   .\run_car_probe.ps1                          # repro mode, 120 s
#   .\run_car_probe.ps1 -Mode quick              # snapshot only (~20 s)
#   .\run_car_probe.ps1 -Serial <serial> -DurationSec 180
# Output is pulled to .\EVCam_probes\ (next to the repo tools dir).
# ASCII only on purpose: PS 5.1 without BOM chokes on non-ASCII scripts.

param(
    [string]$Serial = "",
    [string]$Mode = "repro",
    [int]$DurationSec = 120
)

$ErrorActionPreference = "Stop"

$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) { $adb = "adb" }

$kit = Join-Path $PSScriptRoot "car_probe_kit.sh"
if (-not (Test-Path $kit)) { Write-Error "kit not found: $kit" }

function Invoke-Adb {
    param([string[]]$AdbArgs)
    if ($Serial) {
        & $adb -s $Serial @AdbArgs
    } else {
        & $adb @AdbArgs
    }
}

# --- device check ---
$devices = & $adb devices
Write-Host "== devices =="
Write-Host $devices
$lines = @($devices | Where-Object { $_ -match "\tdevice$" })
if ($lines.Count -eq 0) {
    Write-Error "no adb device in 'device' state; connect the car head unit first"
}
if (-not $Serial -and $lines.Count -gt 1) {
    Write-Warning "multiple devices; using the first. Use -Serial to pin one."
}

# --- push kit ---
Write-Host "== push kit =="
Invoke-Adb @("push", $kit, "/data/local/tmp/car_probe_kit.sh") | Write-Host

# --- run (try root first, fall back to plain sh) ---
Write-Host "== run kit ($Mode, $DurationSec s) =="
Write-Host ">>> during repro: enter 360 once (R gear or turn signal), then exit <<<"
$output = $null
$remoteResult = $null
try {
    $output = Invoke-Adb @("shell", "su", "0", "sh", "/data/local/tmp/car_probe_kit.sh", $Mode, "-d", "$DurationSec") 2>&1
} catch {
    Write-Warning "su 0 failed ($_), retrying without root"
}
if (-not $output) {
    $output = Invoke-Adb @("shell", "sh", "/data/local/tmp/car_probe_kit.sh", $Mode, "-d", "$DurationSec") 2>&1
}
$output | ForEach-Object { Write-Host $_ }
$remoteResult = ($output | Select-String -Pattern "RESULT: (.+)$") |
    ForEach-Object { $_.Matches[0].Groups[1].Value } |
    Select-Object -Last 1

if (-not $remoteResult) {
    Write-Error "kit did not report a RESULT path; check output above"
}

# --- pull ---
$destDir = Join-Path $PSScriptRoot "EVCam_probes"
if (-not (Test-Path $destDir)) { New-Item -ItemType Directory -Path $destDir | Out-Null }
$localName = Split-Path $remoteResult -Leaf
$localPath = Join-Path $destDir $localName
Write-Host "== pull $remoteResult -> $localPath =="
Invoke-Adb @("pull", $remoteResult, $localPath) | Write-Host
Invoke-Adb @("shell", "rm", "-f", $remoteResult) | Out-Null

Write-Host ""
Write-Host "DONE: $localPath"
Write-Host "send this file back for analysis (it contains logcat, pid track, tombstones, applog)"
