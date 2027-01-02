# Referência de configuração e constantes

Valores implementados no código. A versão atual do app está em `app/build.gradle.kts`.

## Versão do app

Em `app/build.gradle.kts`: `versionName` **0.8.691**, `versionCode` **718**.

## SyncCoordinator

| Constante | Valor | Descrição |
|-----------|-------|-----------|
| `SYNC_WAIT_STATUS_REFRESH_MS` | 400 | Enquanto o sync espera a vez, o status relê o passo e o progresso do trabalho atual |
| `GALLERY_METADATA_DEBOUNCE_MS` | 450 | Debounce do Flow Room → UI, fora do sync. A releitura ocorre quando muda a quantidade, o estado da nuvem, a data de captura ou o GPS |
| `INDEX_STATS_OPEN_DEFER_MS` | 8 000 | Estatísticas do índice esperam a abertura da galeria |
| `GALLERY_METADATA_DEBOUNCE_DURING_SYNC_MS` | 4 000 | Debounce da grade nas etapas de nuvem do sync |
| indexação com miniaturas | 450 | Indexação local, registro só na nuvem, data de captura e o passo final de GPS usam `GALLERY_METADATA_DEBOUNCE_MS` |
| `GALLERY_METADATA_DEBOUNCE_DURING_PREFETCH_MS` | 20 000 | Debounce da grade durante prefetch em massa |
| `GALLERY_DISPLAY_REFRESH_COALESCE_MS` | 2 000 | Refresh da galeria fora do prefetch em massa |
| `GALLERY_DISPLAY_REFRESH_DURING_PREFETCH_MS` | 20 000 | Refresh da galeria durante prefetch em massa |
| `GALLERY_AUTO_SYNC_DELAY_AFTER_USABLE_MS` | 25 000 | Folga após a primeira janela da galeria ficar pintada no cold start, antes do sync automático |
| `GalleryUseSyncPause.INDEX_ROW_DELTA_LIMIT` | 8 | Durante a pausa enquanto a galeria ainda carrega, ou com rolagem, toque ou foto aberta, mudança maior que isso no índice recomeça o sync pelo aparelho |
| `GalleryGridScrollGate.GALLERY_USE_PAUSE_MS` | 120 000 | Pausa dos processos ao lado depois do último toque na galeria ou no álbum. Entrar na galeria começa o contador. Qualquer toque regenera. Enquanto corre, pausam sync automático, **Sincronizar agora**, índice em massa, GPS, miniaturas em massa e a montagem de álbuns que a tela aberta não está esperando. O aviso mostra **Pausado** e o arquivo já aberto não publica percentual. A janela visível segue. A tela do sincronismo continua mostrando o andamento. O primeiro sincronismo, enquanto `lastBidirectionalSyncCompletedAtMs` ainda é 0, não pausa pelo uso |
| `ThumbnailPace.IDLE_AFTER_MS` | 8 000 | Sem toque por esse tempo, o decode da grade parada deixa o ritmo de quem está olhando. Não é o contador da pausa do uso da galeria |
| `GalleryUseSyncPause.INCONSISTENCY_ERROR_LIMIT` | 3 | Erros novos com `lastError` durante essa pausa recomeçam o sync pelo aparelho |
| `GalleryUseSyncPause.POLL_MS` | 500 | Intervalo da conferência do índice e dos erros enquanto o sync espera a galeria |
| `GalleryLargeLibrary.REBUILD_DEFER_ROW_COUNT` | 5 000 | Acima disso, rebuild do catálogo na abertura é em segundo plano |
| `GalleryLargeLibrary.FAST_VISIBLE_FILTER_ROW_COUNT` | 3 000 | Filtro de grade usa flags do índice sem stat em disco |
| `GalleryLargeLibrary.WARM_LOCAL_INDEX_DEFER_MS` | 12 000 | Atraso antes de varrer MediaStore com Room vazio |
| `GalleryLargeLibrary.METADATA_PREVIEW_ROW_COUNT` | 4 000 | Usar SELECT LIMIT antes do índice completo |
| `GalleryLargeLibrary.METADATA_PREVIEW_LIMIT` | 1 500 | Prévia da galeria, sem ordenar a tabela inteira. O índice inteiro segue em páginas, numa leitura só |
| `GALLERY_OPEN_THUMB_BATCH` | 32 | Itens por leva de miniatura com a galeria aberta |
| `GALLERY_OPEN_THUMB_MAX_PER_PASS` | 64 | Máximo por passagem silenciosa com a galeria aberta |
| ritmo da galeria aberta | decode da grade | A rolagem ou a foto aberta decodifica uma miniatura por vez. O paralelo do sync não usa essa regra |
| `ALBUM_COVER_REVISION_COALESCE_MS` | 280 | Agrupar revisões de capa |
| `ACTIVE_ITEM_PROGRESS_MIN_INTERVAL_MS` | 280 | Throttle das barras de transferência |
| `NOTIFICATION_STATUS_MIN_INTERVAL_MS` | 400 | Intervalo mínimo para atualizar o texto da notificação quando muda a operação |
| `SyncForegroundService.FOREGROUND_READY_WAIT_MS` | 4 000 | Fora da thread principal, o pedido do serviço espera o `startForeground` antes de zerar o índice ou seguir o trabalho pesado |
| `SyncForegroundNotifications.VISIBLE_DELAY_MS` | 5 000 | O serviço chama `startForeground` na hora com notificação silenciosa. O ícone da barra só aparece se o trabalho ainda estiver rodando depois de 5 s |
| `RUN_QUEUE_UI_COALESCE_MS` | 250 | Janela fixa para tirar da fila os itens já concluídos. Um item seguinte não reinicia a espera |
| `PARALLEL_UPLOADS` | 5 | Teto de envios. Com o app minimizado e o celular folgado, sobe para 16. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive quem já esperava. Fora dela, calor e a thread principal parada podem baixar |
| `UPLOAD_SINGLE_FILE_TIMEOUT_MS` | 45 min | Tempo máximo de um envio |
| `PARALLEL_THUMBNAILS` | 8 | Teto. O app minimizado usa 16 se o celular estiver folgado. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive quem já esperava. Fora dela, uso da galeria não baixa esse número |
| `PARALLEL_THUMBNAILS_FOREGROUND_IDLE` | 6 | Miniaturas com o app aberto, se o modo econômico estiver ativo |
| `ThumbnailPace` | 16 / 8, teto 16 a 1 | Ritmo do sync em massa: 16 com o app minimizado e o celular folgado; 8 nos demais casos. Com a tela de sincronismo aberta, o paralelo sobe para 16 na hora, inclusive o arquivo que já esperava com o teto antigo da etapa, e não desce por calor, recurso, pausa da galeria ou outro teto. Fora dela, uso da galeria, rolagem e foto aberta não baixam. O 16 é o teto: cada item da nuvem pode segurar 512 KiB de EXIF e uma miniatura de até 1280 px, e acima disso a memória e o HTTP 429 comem o ganho. O uso do processador é o deste app (`Process.getElapsedCpuTime()`), leitura que qualquer celular libera. Esse uso alto no cache ou no sync é trabalho normal e não baixa o teto. Fora da tela de sincronismo, temperatura moderada, ou a thread principal parada por 1,5 s, descem o teto um degrau a cada 2 s. A volta também é um degrau, depois de 3 amostras sem calor e com a tela respondendo |
| `PARALLEL_GPS_BACKFILL` | 5 | Teto de leituras de GPS. Com o app minimizado e o celular folgado, sobe para 16. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive quem já esperava. Fora dela, calor e a thread principal parada podem baixar |
| `PARALLEL_CLOUD_ONLY_REGISTER` | 8 | Teto de itens só na nuvem. Com o app minimizado e o celular folgado, sobe para 16. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive quem já esperava. Fora dela, calor e a thread principal parada podem baixar |
| `MAX_THUMBNAIL_PARALLELISM` | 16 | Threads de decode e leitura de miniatura. Acompanha o teto 16 |
| sessão da grade | 2/3 do large heap, até 384 MB, reserva 160 MB | Miniaturas residentes na memória da grade. O cache não come a reserva |
| `GalleryGridPagination.pageSize` | 160 | Página seguinte da janela montada da grade |
| `GalleryGridPagination.initialLimit` | 160 | Primeira montagem da grade, perto do que está visível |
| `GalleryGridPagination.preloadTailSlots` | 48 | Folga abaixo da tela antes de pedir a próxima página. Curta e maior que zero |
| decode da grade na rolagem | desligado | Na rolagem a grade só pinta o que já está na memória |
| decode da grade no idle | visível + 48 | Não pré-decodifica a janela montada inteira no primeiro idle |
| `AlbumCoverLoadWindow.preloadBelow` | 6 | Folga curta abaixo da tela na grade de álbuns. A capa só decodifica no visível e nesses poucos álbuns |
| `SYNC_METADATA_PAGE_SIZE` | 400 | Página do índice Room na galeria e nas miniaturas |
| `ROOM_UPSERT_CHUNK` | 64 | Upsert em lote no Room |
| `THUMB_CACHE_MAX_SIDE_PX` | 1280 | Lado máximo da miniatura local e da foto aberta |
| `THUMB_CACHE_JPEG_QUALITY` | 88 | Qualidade JPEG da miniatura |
| `GalleryThumbnailEncodePolicy.GRID_MAX_SIDE_PX` | 512 | Lado máximo do JPEG em `cache/thumbs_grid/`, usado só pela grade |
| `GalleryThumbnailEncodePolicy.GRID_JPEG_QUALITY` | 80 | Qualidade JPEG da miniatura da grade |
| `THUMB_PREFETCH_BATCH` | 512 | Itens por leva de miniatura |
| `THUMB_VIDEO_SCHEDULED_RETRY_ATTEMPTS` | 3 | Depois do sync completo, o próximo sync agendado tenta de novo o vídeo sem miniatura. Se ainda falhar, a grade mostra o ícone de sem miniatura |
| `LOCAL_PASS_CAP` | 1 200 | Fotos e vídeos locais na leva depois que o status do sync solta |
| `REMOTE_PASS_CAP` | 400 | Itens só na nuvem nessa mesma leva |
| `THUMB_BACKGROUND_MAX_TOTAL_PER_PASS` | 800 | Continuação curta, com preparar miniaturas desligado |
| `THUMB_BACKGROUND_CONTINUE_PASSES` | 6 | Passagens curtas dessa continuação |
| `THUMB_PREPARE_GALLERY_MAX_PER_PASS` | 2 000 | Leva enquanto prepara todas as miniaturas da galeria |
| `THUMB_RUN_QUEUE_UI_CAP` | 48 | Linhas de miniatura visíveis na fila da tela Sync |
| `GPS_BACKFILL_ROUNDS` | 8 | Passagens curtas de GPS |
| `GPS_BACKFILL_MANUAL_ROUNDS` | 48 | Passagens da reindexação manual de GPS |
| `GPS_LOCAL_BATCH` / `GPS_CLOUD_BATCH` | 500 | Leituras por passagem |
| `LOCAL_ACCESS_WRITE_THROTTLE_MS` | 60 000 | Intervalo mínimo entre gravações de acesso no MediaStore |

Tolerância de timestamp na reconciliação: **2 s**. As datas do índice ficam em segundos.

## SyncPreferences

| Constante | Valor | Descrição |
|-----------|-------|-----------|
| `CANCEL_COOLDOWN_MS` | 10 min | Depois de cancelar um sync manual |
| `backgroundSyncIntervalMinutes` | 15 min | Intervalo do sync automático, de 15 min a 12 h |
| `AUTO_BIDIRECTIONAL_MIN_INTERVAL_MS` | 15 min | Padrão desse intervalo |
| `AUTO_BIDIRECTIONAL_UPLOAD_RETRY_MS` | 3 min | Intervalo menor quando ainda há envio ou download pendente |
| `MEDIA_LIBRARY_SUPPRESS_DURING_SYNC_MS` | 15 min | Watcher desligado durante o sync |
| `MEDIA_LIBRARY_SUPPRESS_AFTER_LOCAL_RELEASE_MS` | 10 min | Watcher desligado depois de liberar espaço |
| `DEFAULT_LOCAL_IDLE_RELEASE_DAYS` | 90 | Padrão da liberação automática (1–180) |
| `SYNC_MIN_BATTERY_PERCENT` | 30 | Padrão do limite. Ajustável de 5 a 80 em `pauseSyncBatteryPercent` |
| `pauseSyncOnLowBattery` | ligado | Desligado, o sync ignora o nível da bateria. Ligado, só o sync automático da nuvem pausa. Sincronizar agora faz o sync completo |
| `notificationsEnabled` | desligado | Desligado, o aviso some o quanto o Android permitir. O `startForeground` segue, sem passo e sem percentual. Ligado, os avisos aparecem |

Chaves comuns: `wifiOnly` (padrão ligado; o sync automático espera o Wi‑Fi, e **Sincronizar agora** usa a rede ligada), `notificationsEnabled` (padrão desligado; desligado, o aviso some o quanto o Android permitir e o sync continua), `pauseSyncOnLowBattery`, `pauseSyncBatteryPercent`, `backgroundSyncAlwaysEnabled`, `hasCompletedSetup`, `syncMode`, `cloudProvider`, `autoFreeLocalSpaceWhenSynced`, `autoFreeLocalSpaceWhenIdle`. A grade só mostra item com miniatura pronta, a rolagem só pinta o que já está na memória, e o app prepara as miniaturas até a galeria ficar pronta. O ritmo do sync em massa segue recursos e temperatura, sem baixar por uso da galeria. Com a tela de sincronismo aberta, o paralelo sobe para 16 na hora, inclusive quem já esperava. Fora dela, com o app minimizado fica em 8, ou sobe para 16 se o celular estiver folgado e sem aquecer. Se o celular apertar ou aquecer, o paralelo desce um degrau por vez até aliviar.

## Background

| Origem | Valor |
|--------|-------|
| WorkManager periódico | intervalo dos Ajustes, padrão 15 min |
| `enqueueSyncSoon` delay padrão | 30 s |
| Rede (Application) | ~25 s |
| Boot | 90 s |
| MediaStore debounce | 8 s |
| MediaStore → índice da grade | 400 ms. A grade relê o índice na hora, inclusive durante prefetch ou sync. Se o mutex estiver ocupado, o arquivo novo entra mesmo assim |
| MediaStore → sync delay | 30 s |
| Bateria liberada de novo | sync em 5 s |
| Serviço de sync | `SyncForegroundService` segura o processo; o sync continua no processo se o serviço for recriado. `syncServiceRunActive` só retoma se o processo tiver morrido |

## OneDrive Graph

| Constante | Valor |
|-----------|-------|
| `FULL_REMOTE_LISTING_INTERVAL_MS` | 24 h, sem disparar a listagem sozinho. O primeiro sync lista a pasta uma vez pelo delta. A varredura recursiva fica para item do delta sem caminho, ou índice claramente menor que a última contagem da pasta. A conta de alterações do delta não dispara essa varredura |
| `PARENT_WALK_MAX_DEPTH` | 48 |
| `EXIF_PROBE_BYTES` | 512 KiB |
| `STREAM_BUFFER_BYTES` | 64 KiB |
| OkHttp connect / read / call | 30 s / 90 s / 120 s |
| `SIMPLE_UPLOAD_MAX_BYTES` | 4 MiB |
| Fragmento da sessão de upload | 3,125 MiB (`320 KiB × 10`) |
| `GRAPH_LIST_PAGE_SIZE` | 999 | Itens por página da listagem e do delta |
| `GraphRateLimit.MAX_ATTEMPTS` | 5 | Tentativas no total após HTTP 429 |
| Espera do `Retry-After` | 1–20 s | Pausa pedida pelo OneDrive antes de continuar |
| Token Graph | renova 2 min antes do `exp` | Depois de HTTP 401, o MSAL renova à força e a chamada é repetida uma vez |

## Dropbox

| Constante | Valor |
|-----------|-------|
| Envio simples | até 8 MiB |
| `DROPBOX_LIST_PAGE_SIZE` | 2000 | Itens por página da listagem da pasta de sync |
| `RATE_LIMIT_RETRIES` | 6 | Novas tentativas após `too_many_write_operations` ou HTTP 429 |
| Espera do `retry_after` | 1–20 s | Pausa pedida pelo Dropbox antes de gravar de novo |
| Gravações simultâneas | 1 | Envio, pasta e exclusão não correm juntos |
| Bloco da sessão de upload | 8 MiB |
| `EXIF_PROBE_BYTES` | 512 KiB |
| OkHttp connect / read / write / call | 30 s / 90 s / 90 s / 120 s |
| Redirect | `onegallery://dropbox-auth` |
| Chave | `DROPBOX_APP_KEY` em variável de ambiente, `dropbox.properties` ou `local.properties` |

## Room UI

| Limite | Valor |
|--------|-------|
| Fila pendente observada | LIMIT **200** |
| Itens com atenção na tela Sync | LIMIT **25** na consulta curta; a tela também usa a contagem do índice |

## Outros

| Componente | Constante |
|------------|-----------|
| VideoThumbnailHelper | MAX_EDGE 512 px |
| MapMarkerBitmapCache | MAX_ENTRIES 512 |
| AlbumCoverBitmapCache | MAX_ENTRIES 32; 16–32 MB conforme o large heap. Capas vistas há pouco; o JPEG de cada álbum continua no disco |
| DebugCrashLog | MAX_HISTORY 80 erros |

## Capacidade

`SyncCapability.bidirectionalSyncEnabled = true`
