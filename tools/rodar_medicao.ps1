# Roda um medidor no PC e toca em Iniciar no celular conectado por USB.
# Uso: rodar_medicao.ps1 [-Medidor medir_atraso.py] [-Segundos 20] [-Extras '--ei buffer_ms 20']
param([string]$Medidor = 'medir_atraso.py', [int]$Segundos = 20, [string]$Extras = '')

$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$env:PYTHONIOENCODING = 'utf-8'
if (Get-NetUDPEndpoint -LocalPort 9000, 9001 -ErrorAction SilentlyContinue) {
    Write-Output 'Porta 9000 ou 9001 ocupada (feche o OBS).'; exit 1
}

$saida = [IO.Path]::GetTempFileName(); $erros = [IO.Path]::GetTempFileName()
$processo = Start-Process python -ArgumentList "-u `"$PSScriptRoot\$Medidor`" $Segundos" `
    -PassThru -WindowStyle Hidden -RedirectStandardOutput $saida -RedirectStandardError $erros

& $adb shell am force-stop br.pontecam
& $adb logcat -c
& $adb shell "am start -n br.pontecam/.MainActivity $Extras" | Out-Null
$tela = (& $adb shell "sleep 3; uiautomator dump /sdcard/pc_ui.xml >/dev/null; cat /sdcard/pc_ui.xml; rm /sdcard/pc_ui.xml") -join ''
$botao = [regex]::Match($tela, 'text="(?i:Iniciar)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
if ($botao.Success) {
    $g = $botao.Groups
    & $adb shell input tap (([int]$g[1].Value + [int]$g[3].Value) / 2) (([int]$g[2].Value + [int]$g[4].Value) / 2)
    if (-not $processo.WaitForExit(($Segundos + 40) * 1000)) { taskkill /PID $processo.Id /T /F | Out-Null }
} else {
    Write-Output 'Botão Iniciar não encontrado (tela bloqueada?).'
    taskkill /PID $processo.Id /T /F | Out-Null
}
& $adb shell am force-stop br.pontecam
Get-Content $saida -Encoding UTF8
Get-Content $erros -Encoding UTF8 | Select-Object -First 8
Remove-Item $saida, $erros
