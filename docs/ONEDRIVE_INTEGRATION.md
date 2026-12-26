# Integração OneDrive

`SyncMode` (`sync/SyncMode.kt`) inclui os modos OneDrive abaixo e também `DROPBOX`. O coordinator delega listagem, upload, download e delete conforme o modo ativo. Dropbox está em [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md).

## Comparativo

| Modo | Como o usuário configura | Backend no código |
|------|--------------------------|-------------------|
| `LOCAL_ONLY` | Sem nuvem | Nenhum remoto |
| `ONEDRIVE_LOCAL_MIRROR` | Pasta `Pictures/OneGallerySync` + app OneDrive | `LocalMirrorRepository` |
| `ONEDRIVE_FOLDER` | Seletor SAF (My Files / OneDrive) | `SaOneDriveRepository` + URI persistida |
| `ONEDRIVE_GRAPH` | Login Microsoft + pasta na nuvem | `OneDriveRepository` + MSAL |

## Modo Graph (recomendado para “estilo ES File Explorer”)

### Autenticação

- **MSAL** (`auth/MsalAuthManager.kt`), scopes Graph para arquivos.
- Client ID em build: `msal.properties` → `BuildConfig` (ver [BUILTIN_MSAL.md](BUILTIN_MSAL.md)).
- Redirect: `msauth://…` + `BrowserTabActivity` no manifest.
- A conta é lida fora da tela principal e o token silencioso roda na thread própria da renovação. **Entrar com Microsoft** abre a entrada da conta na hora, sem esperar a saída da conta salva. A renovação da sessão espera a configuração da nuvem terminar. Com a sessão pronta, a lista de pastas abre mesmo se a escolha da nuvem estiver na tela.
- Se a Graph responder HTTP 401, `runWithToken` descarta o token em memória, pede ao MSAL um token novo com renovação forçada e repete a chamada uma vez. Isso vale também para o download parcial e o envio por OkHttp, que falham com `IOException` e não com `HttpException`. O download parcial usa o mesmo Bearer da chamada; a URL `/content` não carrega um token próprio. O 401 só entra no histórico de erros se a repetição também falhar.

### Pasta de sync

- Usuário escolhe pasta em `OneDriveCloudBrowserScreen`.
- Preferências: `GraphFolderPreferences` (item id, path exibido, **delta link**, timestamp última listagem completa).

### Listagem remota

Implementação em `OneDriveRepository`:

1. **Delta query** quando possível (rápido, incremental). No primeiro sync, e quando o marcador cai, o delta começa na pasta de sync, lista a árvore uma vez e grava o `deltaLink`. Essa passagem já basta; a pasta não é listada de novo em seguida.
2. Cada id do OneDrive guarda o caminho na pasta de sync. O delta traz o id e o pai; o caminho sai dessa memória, sem relistar a pasta.
3. Pasta renomeada reescreve o caminho dos filhos, porque o delta não reenvia esses arquivos.
4. **Listagem recursiva** só quando um item do delta continua sem caminho, ou quando o índice está claramente menor que a última contagem da pasta. A quantidade de alterações do delta não é comparada com o total da pasta para mandar varrer de novo.
5. Se o pai ainda for desconhecido, um GET desse item resolve o caminho (`PARENT_WALK_MAX_DEPTH` = 48).
6. Vincula linhas Room existentes ao `oneDriveItemId` remoto quando o path bate.
7. Cada página da listagem pede até 999 itens, entra no índice e sai da memória. O ponto da página fica gravado. Se o sync parar, a próxima passagem continua dali. Data e miniatura ficam para o passo seguinte. O GPS fica no passo final do grupo. O arquivo que já terminou não é refeito. O Dropbox faz o mesmo.

### Upload

- **≤ 4 MiB:** upload simples (`GraphResumableTransfer.SIMPLE_UPLOAD_MAX_BYTES`).
- **Maior:** sessão de upload resumável com fragmentos; estado opcional em `UploadSessionStore`.
- Progresso reportado para `SyncCoordinator.activeItems`.

### Download

- Original: download resumável com Range + progresso.
- Miniatura: endpoint Graph thumbnail (large/medium) ou prefixo de imagem (0–2 MiB) para decode local.
- Probe EXIF/GPS na nuvem: **512 KiB** (`EXIF_PROBE_BYTES`) do início/fim do arquivo.

### HTTP

- Cliente OkHttp dedicado com timeouts (connect 30 s, read/write 90 s, call 120 s) para não bloquear slots paralelos indefinidamente.
- **Parar** cancela a chamada HTTP em curso. O cancelamento sai como falha de IO na thread do OkHttp e a coroutine do sync trata como parada. O app segue aberto.
- Se o OneDrive responder HTTP 429, o app espera o `Retry-After` (até 20 s) e tenta de novo, até 5 vezes no total. A tela mostra “O OneDrive pediu para esperar antes de continuar.” Se as 5 tentativas falharem, o próximo sync automático espera o intervalo dos Ajustes e começa pelo aparelho. Um aviso antigo com HTTP 429 é reescrito no próximo sync e o arquivo volta para a fila de envio.

## Modo SAF (`ONEDRIVE_FOLDER`)

- Usuário concede árvore via Storage Access Framework.
- `OneDriveFolderPreferences` guarda URI persistível.
- Operações via `DocumentFile` — depende do provedor (Samsung My Files, etc.).

## Modo espelho local (`ONEDRIVE_LOCAL_MIRROR`)

- Copia arquivos para `Pictures/OneGallerySync/`.
- App **OneDrive** da Microsoft faz upload automático para a nuvem.
- Sem MSAL no fluxo de transferência direta.

## Política de pasta

- Nome padrão de espelhamento: **`OneGallerySync`** (`SyncPolicy.ONEDRIVE_MIRROR_ROOT`).
- Caminhos relativos preservam estrutura (ex.: WhatsApp dentro de Pictures).

## Setup na UI

```mermaid
flowchart TD
    W[WelcomeScreen] --> C[CloudConnectionScreen]
    C -->|OneDrive, sem token| S[SignInGate]
    C -->|OneDrive, sessão renovada| B[OneDriveCloudBrowserScreen]
    S -->|token pronto| B
    B --> G[connectGraphSyncFolder + sync]
    C -->|Dropbox| D[DropboxSignInGate]
    D --> DB[DropboxCloudBrowserScreen]
    C -->|Local| LO[interrupt + clearSyncIndex + useLocalOnlyMode]
```

Em Ajustes, **Reconfigurar nuvem** abre a mesma `CloudConnectionScreen`.

## Diagnóstico

- `SyncSetupDiagnostics` — factory para mensagens de setup.
- Aba Sync mostra erros de sessão, rede e fila pendente.

## Documentos Azure relacionados

- [MICROSOFT_APP_REGISTRATION.md](MICROSOFT_APP_REGISTRATION.md)
- [AZURE_PERMISSIONS.md](AZURE_PERMISSIONS.md)
- [AZURE_REDIRECT.md](AZURE_REDIRECT.md)
