# Pipeline de sincronização

O motor central é `SyncCoordinator` (`app/src/main/java/com/onegallery/sync/sync/SyncCoordinator.kt`). Toda operação pesada passa por coroutines no escopo da aplicação, com **`longTaskMutex`** para evitar dois syncs completos ao mesmo tempo.

## Entradas públicas principais

| Método | Uso |
|--------|-----|
| `runBidirectionalSync(userInitiated)` | Sync completo aparelho ↔ nuvem |
| `resetSyncIndexForFreshStart` | Zera o índice e o cache; a tela e a notificação mostram **Zerando índice…** com percentual |
| `indexLocalLibrary()` | Só reindexar MediaStore → Room |
| Miniaturas e data de captura | Preview e data de captura mantêm a tela em rodando e a notificação até terminarem |
| `ensureThumbnailCached(path)` | Uma miniatura (grade, detalhe, prefetch) |
| `downloadOriginalOnDemand` / `recallOriginalToDevice` | Original completo |
| `resolvePendingDelete` / `requestDelete` | Propagação de exclusões após confirmação |

`SyncTaskLauncher` encapsula chamadas a partir da UI/WorkManager com registro de jobs canceláveis.

## Fases do sync bidirecional

Estados expostos em `SyncUiState.progressPhase` (`SyncProgressPhase`):

```mermaid
flowchart TD
    B[INDEXING_LOCAL e miniaturas] --> Dloc[data e GPS locais]
    Dloc --> A[PREPARING]
    A --> C[LISTING_REMOTE]
    C --> D[RECONCILING_LOCAL]
    D --> E[Uploads paralelos]
    E --> F[REGISTERING_CLOUD_ONLY]
    F --> G[SANITIZING_INDEX]
    G --> H[FINISHING]
    H --> M[IDLE]
    M --> J[preview: tela segue em rodando]
    M --> L[data de captura em 2º plano]
```

### 1. Indexação local (`INDEXING_LOCAL`)

O sync começa pelo que já está no aparelho, antes da validação da nuvem.

- Se a pasta da nuvem mudou, o índice é recriado e em seguida a biblioteca local é indexada de novo.
- `LocalMediaRepository` varre **imagens e vídeos** via MediaStore.
- `SyncPolicy.shouldIncludeLocalItem` exclui lixeira e caminhos irrelevantes.
- Upsert em `sync_metadata` por **`canonicalPath`** (ver [DATA_AND_INDEX.md](DATA_AND_INDEX.md)).
- Caminhos WhatsApp e pastas do usuário são normalizados em `SyncPaths`.
- GPS e data de captura locais entram nessa indexação.
- O passo se chama **Indexando e gerando miniaturas…**. A fila da tela Sync lista os arquivos do aparelho. O item em leitura fica no topo; quando a indexação e a miniatura terminam, ele sai e os seguintes sobem. O índice grava no Room em lotes pequenos, a miniatura local sai nesse mesmo lote, e a grade relê o índice a cada poucos décimos de segundo. O item entra na grade quando a miniatura já está no cache.
- Se ainda faltar miniatura local depois dessa passagem, o app completa o restante antes da validação da nuvem.
- Depois completa, só no aparelho, a data de captura e o GPS que ainda faltarem. Cada arquivo local é lido uma vez nessa passagem. A leitura abre o arquivo original para o EXIF trazer o GPS, e o vídeo usa a localização gravada nele. Se o arquivo não tiver GPS, o índice segue sem coordenadas e a nuvem entra em seguida. A contagem mostra quantos arquivos já foram lidos, sem passar do total. A fila da data de captura e a do GPS também sobem conforme cada arquivo termina. Quando o GPS entra no índice, a aba Locais remonta.

### 2. Preparação (`PREPARING`)

- Depois do índice, das miniaturas locais, da data de captura e do GPS do aparelho, verifica só a conta da nuvem ativa (Graph ou Dropbox), a rede, a política **só Wi‑Fi** e a regra de bateria (ligada por padrão, **30%**, ajustável nos Ajustes; com o carregador ligado o sync segue). O texto dessa etapa fala em conta, rede, Wi‑Fi e bateria. A checagem espera a conta responder. A fila de preview local sai da tela antes dessa validação. Só essa validação inicial fica sem percentual, com a barra girando. Indexação, miniaturas locais, listagem, comparação, envio, registro, GPS, miniaturas, data de captura, saneamento, zerar índice e a espera das miniaturas mostram progresso. A listagem avança com os arquivos já encontrados na nuvem.
- `SyncForegroundGuard` mostra a notificação enquanto o sync, o preview ou a data de captura estão em andamento. A notificação mostra o percentual do processo inteiro e o nome da operação atual, sem o nome do arquivo. A tela Sync mostra duas barras: o total do sincronismo e o total da operação em curso. Baixar preview e data de captura entram nesse total quando seguem o sync. Miniaturas mostram o total que faltava no início.
- Depois da validação, aplica exclusões legadas pendentes. O rebuild de índice, se a pasta raiz na nuvem mudou, já aconteceu antes da indexação local.

### 3. Listagem remota (`LISTING_REMOTE`)

Depende de `SyncPreferences.syncMode` (ver [ONEDRIVE_INTEGRATION.md](ONEDRIVE_INTEGRATION.md)):

- **Graph:** delta quando há `deltaLink` válido. O caminho de cada id fica guardado, então a alteração se encaixa sem relistar a pasta. A listagem recursiva entra só na primeira vez, se o marcador cair, se a contagem não bater, ou se um item continuar sem caminho.
- **Dropbox:** cursor de `files/list_folder`. A data vem em segundos. Trocar para o Dropbox ou mudar a pasta força uma listagem completa.
- **SAF / espelho local:** listagem no backend correspondente.

Resultado: snapshot de arquivos remotos com id, hash, tamanho e data de modificação em segundos. No Dropbox o hash é o `content_hash`.

### 4. Reconciliação (`RECONCILING_LOCAL`)

A fila da tela Sync, nesta fase, lista cada cópia local ainda por comparar. O item em andamento aparece no topo; quando a comparação dele termina, ele sai e os seguintes sobem. Quem ainda precisa de envio volta à fila só na etapa de upload.

Para cada linha local indexada:

- Se não existe remoto → candidato a **upload**, inclusive quando a linha ainda tem um id de outra nuvem.
- Se existe remoto → compara timestamp (tolerância ~2 s), tamanho e o hash da nuvem ativa (**QuickXorHash** no OneDrive, **content_hash** no Dropbox).
- Sync ocioso (delta vazio e aparelho estável) só pula a comparação se não houver arquivo local ainda sem confirmação na nuvem.
- Nuvem mais nova → `PENDING_DOWNLOAD` ou placeholder (miniatura primeiro, original sob demanda).
- Local mais novo → upload. No Graph, envio simples até 4 MiB e sessão acima disso. No Dropbox, envio simples até 8 MiB e sessão em blocos de 8 MiB.
- Detecção de arquivo removido de um lado → `pendingDeleteTarget` (LOCAL / REMOTE / BOTH) **sem apagar até confirmação**.

Uploads em lote: **`PARALLEL_UPLOADS = 5`**, com barras de progresso na tela Sync (`activeItems`). No Dropbox, a gravação em si fica em série e um limite de escrita espera e tenta de novo, sem gravar o JSON do Dropbox na lista de erros.

### 5. Registro só na nuvem (`REGISTERING_CLOUD_ONLY`)

- O passo também se chama **Indexando e gerando miniaturas…**.
- Arquivos presentes no drive sem par local → `CloudSyncState.CLOUD_ONLY`.
- Não baixa o original automaticamente. A miniatura da nuvem é gerada nesse mesmo passo, assim que o item entra no índice. O que ainda faltar segue no pós-sync.

### 6. Sanitização (`SANITIZING_INDEX`)

- `SyncIndexMaintenance`: duplicatas, órfãos, linhas inconsistentes após reconciliação.

### 7. Finalização e pós-sync

- `FINISHING`: mensagem resumida, contagem de pendentes.
- Assim que envio, download e índice terminam, `isRunning` encerra. Se o preview ainda baixa, a tela continua em rodando e **Sincronizar agora** fica indisponível. A comparação com a nuvem não lê GPS.

#### Depois que o status solta

1. Exclusões já confirmadas que ainda estavam na fila são aplicadas.
2. A leva de miniaturas (fotos locais, vídeos locais, nuvem, capas) e a contagem do que falta seguem com a tela em rodando, até o preview terminar.
3. **`backfillMissingCaptureTimes`**: ordenação por data de captura, com status, percentual e notificação. A fila lista os arquivos ainda sem data; cada um sai quando a leitura termina e os seguintes sobem.
4. O sync já lê o GPS local na indexação, quando o item ainda não tem coordenadas. A leitura de GPS nos arquivos da nuvem fica em `refreshPhotoLocations` (`BACKFILL_GPS`, até 48 passagens). A tela Sync hoje não mostra um botão separado para essa leitura; o texto de fim de sync ainda cita “indexar GPS”.

## UI de progresso (tela Sync)

- **`activityHeadline` / `activityDetail`**: texto principal da fase. Enquanto o sync está ocupado, a tela não volta para “Pronto para sincronizar.” O nome da nuvem nesses textos e na notificação é o provedor em uso: Dropbox ou OneDrive.
- Se as miniaturas ainda seguram o mutex, o status diz que está aguardando, mantém o percentual das miniaturas e o sync começa quando essa etapa solta. Só a validação inicial de **Preparando sincronismo** fica com a barra girando.
- **`activeItems`**: até N transferências ativas com bytes (lista autoritativa em memória + publish coalescido na main thread).
- **`runQueue`**: fila viva da etapa atual (indexação, miniaturas, data de captura, GPS, comparação, envio, registro e saneamento). Cada item concluído sai da lista e os seguintes sobem. Enquanto o sync está ocupado, a tela mostra essa fila viva, mesmo vazia, e não volta para a fila parada do Room. As saídas são publicadas a cada `RUN_QUEUE_UI_COALESCE_MS` (250 ms); um item que termina em seguida não reinicia essa espera. O texto de progresso e as transferências ativas não recolocam na fila um item que já saiu. Durante o prefetch de miniaturas a tela Sync mostra essa fila viva, com o status em rodando e **Parar** disponível.

## Cancelamento e limites automáticos

- Cancelamento pelo usuário: o status mostra **Parando…** na hora, as chamadas HTTP em andamento são canceladas e os jobs filhos param. O próximo **Sincronizar agora** só começa depois que esse trabalho solta, e não herda o estado de parada. Cooldown (`CANCEL_COOLDOWN_MS`).
- Sync automático: intervalo mínimo **12 min** entre bidirecionais (`AUTO_BIDIRECTIONAL_MIN_INTERVAL_MS`).
- Durante sync: **MediaStore watcher suprimido** para evitar loop; idem após liberação de espaço local (janelas em [CONFIGURATION_REFERENCE.md](CONFIGURATION_REFERENCE.md)).

## Mutex e concorrência

| Recurso | Regra |
|---------|--------|
| `longTaskMutex` | Um sync completo ou enrichment longo por vez |
| `PARALLEL_UPLOADS` | 5 envios simultâneos |
| `thumbnailParallelism` | 1 a 8 miniaturas locais ao mesmo tempo, padrão 4 |
| `galleryMetadata` | Flow Room com debounce 450 ms para não recomputar UI a cada upsert |

## Flag de capacidade

`SyncCapability.bidirectionalSyncEnabled = true`. O sync ainda depende de permissões, da conta OneDrive ou Dropbox e do volume de mídia no aparelho.
