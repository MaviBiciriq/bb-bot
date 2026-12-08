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
    val banner: Boolean
)

object Vision {
    fun l1(a: Int, b: Int): Int =
        abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
            abs((a and 255) - (b and 255))

    private fun consider(best: IntArray, start: Int, end: Int, width: Int) {
        val length = end - start + 1
        if (length >= 0.60f * width &&
            length <= width &&
            length > best[1] - best[0] + 1
        ) {
            best[0] = start
            best[1] = end
        }
    }

    fun analyze(frame: Frame): Screen? {
        val width = frame.w
        val height = frame.h
        val pixels = frame.px
        val stride = frame.stride
        if (width < 40 || height < 80 || stride < width) return null

        val backgroundX = max(4, (0.012f * width).toInt()).coerceAtMost(width - 1)
        val scanStart = (0.10f * width).toInt()
        val scanEnd = (0.90f * width).toInt()

        // Locate the square board's vertical span from rows that differ from the background.
        val best = intArrayOf(0, -1)
        var start = -1
        var last = -1

        for (y in 0 until height) {
            val background = pixels[y * stride + backgroundX]
            var different = 0
            var samples = 0
            var x = scanStart

            while (x < scanEnd) {
                if (l1(pixels[y * stride + x], background) > 60) different++
                samples++
                x += 3
            }

            if (samples > 0 && different > 0.55f * samples) {
                if (start < 0) {
                    start = y
                } else if (y - last > 9) {
                    consider(best, start, last, width)
                    start = y
                }
                last = y
            }
        }

        if (start >= 0) consider(best, start, last, width)
        if (best[1] < 0) return null

        val top = best[0]
        val bottom = best[1]
        val side = (bottom - top + 1).toFloat()

        // A detected board must be square-sized and completely inside the captured frame.
        if (side < 0.55f * width || side > width.toFloat() ||
            top < 2 || top + side > height - 2
        ) return null

        val left = (width - side) / 2f
        if (left < 1f || left + side > width - 1f) return null
        val cell = side / 8f
        if (cell < 2f) return null

        // Read the 8x8 board from safe interior samples of each cell.
        var board = 0L
        for (row in 0..7) {
            for (col in 0..7) {
                val centerX = (left + (col + 0.5f) * cell).toInt().coerceIn(2, width - 3)
                val centerY = (top + (row + 0.5f) * cell).toInt().coerceIn(2, height - 3)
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

        // Detect the tray below the board.
        val trayTop = (bottom + 0.02f * height).toInt().coerceIn(0, height)
        val trayBottom = min(height, (bottom + 0.24f * height).toInt())
        val trayHeight = trayBottom - trayTop
        if (trayHeight < 10) {
            return Screen(board, left, top.toFloat(), cell, emptyList(), false)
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

        // Split the tray into piece groups. A narrower gap helps keep nearby pieces separate.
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
            return Screen(board, left, top.toFloat(), cell, emptyList(), banner)
        }

        val dimensions = validGroups.map {
            intArrayOf(it[1] - it[0] + 1, it[3] - it[2] + 1)
        }
        val pieceCell = fitCell(dimensions, cell)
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
        return Screen(board, left, top.toFloat(), cell, pieces, false)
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
