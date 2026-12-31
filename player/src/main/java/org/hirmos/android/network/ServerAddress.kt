package org.hirmos.android.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** An origin, never an arbitrary URL supplied by metadata or a redirect. */
class ServerAddress private constructor(val url: HttpUrl) {
    val origin: String get() = url.toString().removeSuffix("/")
    val recoveryPage: String get() = path("recuperar").toString()
    fun path(vararg segments: String): HttpUrl = url.newBuilder().apply {
        segments.forEach { addPathSegment(it) }
    }.build()

    companion object {
        fun parse(input: String, allowLabHttp: Boolean = false): ServerAddress {
            val value = input.trim()
            val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("Escribe la dirección HTTPS de Hirmos.")
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null && url.encodedPath == "/") {
                "Usa solo el servidor, sin credenciales, rutas ni parámetros."
            }
            require(url.isHttps || (allowLabHttp && url.host in setOf("10.0.2.2", "127.0.0.1"))) {
                "El acceso requiere HTTPS."
            }
            return ServerAddress(url)
        }
    }
}
