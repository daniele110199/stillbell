// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime
import java.util.UUID

enum class Effect(val label: String, val detail: String, val icon: String, val defaultMinutes: Int = 0) {
    DISMISS("Dismiss", "Remove matching notifications", "close"),
    COOLDOWN("Cooldown", "Dismiss repeats for a while", "wave", 5),
    SNOOZE("Snooze", "Show each notification again later", "clock", 30),
    BATCH("Batch", "Bring notifications back together", "stack", 60),
    REMIND("Remind", "Remind if it’s still in your shade", "bell", 30),
    VIBRATE("Vibrate", "Play a vibration pattern", "vibrate"),
    KEEP("Keep", "Leave it alone and skip rules below", "check"),
    TASK("Make task", "Turn it into a to-do with your AI provider", "check");

    val durations: List<Int>
        get() = when (this) {
            BATCH -> listOf(5, 15, 30, 60, 120, 240)
            COOLDOWN -> listOf(1, 2, 5, 10, 15, 30, 60)
            else -> listOf(1, 5, 10, 15, 30, 60, 120, 240, 720, 1440)
        }
}

enum class VibrationStrength(val label: String, val amplitude: Int?) {
    SYSTEM("System default", null),
    SOFT("Soft", 64),
    MEDIUM("Medium", 128),
    STRONG("Strong", 255),
}

data class Rule(
    val id: String = UUID.randomUUID().toString(),
    val enabled: Boolean = true,
    val effect: Effect = Effect.DISMISS,
    val apps: Set<String> = emptySet(),
    val keyword: String = "",
    val minutes: Int = effect.defaultMinutes,
    val conversation: Boolean = true,
    val pattern: PatternSpec = PatternSpec(Preset.LONG),
    val strength: VibrationStrength = VibrationStrength.SYSTEM,
    val chain: List<VibrationBlock> = emptyList(),
    val start: Int? = null,
    val end: Int? = null,
) {
    fun matches(pkg: String, title: String, body: String, time: LocalTime): Boolean {
        if (!enabled || (apps.isNotEmpty() && pkg !in apps)) return false
        if (keyword.isNotBlank() && !title.contains(keyword, true) && !body.contains(keyword, true)) return false
        val from = start ?: return true
        val until = end ?: return true
        val minute = time.hour * 60 + time.minute
        return if (from < until) minute >= from && minute < until else minute >= from || minute < until
    }

    val actionLabel: String
        get() = when (effect) {
            Effect.SNOOZE -> "Snooze for ${durationLabel(minutes)}"
            Effect.BATCH -> "Batch every ${durationLabel(minutes)}"
            Effect.REMIND -> "Remind in ${durationLabel(minutes)}"
            Effect.COOLDOWN -> "${durationLabel(minutes)} cooldown"
            else -> effect.label
        }

    fun vibrationTimings(): LongArray = if (chain.isEmpty()) pattern.timings() else chain.waveform()

    fun vibrationLabel(): String {
        if (chain.isEmpty()) return pattern.shortLabel()
        val pulses = chain.count { it.type != VibrationBlockType.PAUSE }
        return if (pulses == 1) "Custom chain · 1 pulse" else "Custom chain · $pulses pulses"
    }

    fun toJson() = JSONObject().apply {
        put("id", id)
        put("enabled", enabled)
        put("effect", effect.name)
        put("apps", JSONArray(apps.toList()))
        put("keyword", keyword)
        put("minutes", minutes)
        put("conversation", conversation)
        put("pattern", pattern.encode())
        put("strength", strength.name)
        if (chain.isNotEmpty()) put("chain", chain.encodeBlocks())
        start?.let { put("start", it) }
        end?.let { put("end", it) }
    }

    companion object {
        fun fromJson(json: JSONObject): Rule {
            val action = Effect.valueOf(json.getString("effect"))
            val selected = json.optJSONArray("apps") ?: JSONArray()
            return Rule(
                id = json.getString("id"),
                enabled = json.optBoolean("enabled", true),
                effect = action,
                apps = List(selected.length()) { selected.getString(it) }.toSet(),
                keyword = json.optString("keyword"),
                minutes = json.optInt("minutes", action.defaultMinutes).coerceIn(0, 1440),
                conversation = json.optBoolean("conversation", true),
                pattern = PatternSpec.decode(json.optString("pattern")) ?: PatternSpec(Preset.LONG),
                strength = VibrationStrength.entries.firstOrNull { it.name == json.optString("strength") }
                    ?: VibrationStrength.SYSTEM,
                chain = json.optJSONArray("chain").decodeBlocks(),
                start = json.optInt("start", -1).takeIf { it in 0..1439 },
                end = json.optInt("end", -1).takeIf { it in 0..1439 },
            )
        }
    }
}

fun durationLabel(minutes: Int): String = when {
    minutes == 1440 -> "1 day"
    minutes >= 60 && minutes % 60 == 0 -> "${minutes / 60} hr"
    else -> "$minutes min"
}

class RuleSettings(context: Context) {
    private val prefs = context.getSharedPreferences("stillbell", Context.MODE_PRIVATE)
    var paused: Boolean
        get() = prefs.getBoolean(KEY_PAUSED, false)
        set(value) = prefs.edit().putBoolean(KEY_PAUSED, value).apply()
    var historyEnabled: Boolean
        get() = prefs.getBoolean("history_enabled", true)
        set(value) = prefs.edit().putBoolean("history_enabled", value).apply()

    var rules: List<Rule>
        get() = runCatching {
            val array = JSONArray(prefs.getString("rules", "[]"))
            List(array.length()) { index ->
                runCatching { Rule.fromJson(array.getJSONObject(index)) }.getOrNull()
            }.filterNotNull()
        }.getOrDefault(emptyList())
        set(value) = prefs.edit().putString("rules", JSONArray(value.map(Rule::toJson)).toString()).apply()

    fun register(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unregister(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    companion object {
        const val KEY_PAUSED = "paused"
    }
}
