param(
    [string]$GradleTask = "assembleRelease",
    [switch]$NoEmbeddedToken,
    [switch]$Online
)
$ErrorActionPreference = "Continue"
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$workspaceRoot = (Resolve-Path (Join-Path $projectRoot "..")).Path
$stageRoot = Join-Path $env:LOCALAPPDATA ("Temp\push-assistant-work-" + $(if ($NoEmbeddedToken) { "public" } else { "private" }))
$stage = Join-Path $stageRoot "project"
if (Test-Path $stageRoot) { Remove-Item -Recurse -Force $stageRoot }
New-Item -ItemType Directory -Force -Path $stage | Out-Null

robocopy $projectRoot $stage /E /XD build .gradle build-output /XF *.apk | Out-Null
# A fresh staging dir already excludes stale .secrets. Only copy real secrets for local builds.
if (-not $NoEmbeddedToken) {
    $secretSrc = Join-Path $workspaceRoot ".secrets"
    if (Test-Path $secretSrc) {
        Copy-Item $secretSrc (Join-Path $stageRoot ".secrets") -Recurse -Force
    }
}

$gradleBat = Join-Path $env:USERPROFILE ".gradle\wrapper\dists\gradle-8.7-bin\af3un6e4ivqgjcdo5lfa5efog\gradle-8.7\bin\gradle.bat"
$gradleArgs = @()
if (Test-Path $gradleBat) {
    $exe = $gradleBat
    if (-not $Online) { $gradleArgs += "--offline" }
    $gradleArgs += "--no-daemon"
} elseif (Test-Path (Join-Path $stage "gradlew.bat")) {
    $exe = Join-Path $stage "gradlew.bat"
} else {
    $gCmd = Get-Command gradle.bat -ErrorAction SilentlyContinue
    if (-not $gCmd) { $gCmd = Get-Command gradle -ErrorAction SilentlyContinue }
    if (-not $gCmd) { throw "Gradle not found. Install Gradle 8.7+ or generate gradlew." }
    $exe = $gCmd.Source
}
$gradleArgs += "--no-daemon"
$gradleArgs += $GradleTask
$gradleArgs += "--console=plain"
$outLog = Join-Path $stageRoot "gradle-out.log"
$errLog = Join-Path $stageRoot "gradle-err.log"
$p = Start-Process -FilePath $exe -ArgumentList $gradleArgs -WorkingDirectory $stage -RedirectStandardOutput $outLog -RedirectStandardError $errLog -PassThru -Wait
Get-Content $outLog -Encoding UTF8
if (Test-Path $errLog) { Get-Content $errLog -Encoding UTF8 }
Write-Output ("BUILD_EXIT=" + $p.ExitCode)
if ($p.ExitCode -ne 0) { exit $p.ExitCode }

$apk = Join-Path $stage "app\build\outputs\apk\release\app-release.apk"
if (Test-Path $apk) {
    $destDir = Join-Path $projectRoot "build-output"
    New-Item -ItemType Directory -Force -Path $destDir | Out-Null
    $name = if ($NoEmbeddedToken) { "pushgo-v1.2.2-public.apk" } else { "pushgo-v1.2.2.apk" }
    $dest = Join-Path $destDir $name
    Copy-Item $apk $dest -Force
    Write-Output ("APK=" + $dest)
}
