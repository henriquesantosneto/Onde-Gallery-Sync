# Mapa de código — referência rápida para IA

Caminhos relativos à raiz do repo: `app/src/main/java/com/onegallery/sync/`.

## Entrada e DI

| Responsabilidade | Arquivo |
|------------------|---------|
| Application, wiring singletons | `OneGalleryApplication.kt` |
| Activity, permissões, delete launcher | `MainActivity.kt` |
| Navegação Compose, setup, tabs | `ui/OneGalleryApp.kt` |
| Lançar jobs sync da UI | `sync/SyncTaskLauncher.kt` pede o sync ao `SyncForegroundService` |

## Sync (coração)

| Responsabilidade | Arquivo |
|------------------|---------|
| Orquestração completa | `sync/SyncCoordinator.kt` |
| Fases UI sync | `sync/SyncProgressPhase.kt` |
| Estado UI sync, fila, active items | `sync/SyncQueue.kt` (+ campos em coordinator) |
| Política lixeira, estados | `sync/SyncPolicy.kt`, `sync/CloudSyncState` (em SyncPolicy ou arquivo enum) |
| Caminhos canônicos | `sync/SyncPaths.kt` |
| Hash / fingerprint | `sync/ContentFingerprint.kt`, `sync/QuickXorHash.kt`, `data/dropbox/DropboxContentHash.kt` |
| HTTP em andamento cancelável | `data/cloud/InFlightHttpCalls.kt` |
| Preferências sync | `sync/SyncPreferences.kt` |
| Modo nuvem enum e nome da nuvem nas mensagens | `sync/SyncMode.kt` |
| Foreground service | `sync/SyncForegroundService.kt` segura o processo do sync; `sync/SyncForegroundGuard.kt` segura a notificação |
| Rede online/WiFi | `sync/NetworkMonitor.kt` |
| Bateria para o sync | `sync/BatteryMonitor.kt` |
| Boot | `sync/BootCompletedReceiver.kt` |
| Watcher MediaStore | `sync/MediaLibraryChangeWatcher.kt` |
| Saneamento índice | `sync/SyncIndexMaintenance.kt` |
| App em foreground | `sync/AppForegroundState.kt` |
| Ritmo do sync em massa | `sync/ThumbnailPace.kt`. Com a tela de sincronismo aberta, o paralelo sobe para 16 na hora, inclusive quem já esperava, e não desce |
| Pausa do sync com a galeria em uso | `sync/GalleryUseSyncPause.kt`, `GalleryGridScrollGate.galleryUseHoldsSync` — o contador dura 2 minutos sem toque e qualquer toque na galeria ou no álbum regenera. Enquanto corre, pausam sync automático, **Sincronizar agora**, índice em massa, GPS, miniaturas em massa e a montagem de álbuns que a tela aberta não está esperando. A janela visível segue. O aviso mostra **Pausado** e o arquivo já aberto não publica percentual. Na tela do sincronismo a pausa não entra. O primeiro sincronismo não pausa pelo uso |
| Exclusão pending enum | `sync/PendingDeleteTarget.kt` |
| Exclusão na nuvem espelhada no aparelho | `sync/CloudDeletionPolicy.kt` |

## Background

| Responsabilidade | Arquivo |
|------------------|---------|
| Worker | `worker/SyncWorker.kt` |
| Agendamento | `worker/BackgroundSyncScheduler.kt` |

## Dados locais

| Responsabilidade | Arquivo |
|------------------|---------|
| Room DB | `data/local/db/AppDatabase.kt` |
| Entidade índice | `data/local/db/SyncMetadataEntity.kt` |
| DAO metadata | `data/local/db/SyncMetadataDao.kt` |
| Caminhos já vistos na listagem | `data/local/db/RemoteListingSeenDao.kt` |
| Álbuns usuário | `data/local/db/UserAlbumEntity.kt`, `UserAlbumDao.kt` |
| MediaStore scan | `data/local/LocalMediaRepository.kt` |
| Cache thumbs/thumbs_grid/originals | `data/local/MediaCacheRepository.kt` |
| GPS / label | `data/local/MediaLocationResolver.kt`, `MediaLocation.kt` |
| Locais na galeria | `ui/gallery/GalleryCatalogFingerprint.kt`, `GalleryDisplayBuildCache.kt`, `GalleryCatalogSession.kt`, `data/local/PlaceAlbumGroups.kt` |
| Data captura | `data/local/MediaCaptureTimeResolver.kt` |
| Thumb vídeo | `data/local/VideoThumbnailHelper.kt` |
| Delete Android 11+ | `data/local/MediaDeleteRequestRouter.kt` |
| Permissões | `data/local/MediaAccessPermissions.kt` |
| Lugares | `data/local/PlaceComponents.kt`, `PlaceMatchKey.kt` |

## Multicloud

| Responsabilidade | Arquivo |
|------------------|---------|
| Contrato API nuvem | `data/cloud/CloudSyncBackend.kt` |
| Ficheiro remoto neutro | `data/cloud/RemoteCloudFile.kt` |
| Adapter OneDrive Graph | `data/cloud/OneDriveGraphCloudBackend.kt` |
| Registry (provedor ativo) | `data/cloud/CloudSyncBackendRegistry.kt` |
| Dropbox | `data/cloud/DropboxCloudBackend.kt`, `data/dropbox/DropboxRepository.kt`, `data/dropbox/DropboxPaths.kt` |
| Login Dropbox | `data/dropbox/DropboxAuthManager.kt`, `data/dropbox/DropboxAuthStore.kt`, `ui/dropbox/` |
| Pasta e chave Dropbox | `data/dropbox/DropboxFolderPreferences.kt`, `data/dropbox/DropboxAppConfig.kt` |

Ver [MULTICLOUD.md](MULTICLOUD.md) e [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md).

## OneDrive / Graph

| Responsabilidade | Arquivo |
|------------------|---------|
| Graph principal | `data/onedrive/OneDriveRepository.kt` |
| Retrofit API | `data/onedrive/GraphApiService.kt` |
| Upload/download resumável | `data/onedrive/GraphResumableTransfer.kt` |
| Prefs pasta Graph | `data/onedrive/GraphFolderPreferences.kt` |
| SAF | `data/onedrive/SaOneDriveRepository.kt`, `OneDriveFolderPreferences.kt` |
| Espelho Pictures | `data/onedrive/LocalMirrorRepository.kt` |
| Browser UI cloud | `ui/onedrive/OneDriveCloudBrowserScreen.kt` |
| Browser SAF | `ui/onedrive/OneDriveSafBrowserScreen.kt` |

## Auth

| Responsabilidade | Arquivo |
|------------------|---------|
| MSAL sessão | `auth/MsalAuthManager.kt` |
| Sign-in UI | `ui/auth/SignInGate.kt` |
| Config MSAL | `auth/MsalConfigFactory.kt`, `res/raw/auth_config.json` |

## UI galeria

| Responsabilidade | Arquivo |
|------------------|---------|
| ViewModel galeria | `ui/gallery/GalleryViewModel.kt` |
| Entity → item UI | `ui/gallery/GalleryMapper.kt` |
| Modelo item | `ui/gallery/GalleryDisplayItem.kt` |
| Visibilidade cloud | `ui/gallery/GalleryBrowseVisibility.kt` |
| Dedupe | `ui/gallery/GalleryDisplayDedupe.kt` |
| Grade | `ui/gallery/GalleryScreen.kt`, `ui/gallery/GalleryBlitGrid.kt`, `ui/gallery/GalleryGridReturnState.kt`. Álbum e local abrem no começo; só Fotos restaura a rolagem |
| Célula thumb | `ui/gallery/GalleryThumbnailImage.kt` |
| Detalhe | `ui/gallery/MediaDetailScreen.kt` |
| Capas álbum | `ui/gallery/AlbumCoverModel.kt`, `AlbumCoverLocalIndex.kt`, `AlbumCoverThumbnailPlanner.kt`, `AlbumCoverBucketKeys.kt` |
| Badges nuvem | `ui/gallery/GalleryCloudBadge.kt` |
| Mapa | `ui/places/PlacesMapScreen.kt` |

## UI sync / settings / albums

| Responsabilidade | Arquivo |
|------------------|---------|
| Aba Sync | `ui/sync/SyncStatusScreen.kt` |
| Ajustes | `ui/settings/SettingsScreen.kt` |
| Erros e histórico | `debug/DebugCrashLog.kt`, `ui/debug/DebugCrashScreen.kt`, `ui/debug/DebugCrashHistoryScreen.kt` |
| Álbuns grid | `ui/albums/AlbumsScreen.kt` |
| Welcome | `ui/welcome/WelcomeScreen.kt` |
| Escolha da nuvem | `ui/cloud/CloudConnectionScreen.kt` |

## Manifest / build

| Responsabilidade | Arquivo |
|------------------|---------|
| Components | `app/src/main/AndroidManifest.xml` |
| Versão, deps | `app/build.gradle.kts` |
| Ship APK | `scripts/ship-apk.sh` |

## Busca rápida por símbolo

Use ripgrep no repo:

```bash
rg "runBidirectionalSync" app/
rg "ensureThumbnailCached" app/
rg "pendingDeleteTarget" app/
rg "longTaskMutex" app/
rg "isVisibleInGalleryBrowse" app/
```

## Relação com documentação

| Pasta doc | Tema |
|-----------|------|
| SYNC_PIPELINE.md | Fases coordinator |
| DATA_AND_INDEX.md | Room entity fields |
| THUMBNAILS_CACHE_AND_DOWNLOADS.md | ensureThumbnail*, prefetch |
| AI_AGENT_GUIDE.md | Invariantes normativos |
