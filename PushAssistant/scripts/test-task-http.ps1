$ErrorActionPreference = "Stop"
$wsRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$out = Join-Path $env:TEMP "push-httpjson-live-test"
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path $out | Out-Null
$base = Join-Path $wsRoot "PushAssistant\app\src\main\java\com\jrafina\pushassistant"
& (Join-Path $env:JAVA_HOME "bin\javac.exe") --release 8 -encoding UTF-8 -d $out (Join-Path $base "HttpJson.java") (Join-Path $base "net\WsClient.java") (Join-Path $wsRoot "PushAssistant\tools\HttpJsonLiveTest.java")
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $env:JAVA_HOME "bin\java.exe") "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" -cp $out com.jrafina.pushassistant.HttpJsonLiveTest (Join-Path $wsRoot ".secrets\push-server.json")
exit $LASTEXITCODE
