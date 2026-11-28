#!/bin/bash
# Publica una versión nueva en GitHub Releases. Las apps instaladas la descargan e instalan solas.
# Antes: subir versionCode (y versionName) en app/build.gradle.kts.
# Necesita la clave permanente en ~/.android-keys/botdestickers.properties y gh con sesión iniciada.
set -euo pipefail
cd "$(dirname "$0")/.."
GH="${GH:-$(command -v /home/linuxbrew/.linuxbrew/bin/gh || command -v gh)}"
CODE=$(grep -oP 'versionCode = \K[0-9]+' app/build.gradle.kts)
NAME=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
[ -f "$HOME/.android-keys/botdestickers.properties" ] || { echo "Falta la clave permanente"; exit 1; }
[ -f app/libs/wacore.aar ] || scripts/compilar-nucleo.sh
export JAVA_HOME="${JAVA_HOME:-/var/opt/android-studio/jbr}"
./gradlew assembleRelease -q
APK="BotDeStickers-$NAME.apk"
cp app/build/outputs/apk/release/app-release.apk "build/$APK" 2>/dev/null || { mkdir -p build; cp app/build/outputs/apk/release/app-release.apk "build/$APK"; }
cp "build/$APK" "$HOME/Escritorio/BotDeStickers.apk"
git push origin HEAD
"$GH" release create "v$CODE" "build/$APK" --title "$NAME" --notes "${NOTAS:-Versión $NAME}"
echo "Publicada la versión $NAME (v$CODE)"
