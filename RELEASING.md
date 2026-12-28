# Publicar una APK de Hirmos

El [flujo Android](.github/workflows/android.yml) compila y comprueba cada
propuesta de cambio y cada actualización de `main`. También puede ejecutarse
manualmente para verificar el proyecto. **Solo la creación de un tag estable
`vM.m.p` en un commit de `main` permite firmar y publicar.**

| Compilación | Paquete | Firma |
| --- | --- | --- |
| Debug | `org.example.hirmos.lab` | Depuración local |
| Release sin tag | `org.example.hirmos.lab` | Sin firma, para pruebas locales |
| Release con `-PhirmosReleaseTag=vM.m.p` | `org.hirmos.android` | GitHub firma el APK tras las comprobaciones |

Los dos paquetes almacenan sus datos por separado. Para actualizar una
instalación pública, usa siempre la misma clave de distribución y un
`versionCode` mayor. Antes de la primera publicación, guarda una copia
protegida de la clave, su alias y las contraseñas. Prueba que puedes
recuperarla y que el certificado recuperado tiene la huella esperada.

## Configurar la firma una vez

En **Settings → Environments → android-release**, limita los despliegues
a tags `v*`. Limita también quién puede crear y modificar esas etiquetas.
Guarda la clave de distribución fuera del repositorio. Configura estos
valores en el entorno de publicación.

| Tipo | Nombre | Contenido |
| --- | --- | --- |
| Secreto | `ANDROID_KEYSTORE_BASE64` | Almacén de claves binario en Base64, en una sola línea |
| Secreto | `ANDROID_KEY_ALIAS` | Alias de la clave de distribución |
| Secreto | `ANDROID_STORE_PASSWORD` | Contraseña del almacén |
| Secreto | `ANDROID_KEY_PASSWORD` | Contraseña de la clave |
| Variable | `ANDROID_CERT_SHA256` | Huella SHA-256 del certificado, con o sin dos puntos |

Para consultar el certificado usa `keytool -list -v -keystore "$KEYSTORE" -alias "$KEY_ALIAS"`.
Con GitHub CLI autenticado en el repositorio correcto puedes cargar el
almacén sin imprimir su contenido ni escribirlo en el historial de la terminal.
La codificación Base64 requiere la misma protección que el archivo original.

```sh
base64 < "$KEYSTORE" | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --env android-release
gh secret set ANDROID_KEY_ALIAS --env android-release
gh secret set ANDROID_STORE_PASSWORD --env android-release
gh secret set ANDROID_KEY_PASSWORD --env android-release
gh variable set ANDROID_CERT_SHA256 --env android-release
```

Las credenciales se entregan únicamente al paso de firma en un segundo
ejecutor. El almacén temporal se elimina al terminar ese paso. El proceso
se detiene si falta la configuración, si la firma es de depuración o si
el certificado difiere del previsto.

## Ensayar sin publicar

Con el [entorno de compilación](GUIDE.md#compilar) listo y Python 3.11 o
posterior, puedes pasar una versión directamente a Gradle. Esto funciona
sin crear un tag ni acceder a las claves de firma.

```sh
tag=v1.2.3
python3 -B tools/test_release.py
./gradlew --no-daemon --dependency-verification strict -PhirmosReleaseTag="$tag" \
  :player:testDebugUnitTest :player:lintDebug :player:assembleDebugAndroidTest :player:assembleRelease
python3 -B tools/release.py inspect "$tag" player/build/outputs/apk/release/player-release-unsigned.apk
```

La compilación de distribución exige HTTPS. El flujo ejecuta las pruebas
de JVM y Lint, compila las pruebas instrumentadas y verifica el paquete,
la versión, la etiqueta visible y la alineación. La ejecución de pruebas
en emulador y teléfono se describe en la [guía](GUIDE.md#probar).

## Publicar

Parte de un commit verificado de `main`. Elige una versión estable superior
a las etiquetas anteriores. Por ejemplo, `v1.2.3` se muestra como `1.2.3`
y usa el código `1002003`. Se calcula como
`mayor × 1 000 000 + menor × 1 000 + parche`. Los límites son 2099 para el
primer componente y 999 para los demás. La primera versión posible es
`v0.0.1`. No se admiten ceros iniciales ni sufijos.

**Los siguientes comandos sí solicitan la publicación.** Ejecuta estos
pasos solo desde un clon del repositorio Android y tras revisar el destino.

```sh
git remote get-url origin
git switch main
git pull --ff-only
git tag -a "$VERSION_TAG" -m "Hirmos para Android $VERSION_TAG"
git push origin "refs/tags/$VERSION_TAG"
```

El flujo carga la APK firmada y su archivo `.apk.sha256` en
[Releases](https://github.com/Rigo85/hirmos-android/releases). En caso de
fallo, revisa el paso correspondiente antes de volver a ejecutar el flujo
de la misma etiqueta. No muevas tags publicados.

## Verificar la descarga

Desde el directorio donde guardaste ambos archivos, con las herramientas
de Android en el PATH, comprueba el archivo y la identidad de la firma.
Compara la huella del certificado con la que verificaste al preparar la clave.

```sh
sha256sum --check "hirmos-$VERSION_TAG.apk.sha256"
apksigner verify --verbose --print-certs "hirmos-$VERSION_TAG.apk"
```

Referencias de [firma de Android](https://developer.android.com/tools/apksigner),
[versionado](https://developer.android.com/studio/publish/versioning),
[entornos de GitHub Actions](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments)
y [creación de releases](https://cli.github.com/manual/gh_release_create).
