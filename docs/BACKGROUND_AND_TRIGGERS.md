# Sincronização em segundo plano e gatilhos

## Objetivo

Manter o índice `sync_metadata` alinhado com o MediaStore e com a nuvem ativa (OneDrive ou Dropbox) **sem exigir que o app esteja aberto**, respeitando Wi‑Fi, bateria, pausa manual e anti-loop.

## Componentes

| Componente | Arquivo | Função |
|------------|---------|--------|
| WorkManager periódico | `worker/SyncWorker.kt` | Chama `runBidirectionalSync(userInitiated = false)` |
| Agendador | `worker/BackgroundSyncScheduler.kt` | Periodic no intervalo dos Ajustes + one-shot com delay |
| Boot | `sync/BootCompletedReceiver.kt` | Após boot/update, sync ~90 s depois |
| MediaStore | `sync/MediaLibraryChangeWatcher.kt` | ContentObserver imagens/vídeos |
| Rede | `OneGalleryApplication.registerWifiSyncNetworkGuard` | Callback de rede padrão |
| Bateria | `OneGalleryApplication.registerBatterySyncGuard` | `ACTION_BATTERY_CHANGED`; ao sair do bloqueio, agenda sync em 5 s |
| Foreground | `sync/SyncForegroundService.kt` + `SyncForegroundGuard` | O mesmo serviço executa o sync com o app aberto ou em segundo plano. A notificação acompanha a operação longa. O texto diz Dropbox ou OneDrive conforme o provedor |

## WorkManager

### Trabalho periódico

- **Nome único:** `onegallery_bidirectional_sync` (`SyncWorker.UNIQUE_NAME`).
- **Intervalo:** o escolhido em Ajustes, de 15 min a 12 h, padrão 15 min (`PeriodicWorkRequestBuilder`).
- **Vídeo sem miniatura:** o sync agendado (`userInitiated = false`) tenta de novo, até 3 vezes, o vídeo que o sync completo não conseguiu. Só depois disso a grade mostra o ícone de sem miniatura.
- **Rede:** `UNMETERED` se “só Wi‑Fi” ligado; senão `CONNECTED`.

### Trabalho imediato (debounced)

- **Nome único:** `onegallery_bidirectional_sync_now` (`IMMEDIATE_UNIQUE`).
- **Delay padrão:** 30 s (`enqueueSyncSoon`); **REPLACE** reinicia o timer se houver rajada de eventos.
- **Cooldown:** se cair no intervalo dos Ajustes (ou **3 min** com envios/downloads pendentes), agenda `onegallery_bidirectional_sync_deferred` (KEEP) em vez de descartar o gatilho.
- Usado por: watcher de biblioteca, callback de rede (~25 s), boot.

### Pré-condições (não enfileira se)

- `backgroundSyncAlwaysEnabled == false`
- modo só galeria local (`SyncMode.LOCAL_ONLY`): o watcher ainda indexa o aparelho, mas não agenda sync de nuvem
- Setup incompleto (`hasCompletedSetup == false`)
- `isAutoSyncPaused()` (usuário pausou)
- `shouldDeferBackgroundSyncByTime()` (cooldown pós-cancelamento / intervalo mínimo entre auto-sync)
- regra de bateria ligada e nível no percentual dos Ajustes ou abaixo, sem carregar (`pauseSyncOnLowBattery`, `pauseSyncBatteryPercent`, padrão 30%)
- um sincronismo bidirecional já em andamento (`isRunning`)

Miniaturas em andamento, com a notificação ainda visível, não impedem o próximo sync automático. O sync espera o mutex e começa quando a leva atual solta.

## Boot e atualização do app

`BootCompletedReceiver` escuta:

- `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`
- `MY_PACKAGE_REPLACED`
- `QUICKBOOT_POWERON` (alguns OEMs)

→ `BackgroundSyncScheduler.onDeviceBoot` → sync atrasado **90 s**.

## MediaLibraryChangeWatcher

- Observa URIs de imagens e vídeos no MediaStore enquanto a configuração inicial já terminou, mesmo com o sync em segundo plano desligado.
- Na hora, invalida a leitura local e grava no Room só o que mudou no aparelho, depois de **400 ms**. A foto nova entra na grade com a miniatura do MediaStore, sem esperar o JPEG do app e sem esperar o sync da nuvem. A grade relê o índice nessa hora, mesmo durante prefetch ou sync. Se o mutex estiver ocupado, o arquivo novo entra assim mesmo; a saída do que sumiu espera o mutex e tenta de novo. Foto que sumiu do MediaStore sai do índice nessa leitura, para não ficar célula cinza.
- Escolher a pasta do OneDrive ou do Dropbox, na primeira configuração ou ao reconfigurar, liga de novo o observador. Na primeira abertura o setup ainda não tinha terminado e o observador estava parado.
- **Debounce do sync:** 8 s (`DEBOUNCE_MS`) antes de reagir.
- Enfileira sync com delay **30 s** (`LIBRARY_CHANGE_DELAY_SEC`) para agrupar imports (WhatsApp, câmera). O `enqueueSyncSoon` padrão, usado por outros gatilhos, também é 30 s. No modo só aparelho essa fila de nuvem não entra; a leitura local do observador continua.
- O sync em segundo plano continua **suprimido** enquanto sync está rodando e por janelas após sync / liberação de espaço (evita ciclo infinito). A conferência completa do aparelho espera o mutex e tenta de novo. O arquivo novo não espera essa vez.

## Callback de rede (`OneGalleryApplication`)

- Quando a rede fica disponível e válida → `enqueueSyncSoon` (~25 s).
- Se política Wi‑Fi-only e rede é medida → cancela o sync automático em andamento. O sync pedido em **Sincronizar agora** segue nos dados móveis. Sem rede, o sync para.

## Foreground service

- Tipo `dataSync` (Android 14+).
- A tela sempre pede o sync a `SyncForegroundService`. O mesmo serviço segura o processo com o app aberto e depois de minimizar. Minimizar ou trocar de app não recomeça a etapa da nuvem. O WorkManager só espera esse serviço ou o pede de novo se o processo morrer.
- Se o Android recriar o serviço no meio do sync, o trabalho que já está no processo continua. `syncServiceRunActive` só pede o serviço de novo se esse trabalho tiver morrido com o processo. Parar, o Wi‑Fi no sync automático ou a bateria no sync automático limpam essa marca.
- A notificação **Sincronizando** aparece enquanto há operação longa: sync, zerar o índice, a checagem da galeria, limpar órfãos, indexar o aparelho, GPS, download de preview ou data de captura. Vale também se o app foi minimizado no meio. O texto mostra o passo geral em curso, como listar a pasta da nuvem, e a barra usa o percentual do processo inteiro, sem o nome do arquivo. Com o sync pausado pelo uso da galeria, a notificação mostra **Pausado** sem a barra e, ao soltar, volta o passo e o percentual que havia. Operações de cada arquivo não trocam esse texto. Quando o passo muda, a notificação acompanha. O serviço sobe uma vez; as mudanças seguintes só atualizam a notificação, para o Android não fechar o app com `ForegroundServiceDidNotStartInTimeException` enquanto a grade reconstrói o índice.
- `onCreate` e `onStartCommand` chamam `startForeground` na hora, com um texto fixo, antes de ler o sync. Zerar o índice pede o serviço fora da thread principal e espera essa promoção, até 4 s, antes de apagar o índice. Assim a limpeza da galeria não segura a thread principal antes do serviço entrar em primeiro plano.
- Esse primeiro `startForeground` usa o canal silencioso. O ícone da barra só aparece se o trabalho ainda estiver rodando depois de **5 s** (`VISIBLE_DELAY_MS`). Processo curto não pisca o ícone. Se o serviço precisar subir na hora, a promoção não espera esse atraso.
- Quando essa operação termina, para ou falha, a notificação sai. Parado, pausado, adiado ou esperando, a notificação não mostra **Pronto para sincronizar.** O progresso continua só enquanto o sync, o prefetch ou a outra operação longa seguem.
- A chave **Notificações** em Ajustes vem desligada. Desligada, o aviso some o quanto o Android permitir: canal `onegallery_sync_quiet_v2`, sem passo e sem percentual, sem republicar a cada etapa, e a abertura não pede a permissão de notificação. O sync continua. O serviço ainda chama `startForeground`, para o Android não fechar o processo. O canal não é apagado enquanto o serviço está no ar. Se a permissão já foi concedida, o Android ainda pode manter a notificação mínima desse serviço. Ligada, o aviso aparece.
- Se o processo voltar sem sync ativo, o serviço encerra e remove o aviso que tiver ficado.
- Ref-count em `SyncForegroundGuard` durante o sync.
- Canal: `onegallery_sync_v2`, notification id `4101`.

## Liga/desliga “sempre em segundo plano”

`BackgroundSyncScheduler.applyAlwaysOnPolicy`:

- **Ligado:** periodic WorkManager + `mediaLibraryChangeWatcher.start()`.
- **Desligado:** cancela works únicos/periódicos + `watcher.stop()`.

Chamado em `OneGalleryApplication.rescheduleBackgroundSync()` quando preferências mudam. Na abertura fria esse reagendamento vai para a fila da thread principal depois de `Application.onCreate`, para o WorkManager não segurar a primeira tela.

## Bateria

A regra vem ligada, com limite padrão de **30%**. Nos Ajustes dá para desligar ou escolher outro percentual, de 5% a 80%. Com a regra ligada, bateria no limite ou abaixo e sem carregador, o sync automático da nuvem pausa. A passagem do aparelho segue: índice, miniaturas do MediaStore, observador e modo só aparelho. Se o sync automático já estiver na nuvem, essa etapa para. **Sincronizar agora** faz o sync completo, inclusive a nuvem, mesmo com a bateria baixa, e a queda da bateria não cancela esse sync manual. Com o carregador ligado, o sync automático segue. Quando a bateria passa do limite, o carregador entra, ou a regra é desligada, a pausa da bateria é liberada e o sync automático é agendado de novo.

## Sync manual

- Aba **Sync** ou **Ajustes** → a tela chama `SyncForegroundService.requestSync` com `userInitiated = true` (ignora alguns deferrals de tempo, a pausa de bateria e o **Só Wi‑Fi**, mas ainda respeita mutex e exige alguma rede). Esse sync forçado segue fora do Wi‑Fi e com bateria baixa. Enquanto a galeria ou o álbum está em uso, ele também pausa. Ainda exige alguma rede e o mutex. A listagem da grade e as miniaturas da janela visível seguem.
- **Cold start:** com a tela aberta, o sync automático (WorkManager / rede / MediaStore) fica **adiado** até a primeira janela visível da galeria estar pintada: altura da biblioteca reservada e miniaturas visíveis já na memória, ou a janela vazia de verdade depois do snapshot. O sinal sai em `GalleryBlitGrid` / `GalleryScreen` e chama `markGalleryUsableForAutoSync`. Não espera a biblioteca inteira nem os álbuns. O primeiro snapshot sozinho não libera o sync. Só então o agendador enfileira sync com ~25 s de folga (`GALLERY_AUTO_SYNC_DELAY_AFTER_USABLE_MS`). No modo só aparelho essa fila não entra. Índice local, leitura do MediaStore e a montagem da galeria **não** esperam isso. Sync **manual** ignora a trava de abertura. Com o sync automático já em curso, o próximo arquivo espera enquanto o contador de 2 minutos do uso da galeria corre, ou enquanto a grade rola. Qualquer toque na galeria regenera o contador. O índice em massa, o GPS e as miniaturas em massa esperam o mesmo contador. Depois de 2 minutos sem toque, o sync continua do ponto. Na tela do sincronismo essa pausa por uso não entra. Enquanto a pausa segura, a tela mostra **Pausado** no lugar da barra de status e, ao soltar, volta o status que havia. **Sincronizar agora** também entra nessa espera enquanto a galeria ou o álbum está em uso. O arquivo já aberto não publica percentual. **Indexando arquivos da nuvem…** só aparece depois que o primeiro arquivo dessa etapa pode começar. Mudança pequena do índice segue. Acima de `GalleryUseSyncPause.INDEX_ROW_DELTA_LIMIT` (8) ou com `INCONSISTENCY_ERROR_LIMIT` (3) erros novos, a passagem recomeça pelo aparelho.
- **Segundo plano sem a tela:** se o processo acordou só pelo WorkManager e a activity da galeria não existe, o código **não** espera pintura. A trava de cold start só vale depois que `MainActivity` ou `GalleryViewModel` marcam a UI neste processo. Sem essa marca, `shouldDeferAutomaticBidirectionalSync` não segura o worker pela galeria, e o processo não fica bloqueado para sempre.
- Primeiro sync após escolha de pasta na nuvem: começa na hora pelo fluxo de setup (`OneGalleryApp` após login/pasta). A reconfiguração usa o mesmo caminho. No modo só aparelho, a escolha indexa o aparelho na hora e não relança sync de nuvem.

## Diagrama simplificado

```mermaid
flowchart LR
    subgraph triggers [Gatilhos]
        WM[WorkManager 15min]
        Boot[Boot 90s]
        MS[MediaStore 8s debounce]
        Net[Rede ~25s]
        User[Usuário Sync agora]
    end
    subgraph gates [Portões]
        P[Prefs setup + WiFi + pausa + bateria]
        T[Intervalo 12min auto]
        M[Mutex longTask]
    end
    SC[SyncCoordinator.runBidirectionalSync]
    triggers --> P --> T --> M --> SC
```

Ver também limites numéricos em [CONFIGURATION_REFERENCE.md](CONFIGURATION_REFERENCE.md).
