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

Após setup: **três abas** (`MainTab`: Galeria, Álbuns, Ajustes).

## Abas principais

| Tab | Rota | Screen |
|-----|------|--------|
| Galeria | `gallery` | `GalleryScreen` |
| Álbuns | `albums` | `AlbumsScreen` |
| Ajustes | `settings` | `SettingsScreen` |

## Rotas aninhadas

| Rota | Destino |
|------|---------|
| `settings/sync` | `SyncStatusScreen` (entrada em Ajustes → item **Sync**; barra de progresso no item enquanto roda) |
| `albums/browse` | `GalleryScreen` filtrada por álbum (tab Álbuns permanece selecionada) |
| `places_map` | `PlacesMapScreen` |
| `media/{encodedPath}` | `MediaDetailScreen` (path URL-encoded) |

Helpers em `OneGalleryApp.kt`: `openGalleryTab`, `openAlbumsTab`, `openMainTab`, handlers de Back para modos de seleção.

## SyncStatusScreen

- Aberta a partir de **Ajustes → Sync** (rota `settings/sync`).
- Card de status (conexão, fase, headline/detail). Com Dropbox configurado, o status, a listagem e as miniaturas falam em Dropbox.
- **Transferências em paralelo:** lista `activeItems` com `SyncActiveTransferRow` + barra de progresso.
- Fila: `runQueue` durante sync ou `syncQueue` do Room quando idle.
- Estatísticas derivadas de metadata (problemas, pendentes).
- Botões: sincronizar agora, limpar erros, confirmar exclusões.

## SettingsScreen

- Uma seção **Nuvem** mostra o provedor, a conta e a pasta atuais. **Configurar nuvem** ou **Reconfigurar nuvem** abre `CloudConnectionScreen` (OneDrive, Dropbox ou só galeria local). Voltar do login ou da pasta retorna a essa escolha. Sair da conta aparece só para o provedor em uso. Também: Wi‑Fi only, background, liberar espaço e diagnóstico.

## Tema

- `ui/theme/Theme.kt`, `Color.kt`, `Type.kt`
- Insets: `OneGalleryInsets.kt`, `ZeroScaffoldContentInsets` onde aplicável.

## Imagens

- **Coil** configurado na Application (memória + disco + decoder de vídeo).

## Mapa

- **MapLibre** inicializado na Application.
- Permissão de localização opcional para centralizar mapa (`MapDeviceLocation.kt`).
