# Compila o plugin e o instala em %ProgramData%\obs-studio\plugins (OBS 32.2.1).
# -SemInstalar só compila (usado pelo tools\empacotar_plugin.ps1).
# Requer: Visual Studio Build Tools com "Desenvolvimento para desktop com C++".
param([switch]$SemInstalar)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$obsVersion = '32.2.1'
$depsVersion = '2026-07-15'
$depsHash = '6f90e9598fa10cff5ad23cdcfae49b87868c07bf896b02cd464582b4ce2f2ba9'
$obsDll = "$env:ProgramFiles\obs-studio\bin\64bit\obs.dll"
$dev = "$env:USERPROFILE\Tools\obs-dev"
$build = Join-Path $PSScriptRoot 'build'
New-Item -ItemType Directory -Force $dev, $build | Out-Null

$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$vs = if (Test-Path $vswhere) { & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath }
if (-not $vs) { throw 'Compilador C++ não encontrado (instale o Visual Studio Build Tools).' }

# Cabeçalhos do OBS (mesma versão instalada)
if (-not (Test-Path "$dev\obs-studio\libobs\obs.h")) {
    $ErrorActionPreference = 'Continue'
    git clone -q --depth 1 --branch $obsVersion --filter=blob:none --sparse https://github.com/obsproject/obs-studio.git "$dev\obs-studio" 2>$null
    git -C "$dev\obs-studio" sparse-checkout set libobs deps/w32-pthreads 2>$null
    $ErrorActionPreference = 'Stop'
}

# FFmpeg usado pelo OBS (cabeçalhos e .lib)
if (-not (Test-Path "$dev\deps\include\libavcodec\avcodec.h")) {
    $zip = "$dev\windows-deps-$depsVersion-x64.zip"
    Invoke-WebRequest "https://github.com/obsproject/obs-deps/releases/download/$depsVersion/windows-deps-$depsVersion-x64.zip" -OutFile $zip -UseBasicParsing
    if ((Get-FileHash $zip -Algorithm SHA256).Hash -ne $depsHash) { throw 'Hash das dependências não confere.' }
    Expand-Archive $zip -DestinationPath "$dev\deps" -Force
    Remove-Item $zip
}

$env:VSCMD_SKIP_SENDTELEMETRY = '1'
$env:PATH += ";$(Split-Path $vswhere)"  # o vcvars chama o vswhere pelo nome
cmd /c "`"$vs\VC\Auxiliary\Build\vcvars64.bat`" >nul && set" | ForEach-Object {
    if ($_ -match '^([^=]+)=(.*)$') { Set-Item "env:$($Matches[1])" $Matches[2] }
}

# obs.lib a partir das funções exportadas pela obs.dll instalada
if (-not (Test-Path "$dev\obs.lib")) {
    $names = dumpbin /nologo /exports $obsDll | ForEach-Object { if ($_ -match '^\s+\d+\s+[0-9A-F]+\s+[0-9A-F]{8}\s+(\S+)') { $Matches[1] } }
    Set-Content "$dev\obs.def" (@('LIBRARY obs', 'EXPORTS') + $names) -Encoding ASCII
    lib /nologo /def:"$dev\obs.def" /machine:x64 /out:"$dev\obs.lib" | Out-Null
}

# obsconfig.h é gerado pela compilação completa do OBS; para um plugin bastam estes valores.
Set-Content "$build\obsconfig.h" @('#pragma once', '#define OBS_RELEASE_CANDIDATE 0', '#define OBS_BETA 0') -Encoding ASCII

# A página do painel vai dentro da DLL, como bytes (texto literal teria limite de tamanho).
$page = [IO.File]::ReadAllBytes("$PSScriptRoot\painel.html")
Set-Content "$build\painel_html.h" @('#pragma once', 'static const unsigned char PANEL_HTML[] = {', ($page -join ','), '};') -Encoding ASCII

cl /nologo /LD /O2 /EHsc /std:c++17 /MD /utf-8 /DNOMINMAX /DNDEBUG `
    /I "$build" /I "$dev\obs-studio\libobs"/I "$dev\obs-studio\deps\w32-pthreads" /I "$dev\deps\include" `
    "$PSScriptRoot\lancam.cpp" "$PSScriptRoot\vendor\qrcodegen\qrcodegen.cpp" /Fo"$build\\" /Fe"$build\lancam.dll" `
    /link "$dev\obs.lib" "$dev\deps\lib\avcodec.lib" "$dev\deps\lib\avutil.lib" ws2_32.lib bcrypt.lib
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if ($SemInstalar) { return }

if (Get-Process obs64 -ErrorAction SilentlyContinue) { throw 'Feche o OBS para instalar o plugin.' }
$dest = "$env:ProgramData\obs-studio\plugins\lancam\bin\64bit"
New-Item -ItemType Directory -Force $dest | Out-Null
Copy-Item "$build\lancam.dll" $dest -Force
Write-Output "Plugin instalado em $dest"
