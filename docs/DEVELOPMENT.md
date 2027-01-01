# Desenvolvimento e release

## Requisitos

- JDK 17+
- Android SDK 34 (compile/target), minSdk **26**
- Gradle wrapper incluído (`./gradlew`)

## Configuração Dropbox

1. Copiar `dropbox.properties.example` → `dropbox.properties` (o arquivo não entra no Git)
2. Preencher `DROPBOX_APP_KEY`. Também vale `local.properties` ou a variável de ambiente `DROPBOX_APP_KEY`
3. Cadastrar o redirect `onegallery://dropbox-auth` — ver [DROPBOX_INTEGRATION.md](DROPBOX_INTEGRATION.md)

## Configuração MSAL (obrigatório para Graph)

1. Copiar `msal.properties.example` → `msal.properties`
2. Preencher `MSAL_CLIENT_ID` — ver [BUILTIN_MSAL.md](BUILTIN_MSAL.md)
3. Registrar redirect — [AZURE_REDIRECT.md](AZURE_REDIRECT.md)

Keystore debug commitado em `keystore/debug.keystore` para hash de redirect estável.

## Build

```bash
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease   # requer signing config release
```

APK debug: `app/build/outputs/apk/debug/app-debug.apk`

## Estrutura do repositório

```text
/workspace
├── app/src/main/java/com/onegallery/sync/   # Código Kotlin
├── app/src/main/res/                        # Recursos, auth_config.json
├── app/src/main/AndroidManifest.xml
├── docs/                                    # Documentação
├── scripts/                                 # ship-apk, push GitHub
├── releases/                                # APK publicado + LEIA-ME
├── keystore/
├── msal.properties.example
├── dropbox.properties.example
└── README.md
```

## Pacotes principais

| Pacote | Responsabilidade |
|--------|------------------|
| `sync` | Coordinator, policy, foreground, receivers |
| `data.local` | MediaStore, cache, geo, delete |
| `data.local.db` | Room |
| `data.onedrive` | Graph, SAF, mirror |
| `data.dropbox` | Login, pasta e API Dropbox |
| `data.cloud` | Contrato comum e escolha do provedor |
| `auth` | MSAL |
| `worker` | WorkManager |
| `ui.*` | Compose |

## Script `scripts/ship-apk.sh`

Automatiza release debug interna:

1. Lê versão de `app/build.gradle.kts`
2. `./gradlew :app:assembleDebug`
3. Copia para `releases/OneGallerySync-{versionName}-debug.apk` e tira o APK anterior dessa pasta
4. Atualiza `releases/LEIA-ME.txt`
5. Commit/push + GitHub Release `v{version}-debug`

## Testes no dispositivo

Checklist manual sugerido:

- [ ] Permissões de mídia + (opcional) localização de mídia
- [ ] Login OneDrive ou Dropbox + escolha de pasta
- [ ] Sync completo + tela Sync (fases, fila e barras). Com Dropbox, o status diz Dropbox
- [ ] Arquivo só no aparelho sobe para a pasta escolhida
- [ ] Regra de bateria: no limite, sem carregar, o sync automático da nuvem pausa; **Sincronizar agora** segue; com carregador, o automático volta
- [ ] Item cloud-only aparece após miniatura
- [ ] Download original no detalhe
- [ ] Exclusão com confirmação
- [ ] Boot / rede / import WhatsApp dispara sync (sem loop)
- [ ] Só Wi‑Fi: o sync automático espera o Wi‑Fi; **Sincronizar agora** segue nos dados móveis; sem rede, para

Há testes unitários em `app/src/test` (`./gradlew :app:testDebugUnitTest`). A validação de login, sync e galeria continua no aparelho.

## ProGuard

Release: `minifyEnabled false` no `build.gradle.kts` atual.

## Contribuição / branches

Desenvolvimento ativo pode usar branch `cursor/*` no remoto Origin; `main` no GitHub recebe releases via script.

## Documentação

Índice completo: [docs/README.md](README.md)
