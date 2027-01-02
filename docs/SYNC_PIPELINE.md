# Pipeline de sincronização

O motor central é `SyncCoordinator` (`app/src/main/java/com/onegallery/sync/sync/SyncCoordinator.kt`). Toda operação pesada passa por coroutines no escopo da aplicação, com **`longTaskMutex`** para evitar dois syncs completos ao mesmo tempo.

## Entradas públicas principais

| Método | Uso |
|--------|-----|
| `interruptSyncForConfigurationChange` | Para o sync em curso na hora. Zerar, trocar o modo, a pasta ou o provedor chamam esta função antes do próximo passo |
| `clearSyncIndex` | Limpa índice, miniaturas, sessão da galeria, ponto de listagem e progresso. **Zerar índice** e qualquer troca de modo, pasta ou provedor chamam esta função. Não apaga foto do celular nem arquivo na nuvem. A conta da nuvem continua |
| `resetSyncIndexForFreshStart` | Chama `clearSyncIndex`. A tela mostra **Zerando índice…** |
| `indexLocalLibrary()` / `prepareDeviceLibraryBeforeCloudValidation` | A indexação do aparelho |
| `runBidirectionalSync(userInitiated)` | Indexa o aparelho e depois a nuvem. Configurar a pasta, na primeira vez ou ao reconfigurar, e zerar o índice chamam este mesmo sync na hora, depois da limpeza. No modo só aparelho, a escolha indexa o aparelho na hora e não tenta a nuvem. O sync automático não entra nesse caminho |
| `reprocessEntireGallery()` | Checagem manual da galeria inteira. Só completa o que ainda falta |
| Miniaturas e data de captura | Preview e data de captura mantêm a tela em rodando e a notificação até terminarem |
| `ensureThumbnailCached(path)` | Uma miniatura (grade, detalhe, prefetch) |
| `downloadOriginalOnDemand` / `recallOriginalToDevice` | Original completo |
| `resolvePendingDelete` / `requestDelete` | Propagação de exclusões após confirmação |

`SyncTaskLauncher` encapsula chamadas a partir da UI/WorkManager com registro de jobs canceláveis.

## Fases do sync bidirecional

Estados expostos em `SyncUiState.progressPhase` (`SyncProgressPhase`):

```mermaid
flowchart TD
    B[INDEXING_LOCAL: cada arquivo com data e miniatura] --> A[PREPARING]
    A --> C[LISTING_REMOTE]
    C --> D[RECONCILING_LOCAL]
    D --> E[Uploads paralelos]
    E --> F[REGISTERING_CLOUD_ONLY]
    F --> G[SANITIZING_INDEX]
    G --> P[BACKFILL_GPS]
    P --> H[FINISHING]
    H --> M[IDLE]
    M --> J[preview: tela segue em rodando]
```

### 1. Indexação local (`INDEXING_LOCAL`)

O sync começa pelo que já está no aparelho, antes da validação da nuvem. Se o sync parou depois dessa passagem e o índice ainda existe, a retomada conclui a etapa da nuvem e só então recomeça pelo aparelho. O sync automático não pega o próximo arquivo de envio, download, indexação ou nuvem enquanto Fotos ou Álbuns ainda carregam, ou enquanto há rolagem, toque recente ou foto aberta. Retoma quando não há mais o que carregar e a pessoa está sem interagir. Enquanto espera, a tela mostra **Pausado** no lugar da barra de status e, ao soltar, volta o status que havia. Na tela do sincronismo essa pausa não entra. **Sincronizar agora** também pausa enquanto a galeria ou o álbum está em uso. O primeiro sincronismo não pausa pelo uso, para a grade ter o que exibir. Depois dele, a pausa volta. O arquivo já aberto não publica percentual. O título **Indexando arquivos da nuvem…** só entra quando o primeiro arquivo dessa etapa pode começar. O arquivo já aberto termina e `resumeCloudAfterLocalPrep` guarda a etapa. Quando a carga do uso atual termina e a pessoa fica sem interagir, a mesma passagem continua. Usar a grade não recomeça pelo aparelho. Se durante essa espera o índice mudar mais de 8 linhas, ou surgirem 3 erros novos, a passagem atual é cancelada e recomeça pelo aparelho, sem o cooldown do **Parar**. A listagem a partir de `sync_metadata`, a grade, as miniaturas da janela visível, as capas sob demanda e a releitura da grade não esperam. Zerar o índice e qualquer troca de modo, pasta ou provedor usam a mesma `clearSyncIndex`. O sync que vem em seguida é o mesmo `runBidirectionalSync`, então a indexação local não tem outro caminho.

- Se a pasta da nuvem mudou, o índice é recriado e em seguida a biblioteca local é indexada de novo.
- `LocalMediaRepository` varre **imagens e vídeos** via MediaStore.
- `SyncPolicy.shouldIncludeLocalItem` exclui lixeira e caminhos irrelevantes.
- Upsert em `sync_metadata` por **`canonicalPath`** (ver [DATA_AND_INDEX.md](DATA_AND_INDEX.md)).
- Caminhos WhatsApp e pastas do usuário são normalizados em `SyncPaths`.
- Cada arquivo do aparelho é fechado de uma vez: índice, data de captura e miniatura. O GPS não entra neste passo. Só então ele sai da fila e o seguinte sobe. A grade mostra o item assim que a miniatura entra no cache.
- Arquivo igual ao índice, com a data já lida e a miniatura pronta, segue sem reabrir o original. O GPS não segura esse pulo. A fila da tela Sync lista só os arquivos que ainda precisam desse trabalho.
- O passo se chama **Indexando arquivos do aparelho…**. O status e a notificação mostram o passo geral. A grade relê o índice a cada poucos décimos de segundo.
- Se algum arquivo do aparelho ainda estiver sem miniatura, essa miniatura é gerada de novo no mesmo passo, item a item, antes da validação da nuvem. A mídia local não abre depois um passo geral de miniaturas ou de data. A data de captura pula o arquivo que já foi lido. A nuvem entra só depois dessa passagem do aparelho. O GPS fica para o passo final do grupo.

### 2. Preparação (`PREPARING`)

- Depois do índice, das miniaturas e da data de captura de cada arquivo do aparelho, verifica só a conta da nuvem ativa (Graph ou Dropbox), a rede, e, no sync automático, a política **só Wi‑Fi** e a regra de bateria. **Sincronizar agora** ignora só Wi‑Fi e bateria, e ainda para se não houver rede (ligada por padrão, **30%**, ajustável nos Ajustes; com o carregador ligado o sync segue). O texto dessa etapa fala em conta, rede, Wi‑Fi e bateria. A checagem da conta roda fora da tela principal e espera a Microsoft devolver a sessão, no mesmo caminho da 0.8.570. A fila de preview local sai da tela antes dessa validação. Só essa validação inicial fica sem percentual, com a barra girando. Indexação, miniaturas locais, listagem, comparação, envio, registro, GPS, miniaturas, data de captura, saneamento, zerar índice e a espera das miniaturas mostram progresso. A listagem avança com os arquivos já encontrados na nuvem.
- `SyncForegroundGuard` mostra a notificação enquanto o sync, o preview ou a data de captura estão em andamento. A notificação mostra o percentual do processo inteiro e o passo geral em curso, como **Listando pasta no OneDrive…**, sem a operação de cada arquivo e sem o nome do arquivo. A tela Sync mostra duas barras: o total do sincronismo e o total da operação em curso. Baixar preview e data de captura entram nesse total quando seguem o sync. Miniaturas mostram o total que faltava no início.
- Quando envio, download e índice terminam (`finishBidirectionalSyncAndRelease`), o **processo agrupado, a notificação e o worker são liberados**. Miniaturas que ainda seguram o mutex não deixam a notificação em “Sincronizando” com a fila vazia. Com o status **Pronto para sincronizar.**, a notificação sai. Esse aviso fica na tela e não aparece na notificação, inclusive se o sync estiver pausado, adiado ou esperando.
- Depois da validação, aplica exclusões legadas pendentes. O rebuild de índice, se a pasta raiz na nuvem mudou, já aconteceu antes da indexação local.

### 3. Listagem remota (`LISTING_REMOTE`)

Depende de `SyncPreferences.syncMode` (ver [ONEDRIVE_INTEGRATION.md](ONEDRIVE_INTEGRATION.md)):

- **Graph:** o primeiro sync, e o sync depois que o marcador cai, listam a pasta uma vez pelo delta a partir da raiz e gravam o `deltaLink`. Não há uma segunda passagem recursiva só para repetir a mesma pasta. Com `deltaLink` válido, as syncs seguintes usam só o delta. O caminho de cada id fica guardado, então a alteração se encaixa sem relistar a pasta. A quantidade de alterações do delta não é o total da pasta e não dispara outra varredura. A listagem recursiva entra se um item continuar sem caminho, ou se o índice estiver claramente menor que a última contagem da pasta. Essa decisão é a função de `GraphDeltaPaths`; o repositório não pode ter outro método com o mesmo nome, senão a chamada volta para si e o sync estoura a pilha.
- **Dropbox:** cursor de `files/list_folder`. A data vem em segundos. Trocar para o Dropbox ou mudar a pasta força uma listagem completa.
- **SAF / espelho local:** listagem no backend correspondente.
- Se a bateria cair no limite sem carregador, a listagem para na hora. A tela e a notificação saem do estado rodando. Com o carregador, **Sincronizar agora** volta e o sync automático é agendado.

Resultado: a listagem não devolve a pasta inteira. Cada página do OneDrive pede até 999 itens e a do Dropbox até 2000. Cada página grava id, hash, tamanho e data no índice e sai da memória. No Dropbox o hash é o `content_hash`.

Enquanto a pasta é listada, cada página entra no índice e sai da memória. O OneDrive e o Dropbox guardam o ponto da listagem. Se o sync for cancelado, a próxima passagem continua desse ponto e não refaz o arquivo que já tem miniatura e data. A exclusão só é marcada depois que a lista termina. Data de captura e miniatura continuam no passo **Indexando arquivos da nuvem…**. O GPS fica para o passo final.

### 4. Reconciliação (`RECONCILING_LOCAL`)

A fila da tela Sync, nesta fase, lista cada cópia local ainda por comparar. O item em andamento aparece no topo; quando a comparação dele termina, ele sai e os seguintes sobem. Quem ainda precisa de envio volta à fila só na etapa de upload.

Para cada linha local indexada:

- Se não existe remoto e a foto nunca esteve na nuvem → candidato a **upload**.
- Se o arquivo já estava na nuvem e a consulta do item confirma que sumiu → apaga também a cópia no aparelho. Falha de acesso à nuvem não apaga a foto. Não reenvia.
- Se existe remoto → compara timestamp (tolerância ~2 s), tamanho e o hash da nuvem ativa (**QuickXorHash** no OneDrive, **content_hash** no Dropbox).
- Sync ocioso (delta vazio e aparelho estável) só pula a comparação se não houver arquivo local ainda sem confirmação na nuvem.
- Nuvem mais nova → `PENDING_DOWNLOAD` ou placeholder (miniatura primeiro, original sob demanda).
- Local mais novo → upload. No Graph, envio simples até 4 MiB e sessão acima disso. No Dropbox, envio simples até 8 MiB e sessão em blocos de 8 MiB.
- Arquivo que já estava na nuvem e sumiu de lá → apaga a cópia no aparelho. Se o Android pedir confirmação e ela não vier, fica `pendingDeleteTarget` e o próximo sync tenta de novo.

Uploads em lote: **`PARALLEL_UPLOADS = 5`**, com barras de progresso na tela Sync (`activeItems`). No Dropbox, a gravação em si fica em série e um limite de escrita espera e tenta de novo, sem gravar o JSON do Dropbox na lista de erros. Sem arquivo para enviar, o sync não abre a etapa de envio nem fica em **Envio concluído**. Em seguida o status passa para **Indexando arquivos da nuvem…**, antes de conferir o que ainda falta. Se essa conferência não achar item, a passagem da nuvem não relê a pasta de novo e segue para a verificação do índice.

### 5. Registro só na nuvem (`REGISTERING_CLOUD_ONLY`)

- O passo se chama **Indexando arquivos da nuvem…**. O status e a notificação mostram esse passo geral.
- Arquivos presentes no drive sem par local → `CloudSyncState.CLOUD_ONLY`. A listagem já gravou esses arquivos no índice.
- Este passo vem depois do aparelho: índice local, data e miniaturas locais terminam antes da validação e da listagem da nuvem. O GPS fica para o passo final.
- Cada item da nuvem é fechado por vez: data de captura e miniatura. O GPS não entra neste passo. O registro no índice já aconteceu durante a listagem. Só então o item sai da fila e o seguinte sobe. Não baixa o original automaticamente. Se a miniatura da nuvem ainda faltar, ela é gerada de novo nesse mesmo passo, antes de **Verificando consistência do índice…** e de **Finalizando sincronismo…**. Esse fechamento também roda quando a comparação item a item foi pulada e ainda falta miniatura ou data. Se a conferência não achar item pendente, essa releitura não roda. A miniatura dessa indexação não fica para o cache depois de Finalizando.

### 6. Sanitização (`SANITIZING_INDEX`)

- `SyncIndexMaintenance`: duplicatas, órfãos, linhas inconsistentes após reconciliação.

### 7. GPS (`BACKFILL_GPS`)

- Depois da indexação do aparelho, da nuvem e da verificação do índice, o grupo abre **Indexando localização (GPS)…**.
- Esse passo lê o GPS dos arquivos locais e dos itens da nuvem. No modo só galeria local, só o aparelho entra. OneDrive e Dropbox usam o provedor ativo.
- Arquivo já lido, inclusive sem coordenada, não é reaberto. Quando a coordenada entra no índice, a aba Locais remonta.
- A fila do grupo mostra o item em leitura e o progresso dessa etapa. No percentual do processo, esse passo ocupa o trecho depois da verificação do índice e antes de Finalizando.

### 8. Finalização e pós-sync

- `FINISHING`: mensagem resumida, contagem de pendentes.
- Assim que envio, download e índice terminam, `isRunning` encerra. Se o preview ainda baixa, a tela continua em rodando e **Sincronizar agora** fica indisponível. A comparação com a nuvem não lê GPS.

#### Depois que o status solta

1. Exclusões já confirmadas que ainda estavam na fila são aplicadas.
2. A leva de miniaturas (fotos locais, vídeos locais, nuvem, capas) e a contagem do que falta seguem em segundo plano. A tela Sync permanece no resultado final, sem percentual 0% e sem fila vazia em “Sincronizando”.
3. A data de captura já foi lida em cada arquivo, no aparelho e no item só da nuvem. O GPS do grupo já rodou no passo final.
4. A leitura manual de GPS continua em `refreshPhotoLocations` (`BACKFILL_GPS`).

## UI de progresso (tela Sync)

- **`activityHeadline` / `activityDetail`**: texto principal da fase. Enquanto o sync está ocupado, a tela não volta para “Pronto para sincronizar.” O nome da nuvem nesses textos e na notificação é o provedor em uso: Dropbox ou OneDrive.
- Se outro trabalho longo ainda segura o mutex, o status entra no grupo do sincronismo e mostra o passo e o progresso reais dessa etapa, com a fila quando for miniatura. O sync começa quando essa etapa solta. Só a validação inicial de **Preparando sincronismo** fica com a barra girando.
- **`activeItems`**: até N transferências ativas com bytes (lista autoritativa em memória + publish coalescido na main thread).
- **`runQueue`**: fila viva da etapa atual (indexação, miniaturas, data de captura, GPS, comparação, envio, registro e saneamento). Cada item concluído sai da lista e os seguintes sobem. Enquanto o sync está ocupado, a tela mostra essa fila viva, mesmo vazia, e não volta para a fila parada do Room. As saídas são publicadas a cada `RUN_QUEUE_UI_COALESCE_MS` (250 ms); um item que termina em seguida não reinicia essa espera. O texto de progresso e as transferências ativas não recolocam na fila um item que já saiu. Durante o prefetch de miniaturas a tela Sync mostra essa fila viva, com o status em rodando e **Parar** disponível.

## Cancelamento e limites automáticos

- Cancelamento pelo usuário: o status mostra **Parando…** na hora, as chamadas HTTP em andamento são canceladas e os jobs filhos param. O próximo **Sincronizar agora** só começa depois que esse trabalho solta, e não herda o estado de parada. Cooldown (`CANCEL_COOLDOWN_MS`).
- Sync automático: o intervalo dos Ajustes, de 15 min a 12 h, padrão 15 min. Com envio ou download pendente, a nova tentativa pode ocorrer em 3 min.
- Durante sync: **MediaStore watcher suprimido** para evitar loop; idem após liberação de espaço local (janelas em [CONFIGURATION_REFERENCE.md](CONFIGURATION_REFERENCE.md)).

## Mutex e concorrência

| Recurso | Regra |
|---------|--------|
| `longTaskMutex` | Um sync completo ou enrichment longo por vez |
| `PARALLEL_UPLOADS` | Teto de 5 envios. Com o app minimizado e o celular folgado, sobe para 16. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive quem já esperava. Fora dela, calor e a thread principal parada podem baixar |
| `ThumbnailPace` | Ritmo do sync em massa: 16 com o app minimizado e o celular folgado, 8 nos demais casos. Com a tela de sincronismo aberta, sobe para 16 na hora, inclusive o arquivo que já esperava com o teto antigo, e não desce. Fora dela, uso da galeria, rolagem e foto aberta não baixam. O 16 segura a memória do EXIF e da miniatura e evita subir o HTTP 429. Aquecimento, ou a thread principal parada, descem o teto um degrau por vez. O processador alto deste app no cache ou no sync não baixa o teto. Sem calor e com a tela respondendo, o teto sobe de novo |
| `galleryMetadata` | Flow Room com debounce 450 ms. Relê quando muda a quantidade, o estado da nuvem, a data ou o GPS |

## Flag de capacidade

`SyncCapability.bidirectionalSyncEnabled = true`. O sync ainda depende de permissões, da conta OneDrive ou Dropbox e do volume de mídia no aparelho.
