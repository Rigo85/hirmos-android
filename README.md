<p align="center">
  <img src="player/src/main/res/raw/hirmos_cover.png" width="88" alt=""/>
</p>

# Hirmos para Android

Lleva tu música del escritorio al teléfono sin perder la cola. Controla lo
que suena en otro equipo, continúa desde la misma canción o guarda álbumes
para escucharlos sin conexión.

[![Verificación de Android](https://github.com/Rigo85/hirmos-android/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/Rigo85/hirmos-android/actions/workflows/android.yml)
[![Licencia AGPL-3.0-only](https://img.shields.io/badge/licencia-AGPL--3.0--only-405169)](LICENSE)

## Primeros pasos

Necesitas **Android 10 o posterior**, una cuenta de [Hirmos](https://github.com/Rigo85/hirmos)
y la dirección HTTPS de tu servidor. Si usas Navidrome, introduce en el
teléfono la dirección de Hirmos, que es quien se conecta a tu biblioteca.

1. En [Releases](https://github.com/Rigo85/hirmos-android/releases), elige la
   APK firmada de la versión que quieras instalar. Mientras la lista esté vacía,
   puedes [compilar una versión de prueba](#compilar).
2. Abre **Hirmos**, escribe la dirección del servidor e inicia sesión.
3. Busca una canción o abre un álbum. Puedes seguir escuchando con la
   pantalla apagada y usar los controles de Android.

## Elige dónde escuchar

| Si quieres… | En la app |
| --- | --- |
| Pausar el escritorio desde el móvil | Usa los botones de **Control remoto**. El audio sigue en el escritorio. |
| Llevarte la reproducción | Pulsa **Reproducir aquí**. La cola y la posición te acompañan. |
| Guardar un favorito | Pulsa **⋮ → Añadir a Favoritos** en la canción o toca el corazón del reproductor ampliado. |
| Elegir el próximo tema | En la canción, pulsa **⋮ → Reproducir a continuación**. |
| Reordenar varias canciones | Abre **Cola → ⋮ → Seleccionar siguientes** y pulsa **Acciones**. |
| Añadir música a una playlist | Usa **⋮ → Añadir a playlist** para una canción o **Añadir a… → Añadir álbum a playlist** para el disco completo. |
| Crear una lista | Abre **Biblioteca → Playlists → Nueva playlist** o guarda la cola actual. |
| Preparar una playlist para viajar | Abre la lista y pulsa la flecha de descarga. La copia se actualiza cuando tú lo pides. |
| Escuchar tus favoritos sin red | Pulsa **Descargar Favoritos**. Los encontrarás en **Descargas → Playlists**. |
| Guardar un álbum | Pulsa **Descargar álbum**. Puedes seguir escuchando mientras se guarda. |
| Escuchar sin cobertura | En **Descargas**, elige **Sin conexión**. La cola local es independiente. |
| Retomar la sesión compartida | Pulsa **Volver a online**. Hirmos sincroniza las escuchas pendientes de esa cuenta. |

También puedes explorar artistas, consultar sus canciones populares, ver
tu actividad y ajustar el tiempo de las letras sincronizadas. En el
reproductor ampliado puedes silenciar Hirmos y consultar incidencias de la
sesión. Sin conexión puedes editar lo que sonará después desde **Cola**.
Las descargas se guardan en el teléfono, separadas por servidor y cuenta.
La app web conserva sus propias descargas.

Android y la web comparten la [cola online](GUIDE.md#cola-online) y las
playlists de tu cuenta. Puedes cambiar lo que viene después desde el móvil
mientras sigues escuchando en el escritorio.

En **☰ → [Mi cuenta](GUIDE.md#mi-cuenta)** puedes revisar tus sesiones,
cambiar la contraseña y gestionar el envío opcional de escuchas a ListenBrainz.

## Compilar

El proyecto usa Kotlin, Jetpack Compose, Media3 y Room. Desde la raíz del
repositorio, con JDK 25 y las herramientas de línea de comandos de Android
en el PATH, ejecuta lo siguiente.

```sh
sdkmanager "platforms;android-37.2" "build-tools;36.0.0" "build-tools;37.0.0"
./gradlew :player:assembleDebug
```

La APK de prueba queda en `player/build/outputs/apk/debug/player-debug.apk`.
Puedes compilarla sin instalar el servidor en el mismo equipo.
El paquete de prueba y el de distribución se instalan por separado.
Al instalar la primera versión pública tendrás que iniciar sesión y volver
a descargar en ella la música que quieras conservar sin conexión.

## Participar

- [Guía de desarrollo y pruebas](GUIDE.md#compilar)
- [Firma, versiones y publicación](RELEASING.md)
- [Informar de un problema](https://github.com/Rigo85/hirmos-android/issues/new/choose)

El código de Hirmos se distribuye bajo [AGPL-3.0-only](LICENSE).
Consulta también los [créditos de terceros](NOTICE.md).
