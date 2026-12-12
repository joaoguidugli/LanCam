# Compila e roda os testes da sincronia (usa o OBS instalado; rode antes o obs-plugin\compilar.ps1,
# que baixa os cabeçalhos).
$ErrorActionPreference = 'Stop'

$raiz = Split-Path $PSScriptRoot
$dev = "$env:USERPROFILE\Tools\obs-dev"
$build = "$raiz\obs-plugin\build\testes"
New-Item -ItemType Directory -Force $build | Out-Null

$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$vs = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
$env:VSCMD_SKIP_SENDTELEMETRY = '1'
$env:PATH += ";$(Split-Path $vswhere)"
cmd /c "`"$vs\VC\Auxiliary\Build\vcvars64.bat`" >nul && set" | ForEach-Object {
    if ($_ -match '^([^=]+)=(.*)$') { Set-Item "env:$($Matches[1])" $Matches[2] }
}

$opcoes = '/nologo', '/O2', '/EHsc', '/std:c++17', '/MD', '/utf-8', '/DNOMINMAX', "/Fo$build\\"
cl @opcoes "$PSScriptRoot\testar_correlacao.cpp" "/Fe$build\correlacao.exe"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
cl @opcoes /I "$raiz\obs-plugin\build" /I "$dev\obs-studio\libobs" /I "$dev\obs-studio\deps\w32-pthreads" /I "$dev\deps\include" `
    "$PSScriptRoot\testar_sincronia.cpp" "/Fe$build\sincronia.exe" /link "$dev\obs.lib" "$dev\deps\lib\avutil.lib"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& "$build\correlacao.exe"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$obs = "$env:ProgramFiles\obs-studio\bin\64bit"
$env:PATH = "$obs;$env:PATH"
Push-Location $obs
try { & "$build\sincronia.exe" "$build\config" } finally { Pop-Location }
exit $LASTEXITCODE
