# Guía de Hirmos para Android

[Inicio](README.md) · [Mi cuenta](#mi-cuenta) · [Descargas](#descargas-en-el-teléfono) ·
[Compilar](#compilar) · [Pruebas](#probar) · [Distribución](RELEASING.md)

Cliente **nativo Android** de Hirmos en desarrollo, con Kotlin, Jetpack
Compose y AndroidX Media3. El servicio mantiene el reproductor y las
pantallas usan un `MediaController`. Puedes cerrar la ventana y seguir
escuchando con los controles del sistema. La cola local y la posición se
guardan en Room. Al recuperar el proceso, el audio queda **en pausa**.

La primera vez, introduce la dirección HTTPS de tu servidor y tu cuenta.
Si ya tienes una sesión válida, la aplicación
abre **Inicio** con la canción actual, tu actividad, tus artistas de los
últimos 30 días y los discos de tu cuenta. **Ver todos** abre las escuchas
recientes. En **Ver hábitos** puedes elegir el período y agrupar la actividad
por artista, álbum o canción. **Biblioteca** permite recorrer
álbumes, artistas, canciones y géneros. Puedes filtrar los artistas con discos.
Las fichas de artista incluyen Populares, biografía, canciones acreditadas,
discografía y artistas relacionados cuando el servidor los proporciona.

- En la tarjeta de la canción actual de **Inicio**, toca la portada para
  abrir su álbum. A la derecha, **⋮** abre las opciones de esa canción.
  El botón de debajo pausa o reanuda la reproducción en el equipo donde suena.
- En el catálogo, la portada y el título de una canción hacen lo mismo.
  Si ese archivo ya está sonando, ⏸ lo pausa y ▶ lo reanuda donde quedó,
  incluso cuando suena en otro equipo. Para abrir su ficha, toca el nombre
  del álbum. Si falta ese crédito y se conoce el disco, busca **Ir al álbum** en **⋮**.
- En **Buscar**, pulsa ▶ para escuchar la canción ahora. Si es nueva, se
  coloca justo detrás de la actual y al terminar vuelven a sonar las que
  estaban pendientes. Si ya estaba en la cola, saltas a su lugar. La pista
  actual se pausa o se reanuda sin volver al inicio. Se mantienen la salida
  de audio y la repetición que elegiste. Para reproducir un disco completo,
  abre su ficha. Con servidores anteriores, **Reproducir desde** sigue el
  álbum de la canción cuando está disponible.
- Con red, pulsa ▶ en **Populares**, en las canciones de un artista o en un género
  para reproducir las pistas cargadas en el orden de esa lista. En un
  álbum puedes reproducir en orden o elegir **Aleatorio**.
- Toca el título o la portada en la barra inferior para ampliar el reproductor.
  Toca el nombre del artista o del álbum para abrir su ficha. Desde la ficha
  del álbum puedes descargarlo sin interrumpir la reproducción. Toca el año
  para ver otros discos de ese año o un género para explorar su música.
- **Cola** distingue las apariciones de una canción repetida. Toca un título
  para escucharlo o un crédito para consultar su ficha sin cambiar de pista.
  **Letras** sigue la pista actual y permite saltar a las líneas sincronizadas.
  En **Ajustar sincronía** puedes adelantar o retrasar el texto en pasos
  de 0,1 s, hasta 30 s en cada sentido. Toca el valor para volver a cero.
  El ajuste en línea se comparte con la web. Si aparece un aviso de error,
  pulsa **Comprobar y reintentar** para consultar qué valor quedó guardado.
- El menú del reproductor ampliado incluye **Volumen de Hirmos**. Ajusta o
  silencia el audio de la app en este teléfono. El volumen del sistema
  se controla con las teclas físicas. Si la música suena en otro equipo,
  ajusta el volumen allí.
- **Incidencias recientes** muestra hasta diez problemas de la sesión
  cuando los hay. Si fallan el audio y la conexión, el teléfono intenta
  confirmar la incidencia al reconectar mientras conserva el control.
  **Volver a confirmar** comprueba la entrega del aviso al servidor.
  **Reintentar pista** inicia otro intento de reproducción.
- En **Descargas**, toca la flecha para ver las pistas de una transferencia.
  El título del álbum y el nombre del artista abren sus fichas. Con ▶
  puedes escuchar las pistas disponibles, incluidas las de una descarga
  parcial, respetando el orden de la selección.

Las imágenes se cargan desde Hirmos y se mantienen en una caché acotada en
memoria por sesión. La ficha indica el origen de las traducciones automáticas.
El distintivo incluido conserva los términos de su proveedor, recogidos en
[los créditos de terceros](NOTICE.md).

Cuando el teléfono reproduce música en línea, Android recibe el título, el
artista, el álbum, la portada y el progreso aunque cierres la pantalla de
Hirmos. Si falta la portada, se muestra el icono de Hirmos. Los controles
del sistema permiten pausar, reanudar, cambiar de pista y mover la posición.
Android elige su presentación. Al transferir la reproducción a otro equipo,
la aplicación retira la ficha de la sesión multimedia local.

Si la música suena en otro dispositivo, la barra indica **Control remoto**.
Desde Android puedes pausar, reanudar, cambiar de canción, elegir una fila
de la cola, ajustar la repetición o mover la posición. El audio sigue en el
dispositivo que lo reproduce. Solo ese dispositivo registra el progreso.

Si el otro dispositivo está reproduciendo, **Reproducir aquí** lleva
el audio al teléfono. **Traer aquí en pausa** conserva la posición de
una sesión pausada en otro equipo y espera a que pulses ▶.

Si la sesión está en pausa y el servidor confirma que ningún dispositivo
la controla, basta con pulsar ▶. Se conserva la cola y la posición
confirmada. Si el teléfono figura como salida de una sesión anterior,
**Recuperar control** permite recuperarla explícitamente. Cuando el estado
del permiso es incierto, **Actualizar estado** consulta al servidor.
Abrir la aplicación o recuperar la red nunca inicia el audio por sí solo.

Si se corta el canal de control, la barra muestra **Recuperando conexión…**
mientras se intenta recuperar la cola del servidor. El plazo de cada intento
de conexión, incluidos los reintentos del transporte, es de 30 segundos.
Si se agota, la aplicación permite un solo intento adicional por visita
al primer plano. **Reconectar** queda disponible cuando se detiene la
recuperación automática. Volver a establecer el canal no pide el control ni
vuelve a enviar una orden de reproducción. Un rechazo de acceso requiere
intervención del usuario.

El modo online usa el protocolo 6. El servidor gestiona la cola y el permiso
de reproducción. Los comandos conservan su UUID al reintentarse.
Al terminar una pista, Android incluye en `knownQueue` el identificador de
la sesión y la revisión de la cola que ya tiene. Si ambos coinciden tras
avanzar, el servidor puede confirmar la siguiente reproducción sin volver a
enviar la lista en esa respuesta. La aplicación espera la confirmación del
servidor para empezar a sonar. Acepta también la respuesta completa de
servidores anteriores y pide sincronización si le falta la cola indicada.

El proyecto, recursos y pruebas Android viven aquí, con un único módulo `player`.
El código web y el servidor conservan su propio flujo de compilación.

El acceso usa OkHttp, HTTPS y el mismo contrato de cookies que el servidor.
No sigue redirecciones autenticadas ni reintenta login automáticamente. Las
lecturas recuperables tienen un reintento y presupuesto total; una caída de red
conserva el acceso guardado. Un 401 pide renovación para la misma cuenta.
La contraseña no se persiste. El token se guarda en un archivo atómico cifrado
con Android Keystore, fuera de backups; no requiere biometría por petición.
Cerrar acceso detiene el audio online de este dispositivo. La cola online
permanece en el servidor y cada cuenta conserva sus descargas.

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

Cuando empieza a sonar una canción, el reproductor local consulta la ficha
de la siguiente según la cola y la repetición. En cuanto dispone de 6 segundos
de audio por delante o del resto completo de la pista actual, intenta preparar
unos 6 segundos de la siguiente en memoria. Así también se aprovecha la
precarga si pulsas «Siguiente» al principio de una canción.

La precarga usa tramos de hasta 2 MiB, con un máximo de 6 MiB.
Si el servidor confirma la entrada prevista mientras llega un tramo, Media3
puede leer enseguida los bytes guardados y seguir con la misma respuesta.
Si ya terminó la descarga del tramo, la conexión queda cerrada y el audio
continúa desde el primer byte pendiente. La reproducción aún puede tardar
si faltan los primeros datos o si la red es lenta.

Una pausa, un cambio de cola o la pérdida de control descartan la preparación.
Preparar una canción no crea una escucha. Si la fuente no admite rangos
válidos, la pista se puede cargar de la forma habitual al seleccionarla.
El cliente de audio usa HTTP/1.1 sobre TLS para mantener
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
`event=next` marca la orden manual local al salir del coordinador.
`ready` indica una precarga completa. Una fuente `selected` con
`reused=true` también puede estar todavía en preparación.

Cada avance natural medido tiene un evento `delivery` con el mismo instante.
`via` identifica la respuesta que permitió avanzar (`ack` o `snapshot`).
`entries` cuenta la cola y `bytes` mide el mensaje de texto en UTF-8.
La suma de `submitMs`, `roundTripMs`, `decodeMs`, `dispatchMs` y `reduceMs`
da el `controlMs` del avance. `roundTripMs` incluye transporte, servidor y
esperas hasta recibir el mensaje completo. Si la atribución es dudosa,
`via=unknown` conserva el total del avance sin estimar sus componentes.

Las órdenes ya enviadas conservan su identificador ante un reintento por falta
de confirmación. Solo una acción explícita del usuario reclama el audio.
La aplicación pide confirmación para reemplazar una cola editada a mano.
Si la selección queda obsoleta por un cambio en otro equipo, pide elegir
nuevamente.

## Cola online

Abre **⋮** junto a una canción, **Añadir a…** en un álbum u **Opciones de
playlist** en una lista. La playlist se añade completa, aunque estés
viendo los resultados de un filtro.

| Opción | Dónde queda la selección |
| --- | --- |
| Añadir a la cola | Después de las peticiones que ya hiciste y antes de la continuación del disco o lista. |
| Reproducir a continuación | Justo después de la canción actual. |
| Añadir al final | Después de todo lo pendiente. |

La canción en curso sigue en el mismo equipo. Cada pista que ya está
en la cola conserva su sitio. Si quieres cambiarlo, abre **Cola** y usa
el menú de esa fila. Con la cola vacía, puedes prepararla y pulsar
**Reproducir** cuando quieras empezar.

- En **Cola → ⋮ → Seleccionar siguientes**, marca una o varias canciones.
  Abre **Acciones** para moverlas o quitarlas. Si hay poco espacio, el
  botón muestra **⋮**. Con **Mover antes de…**, toca la fila que debe
  quedar después del bloque. Las canciones conservan su orden relativo
  aunque las marques en otro orden.
- **Vaciar siguientes** pide confirmación y conserva lo que suena y lo
  anterior. **Deshacer** recupera la última eliminación durante un máximo
  de 30 segundos si siguen vigentes la cola y la reproducción.
- **Quitar de la cola** en la pista actual pide confirmación y carece de
  deshacer. Se pasa a la siguiente disponible o se detiene el reproductor.
- **Guardar como playlist** crea una copia independiente. Quitar canciones
  de la cola conserva los archivos, favoritos y listas de origen.

Cuando la cola tiene cambios manuales, puedes conservarla o reemplazarla
al reproducir otra colección. Si aparece **Añadir a la cola actual**, esa
opción incorpora la selección sin interrumpir el tema actual.
Si se corta la conexión antes de confirmar una edición, comprueba la
cola al reconectar antes de repetirla.

## Favoritos

Con conexión, abre **⋮** junto a una canción y pulsa **Añadir a Favoritos**
o **Quitar de Favoritos**. En el reproductor ampliado puedes tocar el
corazón directamente. Si pierdes la conexión durante la operación, vuelve
a abrir **Favoritos** para comprobar qué recibió el servidor.

En **Favoritos** se muestran primero las últimas canciones que marcaste.
Pulsa **Reproducir** para empezar por la primera o el botón de reproducción
de una fila para empezar por esa canción. **Aleatorio** inicia una cola
mezclada. Se incluye la colección disponible completa, incluso si todavía
no has pulsado **Cargar más favoritos**. Cambiar tus favoritos deja intacta
la cola en curso.

Para llevarte la colección, pulsa **Descargar Favoritos**. Puedes abrirla
en **Descargas → Playlists → Favoritos**. La copia mantiene el orden que
tenía al descargarla. **Actualizar descarga** incorpora los cambios y
conserva por separado las pistas que desmarcaste. Si la lista está vacía
o falla la preparación, se conserva la copia anterior. Puedes descargar
hasta 5.000 favoritos juntos. Si se interrumpe la transferencia de los
archivos, usa **Continuar** en **Descargas → Transferencias**.

## Playlists

Con conexión, abre **Biblioteca → Playlists** o elige **Playlists** en
el menú de Hirmos. Son las mismas listas privadas de tu cuenta en la
web. Vuelve a abrir Playlists o pulsa **Actualizar** para consultar
los cambios de otro equipo.

- **Nueva playlist** crea una lista vacía. Con **Añadir canciones** puedes
  buscar en la biblioteca y seleccionar varias pistas.
- Pulsa **⋮ → Añadir a playlist** junto a una canción o **Añadir a… → Añadir álbum a
  playlist** en la ficha del disco. El selector muestra qué vas a añadir.
  Si la pista ya está en la lista, se omite. Dos archivos distintos pueden
  compartir título.
- **Guardar cola** crea una playlist a partir de la cola online completa
  o desde la canción actual. El orden de reproducción en curso se conserva.
- Abre **Opciones de playlist → Seleccionar canciones** para mostrar las
  casillas. Marca las filas que quieras **Mover** o **Quitar**. Puedes
  moverlas a otra posición o al final de la lista. Se conserva su orden
  relativo. Sin filtro también puedes arrastrar desde el asa de una fila
  para moverla o desplazar el bloque marcado. La línea indica el destino.
  Para ir a otra página, usa **Mover**. Si arrastras y la lista cambia en
  otro equipo, revisa el orden actualizado antes de repetir el movimiento.
- En **Opciones de playlist** puedes editar el nombre y la descripción,
  duplicar, actualizar o eliminar la lista. Si la lista cambió en otro
  dispositivo mientras editabas, pulsa **Actualizar** y revisa el
  cambio antes de intentarlo otra vez.

**Buscar en esta playlist** filtra la lista completa. Usa **Ver toda la
playlist** para quitar el filtro. Al reproducir desde un resultado,
la cola sigue el orden de la lista completa. **Aleatorio** inicia una
cola mezclada. Los cambios posteriores de la lista dejan la cola intacta.

Para escucharla sin conexión, pulsa la flecha de descarga dentro de la
playlist. Se guardan hasta 5.000 canciones en **Descargas → Playlists**.
La copia conserva la selección y el orden hasta que decidas actualizarla.
Si pierdes la red con la playlist abierta, pulsa **Reproducir sin conexión**
para escuchar esa copia. Al cambiar de red, tú decides si quieres usarla.
Editar o eliminar una playlist online conserva los archivos del dispositivo.

## Mi cuenta

En el acceso, **Olvidé mi contraseña** abre la recuperación en el navegador
del dispositivo con el servidor que hayas elegido. Las invitaciones y la
administración de Hirmos se gestionan desde la web.

Desde Inicio o Biblioteca, pulsa **☰** y toca **Mi cuenta**. Al volver
seguirás donde estabas. Para consultar o cambiar estos ajustes necesitas
conexión a tu servidor de Hirmos.

- **Sesiones abiertas** muestra esta sesión, la actividad aproximada y
  cuándo caduca cada acceso. El nombre del navegador es orientativo.
  Puedes cerrar una sesión, todas las demás o todas, incluida la actual.
  Revisa el aviso antes de confirmar. Las descargas se conservan.
- **Contraseña** pide la actual y dos veces la nueva, de 12 a 1024 caracteres.
  Hirmos renueva tu acceso en el teléfono y cierra el resto de las sesiones.
  Si la reproducción se pausa, pulsa **Reproducir**.
- **ListenBrainz** muestra el estado y los envíos de tu cuenta. Para activarlo,
  pega el *User Token* de tus ajustes de ListenBrainz, revisa qué información
  compartirás y marca la casilla. La vinculación incluye las escuchas nuevas
  desde la activación en tus dispositivos, también las que hagas sin conexión
  cuando vuelvas a sincronizar.

Usa **Renovar token** para mantener los envíos pendientes de la misma cuenta
de ListenBrainz. **Reintentar escuchas retenidas** permite volver a preparar
hasta 500 envíos por petición. Si faltó la confirmación de una entrega, esa
escucha podría estar ya publicada. **Desvincular ListenBrainz** detiene los
envíos nuevos y cancela los pendientes. Un envío en curso podría completarse.

## Descargas en el teléfono

Pulsa **Descargar álbum** en un disco o **⋮ → Descargar canción** en una
pista. El menú de Hirmos abre **Descargas**, donde puedes buscar lo guardado, comprobar
los archivos y consultar las transferencias. Los originales se guardan
en el almacenamiento privado de la aplicación, separados por servidor y
cuenta. Las descargas del navegador se mantienen aparte.

- **Pausar** conserva las canciones completas. **Continuar** vuelve a
  pedir desde el principio solo los archivos pendientes. La ruta de
  originales de Hirmos exige una transferencia completa de cada archivo.
- Usa el menú **⋮** de Descargas para ordenar la vista y, en Transferencias
  o Playlists, filtrar por estado. Cambiar la vista respeta el orden
  de los álbumes, las listas y la cola que está sonando.
- **⋮ → Quitar varias descargas** permite marcar canciones sueltas, álbumes
  o listas enteras. Revisa el espacio estimado y qué canciones conservarán
  otras descargas antes de confirmar. Si hay una transferencia activa,
  espera a que termine o ponla en pausa.
- Una canción puede estar en varias selecciones con una sola copia.
  Abre **⋮** junto a una pista de un álbum descargado y elige **Guardar
  también por separado** para conservarla al quitar el álbum.
- **Verificar** comprueba la longitud y la huella de los archivos locales.
  Si falta una pista o se ha dañado, puedes volver a descargarla.
  **Quitar** solo afecta al dispositivo y pide confirmación.

Android 14 y posteriores usan un trabajo de transferencia iniciado por el
usuario. Android 10 a 13 usan un servicio de primer plano de tipo
`dataSync`. Una descarga nunca toma el control de la reproducción.
Cerrar el acceso pausa las transferencias y conserva los archivos.

Al terminar el lote, Hirmos intenta guardar las portadas y letras disponibles.
Para completar descargas anteriores, abre **Descargas → Transferencias →
Preparar portadas y letras**. No se vuelven a descargar las canciones.
Puedes detener esta tarea y seguir escuchando la música guardada.

### Escuchar sin conexión

Al cambiar de red, la vista ya cargada permanece abierta. Puedes seguir
leyéndola durante el corte. Pulsa **Ver lo guardado** para abrir la copia
local de un artista o álbum disponible, o **Ver descargas** para explorar
tus archivos. Usa Atrás para volver a la ficha anterior.

Si entras en **Inicio**, **Biblioteca** o **Buscar** sin conexión, ves
las descargas de esta cuenta. Los enlaces desde la última canción y
**Populares** también abren las fichas guardadas. Abrir una ficha conserva
la reproducción actual. Recuperar la red respeta la elección de **En este
dispositivo** y la visita a **Descargas**.

Una VPN puede seguir activa después de perder el acceso al servidor.
Ante cambios de red o fallos del canal, la aplicación puede comprobar
`GET /health/live` del servidor configurado, sin enviar credenciales.
La comprobación tiene un plazo de dos segundos y admite una segunda
petición ante un fallo temporal. También puedes pulsar **Comprobar conexión**.
La validación del acceso a tu cuenta y la sincronización del reproductor
siguen siendo independientes de esa respuesta.

1. Pulsa **Reproducir sin conexión** para empezar por la primera pista
   guardada o toca una pista para empezar por ella. También puedes entrar
   por **Descargas → Sin conexión**. Si abres Hirmos sin red con tu perfil
   guardado, elige **Escuchar sin conexión** en el acceso. El teléfono
   usa una cola local. Si estaba sonando el escritorio, seguirá sonando allí.
2. **Reproducir** inicia una selección nueva. Si ya es la que escuchas,
   verás **Pausar** o **Reanudar**. Tocar la pista actual hace lo mismo.
   **Aleatorio** se ilumina al activarlo. Solo mezcla lo que queda por
   escuchar. Al apagarlo, las pendientes recuperan el orden original.
   Si entraste con una sola canción, puedes activar **Aleatorio** desde
   una lista que la contenga para añadir el resto sin interrumpirla.
3. Puedes cambiar de canción, repetir, consultar la cola y ajustar las
   letras sincronizadas guardadas. El ajuste se conserva en el teléfono.
   En **Cola → Editar** puedes mover o quitar las próximas pistas,
   vaciar solo las siguientes o añadir canciones guardadas. La pista
   actual y las anteriores se conservan. Estos cambios afectan únicamente
   a la cola local. Las descargas y la cola compartida siguen intactas.
   Los enlaces de artista y álbum muestran las canciones que tienes
   descargadas. **Volver** recupera la vista y el filtro anteriores.
   Si cierras la aplicación, al abrirla de nuevo podrás reanudar desde
   el último punto guardado, en pausa, con el mismo orden de la cola
   y el estado de **Aleatorio**.
4. Pulsa **Volver a online** para comprobar el acceso y enviar los tramos
   escuchados a tu cuenta. Si falta conexión, puedes seguir en modo local.
   Recuperar la red por sí solo mantiene la cola local y deja pendientes
   las escuchas. Para tomar el control de otro equipo usa la acción de
   traspaso del reproductor online.

Las escuchas pendientes y las descargas pertenecen a la cuenta y al
servidor donde las guardaste. El envío a ListenBrainz depende de tu
configuración en Hirmos. Borrar los datos de la aplicación o desinstalarla
elimina las copias locales y las escuchas que aún no se hayan enviado.

## Compilar

Usa JDK 25, el SDK 37.2 y Build-Tools 36.0.0 y 37.0.0.
El proyecto usa Gradle Wrapper 9.6.0, Compose BOM 2026.11.01,
Kotlin 2.4.21, Media3 1.11.1 y Room 2.8.5. Configura `ANDROID_HOME`
y `JAVA_HOME` o selecciona el SDK en Android Studio.

```bash
sdkmanager "platforms;android-37.2" "build-tools;36.0.0" "build-tools;37.0.0"
./gradlew :player:assembleDebug :player:assembleDebugAndroidTest :player:testDebugUnitTest :player:lintDebug
```

La APK de la app queda en `player/build/outputs/apk/debug/player-debug.apk`.
La variable `HIRMOS_ANDROID_BUILD_ROOT` permite mover las compilaciones
fuera del árbol. `GRADLE_USER_HOME` mueve las dependencias y
`--project-cache-dir` mueve la caché del proyecto. Evita versionar
`local.properties`, claves, APK y cachés.

El paquete de prueba es `org.example.hirmos.lab` y se muestra como
**Hirmos**. El mínimo técnico es Android API 29. La distribución firmada
usa `org.hirmos.android`. Para distinguir las dos instalaciones, consulta el
identificador de paquete en la información de la aplicación o mediante ADB.
Los ejemplos de ADB de esta guía utilizan el paquete de prueba.
La variante release usa R8. El proyecto incluye las versiones y sumas
de comprobación de las dependencias. Investiga cualquier discrepancia
antes de actualizar esos archivos.

Las compilaciones normales requieren HTTPS. Para las pruebas locales en
el emulador, añade `-PhirmosLabHttp=true`. Esta opción permite HTTP solo
en `10.0.2.2` y `127.0.0.1`. La validación de los certificados TLS se
mantiene activa. Configura tu propio servidor y cuenta.

## Probar

Las pruebas JVM comprueban los cambios de red, la recuperación de la
VPN, la respuesta del servidor y la selección de canciones guardadas.
Con memoria limitada, compila primero con `--no-daemon --max-workers=1`
y abre el emulador cuando Gradle haya terminado.

Los dos audios PCM de 18 segundos se generan exclusivamente en el paquete
de instrumentación. `PlaybackServiceTest` y `ProcessRecoveryTest` preparan
un perfil de prueba y usan las descargas, la cola y los controles reales.
Usa un emulador dedicado Google APIs/AOSP sin sesión personal y con `su`
disponible para el evento protegido de auriculares. Configura
`ANDROID_SERIAL` con el identificador del emulador e instala la app
y las pruebas de la misma compilación.

```bash
output=player/build/outputs/apk
if [ -n "${HIRMOS_ANDROID_BUILD_ROOT:-}" ]; then
    output="$HIRMOS_ANDROID_BUILD_ROOT/player/outputs/apk"
fi
if [[ "$ANDROID_SERIAL" == emulator-* ]]; then
    adb -s "$ANDROID_SERIAL" install -r "$output/debug/player-debug.apk" &&
    adb -s "$ANDROID_SERIAL" install -r "$output/androidTest/debug/player-debug-androidTest.apk" &&
    adb -s "$ANDROID_SERIAL" shell am instrument -w -e class org.hirmos.android.PlaybackServiceTest org.example.hirmos.lab.test/androidx.test.runner.AndroidJUnitRunner
else
    echo "Selecciona un emulador de pruebas"
fi
```

Las pruebas ejercitan fin natural sin Activity ni controlador UI, pantalla apagada,
recreación de pantalla, repetición, pérdida de foco, pausa por evento simulado de auriculares y
restricción de cambios del catálogo desde controladores. La aplicación no usa
root; esta simulación es exclusiva del emulador y no certifica hardware Bluetooth.

`OriginalShelfTest` y `DownloadControllerTest` prueban almacenamiento,
cancelación, propiedad y recuperación. `OriginalDownloadIntegrationTest`
requiere los mismos argumentos de laboratorio que `OnlineApiIntegrationTest`.
Compara la reanudación por rangos de Media3 con la descarga de originales
completos mediante la API de prueba.

`OfflinePlaybackTest` comprueba la reproducción local con Media3, la
restauración en pausa, los archivos ausentes y la portada de la sesión.
`OfflineDeliveryTest` cubre la entrega de escuchas y su aislamiento entre
cuentas. Las pruebas de integración comprueban la respuesta de la API
al repetir un envío y el control remoto durante los cambios de modo.

`OnlineAccessTest` comprueba el contrato HTTP, reintentos, cancelación,
redirecciones, renovación, caché de imágenes, navegación y cierre frente
a una respuesta tardía. `OnlinePlaybackTest` valida la selección por
aparición, el orden de las listas y la confirmación de reemplazos.
La comparación opcional de `player/src/androidTest/assets/online-contract.json`
usa los esquemas compilados del [servidor](https://github.com/Rigo85/hirmos).
Ejecuta `npm ci` y `npm run build -w @hirmos/contracts` en ese repositorio.
Desde la raíz del proyecto Android, indica el directorio compilado.

```bash
HIRMOS_CONTRACTS_DIR=../hirmos/packages/contracts/dist node tools/verify-online-contract.mjs
```

Para probar un servidor v6 anterior a la operación `play-now`, añade
`--legacy-v6` al comando. Esa comprobación exige que el servidor anterior
rechace la orden nueva. Si tampoco exporta `playbackControlSchema`, el
verificador avisa que falta la validación del fin de pista.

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
La posición local se guarda cada cinco segundos durante la reproducción
y al pausar, saltar o cambiar de pista. Un cierre forzado puede perder el
avance pendiente. Room escribe fuera del hilo principal. Los registros
`HirmosPlayback`, `HirmosSocket` y `HirmosHttp` informan de las operaciones
sin incluir credenciales.

Para la revisión manual, reproduce un álbum de tu biblioteca, prueba
avance, pausa y repetición y cierra la ventana. Comprueba los controles de
Android. Con el álbum descargado, prueba también una pérdida de conexión
con y sin VPN mientras la canción está en pausa. Comprueba el acceso
a la copia desde Inicio, la barra y la ficha, y que recuperar la red
mantiene la reproducción local hasta elegir **Volver a online**.
No instalar la instrumentación debug sobre una APK release minificada: requiere
un target de pruebas compatible con el mapeo de R8 o una prueba externa por UI y
controles del sistema. No añadir reglas amplias de conservación para ocultar esa
incompatibilidad del arnés de pruebas.

Las claves de firma, configuraciones reales y documentación operativa privada
quedan fuera del repositorio publicable. Los builds y archivos locales del SDK
no se versionan. No se solicita micrófono ni acceso general a archivos.

Licencia: AGPL-3.0-only, como el resto del repositorio.
