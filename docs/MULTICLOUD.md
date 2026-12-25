# Multicloud

## Modelo

- **Um provedor ativo por aparelho:** OneDrive (Graph) **ou** Dropbox.
- O mesmo motor serve galeria, Room, sync, recall, liberar espaço, mapa e segundo plano.
- Os modos antigos do OneDrive (SAF e espelho `Pictures/OneGallerySync`) ficam fora do contrato de API.

A entrada é um caminho só: **Conectar nuvem** ou **Reconfigurar nuvem**, depois OneDrive, Dropbox ou só galeria local. Detalhes de tela em [UI_NAVIGATION.md](UI_NAVIGATION.md).

## O que já está no código

| Peça | Caminho |
|------|---------|
| Contrato | `data/cloud/CloudSyncBackend.kt` |
| Modelo remoto | `data/cloud/RemoteCloudFile.kt`, `RemoteContentHashKind.kt` |
| OneDrive Graph | `data/cloud/OneDriveGraphCloudBackend.kt` |
| Dropbox | `data/cloud/DropboxCloudBackend.kt`, `data/dropbox/` |
| Seleção | `data/cloud/CloudSyncBackendRegistry.kt` |
| Preferência | `SyncPreferences.syncMode` e `SyncPreferences.cloudProvider` |

Em `ONEDRIVE_GRAPH` e `DROPBOX`, o `SyncCoordinator` usa o registry para listar, enviar, baixar e excluir. Miniatura, GPS, data e escolha de pasta do Dropbox ficam em `DropboxRepository`.

O campo Room `oneDriveItemId` guarda o id da nuvem ativa, Graph ou Dropbox. `localQuickXorHash` e `remoteQuickXorHash` guardam QuickXorHash no OneDrive e `content_hash` no Dropbox.

## Paridade

Conta → pasta de sync → delta ou cursor → envio paralelo → só miniatura no sync → original no recall → hash e tamanho → liberar espaço → segundo plano.

- OneDrive Graph: delta e QuickXorHash. Envio simples até 4 MiB.
- Dropbox: cursor de `files/list_folder` e `content_hash`. Envio simples até 8 MiB. A data entra no índice em segundos.

Trocar de modo, provedor ou pasta derruba a sessão da galeria e recomeça índice, cache, ponto de listagem e progresso. A listagem seguinte é completa. Arquivo que ficou só no aparelho volta para a fila de envio. Fotos do celular e arquivos na nuvem ficam. A conta continua.

A chave do Dropbox fica em `dropbox.properties`. Ver [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md).
