#!/bin/bash
# Compila el núcleo en Go (conexión con WhatsApp) como biblioteca de Android: app/libs/wacore.aar
# Necesita: Go, gomobile (go install golang.org/x/mobile/cmd/gomobile@latest), Android SDK + NDK y un JDK.
set -euo pipefail
cd "$(dirname "$0")/../wacore"
export JAVA_HOME="${JAVA_HOME:-/var/opt/android-studio/jbr}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
export PATH="$JAVA_HOME/bin:$HOME/go/bin:$PATH"
mkdir -p ../app/libs
gomobile bind -target=android/arm64,android/amd64 -androidapi 30 -javapkg com.stickerbot -o ../app/libs/wacore.aar .
echo "Listo: app/libs/wacore.aar"
