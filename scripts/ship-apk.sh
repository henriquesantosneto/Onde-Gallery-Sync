#!/usr/bin/env bash
# Build debug APK, commit em releases/, push GitHub e cria release com link estável.
# Uso (agent ou dev, após o usuário confirmar "Sim"):
#   ./scripts/ship-apk.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

GITHUB_REPO="${GITHUB_REPO:-henriquesantosneto/Onde-Gallery-Sync}"

version_name="$(grep 'versionName' app/build.gradle.kts | head -1 | sed -E 's/.*"([^"]+)".*/\1/')"
version_code="$(grep 'versionCode' app/build.gradle.kts | head -1 | sed -E 's/[^0-9]*([0-9]+).*/\1/')"
APK_NAME="OneGallerySync-${version_name}-debug.apk"
RELEASES_APK="$ROOT/releases/$APK_NAME"
tag="v${version_name}-debug"

echo "==> Build $version_name ($version_code)"
./gradlew :app:assembleDebug --quiet

mkdir -p releases
find releases -maxdepth 1 -type f -name 'OneGallerySync*-debug.apk' ! -name "$APK_NAME" -delete
cp -f app/build/outputs/apk/debug/app-debug.apk "$RELEASES_APK"

APKSIGNER="${ANDROID_HOME:-$HOME/android-sdk}/build-tools/34.0.0/apksigner"
if [[ -x "$APKSIGNER" ]]; then
  "$APKSIGNER" verify --min-sdk-version 26 "$RELEASES_APK" >/dev/null
fi

cat > releases/LEIA-ME.txt <<EOF
OneGallery Sync — APK $version_name (versionCode $version_code)
=============================================

Download:

  https://github.com/$GITHUB_REPO/releases/download/$tag/$APK_NAME

Hash Azure (Assinatura debug deste build): pH93hJ0fsCAwFF5NxVPK0Snx6Ws=

Se a instalação falhar ("pacote inválido" / "app não instalado"):
  1. Desinstale qualquer OneGallery Sync antigo (Ajustes → Apps).
  2. Baixe só pelo link GitHub Releases acima (não use HTML do repositório).
  3. Permita instalar apps desconhecidos para Chrome ou "Meus arquivos".
  4. Se você compilou o APK no seu PC antes, a assinatura era outra — desinstale primeiro.
EOF

cat > releases/index.html <<EOF
<!DOCTYPE html>
<html lang="pt-BR">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>OneGallery Sync — APK</title>
  <style>
    body { font-family: system-ui, sans-serif; max-width: 32rem; margin: 2rem auto; padding: 0 1rem; line-height: 1.5; }
    a.button { display: inline-block; margin-top: 1rem; padding: 0.75rem 1.25rem; background: #0078d4; color: #fff; text-decoration: none; border-radius: 8px; font-weight: 600; }
    code { background: #f3f4f6; padding: 0.15rem 0.35rem; border-radius: 4px; }
  </style>
</head>
<body>
  <h1>OneGallery Sync</h1>
  <p>APK de debug (v${version_name}, build ${version_code}) para instalar no Samsung.</p>
  <p><a class="button" href="./${APK_NAME}" download>Baixar ${APK_NAME}</a></p>
  <p>Hash MSAL (debug deste build): <code>pH93hJ0fsCAwFF5NxVPK0Snx6Ws=</code></p>
</body>
</html>
EOF

if ! git diff --quiet -- releases/ app/build.gradle.kts 2>/dev/null || [[ -n "$(git status --porcelain releases/)" ]]; then
  git add -f "releases/$APK_NAME"
  git add releases/
  git add -u releases/
  git commit -m "Release APK debug $version_name" || true
fi

branch="$(git branch --show-current)"
echo "==> Push origin ($branch)"
git push -u origin "$branch"

echo "==> Push GitHub (main + $branch)"
if git remote get-url github >/dev/null 2>&1; then
  git push github "HEAD:refs/heads/$branch"
  git push github HEAD:main
else
  git remote add github "https://github.com/$GITHUB_REPO.git"
  git push github "HEAD:refs/heads/$branch"
  git push github HEAD:main
fi

download_url="https://github.com/$GITHUB_REPO/releases/download/$tag/$APK_NAME"
raw_url="https://raw.githubusercontent.com/$GITHUB_REPO/main/releases/$APK_NAME"

echo "==> GitHub Release $tag"
if gh release view "$tag" --repo "$GITHUB_REPO" >/dev/null 2>&1; then
  gh release upload "$tag" "$RELEASES_APK" --repo "$GITHUB_REPO" --clobber
else
  gh release create "$tag" "$RELEASES_APK" \
    --repo "$GITHUB_REPO" \
    --title "OneGallery Sync $version_name (debug)" \
    --notes "APK debug build $version_code. Instale por cima da versão anterior."
fi

echo ""
echo "DOWNLOAD_URL=$download_url"
echo "RAW_URL=$raw_url"
echo "$raw_url"
