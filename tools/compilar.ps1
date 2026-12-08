# Compila o app e instala no celular conectado.
$android = Join-Path $PSScriptRoot '..\android'
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"
# Sem isto o Gradle falha neste PC com "Unable to establish loopback connection".
$tmp = "$env:USERPROFILE\Tools\gradle\tmp"
New-Item -ItemType Directory -Force $tmp | Out-Null
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=$tmp"

& "$android\gradlew.bat" -p $android --console=plain --no-daemon -q "-Pkotlin.compiler.execution.strategy=in-process" assembleDebug
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r "$android\app\build\outputs\apk\debug\app-debug.apk"
