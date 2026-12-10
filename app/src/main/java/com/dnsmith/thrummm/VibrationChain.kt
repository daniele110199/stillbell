// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import org.json.JSONArray

enum class VibrationBlockType(val label: String, val milliseconds: Int) {
    SHORT("Short", 140), MEDIUM("Medium", 350), LONG("Long", 650), PAUSE("Pause", 300),
}

data class VibrationBlock(val type: VibrationBlockType, val milliseconds: Int = type.milliseconds)

internal const val MAX_VIBRATION_BLOCKS = 24
private const val PULSE_GAP_MS = 90L

internal fun List<VibrationBlock>.waveform(): LongArray {
    val timings = mutableListOf(0L)
    for (block in this) {
        val duration = block.milliseconds.toLong()
        if (block.type == VibrationBlockType.PAUSE) {
            if (timings.size % 2 == 0) timings.add(duration) else timings[timings.lastIndex] += duration
        } else {
            if (timings.size % 2 == 0) timings.add(PULSE_GAP_MS)
            timings.add(duration)
        }
    }
    // The vibration engine expects alternating off/on segments ending on an on segment.
    if (timings.size % 2 != 0) timings.add(0L)
    return timings.toLongArray()
}

internal fun PatternSpec.asVibrationBlocks(): List<VibrationBlock> = timings().drop(1).mapIndexed { index, duration ->
    val kind = when {
        index % 2 == 1 -> VibrationBlockType.PAUSE
        duration <= 200 -> VibrationBlockType.SHORT
        duration <= 500 -> VibrationBlockType.MEDIUM
        else -> VibrationBlockType.LONG
    }
    VibrationBlock(kind, duration.toInt())
}

internal fun List<VibrationBlock>.encodeBlocks(): JSONArray = JSONArray(map { "${it.type.name}:${it.milliseconds}" })

internal fun JSONArray?.decodeBlocks(): List<VibrationBlock> {
    val array = this ?: return emptyList()
    return List(minOf(array.length(), MAX_VIBRATION_BLOCKS)) { index ->
        val (kind, duration) = array.optString(index).split(':').takeIf { it.size == 2 } ?: return@List null
        val type = VibrationBlockType.entries.firstOrNull { it.name == kind } ?: return@List null
        val minLength = if (type == VibrationBlockType.PAUSE) 0 else 1
        val length = duration.toIntOrNull()?.takeIf { it in minLength..5000 } ?: return@List null
        VibrationBlock(type, length)
    }.filterNotNull()
}
