param([switch]$GrantRuntimePermissions)
$ErrorActionPreference = "Stop"
$adb = Get-Command adb.exe -ErrorAction SilentlyContinue
if ($adb) { $adbExe = $adb.Source } else { $adbExe = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe" }
if (-not (Test-Path $adbExe)) { throw "adb not found" }
$proj = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$apk = Join-Path $proj "build-output\pushgo-v1.2.2.apk"
if (-not (Test-Path $apk)) { throw "APK not found: $apk" }
$devices = & $adbExe devices
$devices
$online = $devices | Select-String -Pattern "\s+device$" -Quiet
if (-not $online) {
    Write-Output "未检测到已连接的 Android 设备。请开启手机 USB 调试并授权这台电脑后重试；也可直接把 APK 传到手机安装。"
    exit 1
}
$adbArgs = @("install", "-r")
if ($GrantRuntimePermissions) { $adbArgs += "-g" }
$adbArgs += $apk
& $adbExe @adbArgs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $adbExe shell monkey -p com.jrafina.pushassistant -c android.intent.category.LAUNCHER 1
Write-Output "安装完成并已打开 App。首次使用请授予通知权限、按提示开启电池白名单与厂商自启动，并添加控制中心磁贴。"
