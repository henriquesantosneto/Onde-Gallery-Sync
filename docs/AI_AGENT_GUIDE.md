# Guia para agentes de IA — manutenção correta do OneGallery Sync

Documento normativo: ao implementar ou corrigir código, a IA **deve** alinhar-se a estes fatos e invariantes. Se o código e este guia divergirem, **corrigir o código ou atualizar este guia** no mesmo PR/commit.

## 1. Modelo mental (não negociável)

```text
MediaStore ──────────┐
Graph / Dropbox / SAF ├──► SyncCoordinator ──► sync_metadata (Room) ──► GalleryViewModel ──► Compose
                      │         │
                      │         ├──► cache/thumbs, cache/originals
                      │         └──► SyncUiState (tela Sync)
```

- **Nunca** fazer a grade ler MediaStore, Graph ou Dropbox diretamente para listar a biblioteca.
- **Pode** ler essas fontes dentro do coordinator ou dos repositórios para **atualizar** Room e cache.

## 2. Invariantes de sincronização

### 2.1 Mutex e deferrals

| Invariante | Implementação |
|------------|----------------|
| Um pipeline longo principal | `SyncCoordinator.longTaskMutex` |
| Auto-sync não compete | `shouldDeferAutomaticBidirectionalSync()` — usado por `SyncWorker` e `runBidirectionalSync`. Miniaturas em andamento não fazem o worker desistir; o sync espera o mutex. |
| Cold start com a tela aberta | Auto-sync espera a primeira janela visível pintada (`markGalleryUsableForAutoSync`). Snapshot sozinho não libera. Índice local e MediaStore da abertura seguem. Sem activity/ViewModel, o WorkManager não espera pintura. Sync manual ignora a trava. |
| Galeria em uso | A pausa dura 2 minutos sem toque (`GalleryGridScrollGate.GALLERY_USE_PAUSE_MS`). Entrar na galeria ou no álbum começa o contador. Qualquer toque regenera. Enquanto o contador corre, ou enquanto a grade rola, pausam o sync automático, **Sincronizar agora**, o índice em massa, o GPS, as miniaturas em massa e a montagem de álbuns que a tela aberta não está esperando. Na aba Álbuns, com a lista ainda no indicador, a montagem segue. A janela visível da tela aberta continua, inclusive as capas. Na tela do sincronismo a pausa por uso não entra, e essa tela continua mostrando o andamento. Fora dela, Ajustes e a notificação mostram **Pausado** no lugar da barra de status. O passo e o percentual de antes ficam guardados e voltam quando a pausa solta. O arquivo já aberto termina, sem publicar percentual. A etapa da nuvem fica marcada em `resumeCloudAfterLocalPrep`. **Indexando arquivos da nuvem…** só entra como etapa depois que essa espera solta o primeiro arquivo. Segue desse ponto. Mais de 8 linhas no índice, ou 3 erros novos, durante a pausa: recomeça pelo aparelho. Listagem da grade, miniaturas da janela visível, capas sob demanda e releitura da grade não pausam. O primeiro sincronismo não pausa pelo uso da galeria, para a grade ter o que exibir. Depois que esse sync conclui (`lastBidirectionalSyncCompletedAtMs` deixa de ser 0), a pausa pelo uso volta. **Sincronizar agora** ainda ignora o intervalo, o portão da abertura, o Wi‑Fi e a bateria baixa. Precisa de alguma rede e do mutex. O portão e os 25 s não mudam. |
| Intervalo mínimo auto bidirecional | `SyncPreferences.backgroundSyncIntervalMinutes` (15 min a 12 h, padrão 15 min) |
| Cooldown pós-cancelamento | `CANCEL_COOLDOWN_MS` |
| Fim do sync | Envio, download e índice encerram `isRunning`. A tela volta ao status final e **Sincronizar agora** fica disponível. Miniaturas seguem em segundo plano, sem recolocar a tela em “Sincronizando” nem em 0%. O toque em **Sincronizar agora** marca `syncStartPending`, solta o mutex das miniaturas e o botão espera até o sync começar. Enquanto essa etapa ainda segura a vez, o status fica no grupo do sincronismo e mostra o passo e o progresso reais, como miniaturas ou a indexação do aparelho. |

### 2.2 Loop infinito (regressões conhecidas)

**Não fazer:**

- Disparar `runBidirectionalSync` em **dois lugares** no cold start (ex.: `OneGalleryApp` + `GalleryViewModel.init`).
- Reagir ao MediaStore **durante** sync sem supressão (`MEDIA_LIBRARY_SUPPRESS_DURING_SYNC_MS`).
- Reagir ao MediaStore logo após **liberação de espaço local** sem janela de supressão.
- Atualizar `galleryMetadata` na UI **sem debounce** (450 ms) em mass upsert. A grade relê o índice quando muda a quantidade, o estado da nuvem, a data ou o GPS.
- Coletar `galleryMetadata` como fluxo frio: cada coletor releria o índice inteiro e a abertura ficaria na bolinha. O coordinator compartilha uma leitura só.

**Fazer:**

- Consultar `MediaLibraryChangeWatcher` e `SyncPreferences.shouldDeferBackgroundSyncByTime()` antes de enfileirar work.
- Usar `BackgroundSyncScheduler.enqueueSyncSoon` com REPLACE para debounce.

### 2.3 Reconciliação

- Upload se ausente/desatualizado no remoto; comparação usa timestamp em segundos (+ tolerância ~2 s), tamanho e o hash da nuvem ativa (**QuickXorHash** no OneDrive, **content_hash** no Dropbox).
- Nuvem mais nova → `PENDING_DOWNLOAD` / placeholder; **original completo não** no prefetch em massa.
- Arquivo que já estava na nuvem e sumiu de lá → apagar também no aparelho só depois de a consulta do item confirmar que ele não existe mais. Falha de acesso à nuvem não apaga foto do celular. Foto nunca enviada continua para upload. Se o Android não deixar apagar agora, marcar **`pendingDeleteTarget`** e consultar de novo antes da próxima tentativa.

### 2.4 Modos (`SyncMode`)

Alterações em upload/list/download/delete **devem** passar pelos switches centralizados no coordinator (`listRemoteFiles`, `uploadLocalFile`, `downloadRemoteFile`, `deleteRemoteFile`). Não chamar `OneDriveRepository` da UI.

## 3. Invariantes de UI / galeria

### 3.1 Visibilidade

Arquivo: `GalleryBrowseVisibility.kt`

- Foto ou vídeo ainda no aparelho entra na grade e nos álbuns com a miniatura do MediaStore (`canBrowseFromMediaStore`).
- Item só na nuvem só aparece com miniatura já gravada em `cache/thumbs` (`hasCachedThumbnailFile`). Sem esse JPEG o item da nuvem fica de fora. A célula não pinta cinza enquanto a miniatura da nuvem carrega. Vídeo só na nuvem, depois das tentativas do próximo sync agendado, entra com o ícone de sem miniatura (`missingThumbnail`).
- A célula desenha `cache/thumbs_grid` (até 512 px). A foto aberta usa o JPEG de 1280 px. A visibilidade não depende do arquivo da grade.
- Miniatura nova atualiza só o caminho gravado. Se a ordem da grade não mudou, não cancelar o decode das outras células.
- O spill da sessão hidrata fora de `Application.onCreate`. A galeria espera `awaitGallerySpillHydrated()` antes de tratar o cache do processo como vazio. Essa espera só começa depois que `galleryBootstrap`, `loading` e `indexHydrated` já existem: `viewModelScope` na thread principal pode rodar o bloco ainda no construtor. Com o spill restaurado, a grade aparece sem esperar a primeira leitura do Room nem os álbuns do usuário. Na reabertura, se o spill casa com o índice, a lista salva e as miniaturas da janela visível aparecem no topo, sem remontar o catálogo e sem restaurar a rolagem. Sync, prefetch e MediaStore esperam essa janela. A grade de fotos não espera a montagem dos álbuns. O snapshot vazio inicial do `librarySnapshotCore` não marca a grade como pronta: a bolinha permanece até o primeiro snapshot real (spill, Room ou bootstrap local). Sair de Fotos para Ajustes desmonta a grade. Ao voltar, restaurar a última lista montada, a posição de rolagem e só as miniaturas da janela visível. Não recomeçar a grade vazia nem cair no topo. Tocar de novo na aba Fotos continua pedindo o topo.
- O spill das listas de álbuns grava `locationChecksum` junto com o catálogo. Na reabertura, pastas e locais salvos voltam se essa assinatura casa. Não remontar a lista só porque o processo fechou. A capa do álbum e do local pinta a mesma miniatura da grade: JPEG já gravado primeiro, depois MediaStore. A célula não fica no ícone enquanto essa miniatura puder ser lida. Só a escolha da foto fica salva. Não gerar nem regravar outra imagem de capa. A célula visível pede a capa. Não há segunda leitura do MediaStore da janela inteira. Abrir um álbum ou um local não pede miniatura: a grade carrega na rolagem, como Fotos. Cada abertura começa no começo e não restaura a rolagem anterior.
- Zerar o índice chama `clearGallerySessionAfterIndexReset()`. Não restaurar spill nem sessão se o JPEG da amostra não estiver mais no disco.
- Zerar o índice e qualquer troca de modo, pasta ou provedor chamam `clearSyncIndex`. Isso derruba a sessão da galeria e recomeça índice, cache, ponto de listagem e progresso. Não apaga foto do celular nem arquivo na nuvem. A conta Microsoft ou Dropbox continua, porque a reconfiguração reaproveita a sessão já salva. O sync seguinte é o mesmo `runBidirectionalSync`, que indexa o aparelho antes da nuvem. No modo só local, a indexação do aparelho recomeça com o índice vazio. Não criar outro caminho de limpeza nem pular o aparelho com o índice vazio.
- Zerar o índice, trocar a pasta, trocar o provedor e mudar para galeria local chamam `interruptSyncForConfigurationChange` antes do próximo passo. O sync da nuvem para na hora, sem a pausa do **Parar**.
- Mudar para galeria local grava `LOCAL_ONLY` antes de recomeçar o índice. A pasta do OneDrive pode continuar salva. Na abertura, `repairPersistedConnection` só restaura a nuvem se o modo nunca foi gravado. Não devolver o app ao OneDrive depois que a pessoa escolheu só o aparelho.
- Na galeria só no aparelho, o ícone da grade é o celular para foto que está no aparelho. Não mostrar a nuvem com visto só porque o índice ainda guarda o id antigo da nuvem. Foto `LOCAL_ONLY` também fica com o celular.
- Arquivo no aparelho que ainda não cruzou com a nuvem mostra o ícone do aparelho. A nuvem com visto só aparece depois que a comparação marcou `SYNCED` e o id remoto está no índice. A listagem pode gravar o id antes disso; a indexação do aparelho não promove `LOCAL_ONLY` para `SYNCED` só porque esse id existe.
- `SyncForegroundService` chama `startForeground` no `onCreate` e no `onStartCommand` antes de qualquer parada ou leitura lenta. Zerar o índice espera essa promoção fora da thread principal. Não começar a limpeza do índice enquanto o serviço ainda não entrou em primeiro plano.
- A notificação visível espera `VISIBLE_DELAY_MS` (5 s). O `startForeground` continua imediato, com canal silencioso. Se o trabalho acabar antes, o ícone da barra não aparece.
- A chave `notificationsEnabled` vem desligada. Desligada, o aviso some o quanto o Android permitir: canal `onegallery_sync_quiet_v2`, sem passo e sem percentual, e a abertura não pede `POST_NOTIFICATIONS`. O `startForeground` segue, para o app não fechar. `ensureChannel` não apaga canal: com o serviço em primeiro plano o Android recusa e o app cai. Se a permissão já foi concedida, o Android ainda pode manter a notificação mínima do serviço. Ligada, o aviso aparece e a permissão é pedida se faltar.
- A notificação não mostra **Pronto para sincronizar.** Esse texto fica na tela. Pausado, adiado ou esperando, se a notificação só existia para esse aviso, ela sai. Com sync em andamento, o progresso continua.
- No modo só aparelho, não enfileirar sync de nuvem (periódico, rede, bateria, watcher, boot). O observador do MediaStore continua indexando o aparelho. `runBidirectionalSync` nesse modo não valida a nuvem, não deixa `resumeCloudAfterLocalPrep` ligado e não falha com “Modo só galeria local”.
- Escolher o modo na primeira configuração ou reconfigurar começa o trabalho na hora: pasta da nuvem chama o mesmo `runBidirectionalSync`; só aparelho indexa o aparelho. Escolher a pasta da nuvem também religa o observador do MediaStore. Não disparar outro auto-sync na abertura do app.
- Foto ou vídeo criado no celular entra no índice e na grade sem esperar o sync da nuvem. Se o mutex estiver ocupado, gravar só o arquivo novo. A grade relê o índice na hora, sem o atraso longo do prefetch.

Alterar visibilidade **sem** alterar esta função (ou o mapper) quebra o contrato documentado em `GALLERY_AND_ALBUMS.md`.

### 3.2 Refresh e capas

| Evento | Comportamento esperado |
|--------|-------------------------|
| Miniatura commitada (fora bulk) | `notifyGalleryDisplayRefresh()` + `scheduleAlbumCoverRevisionForPath` |
| Miniatura commitada (bulk prefetch) | **Não** refresh imediato da galeria; coalesce **20 s** (`GALLERY_DISPLAY_REFRESH_DURING_PREFETCH_MS`); capas ainda agendadas |
| Fim do prefetch bulk | `notifyGalleryDisplayRefresh()` + `flushPendingAlbumCoverRevisions()` |

### 3.3 Progresso paralelo (tela Sync)

Arquivo: `SyncCoordinator` — `activeSyncItemsBacking`, `scheduleActiveItemsPublish()`

**Proibido:** `upsertActiveSyncItem` ler `_state.value.activeItems` em thread IO (race → lista infinita ou itens fantasma).

**Obrigatório:** `removeActiveSyncItem` em `finally` após cada transferência/thumbnail worker. `removeFromRunQueue` agenda a saída com `RUN_QUEUE_UI_COALESCE_MS`; não reiniciar esse prazo a cada item, senão a fila fica parada enquanto só a primeira linha muda. Indexação, data de captura, GPS, comparação, envio, registro, miniaturas e saneamento publicam a fila viva e tiram cada item ao terminar. Com o sync ocupado, a tela não volta para a fila parada do Room.

Throttle progresso: `ACTIVE_ITEM_PROGRESS_MIN_INTERVAL_MS` (280 ms).

O ritmo do sync em massa é automático (`ThumbnailPace`): miniaturas, envio, GPS e itens só na nuvem. **16** com o app minimizado se o processador estiver folgado e o celular sem aquecer. Esse 16 é o teto desse reforço de recurso: acima disso a memória da miniatura e do EXIF, e o HTTP 429 da nuvem, comem o ganho. Fora desse reforço o paralelo fica em **8**. Com a tela de sincronismo aberta, o paralelo sobe para **16** na hora, inclusive o arquivo que já esperava com o teto antigo da etapa, e não desce por calor, recurso, pausa da galeria ou outro teto. Fora dela, uso da galeria, rolagem e foto aberta não baixam esse número: a pausa por uso já espera o próximo arquivo. Fora desses reforços, cada etapa respeita o próprio teto. O uso do processador é o deste app, por `Process.getElapsedCpuTime()`, porque qualquer celular libera essa leitura. Esse uso alto no cache ou no sync é trabalho normal e não baixa o teto. Se o celular aquecer, ou a thread principal ficar parada por 1,5 s, o teto desce um degrau por vez, 16, 8, 4, 2, 1, até aliviar. Sem calor e com a tela respondendo, sobe um degrau por vez. A leva de miniaturas não prende o paralelo no número do início.

Na rolagem a grade só pinta a miniatura que já está na memória. Com a lista parada, o decode lê o JPEG já salvo. A sessão fica em dois terços do large heap, até 384 MB, com 160 MB reservados para o resto do app. O cache não come essa reserva. O índice da galeria e a fila de miniaturas são lidos em páginas.

## 4. Invariantes de miniaturas e rede

Ordem em `ensureThumbnailCachedOnIo`: cache → local URI → cached original → Graph thumb → prefix image.

- Clientes HTTP do Graph e do Dropbox **com timeouts** (connect/read/call) — não remover sem substituir.
- HTTP 401 da Graph: `runWithToken` renova o token com `forceRefresh` e repete a chamada uma vez, inclusive quando o download parcial falha com `IOException`. Não tratar só `HttpException`.
- Miniatura na nuvem: Graph no OneDrive; `files/get_thumbnail_v2` no Dropbox, com prefixo do arquivo se a miniatura falhar.
- Prefetch limitado por sync: `THUMB_PREFETCH_MAX_TOTAL_PER_SYNC`, `THUMB_PREFETCH_MAX_ROUNDS` — evita ficar preso só em miniaturas.
- O app prepara as miniaturas até a galeria ficar pronta. A grade só mostra item com miniatura gravada, e na rolagem só pinta o que já está na memória. O paralelo do sync segue recursos e temperatura. Uso da galeria, rolagem e foto aberta não baixam esse número.

## 5. Invariantes de background

| Componente | Constante / nome |
|------------|------------------|
| Periodic work | `SyncWorker.UNIQUE_NAME`, intervalo dos Ajustes (15 min a 12 h, padrão 15 min) |
| One-shot | `IMMEDIATE_UNIQUE`, delay típico 30 s |
| Boot delay | ~90 s |
| Watcher debounce | índice da grade 400 ms; sync em segundo plano 8 s e delay 30 s |

Work só se `backgroundSyncAlwaysEnabled && hasCompletedSetup && !isAutoSyncPaused()`.

Bateria: a regra `pauseSyncOnLowBattery` vem ligada, com limite padrão **30%** (`pauseSyncBatteryPercent`, de 5 a 80). Ligada, sem carregar e no limite ou abaixo: o sync automático da nuvem pausa. Índice do aparelho, miniaturas do MediaStore, o observador e o modo só aparelho seguem. **Sincronizar agora** faz o sync completo, inclusive a nuvem, e a bateria baixa não cancela esse sync manual. Com carregador, ou com a regra desligada, o sync automático da nuvem volta.

Só Wi‑Fi: `wifiOnly` vem ligado. O sync automático espera rede sem medição. **Sincronizar agora** faz o sync da nuvem também nos dados móveis, e sair do Wi‑Fi não cancela esse sync manual. Sem rede nenhuma, o sync para.

Foreground: a tela sempre inicia o sync pelo `SyncForegroundService`. O trabalho fica no processo e o serviço segura a notificação com o app aberto ou em segundo plano. Minimizar ou trocar de app não recomeça a nuvem. O WorkManager espera o serviço ou o pede de novo se o processo morrer. A notificação acompanha o sync, zerar o índice, a checagem da galeria, limpar órfãos, indexar o aparelho, GPS, download de preview e data de captura. O serviço sobe uma vez; depois disso a notificação é atualizada no lugar, sem novo `startForegroundService`. O texto traz o passo geral em curso, como listar a pasta da nuvem, e o percentual do processo inteiro. Com o sync pausado pelo uso da galeria, a notificação mostra **Pausado** sem a barra e, ao soltar, volta o passo e o percentual que havia. Operações de cada arquivo ficam na fila e não trocam o status nem a notificação. Miniaturas mostram o total que faltava, sem falar em leva. Na tela Sync, só a validação inicial de **Preparando sincronismo** fica sem percentual; as outras etapas mostram a barra do processo e a da operação. Cada arquivo do aparelho é fechado de uma vez, no passo **Indexando arquivos do aparelho…**, antes dessa validação: índice, data de captura e miniatura. Arquivo igual ao índice, com a data já lida e a miniatura pronta, segue sem reabrir o original. O GPS não segura esse pulo. Miniatura local que ainda faltar é gerada de novo nesse passo, antes da checagem da conta. A listagem da nuvem grava cada página no índice e não guarda a pasta inteira na memória. Se o sync parar, a listagem continua do ponto gravado. Na nuvem, o passo se chama **Indexando arquivos da nuvem…**. O item sai da fila só quando esse trabalho dele termina. A mídia local não abre depois um passo geral de miniaturas ou de data. O GPS abre o passo final do grupo. O GPS do arquivo original entra no índice no passo final, e a aba Locais remonta quando latitude, longitude ou o rótulo mudam. A nuvem continua um passo depois do aparelho. Nesse passo, cada item só na nuvem também é fechado por vez, com registro, data de captura e miniatura. Miniatura da nuvem que ainda faltar é gerada de novo nesse passo, antes de Finalizando. Depois da indexação, o grupo abre **Indexando localização (GPS)…** e lê o GPS do aparelho e da nuvem. A leitura de GPS passa uma vez por arquivo e a contagem não ultrapassa o total. Foto sem GPS no arquivo fica marcada como já lida e não volta para essa leitura. A nuvem só entra depois dessa geração local. Se o sync parar numa etapa da nuvem, a retomada conclui essa etapa e só então recomeça pelo aparelho. HTTP 429 do OneDrive tenta 5 vezes; se continuar, o próximo sync espera o intervalo e começa pelo aparelho. A validação da conta roda fora da tela principal, para o preparando não travar a interface. A conta Microsoft é lida fora da tela principal e o token silencioso continua na thread própria da renovação. **Entrar com Microsoft** abre a entrada da conta na hora. Com a sessão pronta, a lista de pastas abre mesmo se a escolha da nuvem estiver na tela. A renovação da sessão em segundo plano espera a configuração da nuvem terminar, para não segurar esse login. A tela de login mostra o card do Azure só quando falta configuração. **Checagem completa da galeria** percorre todos os arquivos e só completa data ou miniatura que ainda faltam. O GPS continua no passo próprio. Foto já conferida, inclusive sem GPS, permanece marcada e não é reaberta.

## 6. Roteiro: onde implementar X

| Pedido do usuário | Ler primeiro | Arquivos principais |
|-------------------|--------------|---------------------|
| Sync trava / loop | §2.2, BACKGROUND_AND_TRIGGERS | `SyncCoordinator`, `OneGalleryApp`, `GalleryViewModel`, `MediaLibraryChangeWatcher` |
| Falta mídia na nuvem | ONEDRIVE_INTEGRATION, DROPBOX_INTEGRATION, SYNC_PIPELINE | `OneDriveRepository`, `DropboxRepository`, reconciliação no coordinator |
| Nuvem não aparece na galeria | GALLERY_AND_ALBUMS, THUMBNAILS | `GalleryBrowseVisibility`, prefetch, `GalleryMapper` |
| Barras paralelas erradas | §3.3 | `SyncCoordinator`, `SyncStatusScreen` |
| ANR / UI congela | §3.3, THUMBNAILS | throttle progress, bulk refresh, debounce metadata |
| Exclusão | DELETES_AND_SPACE | `pendingDeleteTarget`, `MediaDeleteRequestRouter` |
| Nova preferência | CONFIGURATION_REFERENCE | `SyncPreferences`, `SettingsScreen` |
| Novo modo nuvem | ONEDRIVE_INTEGRATION, DROPBOX_INTEGRATION | `SyncMode`, coordinator switches, setup UI |

Mapa expandido: [CODE_MAP.md](CODE_MAP.md).

## 7. Anti-padrões (histórico real do projeto)

| Anti-padrão | Por que falhou |
|-------------|----------------|
| Banner global de sync em todas as abas | Usuário pediu revert — progresso **só** na tela Sync |
| 8 miniaturas paralelas + post Main a cada byte | ANR / travamento |
| Refresh galeria a cada thumb no bulk | UI overload; substituído por coalesce durante o prefetch |
| `getAll()` Room a cada leva de prefetch sem limite | Sync “eterno” só em miniaturas |
| Ler `StateFlow.activeItems` na IO para upsert | Lista “Transferências em paralelo” crescia infinito |

## 8. Checklist antes de concluir tarefa (IA)

- [ ] Mudança respeita índice Room como fonte da UI?
- [ ] Item só na nuvem ainda exige miniatura já gravada, e o item do aparelho pode usar a miniatura do MediaStore?
- [ ] Mutex/deferral/watcher supression intactos?
- [ ] `activeItems` usa backing list se tocado?
- [ ] Constantes alteradas refletidas em `CONFIGURATION_REFERENCE.md`?
- [ ] Comportamento novo descrito em doc temático ou § invariante aqui?
- [ ] `./gradlew :app:assembleDebug` OK?
- [ ] APK: só se usuário disse **Sim** para publicar (`.cursor/rules/apk-on-sim.mdc`)?

## 9. Testes manuais sugeridos (pós-mudança em sync/UI)

1. Sync manual completo — fases na tela Sync.
2. Pós-sync miniaturas — o paralelo segue recursos e temperatura, sem baixar por uso da galeria; a fila da tela Sync mostra no máximo 48 linhas; o contador não cresce infinito.
3. Álbum da nuvem enche durante o prefetch, com refresh agrupado.
4. Background: boot/rede não entram em loop (intervalo dos Ajustes / supressão).
5. Item cloud-only aparece após thumb; original só no detalhe.

## 10. Documentos irmãos

- [ARCHITECTURE.md](ARCHITECTURE.md)
- [SYNC_PIPELINE.md](SYNC_PIPELINE.md)
- [CONFIGURATION_REFERENCE.md](CONFIGURATION_REFERENCE.md)
- [CODE_MAP.md](CODE_MAP.md)
- [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md)
- [MULTICLOUD.md](MULTICLOUD.md)
