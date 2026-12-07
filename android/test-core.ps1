param(
    [ValidateSet('all', 'mobile', 'owner', 'relay', 'herhost', 'screen', 'kernel')]
    [string] $Suite = 'all',
    [string] $Filter = '^TestAndroid',
    [ValidateRange(1, 100)]
    [int] $Count = 1
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$testBin = Join-Path $PSScriptRoot '.test-bin'
$goTemp = Join-Path $testBin 'go-temp'
$goCache = Join-Path $testBin 'go-cache'
$null = New-Item -ItemType Directory -Path $goTemp, $goCache -Force
$packages = if ($Suite -eq 'all') { @('mobile', 'owner', 'relay', 'herhost', 'screen') } else { @($Suite) }

$previous = @{}
$goEnvironment = @('GOTMPDIR', 'GOCACHE', 'TEMP', 'TMP')
foreach ($name in $goEnvironment) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
try {
    $env:GOTMPDIR = $env:TEMP = $env:TMP = $goTemp
    if (!$env:GOCACHE) { $env:GOCACHE = $goCache }
    foreach ($package in $packages) {
        $executable = Join-Path $testBin "$package.test.exe"
        $group = if ($package -eq 'relay') { 'pkg' } else { 'internal' }
        Push-Location (Join-Path (Join-Path $repo $group) $package)
        try {
            # Match go test's package working directory without launching its temporary executable.
            & go test -c -o $executable .
            if ($LASTEXITCODE -ne 0) { throw "Could not compile $package tests (exit $LASTEXITCODE)." }
            Write-Host "Running $executable"
            & $executable "-test.run=$Filter" "-test.count=$Count" '-test.timeout=240s' '-test.v'
            if ($LASTEXITCODE -ne 0) { throw "$package tests failed (exit $LASTEXITCODE)." }
        } finally {
            Pop-Location
        }
    }
} finally {
    foreach ($name in $goEnvironment) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
}
