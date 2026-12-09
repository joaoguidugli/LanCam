# Compila o plugin e monta o ZIP para distribuir em dist\.
$ErrorActionPreference = 'Stop'

$raiz = Split-Path $PSScriptRoot
& "$raiz\obs-plugin\compilar.ps1" -SemInstalar
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$versao = [regex]::Match((Get-Content "$raiz\android\app\build.gradle.kts" -Raw), 'versionName = "([^"]+)"').Groups[1].Value
$dist = "$raiz\dist"
$pasta = "$dist\plugin"
if (Test-Path $pasta) { Remove-Item $pasta -Recurse -Force }
New-Item -ItemType Directory -Force "$pasta\lancam\bin\64bit" | Out-Null
Copy-Item "$raiz\obs-plugin\build\lancam.dll" "$pasta\lancam\bin\64bit"
Copy-Item "$raiz\obs-plugin\LEIA-ME.txt", "$raiz\LICENSE", "$raiz\TERCEIROS.md" $pasta

$zip = "$dist\LanCam-plugin-OBS-$versao-windows.zip"
if (Test-Path $zip) { Remove-Item $zip }
# O Compress-Archive do Windows PowerShell grava os caminhos com "\"; o tar do Windows, com "/".
& "$env:SystemRoot\System32\tar.exe" -a -c -f $zip -C $pasta lancam LEIA-ME.txt LICENSE TERCEIROS.md
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Remove-Item $pasta -Recurse -Force
Write-Output "ZIP do plugin: $zip"
