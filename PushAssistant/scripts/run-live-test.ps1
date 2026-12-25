param([string]$SecretsPath = "")
$ErrorActionPreference = "Stop"
$proj = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$ws = (Resolve-Path (Join-Path $proj "..")).Path
if ($SecretsPath -eq "") { $SecretsPath = Join-Path $ws ".secrets\push-server.json" }
$out = Join-Path $env:TEMP "push-ws-live-test-classes"
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path $out | Out-Null
$wsClient = Join-Path $proj "app\src\main\java\com\jrafina\pushassistant\net\WsClient.java"
$testSrc = Join-Path $proj "tools\WsClientLiveTest.java"
$javac = Join-Path $env:JAVA_HOME "bin\javac.exe"
$java = Join-Path $env:JAVA_HOME "bin\java.exe"
& $javac --release 8 -encoding UTF-8 -d $out $wsClient $testSrc
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $java "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" -cp $out WsClientLiveTest $SecretsPath
exit $LASTEXITCODE
