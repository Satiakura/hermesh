param([string] $OutputPath = "")

$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
if (!$OutputPath) {
    $OutputPath = Join-Path $PSScriptRoot "app/libs/hermesh-mobile.aar"
}
$OutputPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputPath)

$Ndk = $env:ANDROID_NDK_HOME
if (!$Ndk) { $Ndk = $env:ANDROID_NDK_ROOT }
if (!$Ndk) {
    $Sdk = $env:ANDROID_HOME
    if (!$Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
    if (!$Sdk -and $env:LOCALAPPDATA) { $Sdk = Join-Path $env:LOCALAPPDATA "Android/Sdk" }
    if ($Sdk) {
        $Ndk = Get-ChildItem -LiteralPath (Join-Path $Sdk "ndk") -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' -and ([version] $_.Name).Major -ge 28 } |
            Sort-Object { [version] $_.Name } -Descending |
            Select-Object -First 1 -ExpandProperty FullName
    }
}
if (!$Ndk -or !(Test-Path -LiteralPath (Join-Path $Ndk "source.properties"))) {
    throw "Android NDK r28 or newer was not found. Install it with SDK Manager or set ANDROID_NDK_HOME."
}
$Revision = Select-String -LiteralPath (Join-Path $Ndk "source.properties") -Pattern '^Pkg\.Revision\s*=\s*(\d+)'
if (!$Revision -or [int] $Revision.Matches[0].Groups[1].Value -lt 28) {
    throw "Android NDK r28 or newer is required: $Ndk"
}
$Clang = Join-Path $Ndk "toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe"
if (!(Test-Path -LiteralPath $Clang -PathType Leaf)) { throw "NDK clang was not found: $Clang" }
$Clang = (Resolve-Path -LiteralPath $Clang).ProviderPath

$BuildStorage = Join-Path $PSScriptRoot ".test-bin"
$GoTemp = Join-Path $BuildStorage "go-temp"
$GoCache = Join-Path $BuildStorage "go-cache"
$CorePack = Join-Path $BuildStorage "corepack.exe"
$TempDir = Join-Path $GoTemp ("hermesh-android-" + [Guid]::NewGuid().ToString("N"))
$TempLibrary = Join-Path $TempDir "libhermeshcore.so"
[IO.Directory]::CreateDirectory($TempDir) | Out-Null
if (!$env:GOCACHE) { [IO.Directory]::CreateDirectory($GoCache) | Out-Null }
$Names = @("GOOS", "GOARCH", "GOARM64", "CGO_ENABLED", "CC")
$StorageNames = @("GOTMPDIR", "GOCACHE", "TEMP", "TMP")
$Previous = @{}
foreach ($Name in ($Names + $StorageNames)) { $Previous[$Name] = [Environment]::GetEnvironmentVariable($Name, "Process") }

Push-Location -LiteralPath $RepoRoot
try {
    $env:GOTMPDIR = $env:TEMP = $env:TMP = $GoTemp
    if (!$env:GOCACHE) { $env:GOCACHE = $GoCache }
    try {
        $env:GOOS = "android"
        $env:GOARCH = "arm64"
        $env:GOARM64 = "v8.0"
        $env:CGO_ENABLED = "1"
        $env:CC = '"' + $Clang + '" --target=aarch64-linux-android31'
        # Pion's anet v0.0.5 requires -checklinkname=0 to use Go and x/net's
        # private IPv6 zone caches for Android interface discovery. Recheck
        # their layout before upgrading Go, x/net or anet.
        go build -trimpath -tags sqlite_omit_load_extension -buildmode=c-shared '-ldflags=-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384' -o $TempLibrary ./cmd/hermesh-android
        if ($LASTEXITCODE -ne 0) { throw "Go Android core build failed ($LASTEXITCODE)." }
    } finally {
        foreach ($Name in $Names) {
            [Environment]::SetEnvironmentVariable($Name, $Previous[$Name], "Process")
        }
    }
    go build -trimpath -o $CorePack ./android/corepack
    if ($LASTEXITCODE -ne 0) { throw "Android core packager build failed ($LASTEXITCODE)." }
    & $CorePack $TempLibrary $OutputPath
    if ($LASTEXITCODE -ne 0) { throw "Android core packaging failed ($LASTEXITCODE)." }
} finally {
    Pop-Location
    foreach ($Name in $StorageNames) { [Environment]::SetEnvironmentVariable($Name, $Previous[$Name], "Process") }
    Remove-Item -LiteralPath $TempLibrary, ([IO.Path]::ChangeExtension($TempLibrary, ".h")) -ErrorAction SilentlyContinue
    [IO.Directory]::Delete($TempDir)
}
