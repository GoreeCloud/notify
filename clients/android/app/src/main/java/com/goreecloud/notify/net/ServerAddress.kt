package com.goreecloud.notify.net

import java.net.URI
import java.net.URISyntaxException

/** The address of someone's own Notify server. There is no default. */
@JvmInline
value class ServerAddress private constructor(val url: String) {
    val host: String get() = URI(url).host

    /** A well-known document of this address. Its name goes between the host and the path (RFC 8615). */
    fun wellKnown(name: String): String = URI(url).let { "${it.scheme}://${it.rawAuthority}/.well-known/$name${it.rawPath.orEmpty()}" }

    companion object {
        private val local = setOf("localhost", "127.0.0.1")

        /**
         * Accepts "notify.example.org" and full https addresses. Null when it is not usable.
         * Unencrypted local addresses are only for this app's own unit tests. Nothing in the app
         * asks for them, and Android would block them.
         */
        fun parse(text: String, allowLocalHttp: Boolean = false): ServerAddress? {
            val given = text.trim()
            val typed = given.trimEnd('/')
            if (typed.isEmpty() || typed.length > 300 || given.endsWith("://")) return null
            val uri = try {
                URI(if (typed.contains("://")) typed else "https://$typed")
            } catch (_: URISyntaxException) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            if (scheme != "https" && !(scheme == "http" && allowLocalHttp && host in local)) return null
            if (uri.port == 0 || uri.port > 65535) return null
            val port = if (uri.port < 0) "" else ":${uri.port}"
            return ServerAddress("$scheme://$host$port${uri.rawPath.orEmpty()}")
        }
    }
}
