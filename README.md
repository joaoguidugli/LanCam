# LanCam

> Nome anterior: PonteCam. Por dentro seguem os nomes antigos (pacote `br.pontecam`, `pontecam.dll`,
> identificador da fonte e do SEI), para não perder fonte, ajustes e permissões.

Usar o Moto G86 como câmera do OBS, com app próprio, sem anuidade e com o menor atraso possível.
(Nome provisório.)

## Como usar (versão 0.1)

1. Compilar e instalar: `powershell -ExecutionPolicy Bypass -File tools\compilar.ps1`
2. No PC, responder a hora (para o timecode seguir o relógio do PC):
   `python tools\receptor.py --so-relogio`
3. No OBS, adicionar uma Fonte de mídia, desmarcar "Arquivo local", entrada
   `srt://0.0.0.0:9000?mode=listener&latency=40000`, formato `mpegts`.
4. No app, informar o IP do PC e tocar em Iniciar.

Resultados em `docs/medicoes.md`; timecode em `docs/protocolo-tempo.md`.

### Com o plugin (recomendado: cerca de 136 ms até o OBS)

1. Instalar o Visual Studio Build Tools com a carga de trabalho C++.
2. Com o OBS fechado: `powershell -ExecutionPolicy Bypass -File obs-plugin\compilar.ps1`
3. No OBS, adicionar a fonte **LanCam (celular)**. Não rodar o `receptor.py` junto.
4. No app, em Ajustes, escolher **Plugin OBS** no seletor de envio e tocar em Iniciar.

**Tally:** borda no celular, **vermelha** quando a fonte está no programa e **verde** quando está só
na prévia do Modo Estúdio. A fonte continua conectada fora do ar.

**Bateria e temperatura:** no alto da tela do celular (âmbar quando aquece ou a bateria acaba) e, no
PC, no painel, nas Propriedades da fonte e no log do OBS. Tally e estado no PC existem só no modo
Plugin OBS.

**Áudio do celular:** em Ajustes, **Enviar áudio do celular ao OBS** (desligado por padrão; pede a
permissão do microfone). A própria fonte LanCam aparece no mixer, com o som já alinhado à imagem;
ajuste fino em Propriedades avançadas de áudio. Dá para ligar e desligar pelo painel depois que a
permissão foi concedida. Só no modo Plugin OBS.

**Gravar no celular:** botão **Gravar**, ou **Controles → Gravar no celular** no painel. Funciona com
ou sem transmissão e continua se a rede cair. Os arquivos ficam em `Movies/LanCam`, em MP4
fragmentado (o mesmo vídeo do envio, com AAC 320 kbps): se o app cair, perdem-se só os últimos
segundos. O nome leva a câmera, a data e o timecode do primeiro quadro, por exemplo
`LanCam_cam1_2026-12-08_TC20-16-32-04.mp4`. A tela mostra quantos minutos ainda cabem. Trocar de
lente com outra câmera, de resolução ou sair do app encerra o arquivo.

**Painel das câmeras no OBS:** menu **Painéis** (Docks) → **Painéis de navegador personalizados**;
nome `LanCam`, endereço `http://127.0.0.1:9020`. Mostra uma ficha por fonte: tally, atraso no
celular e até o OBS, bateria, temperatura e qualidade. Em **Controles** dá para mudar de longe lente,
exposição, branco, foco, estabilização, lanterna e tela preta. Iniciar e Parar continuam só no
celular.

Protocolo em `docs/protocolo-video.md`.

**Iniciar pelo OBS:** no modo plugin, o app aberto fica **em espera**, ligado ao plugin sem mandar
imagem; o painel tem **Iniciar transmissão** e **Parar transmissão**. Se a rede cair ou o OBS fechar, o
envio volta sozinho. O app precisa estar na frente, com a tela desbloqueada (a **Tela preta** poupa
bateria). Em **Ajustes → Iniciar sozinho ao abrir o app**, basta abrir o app para transmitir. Se o IP do
PC mudar, é preciso corrigir no celular.

**Baixo atraso:** em **Ajustes**, ou em **Controles** no painel. Tira cerca de 33 ms em 4K30, mas a
imagem fica com mais contraste e menos detalhe fino. Vem desligado e só aparece em aparelhos com o
modo (testado no G86), na câmera traseira a 30 fps. Ligar ou desligar reabre a câmera; se estiver
gravando, começa um arquivo novo.
## Problemas em outros celulares

Em **Ajustes**, ligar **Registro de problemas**, repetir o que deu errado e tocar em
**Compartilhar registro**. O arquivo (também salvo em `Download/LanCam`) leva o diagnóstico do
aparelho, os eventos e os erros; não tem imagem nem áudio, mas tem o IP do PC. Se o app fechar
sozinho, na abertura seguinte ele salva um `pontecam-falha-….txt` na mesma pasta, mesmo com o
registro desligado.

**Vários celulares:** cada um recebe um número no campo "Câmera nº" do app, e no OBS há uma fonte
LanCam por celular com o mesmo número (porta 9001 + número). O celular é quem procura o PC, então
o plugin não precisa do IP dele. Testado com um celular só.

**Outros aparelhos (Android 12 ou mais novo):** o app pergunta ao celular o que ele faz e monta a
tela com isso: qualidade (4K30 HEVC de preferência), lentes sem perda e controles de imagem. O botão
**Diagnóstico** mostra o relatório do aparelho, para compartilhar quando algo não aparecer. Só o G86
foi testado.

**App e plugin andam juntos:** o protocolo mudou na versão 2; ao atualizar um, atualize o outro.

**A tela:**

- A **prévia fica sempre ligada**: dá para enquadrar, focar e ajustar antes de entrar no ar. Iniciar
  só começa o envio, sem reabrir a câmera.
- À direita, **Iniciar/Parar**, **Imagem** (controles da câmera) e **Ajustes** (resolução, codec,
  seletor **Plugin OBS | SRT**, IP, bitrate, câmera nº no plugin ou buffer no SRT, e Diagnóstico, que
  recomenda a melhor qualidade).
- **Exposição:** automática; obturador fixo com ISO automático; ISO fixo com obturador automático; ou
  manual. Nos dois do meio, quem ajusta é a própria câmera quando ela oferece isso (Android 16 em
  diante); senão é o app, que mede o brilho escolhido pelo automático e o mantém ajustando só o outro
  valor. O Diagnóstico diz qual dos dois vale no aparelho. O caminho pela câmera ainda não foi
  testado em aparelho nenhum (o G86 não o oferece). As travas de exposição e de branco começam
  desligadas sempre que o app é aberto. O que foi testado está em `docs/qa.md`.
- À esquerda, **Grade** de enquadramento e **Tela preta** (cobre a prévia e baixa o brilho, sem parar
  o envio; dois toques para voltar).
- **Tocar na imagem** foca naquele ponto e trava; **toque longo** volta ao automático. Se a câmera não
  conseguir focar ali, o app volta sozinho ao automático.
- Durante o envio os botões somem depois de 6 s; o primeiro toque só os traz de volta.

Nada disso aparece no vídeo enviado. Ideias de recursos em `docs/ideias-moblin.md`.

## Requisitos

- 3840x2160 a 30 fps, HEVC por hardware.
- Cabo de rede (hub USB-C com Ethernet e energia) ou Wi-Fi 5 GHz.
- Bitrate ajustável: começar em 40 Mbps no cabo e 25-35 no Wi-Fi.
- Menor latência possível.

## Latência

O pedido inicial foi 20-40 ms. Da lente até o OBS isso não deve ser possível a 30 fps:
um quadro sozinho já dura 33 ms. Estimativas, ainda **não medidas** no G86:

| Etapa | Estimativa |
|---|---|
| Sensor e processamento da câmera | 40-80 ms |
| Codificação HEVC | 15-35 ms |
| Rede por cabo | menos de 5 ms |
| Decodificação no PC | 5-15 ms |
| Composição e tela do OBS | 17-50 ms |

Metas: **máxima qualidade e mínimo atraso**, sem teto fixo. Os números abaixo são o primeiro
marco, não o ponto de parada.

- Atraso: reduzir etapa por etapa, medindo cada mudança. Primeiro marco: até 50 ms do
  codificador ao PC e menos de 120 ms da lente à tela.
- Qualidade: o maior bitrate que o G86 sustentar sem perder quadros nem reduzir o desempenho
  por calor. O codificador do G86 é só 8 bits (ver `docs/g86-capacidades.md`).
- Modo adotado: **4K30**. O atraso é reduzido dentro dele; 1080p60 fica como opção futura.

Atraso constante se compensa no áudio do OBS, para manter a boca sincronizada.

> **Prioridade para reduzir o atraso:** os próximos ajustes têm de atacar a **câmera e o
> codificador**, não só a rede. Linha de base da versão 0.1: 93 ms da exposição ao quadro
> codificado e 116 ms dali até chegar ao PC (`docs/medicoes.md`).

> **Regra:** reduzir o atraso **sem mexer na qualidade da imagem** (nada de trocar resolução,
> bitrate, redução de ruído, nitidez ou exposição para ganhar milissegundos).

## Próximos passos

1. **Feito (0.1):** plugin do OBS (envio direto, decodificação por hardware com baixo atraso,
   exibição sem fila, timecode no log). A conferir: sincronia automática do áudio.
2. **Em seguida:** reduzir o tempo da **câmera** (cerca de 89 ms, a maior parcela que sobra),
   sem mexer na qualidade da imagem.

## Arquitetura

- `android/`: app em Kotlin (Camera2 + MediaCodec em modo de baixa latência).
- `obs-plugin/`: fonte do OBS e painel das câmeras.
- `docs/`: medições e decisões.

## Fases

1. **Validar o aparelho:** resoluções e fps liberados para apps de terceiros (scrcpy).
2. **Básico:** app envia 4K30 HEVC por SRT para a Fonte de mídia do OBS. Medir o atraso.
3. **Baixa latência:** transporte UDP próprio e plugin do OBS, sem buffer de reprodução.
4. **Ajustes:** controles de foco, exposição, balanço de branco, bitrate; aquecimento em gravação longa.

## Ambiente (verificado em 08/12/2026)

- Presentes: Git, Java, OBS Studio, Visual Studio (pasta), FFmpeg.
- Android Studio e SDK instalados (`%LOCALAPPDATA%\Android\Sdk`: platform 37, build-tools 36.0.0).
- CMake não está no PATH (só na fase 3).

## Licença

Copyright (C) 2026 joaoguidugli. Software livre sob a [GNU GPL versão 3 ou posterior](LICENSE), sem
qualquer garantia. Componentes de terceiros: [TERCEIROS.md](TERCEIROS.md).
