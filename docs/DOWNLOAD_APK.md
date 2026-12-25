# Baixar o APK

## Link estável (após você confirmar **Sim** na conversa)

O agent roda `./scripts/ship-apk.sh` e publica no **GitHub Releases**. O arquivo leva a versão no nome: `OneGallerySync-{VERSÃO}-debug.apk`.

`https://github.com/henriquesantosneto/Onde-Gallery-Sync/releases/download/v{VERSÃO}-debug/OneGallerySync-{VERSÃO}-debug.apk`

Versão atual em `app/build.gradle.kts`: **0.8.636**. O APK publicado ainda é o **0.8.635**.

https://raw.githubusercontent.com/henriquesantosneto/Onde-Gallery-Sync/main/releases/OneGallerySync-0.8.635-debug.apk

A cópia no `main` fica em `releases/OneGallerySync-{VERSÃO}-debug.apk`:

`https://raw.githubusercontent.com/henriquesantosneto/Onde-Gallery-Sync/main/releases/OneGallerySync-{VERSÃO}-debug.apk`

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
adb install -r OneGallerySync-0.8.636-debug.apk
```

Ou copie o APK para o Samsung e abra-o (permitir instalação de apps desconhecidos).
