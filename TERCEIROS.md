# Código e bibliotecas de terceiros

O LanCam é distribuído sob a GPL-3.0-ou-posterior (arquivo `LICENSE`). Tudo abaixo tem licença
compatível com ela. Conferido em 08/12/2026 pelos cabeçalhos e pelos arquivos POM das bibliotecas.

## App Android

| Componente | Uso | Licença |
|---|---|---|
| [RootEncoder](https://github.com/pedroSG94/RootEncoder) 2.8.2, módulos `common` e `srt` | envio SRT; código incluído em `android/vendor/rootencoder`, **com uma alteração** (`ALTERACOES.md`) | Apache 2.0 |
| AndroidX Media3 (muxer) e Annotation | gravação em MP4 | Apache 2.0 |
| Ktor (network) | rede do SRT | Apache 2.0 |
| Kotlin e kotlinx (coroutines e outras) | linguagem | Apache 2.0 |
| Guava (parte usada pelo Media3) | utilitários | Apache 2.0 |
| SLF4J API (usada pelo Ktor) | registro | MIT |
| [ZXing](https://github.com/zxing/zxing) core 3.5.3 | leitura do QR de pareamento | Apache 2.0 |
| Ícones do Material Design (Google) | botões | Apache 2.0 |
| Gradle Wrapper | compilação | Apache 2.0 |

O texto da Apache 2.0 está em `android/vendor/rootencoder/LICENSE.txt`.

## Plugin do OBS

O plugin inclui o [QR Code generator](https://github.com/nayuki/QR-Code-generator) 1.8.0, de Project
Nayuki (licença MIT, no cabeçalho dos arquivos em `obs-plugin/vendor/qrcodegen`), sem alterações.

Não leva cópia das bibliotecas abaixo: usa as que já vêm com o OBS Studio.

| Componente | Licença |
|---|---|
| libobs ([OBS Studio](https://github.com/obsproject/obs-studio)) | GPL 2.0 ou posterior |
| FFmpeg (`libavcodec`, `libavutil`) | LGPL 2.1 ou posterior (a versão distribuída pelo OBS pode incluir partes GPL) |

## Só ideias

A lista em `docs/ideias-moblin.md` veio do README do [Moblin](https://github.com/eerimoq/moblin), e a
forma de reduzir o atraso no OBS foi estudada no plugin público do DroidCam. Nenhum código deles foi
copiado.
