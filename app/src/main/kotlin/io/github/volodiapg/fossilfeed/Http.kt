package io.github.volodiapg.fossilfeed

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset

/** The GET request of the weather sources. */
object Http {
    private const val TIMEOUT_MS = 8000

    /** The answer's text; throws when [service] cannot be reached or answers anything but 200. */
    fun get(url: String, service: String, headers: Map<String, String> = emptyMap(), charset: Charset = Charsets.UTF_8): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            when (val code = conn.responseCode) {
                200 -> return conn.inputStream.bufferedReader(charset).use { it.readText() }
                401, 403 -> throw IOException("$service refused the key ($code)")
                else -> throw IOException("$service answered $code")
            }
        } finally {
            conn.disconnect()
        }
    }
}
