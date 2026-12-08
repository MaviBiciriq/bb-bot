package com.blockblast.bot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class Piece(
    val x0: Int,
    val x1: Int,
    val y0: Int,
    val y1: Int,
    val cells: Array<BooleanArray>
) {
    val rows = cells.size
    val cols = cells.firstOrNull()?.size ?: 0
    val base: Long

    init {
        require(rows in 1..5 && cols in 1..5) { "Invalid piece dimensions: ${rows}x${cols}" }
        var mask = 0L
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                if (cells[row][col]) mask = mask or (1L shl (row * 8 + col))
            }
        }
        base = mask
    }
}

class Screen(
    val board: Long,
    val left: Float,
    val top: Float,
    val cell: Float,
    val pieces: List<Piece>,
    val banner: Boolean,
    val cellY: Float = cell
)

object Vision {
    fun l1(a: Int, b: Int): Int =
        abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
            abs((a and 255) - (b and 255))

    /**
     * Finds the strongest contiguous active span in a one-dimensional score
     * profile. A small gap is allowed because grid lines and shadows interrupt
     * otherwise continuous board edges.
     */
    private fun findSpan(
        scores: FloatArray,
        threshold: Float,
        minLength: Int,
        maxLength: Int,
        maxGap: Int
    ): IntArray? {
        var bestStart = -1
        var bestEnd = -1
        var bestQuality = -1f

        var start = -1
        var lastHit = -1
        var scoreSum = 0f
        var hitCount = 0

        fun saveRun() {
            if (start < 0 || lastHit < start || hitCount == 0) return
            val length = lastHit - start + 1
            if (length in minLength..maxLength) {
                val quality = length * (scoreSum / hitCount)
                if (quality > bestQuality) {
                    bestQuality = quality
                    bestStart = start
                    bestEnd = lastHit
                }
            }
        }

        for (index in scores.indices) {
            val active = scores[index] >= threshold
            if (!active) continue

            if (start < 0 || index - lastHit - 1 > maxGap) {
                if (start >= 0) saveRun()
                start = index
                scoreSum = 0f
                hitCount = 0
            }

            lastHit = index
            scoreSum += scores[index]
            hitCount++
        }

        if (start >= 0) saveRun()
        return if (bestStart >= 0) intArrayOf(bestStart, bestEnd) else null
    }

    fun analyze(frame: Frame): Screen? {
        val width = frame.w
        val height = frame.h
        val pixels = frame.px
        val stride = frame.stride
        if (width < 40 || height < 80 || stride < width) return null

        // Use a narrow strip at the far left as the per-row background reference.
        val backgroundX = max(2, (0.012f * width).toInt()).coerceAtMost(width - 1)
        val scanStart = (0.025f * width).toInt()
        val scanEnd = (0.975f * width).toInt()

        // First find the board's vertical span from horizontal activity.
        val rowScores = FloatArray(height)
        val sampleStart = (0.06f * width).toInt()
        val sampleEnd = (0.94f * width).toInt()

        for (y in 0 until height) {
            val background = pixels[y * stride + backgroundX]
            var different = 0
            var samples = 0
            var x = sampleStart
            while (x < sampleEnd) {
                if (l1(pixels[y * stride + x], background) > 42) different++
                samples++
                x += 4
            }
            rowScores[y] = if (samples == 0) 0f else different.toFloat() / samples
        }

        val rowSpan = findSpan(
            rowScores,
            threshold = 0.48f,
            minLength = max(8, (0.50f * width).toInt()),
            maxLength = (0.98f * height).toInt(),
            maxGap = 10
        ) ?: return null

        val top = rowSpan[0]
        val bottom = rowSpan[1]
        if (top < 2 || bottom >= height - 2 || bottom <= top) return null

        // Then find the real left/right board edges from vertical activity.
        // This removes the previous assumption that the board is horizontally centered.
        val colScores = FloatArray(width)
        val verticalStep = 4
        for (x in scanStart until scanEnd) {
            var different = 0
            var samples = 0
            var y = top
            while (y <= bottom) {
                val background = pixels[y * stride + backgroundX]
                if (l1(pixels[y * stride + x], background) > 42) different++
                samples++
                y += verticalStep
            }
            colScores[x] = if (samples == 0) 0f else different.toFloat() / samples
        }

        val colSpan = findSpan(
            colScores,
            threshold = 0.42f,
            minLength = max(8, (0.50f * width).toInt()),
            maxLength = (0.98f * width).toInt(),
            maxGap = 5
        ) ?: return null

        val left = colSpan[0].toFloat()
        val right = colSpan[1].toFloat()
        val boardWidth = right - left + 1f
        val boardHeight = (bottom - top + 1).toFloat()

        if (left < 1f || right >= width - 1f ||
            boardWidth < 0.50f * width || boardHeight < 0.50f * width
        ) return null

        val aspect = boardWidth / boardHeight
        if (!aspect.isFinite() || aspect !in 0.84f..1.16f) return null

        // Keep independent horizontal and vertical cell sizes. Even a tiny
        // capture scaling mismatch should not shift every placement.
        val cellX = boardWidth / 8f
        val cellY = boardHeight / 8f
        if (cellX < 2f || cellY < 2f) return null

        // Read cell centers, safely inside each detected grid cell.
        var board = 0L
        for (row in 0..7) {
            for (col in 0..7) {
                val centerX = (left + (col + 0.5f) * cellX)
                    .toInt().coerceIn(2, width - 3)
                val centerY = (top + (row + 0.5f) * cellY)
                    .toInt().coerceIn(2, height - 3)
                var red = 0
                var green = 0
                var blue = 0

                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val pixel = pixels[(centerY + dy) * stride + centerX + dx]
                        red += (pixel shr 16) and 255
                        green += (pixel shr 8) and 255
                        blue += pixel and 255
                    }
                }

                if (max(red, max(green, blue)) / 25 > 115) {
                    board = board or (1L shl (row * 8 + col))
                }
            }
        }

        // Detect the tray immediately below the measured board.
        val trayTop = (bottom + 0.02f * height).toInt().coerceIn(0, height)
        val trayBottom = min(height, (bottom + 0.24f * height).toInt())
        val trayHeight = trayBottom - trayTop
        if (trayHeight < 10) {
            return Screen(board, left, top.toFloat(), cellX, emptyList(), false, cellY)
        }

        val mask = BooleanArray(trayHeight * width)
        val occupiedColumns = BooleanArray(width)

        for (y in trayTop until trayBottom) {
            val background = pixels[y * stride + backgroundX]
            for (x in 0 until width) {
                if (l1(pixels[y * stride + x], background) > 110) {
                    mask[(y - trayTop) * width + x] = true
                    occupiedColumns[x] = true
                }
            }
        }

        val groupGap = (0.035f * width).toInt().coerceAtLeast(8)
        val groups = ArrayList<IntArray>()
        var groupStart = -1
        var groupLast = -1

        for (x in 0 until width) {
            if (!occupiedColumns[x]) continue
            if (groupStart < 0) {
                groupStart = x
            } else if (x - groupLast > groupGap) {
                groups.add(intArrayOf(groupStart, groupLast, 0, 0))
                groupStart = x
            }
            groupLast = x
        }
        if (groupStart >= 0) groups.add(intArrayOf(groupStart, groupLast, 0, 0))

        var banner = false
        val validGroups = ArrayList<IntArray>()

        for (group in groups) {
            var minY = Int.MAX_VALUE
            var maxY = -1

            for (y in 0 until trayHeight) {
                var hasPixel = false
                for (x in group[0]..group[1]) {
                    if (mask[y * width + x]) {
                        hasPixel = true
                        break
                    }
                }
                if (hasPixel) {
                    minY = min(minY, y)
                    maxY = y
                }
            }

            if (maxY < 0) continue
            group[2] = minY + trayTop
            group[3] = maxY + trayTop

            if (group[1] - group[0] + 1 > 0.32f * width ||
                group[3] - group[2] + 1 > 0.16f * height
            ) {
                banner = true
            } else {
                validGroups.add(group)
            }
        }

        if (banner || validGroups.isEmpty()) {
            return Screen(board, left, top.toFloat(), cellX, emptyList(), banner, cellY)
        }

        val dimensions = validGroups.map {
            intArrayOf(it[1] - it[0] + 1, it[3] - it[2] + 1)
        }
        val pieceCell = fitCell(dimensions, (cellX + cellY) * 0.5f)
        val pieces = ArrayList<Piece>()

        for (group in validGroups) {
            val pixelWidth = group[1] - group[0] + 1
            val pixelHeight = group[3] - group[2] + 1
            val cols = min(5, max(1, (pixelWidth / pieceCell).roundToInt()))
            val rows = min(5, max(1, (pixelHeight / pieceCell).roundToInt()))
            val cellWidth = pixelWidth.toFloat() / cols
            val cellHeight = pixelHeight.toFloat() / rows

            val rawCells = Array(rows) { row ->
                BooleanArray(cols) { col ->
                    val x = (group[0] + (col + 0.5f) * cellWidth)
                        .toInt().coerceIn(0, width - 1)
                    val y = (group[2] + (row + 0.5f) * cellHeight)
                        .toInt().coerceIn(trayTop, trayBottom - 1)
                    mask[(y - trayTop) * width + x]
                }
            }

            val trimmed = trimEmptyBorder(rawCells) ?: continue
            val minCol = trimmed.second[0]
            val maxCol = trimmed.second[1]
            val minRow = trimmed.second[2]
            val maxRow = trimmed.second[3]

            val x0 = (group[0] + minCol * cellWidth).roundToInt().coerceIn(0, width - 1)
            val x1 = (group[0] + (maxCol + 1) * cellWidth - 1f)
                .roundToInt().coerceIn(x0, width - 1)
            val y0 = (group[2] + minRow * cellHeight).roundToInt().coerceIn(0, height - 1)
            val y1 = (group[2] + (maxRow + 1) * cellHeight - 1f)
                .roundToInt().coerceIn(y0, height - 1)

            pieces.add(Piece(x0, x1, y0, y1, trimmed.first))
        }

        pieces.sortBy { it.x0 }
        return Screen(board, left, top.toFloat(), cellX, pieces, false, cellY)
    }

    private fun trimEmptyBorder(
        cells: Array<BooleanArray>
    ): Pair<Array<BooleanArray>, IntArray>? {
        var minRow = cells.size
        var maxRow = -1
        var minCol = cells.first().size
        var maxCol = -1

        for (row in cells.indices) {
            for (col in cells[row].indices) {
                if (!cells[row][col]) continue
                minRow = min(minRow, row)
                maxRow = max(maxRow, row)
                minCol = min(minCol, col)
                maxCol = max(maxCol, col)
            }
        }

        if (maxRow < minRow || maxCol < minCol) return null
        val trimmed = Array(maxRow - minRow + 1) { row ->
            BooleanArray(maxCol - minCol + 1) { col ->
                cells[minRow + row][minCol + col]
            }
        }
        return trimmed to intArrayOf(minCol, maxCol, minRow, maxRow)
    }

    private fun fitCell(dimensions: List<IntArray>, boardCell: Float): Float {
        var bestError = Float.MAX_VALUE
        var bestSize = boardCell * 0.44f
        var size = 0.30f * boardCell

        while (size <= 0.62f * boardCell) {
            val delta = size / boardCell - 0.44f
            var error = 0.1f * delta * delta

            for (dimension in dimensions) {
                for (value in dimension) {
                    val ratio = value / size
                    val nearest = min(5f, max(1f, ratio.roundToInt().toFloat()))
                    error += (ratio - nearest) * (ratio - nearest)
                    if (ratio > 5f) error += 0.5f * (ratio - 5f)
                }
            }

            if (error < bestError) {
                bestError = error
                bestSize = size
            }
            size += 0.25f
        }

        return bestSize
    }

    /** Center of the green replay button on a Game Over screen, or null. */
    fun findPlay(frame: Frame): FloatArray? {
        var count = 0
        var sumX = 0L
        var sumY = 0L
        var y = 0

        while (y < frame.h) {
            var x = 0
            while (x < frame.w) {
                val pixel = frame.px[y * frame.stride + x]
                val red = (pixel shr 16) and 255
                val green = (pixel shr 8) and 255
                val blue = pixel and 255

                if (green > 130 && red < 100 && blue < 80) {
                    count++
                    sumX += x
                    sumY += y
                }
                x += 3
            }
            y += 3
        }

        if (count == 0 || count * 9f / (frame.w * frame.h) < 0.015f) return null
        return floatArrayOf(sumX.toFloat() / count, sumY.toFloat() / count)
    }
}
