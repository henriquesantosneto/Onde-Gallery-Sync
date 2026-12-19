# Baixar o APK

## Link estável (após você confirmar **Sim** na conversa)

O agent roda `./scripts/ship-apk.sh` e publica no **GitHub Releases**. O link segue este padrão:

`https://github.com/henriquesantosneto/Onde-Gallery-Sync/releases/download/v{VERSÃO}-debug/OneGallerySync-debug.apk`

Versão atual em `app/build.gradle.kts`: **0.8.553**. O APK publicado continua o **0.8.550** até uma nova publicação.

https://github.com/henriquesantosneto/Onde-Gallery-Sync/releases/download/v0.8.550-debug/OneGallerySync-debug.apk

A mesma cópia fica em `releases/OneGallerySync-debug.apk` no `main`:

https://raw.githubusercontent.com/henriquesantosneto/Onde-Gallery-Sync/main/releases/OneGallerySync-debug.apk

Repositório: https://github.com/henriquesantosneto/Onde-Gallery-Sync

**Importante:** o link direto só funciona se o repositório for **público** (ou se você estiver logado no GitHub com acesso). Repositório privado devolve 404 no telemóvel.

## Publicar manualmente

```bash
./scripts/ship-apk.sh
```

Requer `GITHUB_TOKEN` ou `gh auth login` com permissão de release no repo.

## Compilar no PC

```bash
./gradlew :app:assembleDebug
# saída: app/build/outputs/apk/debug/app-debug.apk
```

## Instalar no telemóvel

```bash
adb install -r OneGallerySync-debug.apk
```

Ou copie o APK para o Samsung e abra-o (permitir instalação de apps desconhecidos).
