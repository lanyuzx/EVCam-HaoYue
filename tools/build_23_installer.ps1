param(
    [Parameter(Mandatory = $true)][string]$NdkPath,
    [string]$JdkPath = '',
    [switch]$SkipBuild
)

# One-click installer for the 23-model VF11-A2 (IHU518G) build.
#
# Produces a single zip that a non-developer can use:
#   release/23-haoyue/<stamp>/EVCam-23-haoyue-installer.zip
#     EVCam-standard-release.apk      <- the app
#     evcam_avm_hook_selfheal.zip     <- the Magisk module (unzip not needed)
#     INSTALL.txt                     <- step by step, plus rollback
#     SHA256SUMS.txt                  <- integrity for both archives
#     MANIFEST.txt                    <- versions, hashes, firmware guard
#
# The module zip is built by tools/build_avm_manual_test.ps1 -BootAuto so the
# hook, wrapper and service.sh are always rebuilt from source.

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$out = Join-Path $repo "release/23-haoyue/$stamp"
New-Item -ItemType Directory -Force $out | Out-Null

$sdks = Join-Path $repo 'build/toolchain'
if ([string]::IsNullOrWhiteSpace($JdkPath)) {
    $JdkPath = (Get-ChildItem $sdks -Directory -Filter 'jdk*' | Sort-Object Name -Descending |
        Select-Object -First 1).FullName
}

# 1) Module. The APK embeds the module zip under assets/avm/; that copy is
#    produced by :app:packageAvmModule during the APK build, so it is always in
#    sync with the hook source. The standalone zip is only the fallback.
$embeddedModule = Join-Path $repo 'app/build/generated/avmModuleAssets/avm/evcam_avm_hook_selfheal.zip'
$standaloneModule = Join-Path $repo 'build/avm-selfheal/evcam_avm_hook_selfheal.zip'
if (-not $SkipBuild) {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'build_avm_manual_test.ps1') -NdkPath $NdkPath -BootAuto
    if ($LASTEXITCODE -ne 0) { throw 'Module build failed.' }
}

# 2) App (standard flavor; platform flavor needs keystore/platform.jks).
$apk = Join-Path $repo 'app/build/outputs/apk/standard/release/app-standard-release.apk'
if (-not $SkipBuild) {
    $env:JAVA_HOME = $JdkPath
    Push-Location $repo
    try {
        & .\gradlew.bat :app:assembleStandardRelease --offline --console=plain
        if ($LASTEXITCODE -ne 0) { throw 'APK build failed.' }
    } finally {
        Pop-Location
    }
}
if (-not (Test-Path $apk)) { throw "Missing APK: $apk" }

# The APK build also regenerated the embedded module. Prefer it so the installer
# and the app carry byte-identical archives; fall back to the standalone zip.
$moduleZip = if (Test-Path $embeddedModule) { $embeddedModule } else { $standaloneModule }
if (-not (Test-Path $moduleZip)) { throw "Missing module zip: $moduleZip" }

# 3) Copy the deliverable and compute hashes.
Copy-Item $apk (Join-Path $out 'EVCam-standard-release.apk') -Force
Copy-Item $moduleZip (Join-Path $out 'evcam_avm_hook_selfheal.zip') -Force
$apkHash = (Get-FileHash (Join-Path $out 'EVCam-standard-release.apk') -Algorithm SHA256).Hash
$modHash = (Get-FileHash (Join-Path $out 'evcam_avm_hook_selfheal.zip') -Algorithm SHA256).Hash

$utf8 = New-Object System.Text.UTF8Encoding($false)
$sums = @(
    "$apkHash  EVCam-standard-release.apk",
    "$modHash  evcam_avm_hook_selfheal.zip"
)
[IO.File]::WriteAllLines((Join-Path $out 'SHA256SUMS.txt'), $sums, $utf8)

$versionLine = (Select-String -Path (Join-Path $repo 'app/build.gradle.kts') -Pattern 'versionName').Line.Trim()
$codeLine = (Select-String -Path (Join-Path $repo 'app/build.gradle.kts') -Pattern 'versionCode =').Line.Trim()
$moduleProp = Get-Content (Join-Path $repo 'magisk/evcam_avm_hook/module.prop')
$manifest = @(
    'EVCam 23-model VF11-A2 installer',
    "built:      $stamp",
    "app:        $versionLine / $codeLine",
    "module:     " + ($moduleProp | Where-Object { $_ -like 'version=*' }),
    "moduleCode: " + ($moduleProp | Where-Object { $_ -like 'versionCode=*' }),
    'firmware:   ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys',
    '',
    "apk sha256:    $apkHash",
    "module sha256: $modHash"
)
[IO.File]::WriteAllLines((Join-Path $out 'MANIFEST.txt'), $manifest, $utf8)

$install = @(
    'EVCam 23-model (IHU518G / VF11-A2) install',
    '=========================================',
    '',
    'Prerequisites',
    '  - 23-model Geely Haoyue L, head unit IHU518G / VF11_A2, firmware 226.',
    '  - Magisk 27.0+ installed and working (su available).',
    '  - Park the car, P gear, engine/ACC on, do NOT use the stock 360 or',
    '    reverse camera while installing. Never kill ecarx_avm manually.',
    '',
    '1) Install the Magisk module',
    '   - Open Magisk -> Modules -> Install from storage.',
    '   - Pick evcam_avm_hook_selfheal.zip (do NOT unzip it).',
    '   - Reboot the head unit and keep the car parked.',
    '',
    '2) Install the app',
    '   adb install -r -d EVCam-standard-release.apk',
    '   or push the APK and install from a file manager.',
    '',
    '3) Grant storage permission (first install only)',
    '   adb shell pm grant com.kooo.evcam android.permission.WRITE_EXTERNAL_STORAGE',
    '   adb shell pm grant com.kooo.evcam android.permission.READ_EXTERNAL_STORAGE',
    '',
    '4) Verify',
    '   adb shell "su -c \"ps -A | grep ecarx_avm\""      -> ecarx_avm.real',
    '   adb logcat -d -s AvmHook | tail                   -> listening @evcam_avm',
    '   adb logcat -d -s EvsRawClient | tail              -> frames cam0/1/2/3 growing',
    '   adb shell "su -c \"cat /data/adb/evcam_avm_boot.log\""',
    '',
    '   If the app shows "AVM 采集状态" with no picture after a cold start,',
    '   press "检查并恢复". It only restarts AVM when parked with the stock',
    '   360/reverse camera idle; while driving it refuses.',
    '',
    'Rollback',
    '   Magisk -> Modules -> disable "EVCam AVM Hook", then reboot.',
    '   or: adb shell "su -c \"touch /data/adb/modules/evcam_avm_hook/disable\""',
    '       adb reboot',
    '   Never use kill -9 on ecarx_avm: it can wedge the MTK ISP pipe.',
    '',
    'Integrity',
    '   Compare SHA256SUMS.txt with:',
    '   certutil -hashfile EVCam-standard-release.apk SHA256',
    '   certutil -hashfile evcam_avm_hook_selfheal.zip SHA256'
)
[IO.File]::WriteAllLines((Join-Path $out 'INSTALL.txt'), $install, $utf8)

# 4) Wrap everything in one zip.
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$final = Join-Path $out 'EVCam-23-haoyue-installer.zip'
if (Test-Path $final) { Remove-Item $final -Force }
$archive = [IO.Compression.ZipFile]::Open($final, [IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($name in @('EVCam-standard-release.apk', 'evcam_avm_hook_selfheal.zip',
            'INSTALL.txt', 'SHA256SUMS.txt', 'MANIFEST.txt')) {
        [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $archive, (Join-Path $out $name), $name,
            [IO.Compression.CompressionLevel]::Optimal)
    }
} finally {
    $archive.Dispose()
}
$manifest | Out-String
"installer: $final"
(Get-FileHash $final -Algorithm SHA256).Hash
