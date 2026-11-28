# Bot de Stickers

App de Android que hace **stickers con sonido** para WhatsApp.

- Se conecta a tu WhatsApp como dispositivo vinculado (como WhatsApp Web), usando
  [whatsmeow](https://github.com/tulir/whatsmeow).
- **Solo usa tu chat contigo mismo.** El núcleo (`wacore/`) no tiene ninguna función para escribirle
  a otra persona: el destino es siempre tu propio número.
- Mandate en ese chat un video, un link de TikTok o un sticker, y el bot te pregunta qué sonido ponerle
  con opciones numeradas.
- Incluye un editor de video con vista previa y una barra de dos topes (máximo 5 segundos).
- Pensada para usarse con TalkBack.

> WhatsApp no aprueba las apps no oficiales. Usala con moderación.

## Instalar

Descargá el APK de la última versión en [Releases](../../releases/latest).
La app se actualiza sola desde ahí.

## Compilar

1. `scripts/compilar-nucleo.sh` — compila el núcleo en Go (necesita Go, gomobile, Android SDK y NDK).
2. `./gradlew assembleRelease`

## Publicar una versión

Subir `versionCode` en `app/build.gradle.kts` y ejecutar `scripts/publicar.sh`.
