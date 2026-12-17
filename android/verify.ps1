# Run against a single unlocked test device. All fixtures use a separate
# application ID. No model key or pre-existing PocketDSH install is required.
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[a-zA-Z0-9._:-]+$')]
    [string] $Serial,
    [ValidateSet('All', 'Core', 'Storage', 'Recovery', 'Shared')]
    [string] $Group = 'All',
    [switch] $Offline,
    [switch] $SkipBuild
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$package = 'app.pocketdsh.verification'
$runner = "$package.test/app.pocketdsh.WorkspaceLockVerification"
$adb = if ($env:ANDROID_HOME) {
    Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe'
} else {
    (Get-Command adb.exe -CommandType Application | Select-Object -First 1).Source
}

function Invoke-VerificationDevice {
    param([string[]] $Arguments, [switch] $Live)
    $response = @(& $adb -s $Serial @Arguments | ForEach-Object {
        if ($Live) { Write-Host $_ }
        $_
    })
    if ($LASTEXITCODE -ne 0) { throw "ADB failed on $Serial. $response" }
    $response
}

function Get-VerificationApk {
    param([string] $Folder, [string] $ExpectedPackage)
    $directory = Join-Path $PSScriptRoot "app/build/outputs/apk/$Folder"
    $metadata = Get-Content -Raw -LiteralPath (Join-Path $directory 'output-metadata.json') | ConvertFrom-Json
    if ($metadata.applicationId -cne $ExpectedPackage -or $metadata.elements.Count -ne 1) {
        throw "Expected one APK for $ExpectedPackage."
    }
    (Get-Item -LiteralPath (Join-Path $directory $metadata.elements[0].outputFile)).FullName
}

function Invoke-VerificationSuite {
    param([string] $Name, [string[]] $Extras = @())
    $clock = [Diagnostics.Stopwatch]::StartNew()
    Write-Host "Running $Name on $Serial"
    $result = @(Invoke-VerificationDevice (@('shell','am','instrument','-w') + $Extras + @($runner)) -Live)
    if (@($result -match '^PASS:').Count -ne 1 -or $result -match 'INSTRUMENTATION_FAILED|Process crashed') {
        throw "Verification failed in $Name."
    }
    Write-Host ("Finished {0} in {1:N1} s" -f $Name, $clock.Elapsed.TotalSeconds)
}

if ((Invoke-VerificationDevice @('get-state')) -ne 'device' -or
    (Invoke-VerificationDevice @('shell','getprop','sys.boot_completed')) -ne '1') {
    throw 'The specified device must be online and fully booted.'
}
if (!$SkipBuild) {
    $gradleArgs = @('-PverificationBuild', '--max-workers=2',
        ':app:assembleVerification', ':app:assembleVerificationAndroidTest')
    if ($Offline) { $gradleArgs += '--offline' }
    Push-Location $PSScriptRoot
    try {
        & .\gradlew.bat @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw 'Verification build failed.' }
    } finally { Pop-Location }
}

$target = Get-VerificationApk 'verification' $package
$test = Get-VerificationApk 'androidTest/verification' "$package.test"
foreach ($path in @($target, $test)) {
    $installed = Invoke-VerificationDevice @('install','-r',$path)
    if ($installed -notcontains 'Success') { throw "Test install failed. $installed" }
}
$sdk = [int](Invoke-VerificationDevice @('shell','getprop','ro.build.version.sdk'))
if ($Group -in 'All','Core') {
    foreach ($suite in @('agentContext','mcp','plugins','sessionTools','team','agents','workflow',
            'schedules','panels','shellIsolation','guests','gitScale','gitReplay','justBash')) {
        Invoke-VerificationSuite $suite @('-e',$suite,'true')
    }
}
if ($Group -in 'All','Recovery','Storage' -and $sdk -ge 33) {
    Invoke-VerificationDevice @('shell','pm','grant',$package,'android.permission.POST_NOTIFICATIONS')
}
if ($Group -in 'All','Recovery') {
    Invoke-VerificationSuite 'notifications' @('-e','recovery','notifications')
    Invoke-VerificationSuite 'suspend writes and requests' @('-e','recovery','seed')
    Invoke-VerificationDevice @('shell','am','force-stop',$package)
    Invoke-VerificationSuite 'recover after process death' @('-e','recovery','restore')
}
if ($Group -in 'All','Storage') {
    Invoke-VerificationSuite 'workspace during screen lock'
    Invoke-VerificationSuite 'SAF shell and Git' @('-e','justBash','true','-e','workspaceOnly','true')
}
if ($Group -in 'All','Shared') {
    # Never grant all-files access. Test the mode already chosen for this app.
    $mode = 'denied'
    if ($sdk -ge 30) {
        $current = Invoke-VerificationDevice @('shell','appops','get',$package,'MANAGE_EXTERNAL_STORAGE')
        if ($current -match 'MANAGE_EXTERNAL_STORAGE:\s*allow') { $mode = 'granted' }
    }
    Invoke-VerificationSuite "shared storage ($mode)" @('-e','sharedStorage',$mode)
}
Write-Host "PocketDSH Verify on $Serial passed ($Group)."
