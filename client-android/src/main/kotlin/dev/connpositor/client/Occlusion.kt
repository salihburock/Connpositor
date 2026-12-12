package dev.connpositor.client

import dev.connpositor.protocol.Rect
import dev.connpositor.protocol.WindowInfo
import dev.connpositor.protocol.WindowKind

/** Visible host pixels below which a window is not worth a decoder. */
internal const val MIN_VISIBLE_AREA = 64L * 64L

/** A window only counts as visible if some visible part is at least this wide and tall (not a sliver). */
internal const val MIN_VISIBLE_SIDE = 32

/**
 * The video windows that get a live stream: those the user can actually see on the tablet, top-most
 * first, at most [maxDecoders] and at most [maxPixels] decoded pixels in total (what the device's
 * decoders turned out to hold, see [DecoderBudget]). A window fully covered by opaque windows above it
 * (the usual case with maximized windows) is not streamed at all, which saves host encoders and
 * tablet decoders. A window that does not fit the budget is skipped; smaller ones below may still fit.
 */
internal fun liveVideoWindows(
    windows: Collection<WindowInfo>,
    screen: Rect,
    maxDecoders: Int,
    maxPixels: Long = Long.MAX_VALUE,
): Set<Int> {
    val limit = maxDecoders.coerceAtLeast(1)
    val above = ArrayList<Rect>()
    val live = LinkedHashSet<Int>()
    var pixels = 0L
    for (w in windows.filter { !it.minimized }.sortedByDescending { it.stack }) {
        val video = w.kind == WindowKind.VIDEO || w.kind == WindowKind.DRAWN && android.os.Build.VERSION.SDK_INT < 31
        if (video && live.size < limit && isVisible(clip(w.frame, screen), above)) {
            val cost = w.client.w.toLong().coerceAtLeast(1) * w.client.h.toLong().coerceAtLeast(1)
            // The top-most visible window always gets a decoder, whatever the budget says.
            if (live.isEmpty() || pixels + cost <= maxPixels) {
                live += w.wid
                pixels += cost
            }
        }
        if (opaqueOnTablet(w)) above += w.frame
    }
    return live
}

/**
 * Whether the tablet draws the window fully opaque. Video is (alpha is dropped on capture); native
 * terminals use the Konsole profile's opacity, so whatever is behind them may show through.
 */
internal fun opaqueOnTablet(w: WindowInfo): Boolean = w.kind != WindowKind.TERMINAL && w.opacity >= 0.999f

/** Whether enough of [r] is left uncovered by [covers] to be worth showing live. */
internal fun isVisible(r: Rect, covers: List<Rect>): Boolean {
    val pieces = visiblePieces(r, covers)
    return pieces.sumOf { it.w.toLong() * it.h } >= MIN_VISIBLE_AREA &&
        pieces.any { it.w >= MIN_VISIBLE_SIDE && it.h >= MIN_VISIBLE_SIDE }
}

/** The parts of [r] not covered by any of [covers], as non-overlapping rectangles. */
internal fun visiblePieces(r: Rect, covers: List<Rect>): List<Rect> {
    if (r.w <= 0 || r.h <= 0) return emptyList()
    var pieces = listOf(r)
    for (c in covers) {
        pieces = pieces.flatMap { subtract(it, c) }
        if (pieces.isEmpty()) break
    }
    return pieces
}

/** [a] minus [b] as up to four non-overlapping rectangles. */
internal fun subtract(a: Rect, b: Rect): List<Rect> {
    val x1 = maxOf(a.x, b.x)
    val y1 = maxOf(a.y, b.y)
    val x2 = minOf(a.x + a.w, b.x + b.w)
    val y2 = minOf(a.y + a.h, b.y + b.h)
    if (x1 >= x2 || y1 >= y2) return listOf(a)
    val out = ArrayList<Rect>(4)
    if (a.y < y1) out += Rect(a.x, a.y, a.w, y1 - a.y)
    if (y2 < a.y + a.h) out += Rect(a.x, y2, a.w, a.y + a.h - y2)
    if (a.x < x1) out += Rect(a.x, y1, x1 - a.x, y2 - y1)
    if (x2 < a.x + a.w) out += Rect(x2, y1, a.x + a.w - x2, y2 - y1)
    return out
}

/** [r] clipped to [screen] (unchanged while the screen size is unknown). */
internal fun clip(r: Rect, screen: Rect): Rect {
    if (screen.w <= 0 || screen.h <= 0) return r
    val x1 = maxOf(r.x, screen.x)
    val y1 = maxOf(r.y, screen.y)
    val x2 = minOf(r.x + r.w, screen.x + screen.w)
    val y2 = minOf(r.y + r.h, screen.y + screen.h)
    return if (x2 <= x1 || y2 <= y1) Rect(r.x, r.y, 0, 0) else Rect(x1, y1, x2 - x1, y2 - y1)
}
