package com.blockblast.bot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One tray piece. Coordinates and dimensions are in the captured, scaled frame. */
class Piece(val x0: Int, val x1: Int, val y0: Int, val y1: Int, val cells: Array<BooleanArray>) {
    val rows = cells.size
    val cols = cells.firstOrNull()?.size ?: 0
    val base: Long

    init {
        require(rows in 1..8 && cols in 1..8)
        var bits = 0L
        for (r in 0 until rows) for (c in 0 until cols) {
            if (cells[r][c]) bits = bits or (1L shl (r * 8 + c))
        }
        base = bits
    }
}

/** Board and tray detection result. Board bits use bit (row * 8 + column). */
class Screen(
    val board: Long,
    val left: Float,
    val top: Float,
    val cell: Float,
    val pieces: List<Piece>,
    val banner: Boolean
)

object Vision {
    fun l1(a: Int, b: Int): Int =
        abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
            abs((a and 255) - (b and 255))

    private fun red(c: Int) = (c shr 16) and 255
    private fun green(c: Int) = (c shr 8) and 255
    private fun blue(c: Int) = c and 255
    private fun luminance(c: Int) = (red(c) * 3 + green(c) * 6 + blue(c)) / 10
    private fun saturation(c: Int) = max(red(c), max(green(c), blue(c))) - min(red(c), min(green(c), blue(c)))

    private fun median(values: IntArray): Int {
        values.sort()
        return values[values.size / 2]
    }

    private fun edgeColor(f: Frame): Int {
        val xs = intArrayOf(3, f.w / 2, f.w - 4, 3, f.w - 4)
        val ys = intArrayOf(3, 3, 3, f.h - 4, f.h - 4)
        var r = 0; var g = 0; var b = 0
        for (i in xs.indices) {
            val c = f.px[ys[i] * f.stride + xs[i]]
            r += red(c); g += green(c); b += blue(c)
        }
        return ((r / xs.size) shl 16) or ((g / xs.size) shl 8) or (b / xs.size)
    }

    /** Find the largest nearly-square central panel whose rows and columns differ from the screen background. */
    private fun findBoardRect(f: Frame, bg: Int): IntArray? {
        val x0 = (f.w * 0.07f).toInt()
        val x1 = (f.w * 0.93f).toInt()
        val minSide = (f.w * 0.48f).toInt()
        val maxSide = (f.w * 0.94f).toInt()
        val activeRows = BooleanArray(f.h)
        for (y in 0 until f.h) {
            var active = 0
            var total = 0
            var x = x0
            while (x < x1) {
                if (l1(f.px[y * f.stride + x], bg) > 46) active++
                total++
                x += 3
            }
            activeRows[y] = active >= total * 0.56f
        }

        val runs = ArrayList<IntArray>()
        var start = -1
        var last = -1
        for (y in activeRows.indices) {
            if (activeRows[y]) {
                if (start < 0) start = y
                last = y
            } else if (start >= 0 && y - last > max(5, (f.h * 0.012f).toInt())) {
                val height = last - start + 1
                if (height in minSide..maxSide) runs.add(intArrayOf(start, last))
                start = -1
            }
        }
        if (start >= 0 && last - start + 1 in minSide..maxSide) runs.add(intArrayOf(start, last))

        var best: IntArray? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (run in runs) {
            val topY = run[0]
            val bottomY = run[1]
            val height = bottomY - topY + 1

            // Measure real horizontal panel bounds from rows inside this vertical run.
            var leftBound = -1
            var rightBound = -1
            val colHits = IntArray(f.w)
            var sampleRows = 0
            var sy = topY
            while (sy <= bottomY) {
                sampleRows++
                for (x in 0 until f.w) {
                    if (l1(f.px[sy * f.stride + x], bg) > 42) colHits[x]++
                }
                sy += max(2, height / 24)
            }
            val minColHit = max(1, (sampleRows * 0.55f).toInt())
            for (x in 0 until f.w) {
                if (colHits[x] >= minColHit) {
                    if (leftBound < 0) leftBound = x
                    rightBound = x
                }
            }
            if (leftBound < 0 || rightBound <= leftBound) continue
            val width = rightBound - leftBound + 1
            val side = min(width, height)
            if (side !in minSide..maxSide) continue
            val left = leftBound + (width - side) / 2
            val top = topY + (height - side) / 2
            if (left < 0 || left + side > f.w || top < 0 || top + side > f.h) continue

            var vertActive = 0
            var vertTotal = 0
            var y = top
            while (y < top + side) {
                var active = 0
                for (x in intArrayOf(left + side / 10, left + side / 3, left + side / 2, left + 2 * side / 3, left + 9 * side / 10)) {
                    if (l1(f.px[y * f.stride + x], bg) > 38) active++
                }
                if (active >= 3) vertActive++
                vertTotal++
                y += 4
            }
            val verticalCoverage = if (vertTotal == 0) 0f else vertActive.toFloat() / vertTotal
            val squarePenalty = abs(width - height).toFloat() / max(width, height)
            val centerPenalty = abs((left + side / 2f) - f.w / 2f) / f.w
            val score = verticalCoverage - squarePenalty * 1.4f - centerPenalty
            if (verticalCoverage > 0.65f && squarePenalty < 0.28f && score > bestScore) {
                bestScore = score
                best = intArrayOf(left, top, side)
            }
        }
        return best
    }

    fun analyze(f: Frame): Screen? {
        if (f.w < 100 || f.h < 180 || f.stride < f.w) return null
        val bg = edgeColor(f)
        val rect = findBoardRect(f, bg) ?: return null
        val left = rect[0].toFloat()
        val top = rect[1].toFloat()
        val side = rect[2].toFloat()
        val cell = side / 8f

        // Classify each board square against the darkest reference squares.
        // Using the lower 12.5% handles boards that are up to ~87% full.
        val cellLum = IntArray(64)
        val cellColor = IntArray(64)
        val cellSat = IntArray(64)
        for (r in 0..7) for (c in 0..7) {
            val idx = r * 8 + c
            val cx = (left + (c + 0.5f) * cell).toInt()
            val cy = (top + (r + 0.5f) * cell).toInt()
            var lumSum = 0; var rSum = 0; var gSum = 0; var bSum = 0; var satSum = 0; var n = 0
            for (dy in -2..2) {
                val py = (cy + dy).coerceIn(0, f.h - 1)
                for (dx in -2..2) {
                    val px = (cx + dx).coerceIn(0, f.w - 1)
                    val p = f.px[py * f.stride + px]
                    lumSum += luminance(p)
                    rSum += red(p); gSum += green(p); bSum += blue(p)
                    satSum += saturation(p)
                    n++
                }
            }
            cellLum[idx] = lumSum / n
            cellSat[idx] = satSum / n
            cellColor[idx] = ((rSum / n) shl 16) or ((gSum / n) shl 8) or (bSum / n)
        }
        val order = (0..63).sortedBy { cellLum[it] }
        val refCount = 8
        var refR = 0; var refG = 0; var refB = 0; var refLum = 0
        for (i in 0 until refCount) {
            val id = order[i]
            refR += red(cellColor[id]); refG += green(cellColor[id]); refB += blue(cellColor[id])
            refLum += cellLum[id]
        }
        val emptyColor = ((refR / refCount) shl 16) or ((refG / refCount) shl 8) or (refB / refCount)
        val emptyLum = refLum / refCount
        val bits = LongArray(1)
        for (idx in 0..63) {
            val l = cellLum[idx]
            val s = cellSat[idx]
            val dist = l1(cellColor[idx], emptyColor)
            if (l > emptyLum + 24 || (l > emptyLum + 9 && s > 45) || (dist > 62 && s > 34)) {
                bits[0] = bits[0] or (1L shl idx)
            }
        }

        val trayTop = (top + side + cell * 0.18f).toInt().coerceIn(0, f.h)
        val trayBottom = min(f.h, (top + side + cell * 5.6f).toInt())
        if (trayBottom - trayTop < cell.toInt()) return Screen(bits[0], left, top, cell, emptyList(), false)

        // Build a color mask against the screen background; ignore stray single-pixel noise when grouping.
        val mask = BooleanArray((trayBottom - trayTop) * f.w)
        val colCounts = IntArray(f.w)
        val bgLum = luminance(bg)
        for (y in trayTop until trayBottom) {
            val rowOff = (y - trayTop) * f.w
            for (x in 0 until f.w) {
                val p = f.px[y * f.stride + x]
                val active = l1(p, bg) > 68 && (luminance(p) > bgLum + 12 || saturation(p) > 36)
                if (active) {
                    mask[rowOff + x] = true
                    colCounts[x]++
                }
            }
        }

        // Keep the gap limit tighter than a tray slot gap so adjacent wide pieces don't merge.
        val gapLimit = max(6, (cell * 0.34f).toInt())
        val groups = ArrayList<IntArray>()
        var gx0 = -1; var gx1 = -1
        for (x in colCounts.indices) {
            if (colCounts[x] >= 2) {
                if (gx0 < 0) gx0 = x
                else if (x - gx1 > gapLimit) {
                    groups.add(intArrayOf(gx0, gx1, 0, 0))
                    gx0 = x
                }
                gx1 = x
            }
        }
        if (gx0 >= 0) groups.add(intArrayOf(gx0, gx1, 0, 0))

        for (g in groups) {
            var y0 = trayBottom; var y1 = trayTop - 1
            for (y in trayTop until trayBottom) {
                val rowOff = (y - trayTop) * f.w
                var active = false
                for (x in g[0]..g[1]) if (mask[rowOff + x]) { active = true; break }
                if (active) { y0 = min(y0, y); y1 = max(y1, y) }
            }
            g[2] = y0; g[3] = y1
        }

        val useful = groups.filter { it[1] - it[0] + 1 >= cell * 0.36f && it[3] - it[2] + 1 >= cell * 0.36f }
        val banner = useful.any { it[1] - it[0] + 1 > f.w * 0.48f || it[3] - it[2] + 1 > cell * 5.3f }
        if (banner || useful.size !in 1..3) return Screen(bits[0], left, top, cell, emptyList(), banner)

        val trayCell = fitCell(useful, cell)
        val pieces = ArrayList<Piece>()
        for (g in useful) {
            val width = g[1] - g[0] + 1f
            val height = g[3] - g[2] + 1f
            val cols = (width / trayCell).roundToInt().coerceIn(1, 5)
            val rows = (height / trayCell).roundToInt().coerceIn(1, 5)
            val tileW = width / cols
            val tileH = height / rows
            val cells = Array(rows) { r ->
                BooleanArray(cols) { c ->
                    val x0 = max(0, (g[0] + c * tileW).toInt())
                    val x1 = min(f.w - 1, (g[0] + (c + 1) * tileW).toInt())
                    val y0 = max(trayTop, (g[2] + r * tileH).toInt())
                    val y1 = min(trayBottom - 1, (g[2] + (r + 1) * tileH).toInt())
                    var n = 0; var active = 0
                    var y = y0 + (y1 - y0) / 3
                    while (y <= y1 - (y1 - y0) / 3) {
                        var x = x0 + (x1 - x0) / 3
                        while (x <= x1 - (x1 - x0) / 3) {
                            n++
                            if (mask[(y - trayTop) * f.w + x]) active++
                            x += max(1, (tileW / 5).toInt())
                        }
                        y += max(1, (tileH / 5).toInt())
                    }
                    n > 0 && active >= n * 0.28f
                }
            }
            val trimmed = trimPiece(g[0], g[1], g[2], g[3], cells)
            if (trimmed != null) pieces.add(trimmed)
        }
        pieces.sortBy { it.x0 }
        return Screen(bits[0], left, top, cell, pieces, false)
    }

    /** Trim empty outer rows/columns so piece dimensions and bounds match the active tiles. */
    private fun trimPiece(x0: Int, x1: Int, y0: Int, y1: Int, cells: Array<BooleanArray>): Piece? {
        val rows = cells.size
        val cols = cells.firstOrNull()?.size ?: return null
        var rMin = rows; var rMax = -1; var cMin = cols; var cMax = -1
        for (r in 0 until rows) for (c in 0 until cols) {
            if (cells[r][c]) {
                if (r < rMin) rMin = r; if (r > rMax) rMax = r
                if (c < cMin) cMin = c; if (c > cMax) cMax = c
            }
        }
        if (rMax < rMin || cMax < cMin) return null
        if (rMin == 0 && rMax == rows - 1 && cMin == 0 && cMax == cols - 1) {
            return Piece(x0, x1, y0, y1, cells)
        }
        val tileW = (x1 - x0 + 1f) / cols
        val tileH = (y1 - y0 + 1f) / rows
        val nx0 = (x0 + cMin * tileW).roundToInt()
        val nx1 = (x0 + (cMax + 1) * tileW - 1f).roundToInt().coerceAtLeast(nx0)
        val ny0 = (y0 + rMin * tileH).roundToInt()
        val ny1 = (y0 + (rMax + 1) * tileH - 1f).roundToInt().coerceAtLeast(ny0)
        val cropped = Array(rMax - rMin + 1) { r ->
            BooleanArray(cMax - cMin + 1) { c -> cells[r + rMin][c + cMin] }
        }
        return Piece(nx0, nx1, ny0, ny1, cropped)
    }

    private fun fitCell(groups: List<IntArray>, boardCell: Float): Float {
        var best = boardCell * 0.44f
        var bestError = Float.POSITIVE_INFINITY
        var candidate = boardCell * 0.30f
        while (candidate <= boardCell * 0.62f) {
            var error = ((candidate / boardCell) - 0.44f) * ((candidate / boardCell) - 0.44f)
            for (g in groups) {
                for (dimension in intArrayOf(g[1] - g[0] + 1, g[3] - g[2] + 1)) {
                    val exact = dimension / candidate
                    val nearest = exact.roundToInt().coerceIn(1, 5).toFloat()
                    error += (exact - nearest) * (exact - nearest)
                }
            }
            if (error < bestError) { bestError = error; best = candidate }
            candidate += 0.25f
        }
        return best
    }

    /** Finds a likely green restart button, rejecting tiny green decorations. */
    fun findPlay(f: Frame): FloatArray? {
        var count = 0
        var sx = 0L; var sy = 0L
        var y = f.h / 5
        while (y < f.h * 0.9f) {
            var x = 0
            while (x < f.w) {
                val p = f.px[y * f.stride + x]
                val r = red(p); val g = green(p); val b = blue(p)
                if (g > 132 && g > r * 1.35 && g > b * 1.45 && r < 125) { count++; sx += x; sy += y }
                x += 2
            }
            y += 2
        }
        if (count < f.w * f.h * 0.0008f) return null
        val cx = sx.toFloat() / count
        val cy = sy.toFloat() / count
        if (cx !in f.w * 0.18f..f.w * 0.82f || cy !in f.h * 0.28f..f.h * 0.84f) return null
        return floatArrayOf(cx, cy)
    }
}
