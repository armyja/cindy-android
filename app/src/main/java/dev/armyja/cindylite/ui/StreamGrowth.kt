package dev.armyja.cindylite.ui

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/** The row above the changing part starts exactly at the part's old top.
 * "anchor/end" in Timeline guarantees a neighbor even for the very first reply. */
internal fun streamReadingAnchor(
    key: Any, top: Int, previous: List<Part>, stream: List<Part>, history: List<Part>, waiting: Boolean
): CardScrollAnchor? {
    if (key !is String || !key.startsWith("live/stream/")) return null
    val part = key.substringAfterLast('/').toIntOrNull() ?: return null
    if (part !in previous.indices) return null
    val old = previous[previous.lastIndex - part]
    if ("live/" + old.key != key) return null
    val neighbor = if (stream.isNotEmpty()) {
        // Only the open part grows. A split may move it one or more slots up.
        if (part != previous.lastIndex) return null
        val index = stream.lastIndex - part
        if (index !in stream.indices || stream[index].key != old.key || stream[index].offset != old.offset) return null
        index + 1
    } else {
        // The persisted reply may use different chunk boundaries. Only anchor
        // an identical boundary, never a stale index belonging to another row.
        val last = history.firstOrNull()?.takeIf { it.role == "assistant" } ?: return null
        if (old.text.isEmpty() || !last.fullText.startsWith(old.text, old.offset)) return null
        val id = last.key.substringBeforeLast('/')
        val index = history.indexOfFirst { it.offset == old.offset && it.key.substringBeforeLast('/') == id }
        if (index < 0) return null
        index + 1 + if (waiting) 1 else 0
    }
    return CardScrollAnchor(neighbor, -top)
}

/** Pixel height of the visible prose. The reversed list follows this one value.
 * A critically damped spring closes 99% of a line in ~123 ms. Retargeting only
 * changes the destination, even when multiple lines arrive in the same frame. */
internal class StreamGrowth(private val easeCorrections: Boolean = false) {
    private companion object { const val OMEGA = 54.0 }
    private var target = -1
    private var height = 0.0
    private var velocity = 0.0
    private var time = 0L
    val pending get() = target >= 0 && height != target.toDouble()
    val pixels get() = height.roundToInt()

    fun measure(newHeight: Int, append: Boolean, nowMs: Long) {
        if (!pending) time = nowMs
        if (!append || target < 0 || !easeCorrections && newHeight < target) {
            height = newHeight.toDouble()
            velocity = 0.0
        } else if (newHeight != target) {
            // Keep momentum only if it still points at the target and cannot overshoot it.
            val bound = OMEGA * (newHeight - height)
            velocity = velocity.coerceIn(minOf(0.0, bound), maxOf(0.0, bound))
        }
        target = newHeight
    }

    fun advance(nowMs: Long) {
        if (!pending || nowMs <= time) return
        val dt = (nowMs - time) / 1000.0
        time = nowMs
        val omega = OMEGA
        val gap = target - height
        val decay = exp(-omega * dt)
        val step = (omega * gap - velocity) * dt
        height = target - (gap + step) * decay
        velocity = (velocity + omega * step) * decay
        if (abs(target - height) < 0.5) {
            height = target.toDouble()
            velocity = 0.0
        }
    }
}
