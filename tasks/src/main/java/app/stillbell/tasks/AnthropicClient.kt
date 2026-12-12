// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import org.json.JSONArray
import org.json.JSONObject

/**
 * Claude through the Messages API. Structured outputs (`output_config.format`) make the reply
 * match [TaskPrompt.schema], so it parses as JSON without any cleanup.
 */
internal object AnthropicClient : ProviderClient {
    private const val BASE = "https://api.anthropic.com/v1"
    private const val VERSION = "2026-10-21"

    private fun headers(apiKey: String) = mapOf("x-api-key" to apiKey, "anthropic-version" to VERSION)

    override fun complete(model: String, apiKey: String, system: String, user: String, schema: JSONObject): JSONObject {
        val request = JSONObject()
            .put("model", model)
            .put("max_tokens", 8000)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
            .put("output_config", JSONObject().put("format", JSONObject().put("type", "json_schema").put("schema", schema)))
        val response = JSONObject(Http.request("$BASE/messages", headers(apiKey), request.toString()))
        when (response.optString("stop_reason")) {
            "refusal" -> throw ProviderException(-1, "The model declined to answer")
            "max_tokens" -> throw ProviderException(-1, "The answer was cut off")
        }
        val content = response.optJSONArray("content") ?: JSONArray()
        for (i in 0 until content.length()) {
            val block = content.getJSONObject(i)
            if (block.optString("type") == "text") {
                return runCatching { JSONObject(block.getString("text")) }
                    .getOrElse { throw ProviderException(-1, "The model's answer wasn't valid JSON") }
            }
        }
        throw ProviderException(-1, "The model returned no answer")
    }

    override fun models(apiKey: String): List<String> {
        val data = JSONObject(Http.request("$BASE/models?limit=100", headers(apiKey))).optJSONArray("data") ?: JSONArray()
        return List(data.length()) { data.getJSONObject(it).optString("id") }.filter { it.isNotBlank() }
    }
}
