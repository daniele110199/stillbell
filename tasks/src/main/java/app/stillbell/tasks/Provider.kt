// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

/**
 * The AI providers Tasks can use. The user brings their own key; the model field is editable
 * because model names change often. Saved by [name], so don't rename entries.
 */
enum class Provider(val label: String, val defaultModel: String, val keyHint: String) {
    OPENAI("OpenAI", "gpt-6-luna", "sk-…");

    internal fun client(): ProviderClient = OpenAIClient

    companion object {
        fun from(name: String?): Provider? = entries.firstOrNull { it.name == name }
    }
}
