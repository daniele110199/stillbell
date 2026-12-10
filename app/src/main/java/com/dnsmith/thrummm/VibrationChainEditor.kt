// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.app.Activity
import android.content.ClipData
import android.graphics.drawable.LayerDrawable
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import kotlin.math.hypot

internal class VibrationChainEditor(
    private val activity: Activity,
    initial: List<VibrationBlock>,
    private val onChange: (List<VibrationBlock>) -> Unit,
    private val onTest: (List<VibrationBlock>) -> Unit,
    private val onPresets: () -> Unit,
) : LinearLayout(activity) {
    private val ui = StillUi(activity)
    private val blocks = initial.toMutableList()
    private val board = ui.column()
    private val status = ui.text("", 12, Tone.secondary)
    private val test: View
    private val clear: View

    private data class Dragged(val block: VibrationBlock, val index: Int? = null)

    init {
        orientation = VERTICAL
        with(ui) {
            addView(text("Blocks", 17, bold = true).apply { isAccessibilityHeading = true })
            gap(5)
            addView(text("Drag or tap to add", 13, Tone.secondary))
            gap(10)
            addView(row().apply {
                VibrationBlockType.entries.forEachIndexed { index, type ->
                    if (index > 0) gap(6)
                    val block = VibrationBlock(type)
                    val tile = tile(block)
                    ripple(tile, 14) { insert(Dragged(block), blocks.size) }
                    tile.contentDescription = "Add ${type.label.lowercase()}"
                    draggable(tile, Dragged(block))
                    weight(tile)
                }
            })
            gap(20)
            clear = button("Clear") {
                blocks.clear()
                changed()
            }
            addView(row().apply {
                weight(column().apply {
                    addView(text("Your chain", 17, bold = true).apply { isAccessibilityHeading = true })
                    gap(5)
                    addView(status)
                })
                addView(clear)
            })
            gap(9)
            addView(panel().apply {
                padding(this, 9, 9)
                addView(board)
            })
            gap(10)
            test = button("Test vibration", "vibrate") { onTest(blocks.toList()) }
            addView(test)
            gap(8)
            addView(button("Presets", "wave", click = onPresets))
        }
        refresh()
    }

    private fun tile(block: VibrationBlock) = with(ui) {
        val (fill, ink) = when (block.type) {
            VibrationBlockType.SHORT -> Tone.mint to Tone.green
            VibrationBlockType.MEDIUM -> Tone.blue to Tone.navy
            VibrationBlockType.LONG -> Tone.lavender to Tone.violet
            VibrationBlockType.PAUSE -> Tone.peach to Tone.brown
        }
        column().apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(67)
            padding(this, 3, 7)
            background = shape(fill, 14)
            val markerWidth = when (block.type) {
                VibrationBlockType.SHORT -> 14
                VibrationBlockType.MEDIUM -> 24
                VibrationBlockType.LONG -> 35
                VibrationBlockType.PAUSE -> 19
            }
            addView(View(activity).apply {
                background = if (block.type == VibrationBlockType.PAUSE) {
                    shape(fill, 5, ink)
                } else shape(ink, 5)
            }, LayoutParams(dp(markerWidth), dp(7)))
            gap(7)
            addView(text(block.type.label, 12, ink, true).apply { gravity = Gravity.CENTER }, LayoutParams(-1, -2))
            if (block.milliseconds != block.type.milliseconds) {
                gap(3)
                addView(text("${block.milliseconds} ms", 10, ink), LayoutParams(-2, -2))
            }
        }
    }

    private fun refresh() = with(ui) {
        val hasPulse = blocks.any { it.type != VibrationBlockType.PAUSE }
        val total = blocks.waveform().sum()
        status.text = if (blocks.isEmpty()) "Empty" else activity.getString(R.string.chain_duration, total / 1000.0)
        test.isEnabled = hasPulse
        test.alpha = if (hasPulse) 1f else .5f
        clear.isEnabled = blocks.isNotEmpty()
        clear.alpha = if (clear.isEnabled) 1f else .5f
        board.removeAllViews()
        if (blocks.isEmpty()) {
            val empty = dropTile("Drop blocks here")
            droppable(empty, 0, isAppend = true)
            board.addView(empty)
            return@with
        }

        val size = blocks.size
        val slots = if (size < MAX_VIBRATION_BLOCKS) size + 1 else size
        val rowSize = 4
        for (first in 0 until slots step rowSize) {
            if (first > 0) board.gap(6)
            board.addView(row().apply {
                gravity = Gravity.TOP
                for (offset in 0 until rowSize) {
                    if (offset > 0) gap(6)
                    val index = first + offset
                    val item = when {
                        index < size -> {
                            val block = blocks[index]
                            tile(block).also { tile ->
                                tile.contentDescription = "${index + 1}. ${block.type.label}, ${block.milliseconds} milliseconds"
                                ripple(tile, 14) { blockMenu(tile, index) }
                                draggable(tile, Dragged(block, index))
                                droppable(tile, index)
                            }
                        }
                        index == size && size < MAX_VIBRATION_BLOCKS -> dropTile("Drop here").also {
                            droppable(it, size, isAppend = true)
                        }
                        else -> null
                    }
                    if (item == null) addView(View(activity), LayoutParams(0, 0, 1f))
                    else weight(item)
                }
            })
        }
    }

    private fun dropTile(label: String) = with(ui) {
        column().apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(67)
            padding(this, 4, 6)
            background = shape(Tone.background, 14, Tone.line)
            addView(glyph("plus", Tone.violet), LayoutParams(dp(18), dp(18)))
            gap(5)
            addView(text(label, 11, Tone.secondary).apply { gravity = Gravity.CENTER })
        }
    }

    private fun draggable(view: View, data: Dragged) {
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        fun begin(): Boolean {
            val clip = ClipData.newPlainText("Vibration block", data.block.type.label)
            return view.startDragAndDrop(clip, View.DragShadowBuilder(view), data, 0)
        }
        view.setOnLongClickListener { begin() }
        view.setOnTouchListener { source, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    source.parent.requestDisallowInterceptTouchEvent(true)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(event.rawX - startX, event.rawY - startY) < slop) false
                    else {
                        source.cancelLongPress()
                        source.isPressed = false
                        begin()
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                    source.parent.requestDisallowInterceptTouchEvent(false)
                    false
                }
                else -> false
            }
        }
    }

    private fun droppable(view: View, index: Int, isAppend: Boolean = false) = with(ui) {
        val normal = view.foreground
        fun highlight(after: Boolean) {
            val line = shape(Tone.violet, 3)
            view.foreground = if (isAppend) shape(0x1551408B, 14, Tone.violet) else LayerDrawable(arrayOf(line)).apply {
                setLayerWidth(0, dp(3))
                setLayerHeight(0, (view.height - dp(10)).coerceAtLeast(dp(20)))
                setLayerGravity(0, Gravity.CENTER_VERTICAL or if (after) Gravity.RIGHT else Gravity.LEFT)
            }
        }
        view.setOnDragListener { target, event ->
            if (event.localState !is Dragged) return@setOnDragListener false
            val after = event.x > target.width / 2
            when (event.action) {
                DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION -> highlight(after)
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> target.foreground = normal
                DragEvent.ACTION_DROP -> {
                    target.foreground = normal
                    insert(event.localState as Dragged, if (isAppend || !after) index else index + 1)
                }
            }
            true
        }
    }

    private fun blockMenu(anchor: View, index: Int) {
        val menu = PopupMenu(activity, anchor)
        if (index > 0) menu.menu.add(0, 1, 0, "Move earlier")
        if (index < blocks.lastIndex) menu.menu.add(0, 2, 1, "Move later")
        menu.menu.add(0, 3, 2, "Remove block")
        menu.setOnMenuItemClickListener {
            val block = blocks.removeAt(index)
            when (it.itemId) {
                1 -> blocks.add(index - 1, block)
                2 -> blocks.add(index + 1, block)
            }
            changed()
            true
        }
        menu.show()
    }

    private fun insert(dragged: Dragged, position: Int) {
        val from = dragged.index
        if (from == null && blocks.size == MAX_VIBRATION_BLOCKS) {
            Toast.makeText(activity, "Up to $MAX_VIBRATION_BLOCKS blocks", Toast.LENGTH_SHORT).show()
            return
        }
        if (from != null && (from == position || from + 1 == position)) return
        if (from != null) blocks.removeAt(from)
        val destination = if (from != null && from < position) position - 1 else position
        blocks.add(destination.coerceIn(0, blocks.size), dragged.block)
        changed()
    }

    private fun changed() {
        refresh()
        onChange(blocks.toList())
    }
}
