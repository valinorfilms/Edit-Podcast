# Multicam mobile (Android)

O app de corte multicâmera (podcast, YouTube, palestras e eventos) empacotado como aplicativo Android (.apk), com o Capacitor.

## Como o APK é gerado
O GitHub compila o app sozinho a cada envio para o branch `main`, usando o arquivo `.github/workflows/gerar-apk.yml`. Não é preciso instalar Android Studio.

1. Crie um repositório vazio no GitHub (pode ser privado).
2. Envie esta pasta para ele (o Claude pode fazer isso por você).
3. Na aba **Actions**, acompanhe o "Gerar APK" (leva cerca de 5 minutos).
4. Na aba **Releases**, aparece `Multicam-mobile.apk`.

## Instalar no tablet
1. No tablet, abra a página **Releases** do repositório no Chrome e baixe `Multicam-mobile.apk`.
2. Toque no arquivo baixado. Na primeira vez, o Android pede para **permitir instalar apps desta fonte**: permita para o Chrome.
3. Para atualizar depois, é só baixar o APK novo e instalar por cima. Os dados e ajustes continuam.

## Tela inicial e projetos
- **Novo projeto:** nome + estilo (Podcast com velocidade de corte, YouTube, Corporativo, Eventos, Próprio). O editor abre com o estilo pronto, só faltam os arquivos.
- **Projetos:** todos os projetos do tablet, com continuar, abrir, renomear e apagar. O app salva sozinho.
- Estilos de corte: Podcast, YouTube (alterna nas pausas, ~12 s), Palestra e Próprio (guarda a sua última configuração; os outros voltam ao padrão a cada projeto).

## Diferenças em relação à versão web
- **Salvar no aparelho:** abre o "Salvar como" do Android para escolher a pasta (Downloads, Documentos, SSD/pendrive, Drive…) e o nome do XML.
- **Enviar para…:** abre o menu de compartilhar (WhatsApp, Quick Share, Drive, e-mail…).
- Abre em tela cheia, com ícone próprio, e não depende do link do Claude.
- **Projeto salvo:** o app salva sozinho a cada alteração e ao ir para segundo plano. Ao reabrir, o corte e os ajustes voltam; os arquivos de mídia precisam ser escolhidos de novo para ouvir, assistir ou sincronizar.
- **S-Log3 Cine para Rec. 709:** mostra as câmeras no monitor com o LUT oficial da Sony `1_SGamut3CineSLog3_To_LC-709` (só na visualização; no Premiere o LUT continua sendo aplicado na edição).

## Finalização e render
- **4 · Finalização:** marcar início e fim da conversa, vinheta de abertura e encerramento (vídeos escolhidos por você, como o material bruto), lower thirds com formato, cor e duração ajustáveis, prévia no monitor e posição arrastável.
- **5 · Exportar vídeo:** render no tablet em MP4 1080p 25 Mbps (H.264 + AAC 320), com o LUT da Sony nas câmeras. Opção 4K e exportação só do áudio (M4A). O arquivo vai para `Filmes/Multicam`.
- Na primeira vez, o app pede os **arquivos originais** (câmeras e áudios) pelo seletor do Android, para ter acesso a eles durante o render.
- Use o **teste rápido de 1 minuto** antes do episódio inteiro.
- **Tela bloqueada:** análise, sincronização e render continuam com a tela bloqueada (serviço em primeiro plano com notificação de progresso). Em tablets Samsung, deixe o app em Configurações › Bateria › "Sem restrições".

## Mudar o app
O app inteiro está em `www/index.html`. Depois de alterar, envie para o GitHub e um APK novo é gerado.

## Compilar no PC (alternativa)
Com Node 22, JDK 21 e Android Studio instalados:
```
npm ci
npx cap sync android
npx cap open android   # abre no Android Studio: Build > Build APK
```
