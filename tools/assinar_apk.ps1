# Gera o APK de distribuicao em dist\ e o assina com a sua chave.
# A senha e pedida na hora pelo apksigner: nao fica gravada em lugar nenhum.
# Uso: assinar_apk.ps1 [-Chave caminho\da\chave.jks]
param([string]$Chave = "$env:USERPROFILE\lancam.jks")
$ErrorActionPreference = 'Stop'

$raiz = Split-Path $PSScriptRoot
$android = "$raiz\android"
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"
if (-not (Test-Path $Chave)) {
    Write-Output "Chave nao encontrada em $Chave. Crie uma vez com:"
    Write-Output "& `"$env:JAVA_HOME\bin\keytool.exe`" -genkeypair -keystore `"$Chave`" -alias lancam -keyalg RSA -keysize 4096 -validity 10000"
    exit 1
}
# Sem isto o Gradle falha neste PC com "Unable to establish loopback connection".
$tmp = "$env:USERPROFILE\Tools\gradle\tmp"
New-Item -ItemType Directory -Force $tmp | Out-Null
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=$tmp"

$ErrorActionPreference = 'Continue'
& "$android\gradlew.bat" -p $android --console=plain --no-daemon -q "-Pkotlin.compiler.execution.strategy=in-process" assembleRelease
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$versao = [regex]::Match((Get-Content "$android\app\build.gradle.kts" -Raw), 'versionName = "([^"]+)"').Groups[1].Value
$apksigner = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools\*\apksigner.bat" |
    Sort-Object { [version]($_.Directory.Name -replace '-.*$') } | Select-Object -Last 1
New-Item -ItemType Directory -Force "$raiz\dist" | Out-Null
$saida = "$raiz\dist\LanCam-$versao.apk"

& $apksigner.FullName sign --ks $Chave --ks-key-alias lancam --out $saida "$android\app\build\outputs\apk\release\app-release-unsigned.apk"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $apksigner.FullName verify $saida
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Output "APK assinado: $saida"
