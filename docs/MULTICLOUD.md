# Multicloud — plano e estado

## Modelo de produto

- **Um provedor ativo por instalação:** OneDrive (Graph) **ou** Dropbox.
- Mesmo motor: galeria, Room, sync, recall, liberar espaço, mapa, background.
- Modos legados OneDrive (SAF, espelho `Pictures/`) permanecem fora do contrato API até eventual remoção.

## Fases

| Fase | Conteúdo | Estado |
|------|----------|--------|
| **1** | `CloudSyncBackend`, `RemoteCloudFile`, adapter Graph | **Em curso** — list/upload/download/delete via backend |
| **2** | `DropboxBackend` (OAuth PKCE, cursor, content_hash) | Implementado |
| **3** | UX escolher provedor + pasta | Um caminho só: escolher a nuvem e reconfigurar em Ajustes |
| **4** | Paridade completa no coordinator (menos `when (syncMode)`) | Pendente |
| **5** | App Console Dropbox, rate limits | Pendente |
| **6** | Room: `cloudProvider` + `remoteItemId` (migração) | Pendente |

## Fase 1 — ficheiros

| Peça | Caminho |
|------|---------|
| Contrato | `data/cloud/CloudSyncBackend.kt` |
| Modelo remoto | `data/cloud/RemoteCloudFile.kt`, `RemoteContentHashKind.kt` |
| OneDrive Graph | `data/cloud/OneDriveGraphCloudBackend.kt` |
| Dropbox | `data/cloud/DropboxCloudBackend.kt`, `data/dropbox/` |
| Seleção | `data/cloud/CloudSyncBackendRegistry.kt` |
| Preferência | `SyncPreferences.cloudProvider` (`ONEDRIVE` default) |

O `SyncCoordinator` usa o registry em **ONEDRIVE_GRAPH** e **DROPBOX** para listagem, upload, download e delete. Miniatura, GPS, data e escolha de pasta do Dropbox ficam em `DropboxRepository`.

## Paridade alvo (Graph hoje = referência)

Conta → pasta de sync → delta/cursor → upload paralelo → só miniatura no sync → original no recall → hash+tamanho → liberar espaço → background.

Dropbox: `content_hash` + cursor `list_folder`, sem quickXorHash.

## Próximo passo natural (Fase 2)

O login do Dropbox precisa da chave do app em `dropbox.properties`. Detalhes em [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md).
