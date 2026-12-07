param(
    [string] $Serial,
    [string] $SdkRoot,
    [switch] $Offline,
    [switch] $SkipLint,
    [switch] $SkipBuild,
    [switch] $BuildOnly,
    [switch] $FixtureCoreParity,
    [switch] $FixturePortChanges
)

$ErrorActionPreference = 'Stop'
if ($FixtureCoreParity -and $FixturePortChanges) { throw 'Select just one fixture suite.' }
$output = Join-Path $PSScriptRoot '.test-bin'
$null = New-Item -ItemType Directory -Path $output -Force

if (!$SdkRoot) {
    $properties = Join-Path $PSScriptRoot 'local.properties'
    if (Test-Path -LiteralPath $properties) {
        $sdkLine = Select-String -LiteralPath $properties -Pattern '^\s*sdk\.dir\s*=\s*(.+)$' | Select-Object -First 1
        if ($sdkLine) { $SdkRoot = [regex]::Unescape($sdkLine.Matches[0].Groups[1].Value.Trim()) }
    }
    if (!$SdkRoot) { $SdkRoot = $env:ANDROID_HOME }
    if (!$SdkRoot) { $SdkRoot = $env:ANDROID_SDK_ROOT }
    if (!$SdkRoot) { $SdkRoot = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
}
$SdkRoot = (Resolve-Path -LiteralPath $SdkRoot).ProviderPath

if (!$SkipBuild) {
    $tasks = @(':app:assembleDebug', ':app:assembleDebugAndroidTest')
    if (!$SkipLint) { $tasks += ':app:lintDebug' }
    if ($Offline) { $tasks = @('--offline') + $tasks }
    Push-Location -LiteralPath $PSScriptRoot
    try {
        $ErrorActionPreference = 'Continue'
        & .\gradlew.bat '--no-daemon' '--max-workers=2' '-Dorg.gradle.jvmargs=-Xmx1280m' @tasks 2>&1 |
            Tee-Object -FilePath (Join-Path $output 'android-device-build.log')
        $gradleExit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = 'Stop'
        Pop-Location
    }
    if ($gradleExit -ne 0) { throw "Gradle failed (exit $gradleExit)." }
}

$apk = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'app/build/outputs/apk/debug/app-debug.apk')).ProviderPath
$testApk = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')).ProviderPath
$buildTools = Get-ChildItem -LiteralPath (Join-Path $SdkRoot 'build-tools') -Directory |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1 -ExpandProperty FullName
if (!$buildTools) { throw 'Install Android SDK Build Tools first.' }

$manifest = & (Join-Path $buildTools 'aapt.exe') dump badging $apk
if ($LASTEXITCODE -ne 0 -or !$manifest -or
    !($manifest -match "^sdkVersion:'31'\s*$") -or !($manifest -match "^native-code:\s*'arm64-v8a'\s*$")) {
    throw 'Expected an Android 12+ APK with arm64-v8a as its only native ABI.'
}
& (Join-Path $buildTools 'apksigner.bat') verify $apk
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
& (Join-Path $buildTools 'zipalign.exe') -c -P 16 4 $apk
if ($LASTEXITCODE -ne 0) { throw 'APK alignment verification failed.' }
Get-FileHash -Algorithm SHA256 -LiteralPath $apk
if ($BuildOnly) { return }

$adb = Join-Path $SdkRoot 'platform-tools/adb.exe'
$target = @()
if ($Serial) { $target = @('-s', $Serial) }
$state = & $adb @target get-state
if ($LASTEXITCODE -ne 0 -or $state -ne 'device') {
    throw 'Connect and authorize one Android device, or select it with -Serial.'
}
$deviceSdk = & $adb @target shell getprop ro.build.version.sdk
$deviceAbis = & $adb @target shell getprop ro.product.cpu.abilist
if ($deviceSdk -notmatch '^\d+$' -or [int]$deviceSdk -lt 31 -or 'arm64-v8a' -notin ($deviceAbis -split ',')) {
    throw 'Testing requires an arm64-v8a device on Android 12 or later.'
}
foreach ($package in @($apk, $testApk)) {
    & $adb @target install -r $package
    if ($LASTEXITCODE -ne 0) { throw "Could not install $package." }
}
$testArgs = @()
$testLog = 'android-device-test.log'
if ($FixtureCoreParity) {
    $testArgs = @('-e', 'fixtureCoreParity', 'true')
    $testLog = 'android-core-parity-test.log'
} elseif ($FixturePortChanges) {
    $testArgs = @('-e', 'fixturePortChanges', 'true')
    $testLog = 'android-port-changes-test.log'
}
$instrumentation = & $adb @target shell am instrument -w -r @testArgs ai.hermesh.android.test/ai.hermesh.android.StartupInstrumentation |
    Tee-Object -FilePath (Join-Path $output $testLog)
$instrumentation
if ($LASTEXITCODE -ne 0 -or !($instrumentation -match '^INSTRUMENTATION_CODE: -1\s*$')) {
    throw "Android instrumentation failed; see .test-bin/$testLog."
}
& $adb @target shell am force-stop ai.hermesh.android
$startup = & $adb @target shell am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ai.hermesh.android/.MainActivity |
    Tee-Object -FilePath (Join-Path $output 'android-device-startup.log')
$startup
if ($LASTEXITCODE -ne 0 -or !($startup -match '^Status: ok\s*$')) {
    throw 'Android cold start failed; see .test-bin/android-device-startup.log.'
}
& $adb @target shell pidof ai.hermesh.android
if ($LASTEXITCODE -ne 0) { throw 'The Android app process exited after launch.' }
