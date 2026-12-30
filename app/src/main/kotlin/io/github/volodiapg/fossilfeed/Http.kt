package io.github.volodiapg.fossilfeed

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The GET request of the weather source. */
object Http {
    private const val TIMEOUT_MS = 8000

    /** The answer's text; throws when [service] cannot be reached or answers anything but 200. */
    fun get(url: String, service: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            when (val code = conn.responseCode) {
                200 -> return conn.inputStream.bufferedReader().use { it.readText() }
                else -> throw IOException("$service answered $code")
            }
        } finally {
            conn.disconnect()
        }
    }
}
