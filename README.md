# OneGallery Sync

Galeria Android nativa (Kotlin + Jetpack Compose) que substitui a integração descontinuada **Galeria Samsung ↔ OneDrive**. A nuvem ativa é **OneDrive** ou **Dropbox**, uma por aparelho.

## Funcionalidades

- **Sincronização bidirecional** com a pasta escolhida no OneDrive ou no Dropbox.
- **Todas as pastas de mídia** indexadas via MediaStore (incl. **WhatsApp**, DCIM, etc., conforme visibilidade no sistema).
- **Galeria espelhada**: mesma grade para itens locais e só na nuvem. Item só na nuvem aparece depois que a miniatura está no cache.
- **Originais sob demanda**: download ao abrir o item ou pelo botão “Baixar original”.
- **Álbuns** (pastas do aparelho + álbuns personalizados), **ordenar** por data ou nome, **mover** fotos entre álbuns (organização local — o caminho na nuvem não muda), **excluir** em lote (toque longo na grade).
- Indicadores **nuvem / sync / offline** e tela de **Sync**.
- **Lixeira** ignorada na indexação.
- **Exclusões** só propagam após **confirmação**.
- Sync pausa com bateria baixa, se a regra estiver ligada (padrão **30%**, ajustável).

## Nuvem

Em **Conectar nuvem** o usuário escolhe OneDrive, Dropbox ou só a galeria local.

- **OneDrive:** login Microsoft e pasta na nuvem. Quem compila configura o Client ID em `msal.properties` — [docs/BUILTIN_MSAL.md](docs/BUILTIN_MSAL.md).
- **Dropbox:** login e pasta. Quem compila configura `DROPBOX_APP_KEY` em `dropbox.properties` — [docs/DROPBOX_INTEGRATION.md](docs/DROPBOX_INTEGRATION.md).
- Modos antigos do OneDrive (pasta SAF e espelho em `Pictures/OneGallerySync`) continuam no código.

## Antes de compilar

1. Copie `msal.properties.example` → `msal.properties` e preencha `MSAL_CLIENT_ID` — [docs/BUILTIN_MSAL.md](docs/BUILTIN_MSAL.md).
2. Copie `dropbox.properties.example` → `dropbox.properties` e preencha `DROPBOX_APP_KEY` se for gerar um APK com Dropbox.
3. Detalhes MSAL/redirect: [docs/MICROSOFT_APP_REGISTRATION.md](docs/MICROSOFT_APP_REGISTRATION.md).
4. `./gradlew :app:assembleDebug`

## Comandos

```bash
./gradlew :app:assembleDebug    # debug
./gradlew :app:assembleRelease  # APK release (assine o keystore)
```

## Configurações no app

- **Sync só em Wi‑Fi** (padrão ligado) — Ajustes.
- **Sync em segundo plano**, **preparar miniaturas da galeria** e **pausar sync com bateria baixa** — Ajustes.
- **Sincronizar agora** — tela Sync, aberta por Ajustes.
- Exclusões detectadas no sync aparecem em **Sync**, aguardando confirmação.

## Documentação

Documentação técnica completa (arquitetura, sync, background, OneDrive, Dropbox, galeria, miniaturas, exclusões, UI, constantes, desenvolvimento):

**[docs/README.md](docs/README.md)** — índice de todos os documentos.

**Agentes de IA:** começar por **[AGENTS.md](AGENTS.md)** e **[docs/AI_AGENT_GUIDE.md](docs/AI_AGENT_GUIDE.md)** (invariantes e checklist antes de alterar código).

Destaques:

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — visão geral e diagramas
- [docs/SYNC_PIPELINE.md](docs/SYNC_PIPELINE.md) — fases do sync e pós-sync
- [docs/BACKGROUND_AND_TRIGGERS.md](docs/BACKGROUND_AND_TRIGGERS.md) — WorkManager, boot, MediaStore
- [docs/ONEDRIVE_INTEGRATION.md](docs/ONEDRIVE_INTEGRATION.md) — modos Graph / SAF / espelho
- [docs/DROPBOX_INTEGRATION.md](docs/DROPBOX_INTEGRATION.md) — login, pasta, cursor e envio no Dropbox
- [docs/MULTICLOUD.md](docs/MULTICLOUD.md) — um provedor por aparelho
- [docs/GALLERY_AND_ALBUMS.md](docs/GALLERY_AND_ALBUMS.md) — grade, álbuns, refresh durante download
- [docs/THUMBNAILS_CACHE_AND_DOWNLOADS.md](docs/THUMBNAILS_CACHE_AND_DOWNLOADS.md) — miniaturas e originais
- [docs/CONFIGURATION_REFERENCE.md](docs/CONFIGURATION_REFERENCE.md) — limites e debounces
- [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) — build e `ship-apk.sh`

## Nota importante

A sincronização depende do registro Microsoft ou da chave do Dropbox, das permissões de mídia no Android e do volume de arquivos no aparelho.
