<#
.SYNOPSIS
    Cross-compiles song-decrypt-rs for Android ABIs (arm64-v8a, armeabi-v7a, x86_64)
    with API 26+, 16 KB ELF LOAD alignment, JNI symbol verification, and installs into
    shared/src/main/jniLibs/<abi>/libsong_decrypt_rs.so.

    Mirrors `rust-anything build --profile android` while handling NDK's `.cmd` clang
    wrappers on Windows hosts.
#>
param(
    [string[]]$Abis = @("arm64-v8a", "armeabi-v7a", "x86_64"),
    [int]$Api = 26,
    [string]$Ndk = "",
    [string]$OutDir = ""
)

$ErrorActionPreference = "Stop"

$crateDir = Split-Path -Parent $PSScriptRoot
$repoRoot = Split-Path -Parent (Split-Path -Parent $crateDir)
if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $repoRoot "shared\src\main\jniLibs"
}

if ([string]::IsNullOrWhiteSpace($Ndk)) {
    if ($env:ANDROID_NDK_HOME) {
        $Ndk = $env:ANDROID_NDK_HOME
    } elseif ($env:ANDROID_NDK_ROOT) {
        $Ndk = $env:ANDROID_NDK_ROOT
    } elseif ($env:ANDROID_HOME) {
        $ndkParent = Join-Path $env:ANDROID_HOME "ndk"
        $Ndk = (Get-ChildItem $ndkParent -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
    }
}
if ([string]::IsNullOrWhiteSpace($Ndk) -or -not (Test-Path $Ndk)) {
    throw "Android NDK not found. Set ANDROID_NDK_HOME or ANDROID_HOME."
}

$hostTag = if ($IsWindows -or $env:OS -eq "Windows_NT") { "windows-x86_64" } elseif ($IsMacOS) { "darwin-x86_64" } else { "linux-x86_64" }
$clangExt = if ($hostTag -eq "windows-x86_64") { ".cmd" } else { "" }
$exeExt = if ($hostTag -eq "windows-x86_64") { ".exe" } else { "" }
$ndkBin = Join-Path $Ndk "toolchains\llvm\prebuilt\$hostTag\bin"
$llvmAr = Join-Path $ndkBin "llvm-ar$exeExt"
$llvmNm = Join-Path $ndkBin "llvm-nm$exeExt"
$llvmReadelf = Join-Path $ndkBin "llvm-readelf$exeExt"

# Extract expected JNI symbols from generated src/lib.rs
$libRs = Get-Content (Join-Path $crateDir "src\lib.rs") -Raw
$expectedSymbols = [regex]::Matches($libRs, 'extern\s+"system"\s+fn\s+(Java_[A-Za-z0-9_]+)') |
    ForEach-Object { $_.Groups[1].Value } | Select-Object -Unique
if ($expectedSymbols.Count -eq 0) {
    throw "No JNI symbols found in src/lib.rs"
}
Write-Host "NDK: $Ndk (API $Api)"
Write-Host "Expected JNI symbols ($($expectedSymbols.Count)): $($expectedSymbols -join ', ')"

$abiMap = @{
    "arm64-v8a"   = @{ Triple = "aarch64-linux-android";     Clang = "aarch64-linux-android";    Is64 = $true  }
    "armeabi-v7a" = @{ Triple = "armv7-linux-androideabi";   Clang = "armv7a-linux-androideabi"; Is64 = $false }
    "x86_64"      = @{ Triple = "x86_64-linux-android";      Clang = "x86_64-linux-android";     Is64 = $true  }
    "x86"         = @{ Triple = "i686-linux-android";        Clang = "i686-linux-android";       Is64 = $false }
}

$cargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
if (Test-Path $cargoBin) {
    $env:PATH = "$cargoBin;$env:PATH"
}
# On Windows hosts without MSVC Build Tools (link.exe), proc-macros and build.rs need windows-gnu.
if (($hostTag -eq "windows-x86_64") -and (-not $env:RUSTUP_TOOLCHAIN)) {
    $hasLink = Get-Command "link.exe" -ErrorAction SilentlyContinue
    if (-not $hasLink) {
        $gnuInstalled = (& rustup toolchain list) -match "stable-x86_64-pc-windows-gnu"
        if ($gnuInstalled) {
            $env:RUSTUP_TOOLCHAIN = "stable-x86_64-pc-windows-gnu"
            Write-Host "Using host toolchain: stable-x86_64-pc-windows-gnu (MSVC link.exe not found)"
        }
    }
}

$targetDir = Join-Path $crateDir "target\android"
$libName = "song_decrypt_rs"

foreach ($abi in $Abis) {
    if (-not $abiMap.ContainsKey($abi)) {
        throw "Unsupported ABI: $abi"
    }
    $cfg = $abiMap[$abi]
    $triple = $cfg.Triple
    $tripleUnder = $triple.Replace("-", "_")
    $tripleUpper = $tripleUnder.ToUpperInvariant()
    $linker = Join-Path $ndkBin "$($cfg.Clang)$Api-clang$clangExt"
    if (-not (Test-Path $linker)) {
        throw "NDK clang driver not found: $linker"
    }

    Write-Host "`n=== Building $abi ($triple) ==="
    Set-Item -Path "Env:CARGO_TARGET_${tripleUpper}_LINKER" -Value $linker
    Set-Item -Path "Env:CC_${tripleUnder}" -Value $linker
    Set-Item -Path "Env:AR_${tripleUnder}" -Value $llvmAr
    Set-Item -Path "Env:CARGO_TARGET_${tripleUpper}_RUSTFLAGS" -Value "-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"

    Push-Location $crateDir
    try {
        & cargo build --release --target $triple --target-dir $targetDir --manifest-path (Join-Path $crateDir "Cargo.toml")
        if ($LASTEXITCODE -ne 0) {
            throw "cargo build failed for $abi ($triple)"
        }
    } finally {
        Pop-Location
    }

    $builtSo = Join-Path $targetDir "$triple\release\lib$libName.so"
    if (-not (Test-Path $builtSo)) {
        throw "Built library not found: $builtSo"
    }

    # Verify exported dynamic JNI symbols
    $nmOut = & $llvmNm -D --defined-only $builtSo
    if ($LASTEXITCODE -ne 0) { throw "llvm-nm failed on $builtSo" }
    foreach ($sym in $expectedSymbols) {
        if (-not ($nmOut | Select-String -SimpleMatch $sym -Quiet)) {
            throw "Missing exported JNI symbol '$sym' in $abi ($builtSo)"
        }
    }

    # Verify 16 KB ELF LOAD alignment on 64-bit ABIs
    if ($cfg.Is64) {
        $readelfOut = & $llvmReadelf -l $builtSo
        if ($LASTEXITCODE -ne 0) { throw "llvm-readelf failed on $builtSo" }
        $loadLines = $readelfOut | Where-Object { $_.TrimStart().StartsWith("LOAD") }
        if ($loadLines.Count -eq 0) { throw "No LOAD segments in $builtSo" }
        foreach ($line in $loadLines) {
            $alignHex = ($line.Trim() -split '\s+')[-1]
            $alignVal = [Convert]::ToUInt64($alignHex.TrimStart("0x"), 16)
            if ($alignVal -lt 0x4000) {
                throw "LOAD segment in $abi is not 16 KB aligned ($alignHex): $line"
            }
        }
    }

    $destDir = Join-Path $OutDir $abi
    New-Item -ItemType Directory -Force -Path $destDir | Out-Null
    $destSo = Join-Path $destDir "lib$libName.so"
    Copy-Item $builtSo $destSo -Force
    $sizeKb = [Math]::Round((Get-Item $destSo).Length / 1024.0, 1)
    Write-Host "Installed $destSo ($sizeKb KB, $($expectedSymbols.Count) JNI symbols verified, 16KB align ok)"
}

Write-Host "`nAll Android JNI libraries built and verified."
