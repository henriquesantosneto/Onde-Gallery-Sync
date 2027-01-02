# Miniaturas, cache e downloads

## Pipeline de miniatura (`ensureThumbnailCached`)

Ordem em `ensureThumbnailCachedOnIo`:

1. Já existe em `cache/thumbs/` → retorna.
2. **URI local** (MediaStore) → decode imagem ou frame de vídeo (`VideoThumbnailHelper`).
3. **Original em cache** (`cachedFilePath`) → gera miniatura localmente.
4. **Nuvem**, se estiver online e o modo usar API (`ONEDRIVE_GRAPH` ou `DROPBOX`):
   - OneDrive: `downloadThumbnailToFile` (large, fallback medium). Se falhar e for imagem: `downloadImagePrefixForThumbnail` (Range 0–2 MiB) + decode. Vídeo tenta pôster e quadro.
   - Dropbox: `files/get_thumbnail_v2`. Se falhar, lê um prefixo de até 2 MiB. Vídeo sem miniatura tenta um quadro a partir do começo do arquivo.
5. Commit via `MediaCacheRepository.commitThumbnail` → dispara `onThumbnailCommitted`.
6. Vídeo que falha 5 vezes não ganha o ícone nesse sync. Fica esperando o **próximo sync agendado**, que tenta mais **3** vezes (`THUMB_VIDEO_SCHEDULED_RETRY_ATTEMPTS`). Se ainda não houver quadro, a grade mostra o ícone de sem miniatura. **Checagem completa da galeria** apaga esse ícone e tenta de novo. HTTP 406, HTTP 416 e “Graph não listou miniatura utilizável” não entram em **Erros**.
7. O mesmo commit grava uma cópia menor em `cache/thumbs_grid/` (lado máximo **512 px**, JPEG **80%**). A grade lê esse arquivo. A foto aberta continua no JPEG de **1280 px** em `cache/thumbs/`. A visibilidade do item só na nuvem continua exigindo o arquivo de `cache/thumbs/`. Foto ou vídeo no aparelho entra na grade com a miniatura do MediaStore.

Parâmetros de qualidade local:

- Lado máximo **1280 px**, JPEG **88%** (`THUMB_CACHE_MAX_SIDE_PX`, `THUMB_CACHE_JPEG_QUALITY`).
- Grade: **512 px**, JPEG **80%** (`GalleryThumbnailEncodePolicy.GRID_MAX_SIDE_PX`). Biblioteca que ainda só tem o JPEG grande gera o arquivo da grade na primeira leitura da célula, sem tirar o item da tela.

## Miniaturas locais antes da validação

No sync bidirecional, cada arquivo do aparelho é fechado de uma vez, no passo **Indexando arquivos do aparelho…**, antes de validar conta, rede, Wi‑Fi e bateria. O mesmo item lê a data de captura, gera a miniatura e só então sai da fila. O GPS fica no passo final do grupo. Arquivo igual ao índice, com a data já lida e a miniatura pronta, segue sem reabrir o original. O GPS não segura esse pulo. Se a miniatura local ainda faltar, ela é gerada de novo nesse mesmo passo, antes da validação da nuvem. Foto que o BitmapFactory não abre tenta o ImageDecoder. A mídia local não volta depois num passo geral de miniaturas ou de data. O GPS fica no passo final do grupo. A grade mostra o item do aparelho com a miniatura do MediaStore, sem esperar esse JPEG. Na nuvem, cada item só na nuvem também é fechado por vez: registro, data de captura e miniatura. Se a miniatura da nuvem ainda faltar, ela é gerada de novo no mesmo passo **Indexando arquivos da nuvem…**, antes de Finalizando.

## Prefetch pós-sync

`prefetchMissingThumbnails`:

| Parâmetro | Valor |
|-----------|--------|
| Itens por leva | 512 |
| Paralelismo | automático: **16** com o app minimizado se o celular estiver folgado; **8** nos demais casos. Com a tela de sincronismo aberta, sobe para **16** na hora, inclusive o arquivo que já esperava, e não desce. Fora dela, uso da galeria, rolagem e foto aberta não baixam. Calor e a thread principal parada descem o teto. O 16 é o teto desse reforço de recurso |
| Máx. fotos locais na leva depois do sync | 1.200 |
| Máx. itens só na nuvem nessa leva | 400 |
| Continuação em segundo plano | levas de 800, algumas passagens |

Os envios e o índice encerram `isRunning` e o status de sync volta ao **IDLE**; o prefetch segue em levas curtas e silenciosas, inclusive com a tela Sync aberta. **`isSyncBusy` fica livre** e **Sincronizar agora** pode iniciar. O prefetch automático não pega o próximo arquivo enquanto a galeria ainda carrega, ou enquanto há rolagem, toque recente ou foto aberta. Retoma quando não há mais o que carregar e a pessoa está sem interagir. As miniaturas da janela visível e as capas sob demanda seguem. Com a **galeria aberta, já carregada e sem interação**, as miniaturas que faltam — inclusive as só na nuvem — começam depois que a grade fica usável (`GALLERY_OPEN_THUMB_*`), sem esperar a varredura de capas e sem varrer o índice antes da primeira pintura. Cada leva avisa a grade para o item entrar assim que o JPEG existe. O toque em **Sincronizar agora** interrompe essa continuação. Enquanto a leva atual ainda segura a vez, a tela Sync mostra o passo das miniaturas, a contagem e a fila. O sync começa quando essa etapa solta.

O app continua até não faltar miniatura. A notificação e o status mostram o total que faltava no início, e a contagem segue somando até o fim. O paralelo segue recursos e temperatura. Uso da galeria, rolagem e foto aberta não baixam o número de arquivos ao mesmo tempo. A grade lê a miniatura do MediaStore no aparelho, inclusive na rolagem, e a miniatura já salva na nuvem. Item só na nuvem só entra quando essa miniatura já está gravada.

### UI durante prefetch

- Fase `PREFETCH_THUMBNAILS`, headline *“Completando cache da galeria…”*. O detalhe mostra a contagem e **até N em paralelo**, com o N do ritmo atual. Se o celular aquecer, ou a thread principal ficar parada, esse N desce junto com o teto. O processador alto deste app, sozinho, não baixa o N. Sem calor e com a tela respondendo, o N sobe de novo. A leva em curso acompanha esse N, sem ficar presa no valor do início.
- **`activeItems`**: transferências em andamento (lista backing + throttle de progresso 280 ms).
- **`runQueue`**: itens da leva atual. A tela Sync mostra no máximo 48 linhas de miniatura (`THUMB_RUN_QUEUE_UI_CAP`); o contador usa o total.

### Anti-travamento (histórico de bugs)

- Progresso não lê/escreve `StateFlow` na IO thread para lista ativa — **backing list** + publish coalescido.
- Refresh de galeria durante o prefetch em massa a cada **20 s** (`GALLERY_DISPLAY_REFRESH_DURING_PREFETCH_MS`), não a cada miniatura. Fora disso, o agrupamento é **2 s**.
- O paralelo do sync não baixa com a galeria aberta, a rolagem ou a foto aberta. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive quem já esperava. Fora dela, calor e a thread principal parada descem o teto.
- Timeouts HTTP no Graph e no Dropbox.

## Originais completos

- **Sob demanda** ao abrir detalhe ou botão explícito.
- `downloadOriginalOnDemand` / `recallOriginalToDevice` — não faz parte do prefetch em massa.
- Caminho salvo em `cachedFilePath` na entidade.

## Coil / grade

- `GalleryThumbnailImage` resolve modelo via `GalleryThumbnailModels` + opcionalmente `ensureThumbnailCached` ao compor célula.
- Vídeos: `VideoFrameDecoder` registrado na Application.

## Capas de álbum

- `ensureAlbumCoverThumbnails()` antes do prefetch geral — uma thumb prioritária por álbum (pastas + lugares).
- `AlbumCoverThumbnailPlanner` escolhe candidato que já pode gerar thumb.

## Armazenamento

Paths relativos ao cache interno do app (não expostos na galeria do sistema). Liberação de espaço local do **original** é política separada ([DELETES_AND_SPACE.md](DELETES_AND_SPACE.md)).

- **`cache/thumbs/`** — JPEG de até 1280 px. Libera o item só na nuvem e serve a foto aberta. No aparelho, a grade pode pintar antes a miniatura do MediaStore.
- **`cache/thumbs_grid/`** — JPEG de até 512 px para a célula. Apagar ou limpar a miniatura também apaga este arquivo. Se esse arquivo não abrir, a grade lê de novo o JPEG de 1280 px.

## Constantes relacionadas

Ver tabela completa em [CONFIGURATION_REFERENCE.md](CONFIGURATION_REFERENCE.md).
