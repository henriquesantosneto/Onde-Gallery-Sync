# Integração Dropbox

O Dropbox usa o mesmo motor da galeria: índice Room, miniaturas, recall do original, exclusão com confirmação e sync em segundo plano. Um aparelho fica com um provedor de nuvem por vez. A entrada é um caminho só: **Conectar nuvem** ou **Reconfigurar nuvem**, e daí a escolha entre OneDrive, Dropbox e só galeria local.

## Conta e pasta

- Login OAuth com PKCE. O redirect cadastrado no app Dropbox é `onegallery://dropbox-auth`. A troca do código e a renovação do token têm limite de tempo. Se a sessão não abrir a lista de pastas, a tela mostra o erro e pede para entrar de novo.
- A chave pública entra no APK por `DROPBOX_APP_KEY` (`dropbox.properties`, `local.properties` ou variável de ambiente). Sem a chave, a tela de entrada avisa e o login não abre.
- No console do Dropbox: acesso com escopos, cliente público ligado, e as permissões `account_info.read`, `files.metadata.read`, `files.content.read` e `files.content.write`.
- App novo começa em desenvolvimento. Enquanto isso, só a conta que criou o app entra. Em **Settings → Development users**, **Enable additional users** libera até 500 contas. Com 50 contas ligadas, o Dropbox dá duas semanas para aprovar produção; depois disso, contas novas param de entrar até a aprovação.
- `dropbox.properties` fica fora do Git. O exemplo está em `dropbox.properties.example`.
- A pasta escolhida fica em `DropboxFolderPreferences`. O caminho vazio é a raiz da conta. O envio não cria `OneGallerySync/OneGallerySync`: se o caminho já tem essa pasta, ou se a pasta escolhida já se chama assim, o nome não se repete.
- Se o app Dropbox for do tipo pasta do aplicativo, `path_display` pode vir como `/Apps/Nome/…`. A listagem, o explorador e o envio usam o caminho da API a partir da raiz liberada, sem repetir essa pasta.
- No explorador, **Criar pasta** abre um nome (padrão `OneGallerySync`). Se a pasta já existir, o app entra nela. Depois **Usar esta pasta** grava essa pasta como raiz do sync. As subpastas abrem pelo nome dentro da pasta atual.

## Listagem

1. A primeira passagem lista a pasta inteira com `files/list_folder` recursivo e guarda o cursor.
2. As passagens seguintes pedem só as mudanças com `files/list_folder/continue`.
3. Arquivo ou pasta apagado sai do índice remoto. Se o Dropbox invalidar o cursor, a próxima passagem lista de novo.
4. Cada página pede até 2000 itens, entra no índice com o id do Dropbox e o `content_hash`, e o cursor fica gravado. A página sai da memória. Se o sync parar, a próxima passagem continua desse cursor. Data e miniatura ficam para o passo seguinte. O GPS fica no passo final do grupo. O arquivo que já terminou não é refeito.

## Arquivos

- Envio simples até 8 MiB; acima disso, sessão de upload em blocos de 8 MiB.
- Gravações no Dropbox (envio, pasta, exclusão) seguem uma de cada vez. Se a API responder `too_many_write_operations` ou HTTP 429, o app espera o `retry_after` (até 20 s) e tenta de novo, até 6 vezes. A tela mostra “O Dropbox pediu para esperar antes de gravar de novo.”, nunca o JSON cru. Um aviso antigo com esse JSON é reescrito no próximo sync e o arquivo volta para a fila de envio.
- Download do original no recall, com o mesmo fluxo de abrir a foto.
- Miniatura por `files/get_thumbnail_v2`. Vídeo sem miniatura tenta um quadro a partir do começo do arquivo.
- GPS e data de captura na nuvem leem até 512 KiB do início e, se precisar, do fim do arquivo.
- A comparação de conteúdo usa `content_hash` e tamanho. O OneDrive continua com QuickXorHash.
- A data de modificação do Dropbox entra no índice em segundos, igual ao restante do app. Arquivo que está só no aparelho entra na fila de envio mesmo se a linha ainda guardar um id antigo. Um sync seguinte não pula a comparação enquanto houver arquivo local ainda não confirmado na nuvem.
- A página Sync, a fila, a notificação, os Ajustes, a exclusão e o detalhe da foto dizem Dropbox enquanto esse for o provedor. A notificação lê o modo atual na hora de aparecer, então não fica um texto antigo de OneDrive.

## Onde está no código

| Peça | Arquivo |
|------|---------|
| Login | `data/dropbox/DropboxAuthManager.kt` |
| API | `data/dropbox/DropboxRepository.kt` |
| Hash | `data/dropbox/DropboxContentHash.kt` |
| Backend | `data/cloud/DropboxCloudBackend.kt` |
| Entrada e pasta | `ui/dropbox/` |
| Preferências da pasta | `data/dropbox/DropboxFolderPreferences.kt` |
| Caminho da API | `data/dropbox/DropboxPaths.kt` |
| Chave do app | `data/dropbox/DropboxAppConfig.kt` |
