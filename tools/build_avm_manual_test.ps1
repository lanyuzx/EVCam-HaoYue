param([Parameter(Mandatory = $true)][string]$NdkPath, [switch]$BootAuto, [switch]$Follow)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$module = Join-Path $repo 'magisk/evcam_avm_hook'
$compiler = Join-Path $NdkPath 'toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android28-clang++.cmd'
if ($Follow) {
    $out = Join-Path $repo 'build/avm-follow-test'
    $zip = Join-Path $out 'evcam_avm_hook_follow_test.zip'
} elseif ($BootAuto) {
    $out = Join-Path $repo 'build/avm-selfheal'
    $zip = Join-Path $out 'evcam_avm_hook_selfheal.zip'
} else {
    $out = Join-Path $repo 'build/avm-manual-test'
    $zip = Join-Path $out 'evcam_avm_hook_manual_test.zip'
}
$stage = Join-Path $out 'stage'
$files = @('module.prop', 'customize.sh', 'system/vendor/bin/ecarx_avm',
    'system/vendor/bin/ecarx_avm.real', 'system/vendor/lib64/evcam_avm_hook.so')
# Never use $files[-1] for the compiler output: service.sh is appended below.
$hookLib = 'system/vendor/lib64/evcam_avm_hook.so'
$utf8 = New-Object System.Text.UTF8Encoding($false)

if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
New-Item -ItemType Directory -Force (Join-Path $stage 'system/vendor/bin'), (Join-Path $stage 'system/vendor/lib64') | Out-Null
Copy-Item (Join-Path $module 'system/vendor/bin/ecarx_avm'), (Join-Path $module 'system/vendor/bin/ecarx_avm.real') (Join-Path $stage 'system/vendor/bin')

# The module metadata lives in one place (magisk/evcam_avm_hook/module.prop).
# The manual test package keeps its own "no automatic restart" wording so a
# shop tablet build can never be mistaken for the self-heal package.
if ($BootAuto -or $Follow) {
    foreach ($name in @('module.prop', 'customize.sh', 'service.sh', 'post-fs-data.sh')) {
        $text = [IO.File]::ReadAllText((Join-Path $module $name)).Replace("`r`n", "`n")
        [IO.File]::WriteAllText((Join-Path $stage $name), $text, $utf8)
    }
    $files += 'service.sh'
    $files += 'post-fs-data.sh'
} else {
    [IO.File]::WriteAllText((Join-Path $stage 'module.prop'), (@(
        'id=evcam_avm_hook', 'name=EVCam AVM Hook (VF11/23 manual test)',
        'version=v5-manual-test', 'versionCode=5', 'author=EVCam',
        'description=Experimental VF11-A2 frame capture; does not restart AVM on boot.'
    ) -join "`n"), $utf8)
    [IO.File]::WriteAllText((Join-Path $stage 'customize.sh'), (@(
        '#!/system/bin/sh', 'ui_print "- Installing EVCam VF11-A2 test module"',
        'set_perm "$MODPATH/system/vendor/bin/ecarx_avm" 0 0 0755',
        'set_perm "$MODPATH/system/vendor/bin/ecarx_avm.real" 0 0 0755',
        'set_perm "$MODPATH/system/vendor/lib64/evcam_avm_hook.so" 0 0 0644',
        'ui_print "- Workshop test only. No automatic AVM restart."'
    ) -join "`n"), $utf8)
}

& $compiler -O2 -Wall -Wextra -Werror -fPIC -shared -fno-exceptions -fno-rtti -nostdlib++ '-Wl,--no-undefined' -o (Join-Path $stage $hookLib) (Join-Path $repo 'avm_probe/avm_litecam_hook.cpp') -ldl -llog
if ($LASTEXITCODE -ne 0) { throw 'Hook compilation failed.' }

# Guard rail: the hook must never export the vendor symbols it patches.
$undefined = & (Join-Path $NdkPath 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-readelf.exe') -d --dyn-syms (Join-Path $stage $hookLib)
if ($LASTEXITCODE -ne 0) { throw 'llvm-readelf failed.' }
foreach ($sym in @('_ZN3Mtk15LiteCameraFrame12getImgBufferEv',
        '_ZN14AvmStateManger18onVehicleEventGearEPhh',
        '_ZN14AvmStateManger23onVehicleEventTurnLightEPhh')) {
    if ($undefined -match [regex]::Escape($sym)) { throw "Hook must not define/import vendor symbol $sym" }
}

$fileList = Join-Path $out 'filelist.txt'
[IO.File]::WriteAllLines($fileList, $files, $utf8)
# Windows' bundled bsdtar cannot traverse this repo path (non-ASCII user name,
# ignores the UTF-8 manifest). Use .NET so the archive is byte-exact.
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }
$archive = [IO.Compression.ZipFile]::Open($zip, [IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($name in $files) {
        [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $archive, (Join-Path $stage $name), $name,
            [IO.Compression.CompressionLevel]::Optimal)
    }
} finally {
    $archive.Dispose()
}
$contents = ([IO.Compression.ZipFile]::OpenRead($zip)).Entries | ForEach-Object { $_.FullName }
if ($null -ne (Compare-Object $files $contents)) { throw 'Unexpected ZIP contents.' }
Get-FileHash -LiteralPath $zip -Algorithm SHA256
