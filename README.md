# LanCam

Use um celular Android como câmera do OBS pela rede local, em até 4K, com baixo atraso, tally e
controle pelo PC. Sem conta, sem assinatura e sem passar pela internet.

São duas partes, que precisam ser atualizadas juntas:

- **App Android**, que capta, codifica e envia (ou grava) a imagem e o som.
- **Plugin do OBS**, que recebe, mostra a fonte e traz um painel para comandar os celulares.

Versão 0.1, em desenvolvimento. Testado com **um** celular (Moto G86 5G, Android 17) e OBS 32.2.1 no
Windows 11.

**Para instalar,** baixe o APK e o ZIP do plugin em
[Releases](https://github.com/joaoguidugli/LanCam/releases).

## O que faz

- Vídeo **4K30** HEVC (ou H.264), 50 Mbps por padrão; 1080p30 e 1080p60 quando o aparelho oferece.
- **Timecode SMPTE em cada quadro**, no relógio do PC.
- **Áudio do celular** no OBS, já alinhado à imagem.
- **Gravação no celular**, com ou sem transmissão.
- **Tally**: borda vermelha no programa, verde na prévia do Modo Estúdio.
- **Painel no OBS**: iniciar e parar, estado do aparelho e controles de imagem.
- Volta sozinho depois de queda de rede ou do OBS.

## Requisitos

- Celular com **Android 12 ou mais novo**. Não há versão para iPhone.
- PC com **Windows 64 bits** e OBS Studio. O plugin não funciona em Mac nem em Linux.
- Os dois na mesma rede: Wi-Fi de 5 GHz ou cabo (hub USB-C com Ethernet e energia).

## Instalação

Ainda não há versão pronta para baixar; compila-se do código.

**App** (precisa do Android Studio com SDK 37 e do celular com depuração USB):

```powershell
powershell -ExecutionPolicy Bypass -File tools\compilar.ps1
```

**Plugin** (precisa do Git e do Visual Studio Build Tools com C++; feche o OBS antes):

```powershell
powershell -ExecutionPolicy Bypass -File obs-plugin\compilar.ps1
```

Na primeira vez, o script baixa os cabeçalhos do OBS e as bibliotecas do FFmpeg.

**ZIP do plugin para distribuir:** `tools\empacotar_plugin.ps1` gera em `dist\` um ZIP com a DLL,
as instruções ([LEIA-ME.txt](obs-plugin/LEIA-ME.txt)) e a licença.

**APK para distribuir**, assinado com a sua chave: `tools\assinar_apk.ps1`. Sem chave, ele mostra como
criar uma. O APK assinado não instala por cima do compilado para testes: desinstale antes.

## Primeiro uso

1. No OBS, adicione a fonte **LanCam (celular)**.
2. No OBS, abra **Docas → Docas de navegador personalizadas** e crie uma com o nome `LanCam` e o
   endereço `http://127.0.0.1:9020`.
3. No painel do OBS, clique em **Parear celular (QR)**.
4. No app, em **Ajustes**, toque em **Ler QR do OBS** e aponte para a tela (o envio **Plugin OBS** já vem
   escolhido).
   Isso preenche o IP do PC, o número da câmera e o código de pareamento.
5. Toque em **Iniciar** no celular, ou clique em **Iniciar transmissão** no painel.

Sem a leitura do QR, dá para digitar o IP e o código, que aparece nas **Propriedades** da fonte. Se o IP
do PC mudar, basta ler o QR de novo.

Se não conectar, confira se o firewall do Windows permite o OBS em redes privadas.

## Segurança

Use em **redes de confiança**. O código de pareamento impede que outros aparelhos da rede mandem imagem
para o seu OBS ou comandem o seu celular, mas **vídeo e áudio não são criptografados**: quem conseguir
interceptar a rede pode vê-los, e outro aparelho nela pode atrapalhar a conexão. No modo SRT não há pareamento. Se o código vazar, gere outro nas
Propriedades da fonte. No Windows, deixe a rede marcada como Privada.

## No celular

A prévia fica sempre ligada: dá para enquadrar, focar e ajustar antes de entrar no ar. Nada da tela
aparece no vídeo.

| Onde | O que há |
|---|---|
| Direita | **Iniciar/Parar**, **Gravar**, **Imagem** e **Ajustes** |
| Esquerda | **Grade** e **Tela preta** (baixa o brilho sem parar o envio; dois toques para voltar) |
| Imagem | exposição (automática, obturador fixo, ISO fixo ou manual), branco, foco, estabilização, lanterna |
| Toque na imagem | foca e trava no ponto; toque longo volta ao automático |
| Ajustes | resolução, codec, envio, IP, bitrate, número da câmera, áudio, início automático, diagnóstico e registro |

Durante o envio os botões somem depois de 6 s; o primeiro toque só os traz de volta.

**Espera e início pelo PC.** Com o app aberto, o celular fica ligado ao plugin sem mandar imagem, e o
painel pode iniciar a transmissão. O app precisa estar na frente, com a tela desbloqueada. Com
**Iniciar sozinho ao abrir o app**, basta abri-lo.

**Baixo atraso** (em Ajustes ou no painel). Tira cerca de 33 ms em 4K30, mas a imagem fica com mais
contraste e menos detalhe fino. Vem desligado e só aparece na câmera traseira a 30 fps de aparelhos que
têm o modo (visto no G86, com chip MediaTek).

**Áudio.** Desligado por padrão; ligue em Ajustes e conceda a permissão do microfone. A fonte LanCam
passa a aparecer no mixer do OBS.

**Gravação.** Botão **Gravar** ou painel. Os arquivos ficam em `Movies/LanCam`, em MP4 fragmentado (o
mesmo vídeo do envio, com AAC 320 kbps): se o app cair, perdem-se só os últimos segundos. O nome leva a
câmera, a data e o timecode do primeiro quadro, como `LanCam_cam1_2026-12-08_TC20-16-32-04.mp4`. A 4K
são cerca de 22 GB por hora. Trocar de resolução, de câmera ou sair do app encerra o arquivo.

## No painel do OBS

Uma ficha por fonte, com tally, atraso no celular e até o OBS, bateria, temperatura, qualidade, áudio e
gravação, além do botão de iniciar e parar. Em **Controles**: lente, baixo atraso, tela preta,
gravação, imagem e áudio. Resolução, codec e bitrate só se mudam no celular. O painel responde apenas
ao próprio PC.

**Vários celulares:** dê a cada um um número em **Câmera nº** (1 a 8) e crie uma fonte com o mesmo
número. Ainda não testado com mais de um.

## Sincronia com uma mesa de som

Para o áudio de uma mesa ou interface (por exemplo, as entradas 1-2 de uma Behringer XR18) bater com
uma ou várias câmeras:

1. No OBS, adicione a mesa como fonte (**Captura de entrada de áudio**).
2. No painel LanCam, em **Sincronia de áudio**, marque as câmeras e as entradas de áudio e clique em
   **Ligar sincronia**.
3. Num celular, ligue o áudio (nos **Controles** da câmera ou em Ajustes) e inicie a transmissão. Ele
   precisa ouvir o mesmo som que a mesa.
4. Na entrada de áudio, clique em **Calibrar** e fale ou bata palmas por 10 segundos.
5. Silencie a fonte LanCam no mixer: o som que vai ao ar é o da mesa.

Com a sincronia ligada, as câmeras marcadas são mostradas **180 ms** depois da captura (ajustável), por
isso ficam alinhadas entre si, dentro de um quadro. Esse atraso é maior que o normal: é o preço da
sincronia. O painel mostra em quanto tempo cada câmera chega e quanto cada entrada está sendo atrasada.

A calibração vale enquanto a mesa e o buffer do driver não mudarem. Sem celular por perto, ajuste com os
botões de **+** e **−**, conferindo com uma palma gravada.

## Atraso medido

Em 4K30 HEVC, por Wi-Fi, da captura até o OBS: cerca de **125 a 140 ms**, ou **90 a 105 ms** com baixo
atraso. Não inclui a tela do monitor.

Regra do projeto: reduzir o atraso **sem piorar a imagem por padrão**. O que troca qualidade por tempo
é opcional.

## Sem o plugin (SRT)

Também envia por SRT para uma **Fonte de mídia** do OBS, com mais atraso e sem tally, painel nem áudio.

1. No PC, responda a hora para o timecode: `python tools\receptor.py --so-relogio`
2. Na Fonte de mídia, desmarque "Arquivo local"; entrada
   `srt://0.0.0.0:9000?mode=listener&latency=40000`, formato `mpegts`.
3. No app, em Ajustes, troque o envio para **SRT**, informe o IP e toque em **Iniciar**.

## Se algo der errado

Em **Ajustes**, ligue **Registro de problemas**, repita o erro e toque em **Compartilhar registro**. O
arquivo (também em `Download/LanCam`) leva o diagnóstico do aparelho, os eventos e os erros; não tem
imagem nem áudio, mas tem o IP do PC. Se o app fechar sozinho, ele salva um `lancam-falha-….txt` na
mesma pasta na abertura seguinte.

O botão **Diagnóstico** mostra o que o aparelho oferece; o app monta a tela a partir disso.

## O que falta

- Testar em outros aparelhos, com vários celulares e em uso longo (calor, bateria e som).
- Um instalador para o plugin (hoje é um ZIP para copiar).
- Testar a sincronia com a mesa de som em uso real e com várias câmeras.

## Código

| Pasta | Conteúdo |
|---|---|
| `android/` | app em Kotlin (Camera2 e MediaCodec) |
| `obs-plugin/` | fonte do OBS e painel, em C++ |
| `tools/` | compilação, assinatura e medidores |

## Licença

Copyright (C) 2026 joaoguidugli. Software livre sob a [GNU GPL versão 3 ou posterior](LICENSE), sem
qualquer garantia. Componentes de terceiros: [TERCEIROS.md](TERCEIROS.md).
