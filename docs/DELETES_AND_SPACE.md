# Exclusões e liberação de espaço

## Filosofia

A exclusão é bidirecional. Se o arquivo já estava na nuvem e some de lá, o sync também apaga a cópia no aparelho. A listagem sozinha não basta: o app consulta o item na nuvem e só apaga no celular quando essa consulta confirma que ele sumiu. Falha de rede, sessão, listagem incompleta ou item que só mudou de pasta não apagam a foto. Se muitos arquivos parecerem sumidos de uma vez, nada é apagado no aparelho. Foto que nunca foi enviada não entra nessa regra. Se o Android pedir confirmação e ela não vier, a linha fica com `pendingDeleteTarget` e o próximo sync consulta a nuvem de novo antes de tentar apagar.

## Excluir no aparelho (Android 11+)

Por política do Android, apps com só “fotos e vídeos” **não podem** apagar arquivos de outros apps sem um diálogo do sistema (`MediaStore.createDeleteRequest`).

**Uma vez em Ajustes → Espaço local → “Remover cópias no aparelho” → Conceder:** concede `MANAGE_EXTERNAL_STORAGE` (“Acesso a todos os arquivos”). Vale para **liberar espaço** (manual ou automático) e **excluir** no aparelho — o app remove via caminho + MediaStore **sem diálogo repetido** (`MediaStorageAccess`, `MediaDeleteRequestRouter`).

Sem esse acesso, cada lote de exclusão ainda exige confirmação do Android — limitação do SO, não escolha do app.

## Fluxo de exclusão

1. **Reconciliação** detecta: arquivo sumiu localmente ou remotamente, ou usuário pediu delete na UI.
2. Se sumiu da nuvem e a cópia ainda está no aparelho, o sync marca `PendingDeleteTarget.LOCAL` e apaga no aparelho.
3. Se o Android exigir o diálogo e a exclusão não concluir, a linha continua marcada e o item some da grade até o próximo sync.
4. `resolvePendingDelete` executa:
   - Remoção MediaStore (com `MediaDeleteRequestRouter` / intent sender em Android 11+)
   - exclusão remota no OneDrive (Graph, SAF ou espelho) ou no Dropbox, conforme o `SyncMode`
5. Linha removida ou estado limpo.

## Exclusão imediata

`deleteItemsImmediately` — caminho quando o usuário já confirmou na grade.

1. A grade esconde o item na hora (`optimisticRemovedPaths`).
2. A linha fica com `pendingDeleteTarget` (some do índice visível mesmo se a grade republicar).
3. A cópia no aparelho é removida nesse momento.
4. A nuvem entra numa fila à parte (`remoteDeleteQueue`), sem esperar o pós-sync.
5. Se a exclusão remota falhar, `pendingDeleteTarget` volta a `NONE` e o item reaparece na galeria (só nuvem, se o arquivo local já saiu). Item que já não existia na nuvem (404) conta como excluído.

## Liberar espaço local (`localReleasedForSpace`)

Quando o usuário (ou política automática) remove a cópia no aparelho mas mantém o item na nuvem:

- Flag **`localReleasedForSpace = true`**
- **Não** interpretar como “usuário deletou local” para propagar exclusão na nuvem.
- Item continua visível na galeria se houver miniatura (modo cloud-only).

### Auto-release

- Preferência: dias sem abrir o item (`DEFAULT_LOCAL_IDLE_RELEASE_DAYS` = 90, faixa 1–180).
- `runAutoReleaseIfNeeded()` na Application quando app volta ao foreground.
- A liberação logo após o sync usa `autoFreeLocalSpaceWhenSynced` (padrão ligado). A liberação por dias sem abrir usa `autoFreeLocalSpaceWhenIdle` (padrão desligado) e `localCopyIdleReleaseDays`.

### Após release

- Supressão temporária do **MediaLibraryChangeWatcher** para não disparar sync em loop.

## Lixeira

- Itens em pastas de lixeira são **ignorados** na indexação (`SyncPolicy.shouldIncludeLocalItem`).

## Erros

- Falhas ficam em `lastError` + `CloudSyncState.ERROR`.
- Aba Sync lista itens com atenção (`shouldShowAttentionItem`).
