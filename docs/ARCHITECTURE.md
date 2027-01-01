# Arquitetura — OneGallery Sync

## Objetivo do produto

Galeria Android **nativa** (Kotlin + Jetpack Compose) que substitui a integração descontinuada **Galeria Samsung ↔ OneDrive**, com:

- Sincronização **bidirecional** com Microsoft OneDrive (modo Graph) ou Dropbox. Os modos SAF e espelho local do OneDrive continuam disponíveis.
- Indexação de **toda mídia visível** no MediaStore (DCIM, WhatsApp, Downloads, etc., conforme permissões).
- **Uma grade** para itens locais e só na nuvem, com originais **sob demanda**.
- Álbuns por pasta, lugares (GPS), álbuns do usuário, mapa, aba de status de sync.

Documentação detalhada por tema: [README.md](README.md).

## Princípio central

```text
         ┌─────────────────────────────────────┐
         │         sync_metadata (Room)         │
         │  índice único: local + nuvem + meta  │
         └─────────────────────────────────────┘
              ▲                    │
              │ upsert/reconcile   │ observe (debounced)
              │                    ▼
    ┌─────────────────┐    ┌──────────────────┐
    │ SyncCoordinator │    │  GalleryViewModel │
    └─────────────────┘    └──────────────────┘
              ▲                    │
   MediaStore │ Graph/Dropbox/SAF  ▼
              │              Compose UI
```

Tudo que a galeria mostra passa por **`SyncMetadataEntity`**. MediaStore, OneDrive e Dropbox são **fontes** que o coordinator alinha com essa tabela.

## Camadas

| Camada | Pacote / pasta | Responsabilidade |
|--------|----------------|------------------|
| UI | `ui/` | Compose, navegação, interação |
| Sync | `sync/` | Orquestração, política, estado de sync, foreground |
| Dados locais | `data.local/` | MediaStore, cache, EXIF/GPS, exclusão scoped |
| Persistência | `data.local.db/` | Room DAOs/entities |
| Nuvem OneDrive | `data.onedrive/` | Graph API, SAF, espelho Pictures |
| Nuvem Dropbox | `data.dropbox/`, `data.cloud/` | OAuth PKCE, API Dropbox, contrato `CloudSyncBackend` |
| Auth | `auth/`, `data.dropbox/` | MSAL e sessão Dropbox |
| Background | `worker/` + receivers | WorkManager, boot, watcher |

## Componentes singleton (Application)

`OneGalleryApplication` constrói e expõe:

- `AppDatabase`, `SyncMetadataDao`, `UserAlbumDao`
- `LocalMediaRepository`, `MediaCacheRepository`
- `OneDriveRepository`, `SaOneDriveRepository`, `LocalMirrorRepository`
- `DropboxRepository`, `DropboxAuthManager`, `CloudSyncBackendRegistry`
- `SyncCoordinator` (coração do sync)
- `SyncPreferences`, prefs de pasta Graph/SAF/Dropbox
- `MsalAuthManager`
- `MediaLibraryChangeWatcher`
- `SyncTaskLauncher`

Também: Coil, guard de rede Wi‑Fi, guard de bateria. O re-agendamento do sync em segundo plano sai da frente da primeira tela. O MapLibre sobe só quando o mapa abre.

## SyncCoordinator (resumo)

O coordinator concentra:

- Indexação local e listagem remota
- Reconciliação upload/download/delete **lógico**
- Estado `SyncUiState` (fase, fila, transferências ativas, mensagens)
- Flows: `galleryMetadata`, `albumCoverRevisions`, `galleryDisplayRefreshEpoch`
- Na indexação do sync, cada arquivo do aparelho lê a data de captura, gera a miniatura e só então sai da fila. O item só na nuvem segue o mesmo fechamento, sem GPS. Depois da indexação, o passo **Indexando localização (GPS)…** lê o GPS do aparelho e da nuvem. A grade e os locais remontam quando essas coordenadas entram no índice.
- Depois do sync: o download de preview mantém a tela em rodando. Capas seguem em segundo plano. A data de captura já saiu em cada arquivo e o GPS saiu no passo final do grupo. A leitura manual de GPS fica em `refreshPhotoLocations`.
- APIs de UI: álbuns usuário, mover itens, download original, exclusões

Concorrência:

- **`longTaskMutex`**: um pipeline longo por vez
- Semáforos para uploads (5) e miniaturas (8)
- Lista **`activeSyncItemsBacking`** separada do StateFlow para progresso paralelo sem race

Detalhe das fases: [SYNC_PIPELINE.md](SYNC_PIPELINE.md).

## Modos de nuvem

Enum `SyncMode`: `LOCAL_ONLY`, `ONEDRIVE_LOCAL_MIRROR`, `ONEDRIVE_FOLDER`, `ONEDRIVE_GRAPH`, `DROPBOX`.

O coordinator escolhe implementação em `listRemoteFiles`, `uploadLocalFile`, `downloadRemoteFile`, `deleteRemoteFile`. Graph e Dropbox usam `CloudSyncBackendRegistry`.

Referência: [ONEDRIVE_INTEGRATION.md](ONEDRIVE_INTEGRATION.md), [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md), [MULTICLOUD.md](MULTICLOUD.md).

## UI da galeria

- **`GalleryMapper`**: Entity → `GalleryDisplayItem` (thumb model, URIs, badges).
- **`GalleryBrowseVisibility`**: a grade e os álbuns só mostram o item com miniatura já em cache.
- **`GalleryViewModel`**: combine metadata + prefs + revisões de capa → `GalleryUiState`.

Referência: [GALLERY_AND_ALBUMS.md](GALLERY_AND_ALBUMS.md).

## Background

WorkManager no intervalo dos Ajustes (padrão 15 min) + one-shot debounced; boot; MediaStore observer; callback de rede.

Referência: [BACKGROUND_AND_TRIGGERS.md](BACKGROUND_AND_TRIGGERS.md).

## Segurança e exclusões

Exclusão na grade usa confirmação. Arquivo que já estava na nuvem e sumiu de lá também sai do aparelho. Se o Android não deixar apagar agora, a linha fica com `pendingDeleteTarget`. Android 11+ delete scoped via `MediaDeleteRequestRouter`.

Referência: [DELETES_AND_SPACE.md](DELETES_AND_SPACE.md).

## Diagrama de deploy lógico

```mermaid
flowchart TB
    subgraph device [Aparelho Android]
        UI[Compose UI]
        SC[SyncCoordinator]
        Room[(Room sync_metadata)]
        Cache[cache/thumbs + originals]
        MS[MediaStore]
        UI --> SC
        UI --> Room
        SC --> Room
        SC --> Cache
        SC --> MS
    end
    subgraph cloud [Nuvem]
        Graph[Microsoft Graph OneDrive]
        Dropbox[API Dropbox]
        ODApp[App OneDrive espelho]
    end
    SC -->|ONEDRIVE_GRAPH| Graph
    SC -->|DROPBOX| Dropbox
    SC -->|SAF| Graph
    SC -->|LOCAL_MIRROR| ODApp
```

## Escopo e limitações honestas

| Área | Nota |
|------|------|
| Conflitos | Timestamps em segundos + hash da nuvem ativa (QuickXorHash no OneDrive, content_hash no Dropbox) |
| WhatsApp / OEM | Visibilidade depende de permissões e fabricante |
| Graph | Requer app registrado no Entra ID |
| Dropbox | Requer `DROPBOX_APP_KEY` no APK e o redirect `onegallery://dropbox-auth` |
| Volume enorme | Prefetch de miniaturas limitado por passagem; múltiplos syncs completam o índice |
| Paridade Samsung | Objetivo funcional, não certificação oficial Microsoft/Samsung |

`SyncCapability.bidirectionalSyncEnabled = true` no código.

## Onde ler a seguir

1. [SYNC_PIPELINE.md](SYNC_PIPELINE.md) — fluxo completo
2. [DATA_AND_INDEX.md](DATA_AND_INDEX.md) — schema e estados
3. [CONFIGURATION_REFERENCE.md](CONFIGURATION_REFERENCE.md) — números e limites
4. [DEVELOPMENT.md](DEVELOPMENT.md) — build e release
