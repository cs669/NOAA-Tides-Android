package gov.noaa.tides.data

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Tiny blocking GET helper shared by the NOAA and Open-Meteo clients. Call it off the main thread. */
internal object HttpJson {
    fun get(urlString: String, timeoutMs: Int): String {
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "NOAATideDashboard-Android/1.1")
        }

        try {
            val responseCode = connection.responseCode
            val stream = if (responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream ?: connection.inputStream
            }

            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                reader.readText()
            }

            if (responseCode !in 200..299) {
                throw IllegalStateException("HTTP $responseCode from ${URL(urlString).host}: $body")
            }
            return body
        } finally {
            connection.disconnect()
        }
    }
}
