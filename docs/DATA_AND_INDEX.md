# Dados e índice da galeria

A **fonte da verdade da UI** é a tabela Room `sync_metadata`, não o MediaStore nem a listagem remota isoladamente.

## Room

- **Database:** `onegallery_sync.db`, versão **14** (`AppDatabase.kt`).
- **Migração:** da 12 para a 13 acrescenta as leituras já feitas de data e GPS. Da 13 para a 14 cria `remote_listing_seen`, a marca dos caminhos já vistos na listagem em curso. Outro upgrade de schema ainda usa o fallback destrutivo.

### `remote_listing_seen`

Só o caminho canônico. A listagem completa marca aqui cada arquivo encontrado. No fim, caminho do índice que não está nesta tabela não conta mais como presente na nuvem. Se esse arquivo já estava na nuvem e ainda tem cópia no aparelho, o sync apaga também no celular.

### `SyncMetadataEntity`

Chave primária: **`canonicalPath`** — caminho lógico estável que espelha a hierarquia na pasta de sync (ex.: `DCIM/Camera/IMG_….jpg`).

| Campo | Significado |
|-------|-------------|
| `displayName` | Nome do arquivo |
| `albumName` | Pasta/bucket para álbum de dispositivo |
| `userAlbumName` | Álbum criado pelo usuário (só organização local; nuvem inalterada) |
| `localMediaId` / `localContentUri` | Ligação MediaStore |
| `oneDriveItemId` | Id do item na nuvem ativa (Graph ou Dropbox) |
| `localModifiedAt` / `remoteModifiedAt` | Segundos epoch |
| `capturedAtSeconds` | Data de captura (EXIF / DATE_TAKEN). Na grade, se ela faltar, a ordem usa a data no nome do arquivo e só depois a modificação. |
| `localQuickXorHash` / `remoteQuickXorHash` | Hash para decidir upload: QuickXorHash no OneDrive, `content_hash` no Dropbox |
| `localGalleryRelativePath` | Pasta original no MediaStore, usada ao devolver o arquivo para a galeria |
| `localSizeBytes` / `remoteSizeBytes` | Tamanhos |
| `cloudState` | Ver enum abaixo |
| `cachedFilePath` | Original completo em cache local (se baixado) |
| `pendingDeleteTarget` | Exclusão aguardando confirmação |
| `lastError` | Última falha de sync |
| `locationLabel`, `latitude`, `longitude` | Lugar / mapa |
| `localCaptureTimeProbed` / `localGpsProbed` | A data e o GPS deste arquivo já foram lidos. Sem coordenada ou sem data, o sync e a leitura de GPS não reabrem o original. Arquivo trocado na nuvem volta a ser lido |
| `videoDurationMs` | Duração de vídeo |
| `localReleasedForSpace` | Usuário/sistema removeu cópia local de propósito |
| `localLastAccessedAtMs` | Para liberação automática por inatividade |

Índices: `cloudState`, `cloudState` + `pendingDeleteTarget`, `localMediaId`, `oneDriveItemId`.

### `UserAlbumEntity`

Álbuns manuais (título, id, timestamps). Itens referenciam via `userAlbumName` na linha de metadata.

### DAOs

- `SyncMetadataDao`: observe flows (metadata da galeria, fila pendente LIMIT 200, contagens).
- `UserAlbumDao`: CRUD álbuns do usuário.

## Caminhos canônicos (`SyncPaths`)

- Normalizam prefixos (`Pictures/`, DCIM, WhatsApp encurtado, etc.).
- Raiz lógica: a pasta escolhida no OneDrive (`GraphFolderPreferences`) ou no Dropbox (`DropboxFolderPreferences`). No Dropbox, caminho vazio é a raiz liberada para o app.
- `SyncPaths.collapseRepeatedMirrorFolder` evita `OneGallerySync/OneGallerySync` quando a pasta escolhida já tem esse nome.

## Estados na nuvem (`CloudSyncState`)

| Estado | UI / sync |
|--------|-----------|
| `LOCAL_ONLY` | Só no aparelho (ainda não enviado ou modo sem nuvem) |
| `SYNCED` | Par local ↔ remoto alinhado |
| `PENDING_UPLOAD` | Na fila para envio |
| `PENDING_DOWNLOAD` | Nuvem mais nova; original opcional |
| `CLOUD_ONLY` | Só na nuvem (sem arquivo local) |
| `ERROR` | Falha registrada em `lastError` |

## Exclusões (`PendingDeleteTarget`)

| Valor | Significado |
|-------|-------------|
| `NONE` | Sem exclusão pendente |
| `LOCAL` | Propagar remoção no aparelho |
| `REMOTE` | Propagar remoção na nuvem ativa |
| `BOTH` | Ambos |

Nada é apagado até confirmação na UI (detalhe em [DELETES_AND_SPACE.md](DELETES_AND_SPACE.md)).

## Cache de arquivos (`MediaCacheRepository`)

Diretórios sob cache do app:

- **`cache/thumbs/`** — miniaturas JPEG derivadas no aparelho ou baixadas do OneDrive ou do Dropbox. A grade só mostra o item quando este arquivo existe.
- **`cache/thumbs_grid/`** — cópia de até 512 px para desenhar a célula. A foto aberta usa o arquivo de 1280 px.
- **`cache/originals/`** — cópias completas baixadas sob demanda.

Commit atômico: arquivo staging → rename; callback `onThumbnailCommitted` avisa o coordinator.

## Fluxo de dados para a UI

```text
MediaStore / listagem da nuvem
        ↓
SyncCoordinator (upsert, reconcile)
        ↓
sync_metadata (Room)
        ↓
galleryMetadata Flow (debounce 450ms)
        ↓
GalleryMapper → GalleryDisplayItem
        (latitude, longitude e locationLabel entram na assinatura;
         mudança de GPS remonta a grade e os locais)
        ↓
GalleryViewModel (filtros, álbuns, mapa)
        ↓
Compose (GalleryScreen, AlbumsScreen, …)
```

## Deduplicação

`GalleryDisplayDedupe` remove duplicatas lógicas quando o mesmo conteúdo aparece com chaves diferentes (prioriza item com `oneDriveItemId`, etc.).

## Manutenção

- `compactDuplicateIndexRows()` — compactação de duplicatas no índice.
- `runIndexSanitation()` — passagem de saneamento pós-reconciliação.
