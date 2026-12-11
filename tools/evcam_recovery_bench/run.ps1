param([string]$Serial = 'emulator-5554')
$ErrorActionPreference = 'Stop'
if ($Serial -notmatch '^emulator-') { throw 'This harness is for emulators only' }
$repoDir = (Resolve-Path "$PSScriptRoot/../..").Path
$sdkDir = "$env:LOCALAPPDATA/Android/Sdk"
$jdkDir = 'C:/Program Files/Android/Android Studio/jbr/bin'
$benchDir = "$env:LOCALAPPDATA/Temp/opencode/recovery-bench"
New-Item -ItemType Directory -Path "$benchDir/classes" -Force | Out-Null
& "$jdkDir/javac.exe" -encoding UTF-8 -nowarn --release 11 -cp "$sdkDir/platforms/android-35/android.jar;$repoDir/app/build/intermediates/javac/standardDebug/compileStandardDebugJavaWithJavac/classes" -d "$benchDir/classes" "$PSScriptRoot/RecoveryBench.java" 2> "$benchDir/javac.txt"
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }
& "$jdkDir/jar.exe" cf "$benchDir/bench.jar" -C "$benchDir/classes" .
& "$sdkDir/build-tools/36.0.0/d8.bat" --lib "$sdkDir/platforms/android-35/android.jar" --output $benchDir "$benchDir/bench.jar"
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }
$ErrorActionPreference = 'Continue' # Windows PowerShell 将 adb 正常 stderr 进度视作错误。
adb -s $Serial push "$benchDir/classes.dex" /data/local/tmp/recovery-bench.dex
if ($LASTEXITCODE -ne 0) { throw 'bench push failed' }
adb -s $Serial push "$repoDir/app/build/outputs/apk/standard/debug/app-standard-debug.apk" /data/local/tmp/recovery-app.apk
if ($LASTEXITCODE -ne 0) { throw 'apk push failed' }
try {
    adb -s $Serial shell setprop debug.evcam.hook_bench 1
    adb -s $Serial shell setprop debug.evcam.control_fail 1
    adb -s $Serial shell setprop debug.evcam.restore_retry_ms 100
    adb -s $Serial shell setprop debug.evcam.restore_retry_max 2
    adb -s $Serial shell chmod 444 /data/local/tmp/recovery-bench.dex
    adb -s $Serial shell 'CLASSPATH=/data/local/tmp/recovery-bench.dex:/data/local/tmp/recovery-app.apk app_process /system/bin RecoveryBench preflight'
    if ($LASTEXITCODE -ne 0) { throw 'preflight scenario failed' }
    adb -s $Serial shell 'CLASSPATH=/data/local/tmp/recovery-bench.dex:/data/local/tmp/recovery-app.apk app_process /system/bin RecoveryBench restore'
    if ($LASTEXITCODE -ne 0) { throw 'restore scenario failed' }
} finally {
    adb -s $Serial shell setprop debug.evcam.hook_bench 0
    adb -s $Serial shell setprop debug.evcam.control_fail 0
    adb -s $Serial shell setprop debug.evcam.restore_retry_ms 0
    adb -s $Serial shell setprop debug.evcam.restore_retry_max 0
    # 只清本台架创建的 marker；脚本禁止对真机运行。
    adb -s $Serial shell rm -f /data/data/com.kooo.evcam/cache/evs_hook_takeover.marker
}
