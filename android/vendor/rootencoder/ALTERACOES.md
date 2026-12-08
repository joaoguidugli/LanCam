# RootEncoder 2.8.2 (módulos `common` e `srt`)

Origem: https://github.com/pedroSG94/RootEncoder, tag 2.8.2, commit dffd957. Licença Apache 2.0.

Alteração: `com/pedro/common/nal/NalReader.kt` deixa de descartar o SEI de prefixo do HEVC (tipo 39) e o SEI do H.264 (tipo 6), onde vão o
timecode SMPTE e a hora de captura.
