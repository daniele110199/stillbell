// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

/**
 * The AI providers Tasks can use. The user brings their own key; the model field is editable
 * because model names change often. Saved by [name], so don't rename entries.
 */
enum class Provider(val label: String, val defaultModel: String, val keyHint: String) {
    ANTHROPIC("Anthropic", "claude-haiku-5-5", "sk-ant-…"),
    OPENAI("OpenAI", "gpt-6-luna", "sk-…"),
    GOOGLE("Google", "gemini-3.5-flash-lite", "AIza…");

    /** OpenAI and Google adapters come next; until then they can't be chosen. */
    val supported: Boolean get() = client() != null

    internal fun client(): ProviderClient? = when (this) {
        ANTHROPIC -> AnthropicClient
        OPENAI, GOOGLE -> null
    }

    companion object {
        fun from(name: String?): Provider? = entries.firstOrNull { it.name == name }
    }
}
