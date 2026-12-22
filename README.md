# Hirmos para Android

Cliente **nativo Android** de Hirmos, en desarrollo:
Kotlin, Jetpack Compose y AndroidX Media3. No usa WebView ni empaqueta la PWA.

El servicio posee el reproductor; la pantalla usa un `MediaController`. Incluye
dos fragmentos PCM originales generados durante el build, controles del sistema,
seek, repetición, gestión de foco/auriculares y un checkpoint local en Room.
Cerrar una pantalla no detiene audio en curso. Recuperar un proceso vuelve al
último punto guardado **en pausa**: no persiste una orden de reproducción automática.

Abre **Más opciones → Conectar a Hirmos** para iniciar sesión. En **Tu biblioteca**
puedes buscar canciones, álbumes o artistas. Toca el título de una canción para
verla en su álbum o pulsa ▶ en el resultado para reproducir desde esa pista
y continuar con las siguientes. Si la canción carece de álbum se selecciona
individualmente. La búsqueda consulta el catálogo del servidor.

Si la música está en otro dispositivo, la barra inferior muestra la pista y
quién tiene el control. En pausa, **Tomar control aquí** conserva la posición.
Pulsa ▶ cuando quieras seguir escuchando. Durante la reproducción,
**Reproducir aquí** transfiere el audio en un toque. Tras recuperar el proceso
se requiere una acción explícita. Si se pierde la conexión, **Reconectar**
recupera la cola del servidor sin iniciar audio por su cuenta.

El modo online usa el protocolo 6. El servidor gestiona la cola y el permiso
de reproducción. Los comandos conservan su UUID al reintentarse.
Al terminar una pista, Android incluye en `knownQueue` el identificador de
la sesión y la revisión de la cola que ya tiene. Si ambos coinciden tras
avanzar, el servidor puede confirmar la siguiente reproducción sin volver a
enviar la lista en esa respuesta. La aplicación espera la confirmación del
servidor para empezar a sonar. Acepta también la respuesta completa de
servidores anteriores y pide sincronización si le falta la cola indicada.

Las dos muestras locales siguen disponibles en el laboratorio. Las descargas
nativas y la paridad con la PWA están pendientes.
El proyecto, recursos y pruebas Android viven aquí, con un único módulo `player`.
El código web y el servidor conservan su propio flujo de compilación.

El acceso usa OkHttp, HTTPS y el mismo contrato de cookies que el servidor.
No sigue redirecciones autenticadas ni reintenta login automáticamente. Las
lecturas recuperables tienen un reintento y presupuesto total; una caída de red
conserva el acceso guardado. Un 401 pide renovación para la misma cuenta.
La contraseña no se persiste. El token se guarda en un archivo atómico cifrado
con Android Keystore, fuera de backups; no requiere biometría por petición.
Cerrar acceso detiene el audio online de este dispositivo. Conserva el checkpoint
de las muestras; la cola online permanece en el servidor.

La interfaz incluye ficha de álbum, lista de pistas, barra inferior compacta,
reproductor ampliado y panel de cola. Tocar el título de la barra abre los controles
de progreso, anterior/siguiente y repetición. Atrás cierra primero la vista ampliada
o el panel. El aspecto sigue la paleta y el logo de Hirmos, con componentes nativos.

En línea, Media3 reproduce una pista por vez. Al terminar, el servicio pide la
siguiente al servidor. Si el canal de control se corta antes de enviar la orden,
espera el estado completo de la nueva conexión. Solo avanza si conserva el
control y siguen vigentes la misma ejecución, cola y repetición. Una pausa o
transferencia cancela el avance pendiente. La espera y el envío comparten un
máximo de 12 segundos desde el final de la pista, limitado también por el permiso
de reproducción. El bloqueo parcial de CPU respeta ese mismo límite.
Si el servidor inicia el cierre del WebSocket, el cliente lo confirma para
que el transporte detecte la desconexión y pueda reconectar enseguida.

Cuando quedan como máximo 15 segundos y el final ya está en memoria, el
reproductor intenta preparar unos 6 segundos de la siguiente pista. Solo la
usa si el servidor confirma la entrada prevista. Preparar una canción no
crea una escucha. El cliente de audio usa HTTP/1.1 sobre TLS para mantener
una lectura progresiva incluso detrás de proxies con tiempos de espera
inferiores al intervalo entre actualizaciones de ventana de HTTP/2.
Al terminar cada respuesta de audio cierra esa conexión. La siguiente
precarga abre la suya para evitar reutilizar un socket que el servidor
haya cerrado por inactividad. La API y el canal de control conservan sus
conexiones independientes.

Para diagnosticar el reproductor con un dispositivo de pruebas autorizado,
ejecuta el siguiente comando mientras la sesión online sigue activa.

```bash
adb shell dumpsys activity service org.example.hirmos.lab/org.hirmos.android.playback.PlaybackService hirmos-metrics
```

El servicio conserva en memoria hasta 512 eventos de la conexión actual.
El bloque incluye tiempos del reproductor, rangos leídos y muestras de
recursos, sin títulos, URL ni datos de cuenta. `totalMs` mide el tiempo
desde el final observado hasta que Media3 indica reproducción. La salida
de audio puede añadir latencia. La carga de batería es la del dispositivo.

Cada avance natural medido tiene un evento `delivery` con el mismo instante.
`via` identifica la respuesta que permitió avanzar (`ack` o `snapshot`).
`entries` cuenta la cola y `bytes` mide el mensaje de texto en UTF-8.
La suma de `submitMs`, `roundTripMs`, `decodeMs`, `dispatchMs` y `reduceMs`
da el `controlMs` del avance. `roundTripMs` incluye transporte, servidor y
esperas hasta recibir el mensaje completo. Si la atribución es dudosa,
`via=unknown` conserva el total del avance sin estimar sus componentes.

Las órdenes ya enviadas conservan su identificador ante un reintento por falta
de confirmación. Solo una acción explícita del usuario reclama el audio.
La interfaz permite reproducir, pausar, buscar posición, anterior/siguiente y
repetir; confirma reemplazos cuando la cola tiene ediciones manuales. Todavía no
incluye la gestión completa de colas, artistas, favoritos ni descargas nativas.

## Compilar

Requiere JDK compatible con AGP9.5, SDK37.2 y Build-Tools36/37. El Gradle Wrapper
fija9.6.0; ComposeBOM2026.11.01, Kotlin2.4.21, Media3 1.11.1 y Room2.8.5.
Configurar `ANDROID_HOME`/`JAVA_HOME` o el SDK desde Android Studio.

```bash
cd apk
./gradlew :player:assembleDebug :player:assembleDebugAndroidTest :player:testDebugUnitTest :player:lintDebug
```

La salida normal es `player/build/outputs/apk/debug/player-debug.apk`.
`HIRMOS_ANDROID_BUILD_ROOT` permite sacar los builds del árbol de trabajo;
`GRADLE_USER_HOME` mueve las dependencias y `--project-cache-dir` la caché local.
Nunca versionar `local.properties`, claves, APKs ni cachés.

Identidad provisional de laboratorio: `org.example.hirmos.lab`, nombre visible
**Hirmos · Lab**. minSdk29 es un mínimo técnico provisional, no una certificación
de todos los modelos. La identidad y firma de distribución se fijarán por separado.
La variante release se compila con R8, sin firma de distribución configurada.
El lockfile y los checksums de dependencias están versionados; las verificaciones
normales no deben regenerarlos para resolver automáticamente una discrepancia.

Las compilaciones normales requieren HTTPS. Para un laboratorio sintético del
emulador se puede añadir `-PhirmosLabHttp=true`: el cliente permite HTTP solamente
en `10.0.2.2` o `127.0.0.1`. No incluye URL ni credenciales de un servidor real.
La configuración Android limita la excepción de transporte a esos dos destinos;
no se acepta ningún certificado TLS inválido.

## Probar

En un emulador dedicado Google APIs/AOSP con `su` disponible para enviar el evento
protegido de audio de la prueba, con la APK y su APK de pruebas instaladas:

```bash
./gradlew :player:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.hirmos.android.PlaybackServiceTest
```

Las pruebas ejercitan fin natural sin Activity ni controlador UI, pantalla apagada,
recreación de pantalla, repetición, pérdida de foco, pausa por evento simulado de auriculares y
restricción de cambios del catálogo desde controladores. La aplicación no usa
root; esta simulación es exclusiva del emulador y no certifica hardware Bluetooth.

`OnlineAccessTest` comprueba contrato HTTP, reintentos seguros, cancelación,
redirecciones, renovación, escritura protegida y cierre frente a una respuesta
tardía. El fixture público de `player/src/androidTest/assets/online-contract.json`
también se valida contra los esquemas del servidor después de compilar contracts:

```bash
node apk/tools/verify-online-contract.mjs # desde la raíz del repositorio app
```

`OnlinePlaybackTest` cubre el cierre del WebSocket por el servidor,
autoridad de reproducción, estados parciales y antiguos, confirmación
reducida seguida del estado completo sin reiniciar la pista,
transferencias, fin de pista durante una desconexión, espera de estado completo,
pausa durante la confirmación, reanudación remota y cargas tardías.
`OnlineServiceIntegrationTest` usa la API real del laboratorio
con audio sintético para verificar transferencia, idempotencia, seek/repetición y
Siguiente con pantalla apagada y sin Activity/controlador UI. Necesita los mismos
argumentos explícitos de laboratorio que la prueba HTTP. Se omite si no se indican;
una prueba omitida no acredita integración. El emulador no certifica comportamiento
OEM, ahorro de batería prolongado ni hardware físico.

`OnlineApiIntegrationTest` necesita argumentos explícitos de servidor local y
cuenta sintética; se omite sin ellos. No debe contarse como aprobado por omisión.
Los ensayos de red locales necesitan la compilación de laboratorio indicada arriba.
La prueba de proceso debe ejecutarse en dos fases, indicando explícitamente el
emulador en `ANDROID_SERIAL`:

```bash
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class org.hirmos.android.ProcessRecoveryTest#seed -e recoveryPhase seed org.example.hirmos.lab.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$ANDROID_SERIAL" shell am force-stop org.example.hirmos.lab
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class org.hirmos.android.ProcessRecoveryTest#restore -e recoveryPhase restore org.example.hirmos.lab.test/androidx.test.runner.AndroidJUnitRunner
```

Esas fases se omiten si no reciben su argumento; no deben contarse como pruebas
aprobadas por ejecutar únicamente la suite predeterminada.
Los checkpoints se escriben cada5s durante reproducción y ante cambios/pausa/seek;
un kill puede perder lo aún no confirmado. Room se usa fuera del hilo principal,
con escritura serial y pendiente acotado. No se usa migración destructiva.
Logs locales: `HirmosPlayback` y `HirmosCheckpoint`, sin cuentas ni credenciales.

Para revisión manual: reproducir, avanzar/retroceder, mover la barra, alternar
repetición y elegir **Más opciones → Cerrar vista de prueba**; continuar con los controles de Android.
El emulador no certifica ahorro de batería, Bluetooth ni políticas de fabricantes:
esa aceptación requiere teléfonos físicos y sesiones prolongadas.
No instalar la instrumentación debug sobre una APK release minificada: requiere
un target de pruebas compatible con el mapeo de R8 o una prueba externa por UI y
controles del sistema. No añadir reglas amplias de conservación para ocultar esa
incompatibilidad del arnés de pruebas.

Las claves de firma, configuraciones reales y documentación operativa privada
quedan fuera del repositorio publicable. Los builds y archivos locales del SDK
no se versionan. No se solicita micrófono ni acceso general a archivos.

Licencia: AGPL-3.0-only, como el resto del repositorio.
