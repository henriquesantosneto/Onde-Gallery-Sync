# UI e navegação

Stack: **Jetpack Compose** + Material 3, edge-to-edge (`OneGalleryEdgeToEdge`).

**Mensagens de ação** (exclusão, mover, álbum): `AppUserMessages` na `OneGalleryApplication`; um único `SnackbarHost` no `Scaffold` raiz de `OneGalleryApp` — permanece visível ao trocar de aba ou voltar do detalhe.

## Entrada

- `MainActivity` → `OneGalleryTheme` → `OneGalleryApp`.
- Permissões de mídia e notificação solicitadas conforme API level.
- `MediaDeleteRequestRouter` registrado para resultado de intent de exclusão scoped.

## Fluxo antes das abas

Controlado por `SyncPreferences.hasCompletedSetup` e passos de nuvem:

| Etapa | Composable |
|-------|------------|
| Boas-vindas | `WelcomeScreen` |
| Escolher a nuvem | `CloudConnectionScreen` |
| Login Microsoft | `SignInGate` |
| Escolher pasta Graph | `OneDriveCloudBrowserScreen` |
| Login Dropbox | `DropboxSignInGate` |
| Escolher pasta Dropbox | `DropboxCloudBrowserScreen` |
| Alternativa SAF | `OneDriveSafBrowserScreen` |

Após setup: **três abas** (`MainTab`: Galeria, Álbuns, Ajustes). Sair de Fotos para Ajustes desmonta a grade. Voltar restaura a lista já montada, a posição de rolagem e as miniaturas da janela visível. Não cai no topo e não mostra a grade em branco enquanto a lista remonta. Reabrir o app mostra a lista salva e as miniaturas da janela visível, no topo, sem esperar a remontagem pelo Room.

## Abas principais

| Tab | Rota | Screen |
|-----|------|--------|
| Galeria | `gallery` | `GalleryScreen` |
| Álbuns | `albums` | `AlbumsScreen` |
| Ajustes | `settings` | `SettingsScreen` |

## Rotas aninhadas

| Rota | Destino |
|------|---------|
| `settings/sync` | `SyncStatusScreen` (entrada em Ajustes → item **Sync**; barra de progresso no item enquanto roda. Com o sync pausado pelo uso da galeria, o item mostra **Pausado** no lugar da barra e volta ao status anterior quando a pausa solta) |
| `albums/browse/folder/{folderKey}` | `GalleryScreen` filtrada por pasta (a aba Álbuns permanece selecionada). A grade mostra só esse álbum, inclusive enquanto a biblioteca grande ainda ordena |
| `albums/browse/place/{placeKey}/{placeTitle}` | `GalleryScreen` filtrada por lugar |
| `places_map` | `PlacesMapScreen` |
| foto aberta | `MediaDetailScreen` sobre a grade, sem rota própria no NavHost |

Helpers em `OneGalleryApp.kt`: `openGalleryTab`, `openAlbumsTab`, `openMainTab`, handlers de Back para modos de seleção.

## SyncStatusScreen

- Aberta a partir de **Ajustes → Sync** (rota `settings/sync`). Enquanto essa tela está aberta, a pausa por uso da galeria não segura o sync e o paralelo sobe para 16 na hora, inclusive o arquivo que já esperava, sem descer por calor, recurso ou outra regra. Fora dela, o ritmo fica em 8, ou sobe para 16 se o app estiver minimizado e o celular folgado. Se o celular ficar lento ou aquecer, esse paralelo desce um degrau por vez até aliviar.
- Card de status (conexão, fase, headline/detail, a barra do processo de sincronismo e a barra da operação atual). Com o sync pausado pelo uso da galeria, o card mostra **Pausado** no lugar dessas barras e volta ao status anterior quando a pausa solta. Só a validação inicial de **Preparando sincronismo** usa a barra girando; as outras etapas mostram percentual. Com Dropbox configurado, o status, a listagem, as miniaturas e a notificação falam em Dropbox. Com OneDrive, essas mesmas frases falam em OneDrive. A notificação acompanha o sync, zerar o índice, a checagem da galeria, limpar órfãos, indexar o aparelho, GPS, download de preview e data de captura, com o passo geral em curso e o percentual do processo inteiro, sem o nome do arquivo. Passos como **Listando pasta no OneDrive…** aparecem. Operações de cada arquivo não trocam esse texto. No aparelho o passo é **Indexando arquivos do aparelho…**; na nuvem, **Indexando arquivos da nuvem…**. Depois, **Indexando localização (GPS)…**. Miniaturas mostram o total geral. Se o sincronismo ainda espera essa etapa, o card continua no passo e no progresso das miniaturas. Ajustes, exclusão, liberar espaço e o detalhe da foto usam o nome da nuvem em uso.
- **Transferências em paralelo:** lista `activeItems` com `SyncActiveTransferRow` + barra de progresso.
- Fila: `runQueue` durante o sync, a indexação, a data de captura, o GPS e o prefetch de miniaturas; `syncQueue` do Room quando a tela está parada. Cada item concluído sai e os seguintes sobem. Enquanto o trabalho está em andamento, a lista não volta para a fila parada do Room.
- Estatísticas derivadas de metadata (problemas, pendentes).
- Botões: **Sincronizar agora**, **Checagem completa da galeria**, **Parar** enquanto o sync ou o download de preview roda, limpar avisos antigos, confirmar exclusões. A checagem percorre todos os arquivos e só completa o que ainda falta. Vídeo que ficou com o ícone de sem miniatura volta a ser tentado nessa checagem.

## SettingsScreen

- Uma seção **Nuvem** mostra o provedor, a conta e a pasta atuais. **Configurar nuvem** ou **Reconfigurar nuvem** abre `CloudConnectionScreen` (OneDrive, Dropbox ou só galeria local). O OneDrive abre o login. **Entrar com Microsoft** abre a entrada da conta na hora e, com a sessão pronta, segue para a lista de pastas. Se a entrada da Microsoft terminar com a escolha da nuvem na tela, o app segue mesmo assim para as pastas do OneDrive. O card do Azure fica para quando o APK precisa de configuração. Voltar do login ou da pasta retorna a essa escolha. Sair da conta aparece só para o provedor em uso.
- Também: **Notificações** (desligada por padrão; desligada, o aviso some o quanto o Android permitir e o sync continua), **Só Wi‑Fi** (o sync automático espera o Wi‑Fi; **Sincronizar agora** usa a rede ligada), **Sync em segundo plano**, **Intervalo do sincronismo** (15 min a 12 h, padrão 15 min), **Pausar sync com bateria baixa** (percentual de 5 a 80, padrão 30; pausa só o sync automático da nuvem, e **Sincronizar agora** faz o sync completo), liberar espaço e diagnóstico. As barras de intervalo, bateria e prazo de inatividade mudam com toque na barra ou arrasto horizontal da bolinha. Rolar a tela de Ajustes na vertical não arrasta essas barras. O ritmo do sync em massa segue recursos e temperatura, sem baixar por uso da galeria. Com a tela de sincronismo aberta, o paralelo sobe para 16 na hora, inclusive quem já esperava. Fora dela, com o app minimizado fica em 8, ou sobe para 16 se o celular estiver folgado. Se o celular ficar lento ou aquecer, o paralelo desce um degrau por vez até aliviar. **Erros** guarda fechamentos e outras falhas, como um 403 da nuvem, com o texto da resposta. Dá para abrir um texto antigo, apagar um erro ou apagar tudo. Continuar na abertura tira o aviso e mantém o histórico. **Checagem completa da galeria** percorre todos os arquivos e só completa o que ainda falta. Vídeo com ícone de sem miniatura é tentado de novo. **Zerar índice e recomeçar** fica disponível durante o sync. Ao confirmar, o sync da nuvem para na hora e o status **Zerando índice…** aparece com o percentual e a notificação. Mudar para **só galeria local**, OneDrive, Dropbox, outra pasta ou outro provedor para o sync na hora, derruba a sessão da galeria e recomeça índice, cache, listagem e progresso. Fotos do celular e arquivos na nuvem ficam. A conta continua. A escolha da pasta, ou do modo só aparelho, começa esse trabalho na hora, tanto na primeira configuração quanto ao reconfigurar. No modo só local, a tela mostra **Indexando arquivos do aparelho…**. **Preparando sincronismo** e a nuvem só entram depois dessa passagem. A grade só mostra item com miniatura pronta, a rolagem mostra a miniatura já salva, e o app prepara as miniaturas até a galeria ficar pronta.

## Tema

- `ui/theme/Theme.kt`, `Color.kt`, `Type.kt`
- Insets: `OneGalleryInsets.kt`, `ZeroScaffoldContentInsets` onde aplicável.

## Imagens

- **Coil** configurado na Application (memória + disco + decoder de vídeo).

## Mapa

- **MapLibre** inicializado na primeira abertura do mapa (lugares ou detalhe da foto), não em `Application.onCreate`.
- Permissão de localização opcional para centralizar mapa (`MapDeviceLocation.kt`).
