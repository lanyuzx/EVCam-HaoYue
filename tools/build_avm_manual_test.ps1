param([Parameter(Mandatory = $true)][string]$NdkPath, [switch]$BootAuto)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$module = Join-Path $repo 'magisk/evcam_avm_hook'
$compiler = Join-Path $NdkPath 'toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android28-clang++.cmd'
$out = Join-Path $repo $(if ($BootAuto) { 'build/avm-boot-test' } else { 'build/avm-manual-test' })
$stage = Join-Path $out 'stage'
$zip = Join-Path $out $(if ($BootAuto) { 'evcam_avm_hook_boot_test.zip' } else { 'evcam_avm_hook_manual_test.zip' })
$files = @('module.prop', 'customize.sh', 'system/vendor/bin/ecarx_avm',
    'system/vendor/bin/ecarx_avm.real', 'system/vendor/lib64/evcam_avm_hook.so')
$utf8 = New-Object System.Text.UTF8Encoding($false)

New-Item -ItemType Directory -Force (Join-Path $stage 'system/vendor/bin'), (Join-Path $stage 'system/vendor/lib64') | Out-Null
Copy-Item (Join-Path $module 'system/vendor/bin/ecarx_avm'), (Join-Path $module 'system/vendor/bin/ecarx_avm.real') (Join-Path $stage 'system/vendor/bin')
[IO.File]::WriteAllText((Join-Path $stage 'module.prop'), (@(
    'id=evcam_avm_hook', 'name=EVCam AVM Hook (VF11/23 manual test)',
    'version=v2-manual-test', 'versionCode=2', 'author=EVCam',
    'description=Experimental VF11-A2 frame capture; does not restart AVM on boot.', ''
) -join "`n"), $utf8)
[IO.File]::WriteAllText((Join-Path $stage 'customize.sh'), (@(
    '#!/system/bin/sh', 'ui_print "- Installing EVCam VF11-A2 test module"',
    'set_perm "$MODPATH/system/vendor/bin/ecarx_avm" 0 0 0755',
    'set_perm "$MODPATH/system/vendor/bin/ecarx_avm.real" 0 0 0755',
    'set_perm "$MODPATH/system/vendor/lib64/evcam_avm_hook.so" 0 0 0644',
    'ui_print "- Workshop test only. No automatic AVM restart."', ''
) -join "`n"), $utf8)

& $compiler -O2 -Wall -Wextra -Werror -fPIC -shared -fno-exceptions -fno-rtti -nostdlib++ '-Wl,--no-undefined' -o (Join-Path $stage $files[-1]) (Join-Path $repo 'avm_probe/avm_litecam_hook.cpp') -ldl -llog
if ($LASTEXITCODE -ne 0) { throw 'Hook compilation failed.' }
if ($BootAuto) {
    foreach ($name in @('module.prop', 'customize.sh', 'service.sh')) {
        $text = [IO.File]::ReadAllText((Join-Path $module $name)).Replace("`r`n", "`n")
        [IO.File]::WriteAllText((Join-Path $stage $name), $text, $utf8)
    }
    $files += 'service.sh'
}
& tar.exe -a -cf $zip -C $stage @files
if ($LASTEXITCODE -ne 0) { throw 'ZIP creation failed.' }
$contents = & tar.exe -tf $zip
if ($LASTEXITCODE -ne 0 -or ($null -ne (Compare-Object $files $contents))) { throw 'Unexpected ZIP contents.' }
Get-FileHash -LiteralPath $zip -Algorithm SHA256
