param(
    [string]$Ndk = "$env:LOCALAPPDATA\Android\Sdk\ndk\28.2.13676358"
)

$ErrorActionPreference = "Stop"
$clang = Join-Path $Ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android28-clang++.cmd"
$here  = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not (Test-Path $clang)) { throw "clang not found: $clang" }

# -nostdlib++ : no libc++ (device uses AOSP libc++.so with std::__1; we avoid std entirely)
# Keep frame metadata out of SIMD registers across vendor calls on VX11-A5.
& $clang -shared -fPIC -O2 -mgeneral-regs-only -std=c++17 -nostdlib++ -pthread `
    -o (Join-Path $here "evs9_hook.so") (Join-Path $here "evs9_hook.cpp") `
    -llog -ldl

if ($LASTEXITCODE -ne 0) { throw "build failed: $LASTEXITCODE" }
"[OK] $(Join-Path $here 'evs9_hook.so')  $([math]::Round((Get-Item (Join-Path $here 'evs9_hook.so')).Length/1KB,1)) KB"
