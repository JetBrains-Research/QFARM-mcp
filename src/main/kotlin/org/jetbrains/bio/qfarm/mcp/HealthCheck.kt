package org.jetbrains.bio.qfarm.mcp

import java.net.HttpURLConnection
import java.net.URI

/**
 * Container HEALTHCHECK entry point: succeeds only when the HTTP server answers `/v1/healthz`.
 *
 * Kept in the server jar so the image needs no curl or wget.
 */
fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val code = try {
        val conn = URI("http://127.0.0.1:$port/v1/healthz").toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        conn.requestMethod = "GET"
        conn.responseCode.also { conn.disconnect() }
    } catch (e: Exception) {
        System.err.println("healthcheck failed: ${e.message}")
        1
    }
    kotlin.system.exitProcess(if (code == 200) 0 else 1)
}
