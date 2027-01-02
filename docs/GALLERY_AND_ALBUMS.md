# Galeria, álbuns e lugares

## ViewModel único

`GalleryViewModel` agrega:

- `syncCoordinator.galleryMetadata` → itens deduplicados e filtrados
- `userAlbums`
- `galleryDisplayRefreshEpoch` — invalida mapeamento quando cache muda
- `albumCoverRevisions` — força recomputar capas por `bucketId`
- Preferências locais: ordenação, filtros, seleção múltipla
- Ordem por data: captura (EXIF / `DATE_TAKEN`); se faltar, a data no nome do arquivo; se o nome também não tiver data, a modificação. “Captura (recentes)” fica do mais novo para o mais antigo.

Não há ViewModels separados por tela; Sync e Settings falam direto com `SyncCoordinator`.

## Bibliotecas muito grandes (dezenas de milhares de linhas)

Limites em `GalleryLargeLibrary.kt` (`REBUILD_DEFER_ROW_COUNT` ≈ 5 000):

- **Abertura:** o spill da sessão hidrata em segundo plano, sem travar `Application.onCreate`. A galeria espera essa leitura curta só depois que o estado da grade já existe, e mostra a grade sem remontar o catálogo inteiro na mesma corrida. Essa grade do spill não espera a primeira leitura do Room nem a lista de álbuns do usuário. A grade de fotos também não espera a montagem dos álbuns nem a conferência de capa arquivo a arquivo. Enquanto o primeiro snapshot real ainda não chegou (spill restaurado, Room ou bootstrap local), a tela mostra a bolinha. O snapshot vazio inicial não conta como galeria pronta e não mostra “Nenhuma mídia encontrada”. Galeria realmente vazia, depois desse snapshot, ainda mostra a frase. O rebuild completo vai para um job em segundo plano (~500 ms depois). A varredura do MediaStore para o overlay local começa depois do spill, para não disputar o disco com essa leitura.
- **Zerar índice e troca de modo, pasta ou provedor:** apagam também a sessão em RAM e o spill. A grade antiga não volta com o caminho da miniatura e o arquivo já apagado. A sessão só é reaproveitada se o JPEG ainda estiver no disco.
- **Miniatura nova:** a grade relê só os caminhos cujo JPEG acabou de ser gravado. Se a ordem das fotos não mudou, a célula atualiza sem cancelar o decode das outras.
- **Filtro de miniaturas:** acima de ~3 000 itens, linhas que já têm `showInBrowseGrid` + JPEG conhecido não refazem stat em disco (`belongsOnBrowseGridWithoutDisk`).
- **Refresh do epoch:** com a lista parada, a grade relê só os caminhos avisados pelo `GalleryThumbRevisionBus`. Item só na nuvem entra quando o JPEG chega, sem esperar o sync. Sem lista de caminhos, a releitura continua no catálogo inteiro.
- **Room vazio:** varredura do MediaStore para aquecer o índice espera **12 s** para não competir com a primeira pintura da grade.
- **Índice gigante (≥ ~4 000 linhas):** a abertura não manda lista vazia, então a grade não cai no MediaStore só com o aparelho. O índice é lido **uma vez** para todos os coletores da galeria. Sai a prévia de **1 500** linhas, sem ordenar a tabela inteira, e em seguida o índice completo em páginas. A grade relê o índice quando muda a quantidade, o estado da nuvem, a data de captura ou o GPS. Depois do envio, o ícone passa a mostrar aparelho e nuvem. Miniaturas em massa e as estatísticas do índice esperam a grade ficar usável. Se a sessão já tem o catálogo maior, a prévia não remonta a grade e as mídias da nuvem continuam na tela. Se a leitura completa faltar memória, a prévia continua. Spill com miniaturas tira o spinner na abertura.

## Visibilidade na grade (`GalleryBrowseVisibility`)

Regra central: foto ou vídeo **ainda no aparelho** entra na galeria e nos álbuns com a miniatura do MediaStore (`canBrowseFromMediaStore`). Item **só na nuvem** só aparece quando a miniatura já está gravada em `cache/thumbs`. Sem esse JPEG o item da nuvem fica de fora. A grade não pinta quadrado cinza enquanto a miniatura da nuvem ainda não entrou na memória. Vídeo só na nuvem que esgotou as tentativas do sync agendado entra com o ícone de sem miniatura.

```kotlin
// GalleryBrowseVisibility.kt — resumo
if (canBrowseFromMediaStore()) return true
return hasCachedThumbnailFile(...)
```

## Refresh durante prefetch em massa

Quando o pós-sync baixa milhares de miniaturas:

- **`notifyGalleryDisplayRefresh()`** imediato fora do bulk.
- **Dentro do bulk:** refresh da galeria **coalescido a cada 20 s** (`GALLERY_DISPLAY_REFRESH_DURING_PREFETCH_MS`). Fora do prefetch, o agrupamento é **2 s** (`GALLERY_DISPLAY_REFRESH_COALESCE_MS`).
- **Na indexação com miniaturas** (aparelho e itens só na nuvem) e na data de captura: a grade relê o índice e o cache a cada **450 ms** (`GALLERY_METADATA_DEBOUNCE_MS`). Cada item é fechado por vez, com data e miniatura, e a grade pode mostrá-lo assim que o JPEG entra no cache. O GPS abre um passo final do grupo, **Indexando localização (GPS)…**, para o aparelho e para a nuvem. O item do aparelho pode aparecer com a miniatura do MediaStore. A listagem da nuvem grava o arquivo no índice assim que o encontra; a grade só mostra o item só na nuvem quando a miniatura entra no cache.
- Quando o GPS ou o rótulo de lugar muda no índice, a grade e a aba Locais remontam. A assinatura do catálogo e o item em memória incluem latitude, longitude e `locationLabel`.
- **Capas de álbum:** revisão por caminho com debounce **280 ms** (`scheduleAlbumCoverRevisionForPath`).

Ao terminar uma leva de prefetch, refresh final + `flushPendingAlbumCoverRevisions`.

## Importação para a galeria

Ao trazer um arquivo da nuvem, `SyncPaths.galleryFolderFromCanonicalForImport` grava DCIM, Pictures e Movies no caminho nativo. Os outros álbuns vão para `Pictures/OneGallerySync/…`. Se o álbum já é `OneGallerySync`, a pasta fica `Pictures/OneGallerySync/`, sem repetir o nome.

## Álbuns de pasta

- Agrupamento por `albumName` (bucket MediaStore / pasta lógica).
- `buildAlbums()` → `MediaAlbum` com contagem foto/vídeo, `sortTimestamp`, capa.
- Capa: `AlbumCoverLocalIndex` + `resolveAlbumCoverItem` (prioriza item com miniatura local recente).
- Tile na `AlbumsScreen` usa `coverRevision` e `liveAlbumCoverFor()` para capa ao vivo ao rolar.
- A aba Álbuns mostra nome e quantidade da lista. O spill das listas grava `pathChecksum` e `locationChecksum`. Se essa assinatura casa com o catálogo, a reabertura mostra a lista salva de pastas e de locais, sem remontar. A `LazyVerticalGrid` monta as células. A capa pinta a mesma miniatura da grade: JPEG já gravado primeiro, depois a miniatura do MediaStore. Item só na nuvem usa esse JPEG. A célula não fica no ícone enquanto essa miniatura puder ser lida. Só a escolha da foto fica salva. Não gerar nem regravar outra imagem de capa. A célula visível pede a própria capa e tenta de novo se o catálogo ainda não tiver a foto. Não há segunda leitura do MediaStore da janela inteira. A lista de álbuns não remonta só para gravar um modelo de capa. `AlbumCoverBitmapCache` guarda só bitmaps das capas vistas há pouco (`MAX_ENTRIES` 32).

## Álbuns de lugar

- Agrupamento por célula geográfica (~3 km, `PLACE_CLUSTER_RADIUS_KM`) quando há GPS; sem GPS, rótulo legado. Título do álbum = endereço mais completo do grupo (capa incluída na escolha).
- O GPS do arquivo no aparelho é lido do MediaStore e, se faltar, do EXIF do arquivo original (`MediaStore.setRequireOriginal`) ou da localização gravada no vídeo. Sem essa leitura o álbum de lugar não monta.
- Mesma mecânica de capa com prefixo `place:` no `bucketId`.

## Álbuns do usuário

- CRUD via `SyncCoordinator` + `UserAlbumEntity`.
- **Mover** fotos entre álbuns altera só `userAlbumName` — **não move** o arquivo na nuvem.

## Abrir o app

A grade usa a última lista já montada e, em seguida, o índice do Room. O spill do catálogo é lido no formato gravado, com `pathChecksum` e `locationChecksum`. Falha de leitura não apaga o arquivo. Se o spill casa com o índice, a reabertura mostra essa lista na hora, no topo, com as miniaturas da janela visível decodificadas do JPEG em disco ou do MediaStore. Bitmaps não são gravados. A rolagem da reabertura fica no topo. Até o primeiro snapshot real, a abertura fica na bolinha, sem a frase de nenhuma mídia. Sync, prefetch e a varredura do MediaStore esperam essa janela. **Sincronizar agora** continua podendo começar se a pessoa pedir. O portão da primeira pintura e os 25 s não mudam. Foto ou vídeo ainda no aparelho entra mesmo sem o JPEG do app; a célula pede a miniatura do MediaStore. Item só na nuvem só entra se a miniatura já existe no disco. Foto ou vídeo novo no MediaStore entra no índice em cerca de meio segundo e aparece na grade sem esperar o sync da nuvem, o prefetch de miniaturas ou o mutex do sync. A célula que já pintou a miniatura do sistema não volta a ficar cinza quando o índice relê a mesma foto. Imagem excluída sai da grade nessa releitura, em vez de permanecer como quadrado cinza.

## Abrir a foto

O toque cresce o quadrado da grade até a foto caber na tela, quadro a quadro, com a grade ainda atrás. A tela da foto entra quando esse crescimento termina, e a mesma miniatura fica visível enquanto a foto grande carrega. Ao voltar, a foto encolhe até o quadrado dela na grade, se esse quadrado ainda estiver visível. A pinça na grade não impede o toque seguinte de abrir. A pinça na foto amplia, e o deslize horizontal troca para a foto ao lado, na mesma ordem da grade que estava aberta. Depois que a foto aberta aparece, a vizinha já fica preparada. A faixa acompanha o dedo durante o deslize, como na galeria Samsung, e a miniatura do centro troca na hora. Os controles e o vídeo esperam o deslize terminar. O vídeo ao lado mostra a miniatura durante o deslize e só então abre o player. A sequência do carrossel é a do toque e fica parada enquanto a foto está aberta, inclusive durante o sync. Ela só muda ao reabrir a foto, ou quando o usuário exclui um item dessa visita. Uma exclusão sai da grade na hora, inclusive quando a biblioteca é grande e a lista ainda está sendo remontada, e não volta por uma lista antiga. A faixa aparece assim que a foto abre, inclusive na última foto da grade, já com a foto aberta no centro. Na penúltima, a última foto da grade entra na faixa. As miniaturas são compactas, e só a foto da vez fica um pouco maior. A foto ocupa a tela toda, e a faixa de baixo e a barra de cima ficam por cima dela, com transparência. Depois que o original de um item só na nuvem baixa, o ícone da barra passa de nuvem para nuvem com visto. A sessão da foto fica com a lista do toque, mas o arquivo recuperado atualiza esse ícone na hora, mesmo que uma leitura antiga do índice ainda diga só na nuvem. A faixa usa a miniatura que a grade já tem. As miniaturas vizinhas seguem sendo preparadas em volta dessa foto. O vídeo que toca sozinho na grade fica no mesmo quadrado da miniatura, com o mesmo recorte central. A miniatura permanece até o vídeo já estar nesse quadrado, então a troca não mostra outro tamanho.

## Rolagem da grade

A lista de metadados pode ficar inteira na memória. A grade monta só uma janela: a primeira pintura usa `GalleryGridPagination.initialLimit` (160 fotos), perto do que cabe na tela, com folga curta. A página seguinte (`pageSize` 160) entra antes do fim da janela, com `preloadTailSlots` 48 abaixo da tela, inclusive durante a rolagem. Sem essa folga a rolagem chega no vazio. `loadMoreGridItems` não descarta a página seguinte.

A altura da lista e a barra de data valem para a biblioteca inteira desde o início. O layout reserva os slots do que ainda não foi montado; a página nova só preenche esses slots no fim, sem copiar a lista inteira e sem mudar o topo dos já visíveis nem o `contentOffset`. `maxScroll` não cresce no meio da rolagem. A fração da barra usa o índice atual sobre o total real. `atEnd` e a fração 1 só valem no último item da biblioteca, não no fim da janela de 160. Arrastar a barra usa o índice da biblioteca: se esse índice ainda não está montado, `ensureGridWindowLimit` sobe a janela até alcançá-lo e só então a grade rola, sem pular a posição atual no meio. No embalo, se o máximo já reservado não mudou, o `OverScroller` segue o fling atual. Reiniciar o fling com o mesmo máximo somaria a velocidade pelo flywheel. `gridWindowLimit` só volta a 160, e a grade só pede o topo, na ordenação, no filtro ou no toque de novo na aba.

`buildGalleryGridEntries` da biblioteca inteira corre fora da thread principal. A lista anterior permanece até a nova montagem ficar pronta, para a posição das fotos não pular.

Sair de Fotos para Ajustes desmonta a grade. O `GalleryViewModel` guarda a última `libraryGridEntries` com a ordenação e o agrupamento, a posição de rolagem e só as miniaturas da janela visível. Ao voltar, a grade nasce com essa lista, na mesma posição, e reaproveita essas miniaturas. O resto da sessão é reciclado ao sair. A lista guardada só volta se a ordenação é a mesma e nenhuma foto dela saiu da grade. A janela de 160, a altura reservada e o portão da primeira pintura não mudam. Tocar de novo na aba Fotos continua pedindo o topo.

A grade (`GalleryBlitGridView`) desenha numa view só. Com o dedo na tela ou no embalo:

- copia na hora a miniatura que já está na memória;
- não decodifica e não consulta disco (`isFile` / `length`) na thread principal; a célula sem bitmap na memória fica no quadrado reservado;
- o prefetch automático que ainda gera arquivo espera enquanto a galeria carrega ou a pessoa interage; o número de arquivos em paralelo não baixa por essa espera. Com a tela de sincronismo aberta, essa espera não entra e o paralelo sobe para 16 na hora, inclusive quem já esperava;
- desliga o filtro bilinear e liga de novo quando a lista para;
- a barra de data atualiza no máximo a cada 48 ms.

Com a lista parada, o decode da grade cobre a janela visível e a mesma folga de 48, em levas de 32. A consulta de disco dessa leva corre na thread de decode. O primeiro idle não pré-decodifica um lote grande de fotos fora da tela. A montagem dos álbuns espera a rolagem das fotos parar e não segura a grade de fotos. Durante os 2 minutos de uso, a montagem também espera se a tela aberta não está pedindo essa lista. Na aba Álbuns, com a lista ainda no indicador, a montagem segue. Nome e quantidade dos álbuns podem aparecer depois dessa espera; a capa de cada álbum espera a célula da aba Álbuns. A pausa do uso dura 2 minutos sem toque. Qualquer toque na galeria regenera o contador. Enquanto ele corre, o próximo arquivo de nuvem, envio, download, índice em massa, GPS e prefetch em massa espera, inclusive no **Sincronizar agora**. O arquivo já aberto não publica percentual. Na tela do sincronismo essa pausa por uso não entra. Enquanto espera, a tela mostra **Pausado** no lugar da barra de status e, ao soltar, volta o status que havia. **Sincronizar agora** também pausa enquanto a galeria ou o álbum está em uso. O primeiro sincronismo não pausa pelo uso. Depois dele, a pausa volta. A listagem da grade, as miniaturas visíveis e as capas sob demanda seguem.

A miniatura residente é RGB_565 e, quando o aparelho aceita, vira bitmap de hardware. A sessão guarda dois terços do large heap, até 384 MB, e reserva 160 MB para o resto do app. O cache não ultrapassa o que sobra depois dessa reserva. O que está longe da tela sai primeiro. A janela visível permanece.

## Telas principais

| Tela | Arquivo | Função |
|------|---------|--------|
| Grade | `GalleryScreen.kt` | Timeline, zoom, seleção, badges nuvem |
| Álbuns | `AlbumsScreen.kt` | Grid pasta + lugares |
| Detalhe | `MediaDetailScreen.kt` | Original, EXIF, baixar, excluir |
| Mapa | `PlacesMapScreen.kt` | MapLibre, clusters, pins |
| Sync | `SyncStatusScreen.kt` | Status, fila, barras paralelas |

## Badges e estados

`GalleryCloudBadge.kt` — overlay conforme `CloudSyncState` e se há original local visível. Na galeria só no aparelho, foto que está no celular mostra o ícone do aparelho, mesmo se o índice ainda tiver o id da nuvem. Arquivo no aparelho que ainda não cruzou com a nuvem mostra o celular, não a nuvem com visto. O visto entra só quando o índice marcou Sync e guardou o id remoto. A listagem pode gravar esse id antes da comparação; a reindexação do aparelho não transforma esse arquivo em Sync.

## Ordenação

- Galeria: `GallerySortOrder` (data captura, data adição, nome).
- Lista de álbuns: `AlbumListSort`.

## Mapa

- Pins a partir de itens com lat/long no índice.
- `PhotoMapPinIndex` / clustering para performance.
- Estilo satélite opcional (`SatelliteMapStyle.kt`).

## Navegação aninhada

Ver [UI_NAVIGATION.md](UI_NAVIGATION.md): filtro `GalleryBrowseFilter.AlbumFolder` / `Place` reutiliza `GalleryScreen` dentro da aba Álbuns. O toque no álbum ou no local abre só os itens daquele filtro, na mesma grade de Fotos: janela de 160 e página seguinte na rolagem. Cada abertura começa no começo. A rolagem anterior do álbum ou do local não volta. A grade de Fotos continua restaurando a rolagem ao voltar de outra aba. Abrir o álbum ou o local não pede miniatura. A grade pinta o que já está no aparelho ou no cache, e o sync grava o JPEG que faltar. Com biblioteca grande, a grade não mostra a lista inteira de Fotos enquanto a ordenação ainda sai da tela.
