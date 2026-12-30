# Replay 30s

Gravador de tela leve, feito para celular fraco (pensado para o **Moto G20, 4 GB de RAM**).

Ele **não grava um arquivo o tempo todo**. Em vez disso, mantém continuamente só os
**últimos 30 segundos** codificados na memória (buffer circular). Quando algo legal
acontece no jogo, você toca na **bolinha flutuante** e ele salva esses últimos 30
segundos na galeria (`Filmes/Replay30`), sem recodificar o vídeo — por isso é rápido
e pesa pouco.

## Recursos

- Replay contínuo de **30 segundos** (ex.: começou aos 8s, clicou aos 38s, salva de 8 a 38;
  clicou de novo aos 39s, salva de 9 a 39).
- Resoluções: **480p, 720p e 1080p** (nunca amplia além da tela do celular).
- Bitrate: **2, 4, 6 ou 8 Mbps** (padrão recomendado no Moto G20: 720p + 4 Mbps, 30 fps).
- Áudio: **interno**, **microfone** ou **os dois juntos**.
- Bolinha flutuante: **toque** salva os últimos 30s, **segurar** para, **arrastar** move.
- Sem bibliotecas pesadas: Kotlin puro, codificação por hardware (MediaCodec),
  buffer de ~15 MB de RAM a 4 Mbps.

## Como baixar o APK

O APK é gerado automaticamente pelo GitHub Actions a cada envio para a branch `main`
e publicado na release **`latest`** deste repositório. Baixe o `Replay30.apk` e instale.

## Como usar

1. Abra o app, escolha resolução/bitrate/áudio e toque em **Iniciar replay de 30s**.
2. Permita a bolinha flutuante, o áudio e a captura de tela.
3. Jogue normalmente.
4. Toque na bolinha vermelha para salvar os últimos 30 segundos na galeria.
5. Segure a bolinha para parar.

## Limitações conhecidas

- Alguns jogos/apps bloqueiam o áudio interno ou a captura de tela (DRM). Nesses casos
  o clipe pode sair sem som interno ou com tela preta — é uma limitação do Android/app.
- O Android pede a permissão de captura de tela a cada início de sessão.
- É um APK de depuração (debug), ideal para uso pessoal e testes.
