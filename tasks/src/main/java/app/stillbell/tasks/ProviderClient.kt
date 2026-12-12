// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A failed provider call. [status] is the HTTP status, or 0 when the network failed. */
class ProviderException(val status: Int, message: String) : Exception(message) {
    /** The key was refused: stop until the user pastes a new one. */
    val unauthorized get() = status == 401 || status == 403

    /** Worth trying again later: no network, rate limit or a server problem. */
    val retryable get() = status == 0 || status == 408 || status == 429 || status >= 500
}

/** One adapter per provider. Each returns the model's JSON answer, already parsed. */
internal interface ProviderClient {
    fun complete(model: String, apiKey: String, system: String, user: String, schema: JSONObject): JSONObject
    fun models(apiKey: String): List<String>
}

/** Minimal HTTPS helper on HttpURLConnection, so Tasks needs no networking library. */
internal object Http {
    fun request(url: String, headers: Map<String, String>, body: String? = null): String {
        val connection = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 90_000
                requestMethod = if (body == null) "GET" else "POST"
                headers.forEach { (name, value) -> setRequestProperty(name, value) }
                if (body != null) {
                    doOutput = true
                    setRequestProperty("content-type", "application/json")
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
        } catch (e: IOException) {
            throw ProviderException(0, "Couldn't connect: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw ProviderException(status, errorMessage(status, text))
            return text
        } catch (e: IOException) {
            throw ProviderException(0, "Connection lost: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection.disconnect()
        }
    }

    /** Pulls a readable message out of the error JSON the providers send back. */
    private fun errorMessage(status: Int, body: String): String {
        val detail = runCatching {
            val error = JSONObject(body).opt("error")
            when (error) {
                is JSONObject -> error.optString("message")
                is String -> error
                else -> ""
            }
        }.getOrNull().orEmpty()
        val prefix = when (status) {
            401, 403 -> "API key rejected"
            404 -> "Model or endpoint not found"
            429 -> "Rate limited"
            else -> "Provider error $status"
        }
        return if (detail.isBlank()) prefix else "$prefix: ${detail.take(200)}"
    }
}
