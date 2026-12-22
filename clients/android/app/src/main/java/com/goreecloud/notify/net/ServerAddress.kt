package com.goreecloud.notify.net

import java.net.URI
import java.net.URISyntaxException

/** The address of someone's own Notify server. There is no default. */
@JvmInline
value class ServerAddress private constructor(val url: String) {
    val host: String get() = URI(url).host

    companion object {
        private val local = setOf("localhost", "127.0.0.1", "10.0.2.2")

        /**
         * Accepts "notify.example.org" and full https addresses. Null when it is not usable.
         * Unencrypted addresses work only for a server on the same computer as a test emulator,
         * and only in development builds.
         */
        fun parse(text: String, allowLocalHttp: Boolean): ServerAddress? {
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
