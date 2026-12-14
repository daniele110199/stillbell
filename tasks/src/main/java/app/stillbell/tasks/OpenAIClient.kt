// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import org.json.JSONObject

internal object OpenAIClient : ProviderClient {
    private const val BASE = "https://api.openai.com/v1"

    private fun headers(apiKey: String) = mapOf("Authorization" to "Bearer $apiKey")

    override fun complete(model: String, apiKey: String, system: String, user: String, schema: JSONObject): JSONObject {
        val format = JSONObject().put("type", "json_schema").put("name", "stillbell_tasks")
            .put("strict", true).put("schema", schema)
        val request = JSONObject()
            .put("model", model)
            .put("store", false)
            .put("max_output_tokens", 8000)
            .put("instructions", system)
            .put("input", user)
            .put("text", JSONObject().put("format", format))
        return parse(JSONObject(Http.request("$BASE/responses", headers(apiKey), request.toString())))
    }

    internal fun parse(response: JSONObject): JSONObject {
        when (response.optString("status")) {
            "completed" -> Unit
            "incomplete" -> throw ProviderException(-1, "The answer was cut off or filtered")
            else -> throw ProviderException(-1, "OpenAI couldn't complete the request")
        }
        val output = response.optJSONArray("output") ?: throw ProviderException(-1, "Missing OpenAI output")
        for (i in 0 until output.length()) {
            val item = output.getJSONObject(i)
            if (item.optString("type") != "message") continue
            val content = item.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.getJSONObject(j)
                when (part.optString("type")) {
                    "refusal" -> throw ProviderException(-1, "The model declined to answer")
                    "output_text" -> return runCatching { JSONObject(part.getString("text")) }
                        .getOrElse { throw ProviderException(-1, "The model's answer wasn't valid JSON") }
                }
            }
        }
        throw ProviderException(-1, "The model returned no answer")
    }

    override fun models(apiKey: String): List<String> {
        val data = JSONObject(Http.request("$BASE/models", headers(apiKey))).getJSONArray("data")
        return List(data.length()) { data.getJSONObject(it).optString("id") }
            .filter { it.startsWith("gpt-") }.sorted()
    }
}
