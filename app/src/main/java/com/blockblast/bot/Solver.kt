package com.blockblast.bot

class Move(val piece: Int, val r: Int, val c: Int)

/** Exact planner for the game's 8x8 board and up to three tray pieces. */
object Solver {
    private val rows = LongArray(8) { 0xFFL shl (it * 8) }
    private val columns = LongArray(8) { 0x0101010101010101L shl it }

    @Volatile var lastCleared: Int = 0
        private set

    private data class Result(val board: Long, val cleared: Int)

    private fun place(board: Long, shape: Long): Result {
        val after = board or shape
        var full = 0L
        var n = 0
        for (i in 0..7) {
            if ((after and rows[i]) == rows[i]) { full = full or rows[i]; n++ }
            if ((after and columns[i]) == columns[i]) { full = full or columns[i]; n++ }
        }
        return Result(after and full.inv(), n)
    }

    /** Places one piece. The piece is expressed as a compact row-major 8-bit mask. */
    fun apply(board: Long, piece: Piece, row: Int, column: Int): Long? {
        if (piece.rows !in 1..8 || piece.cols !in 1..8 || row < 0 || column < 0 ||
            row + piece.rows > 8 || column + piece.cols > 8 || piece.base == 0L) return null
        val shape = piece.base shl (row * 8 + column)
        if ((board and shape) != 0L) return null
        val result = place(board, shape)
        lastCleared = result.cleared
        return result.board
    }

    private fun shiftedMask(piece: Piece, row: Int, column: Int): Long = piece.base shl (row * 8 + column)

    /** Score rewards clears and open space while strongly penalizing stranded single-cell holes. */
    private fun evaluate(board: Long): Double {
        var score = -java.lang.Long.bitCount(board) * 38.0
        for (i in 0..7) {
            val rowCount = java.lang.Long.bitCount(board and rows[i])
            val colCount = java.lang.Long.bitCount(board and columns[i])
            score += nearClearValue(rowCount) + nearClearValue(colCount)
        }

        val empty = board.inv()
        // Empty cells with no empty orthogonal neighbor are hard to use later.
        for (r in 0..7) for (c in 0..7) {
            val bit = 1L shl (r * 8 + c)
            if ((empty and bit) == 0L) continue
            var neighbors = 0
            if (r > 0 && (empty and (bit ushr 8)) != 0L) neighbors++
            if (r < 7 && (empty and (bit shl 8)) != 0L) neighbors++
            if (c > 0 && (empty and (bit ushr 1)) != 0L) neighbors++
            if (c < 7 && (empty and (bit shl 1)) != 0L) neighbors++
            if (neighbors == 0) score -= 420.0
        }
        return score
    }

    private fun nearClearValue(filled: Int): Double = when {
        filled >= 7 -> 42.0 + (filled - 7) * 24.0
        filled >= 5 -> (filled - 4) * 5.0
        else -> 0.0
    }

    fun solve(board: Long, pieces: List<Piece>): List<Move> {
        val tray = pieces.take(3)
        if (tray.isEmpty()) return emptyList()
        val path = IntArray(9)
        val bestPath = IntArray(9)
        var bestDepth = 0
        var bestScore = Double.NEGATIVE_INFINITY

        fun search(current: Long, used: Int, depth: Int, clearValue: Double) {
            var found = false
            for (pieceIndex in tray.indices) {
                if ((used and (1 shl pieceIndex)) != 0) continue
                val piece = tray[pieceIndex]
                for (r in 0..(8 - piece.rows)) for (c in 0..(8 - piece.cols)) {
                    val shape = shiftedMask(piece, r, c)
                    if ((current and shape) != 0L) continue
                    found = true
                    val result = place(current, shape)
                    path[depth * 3] = pieceIndex
                    path[depth * 3 + 1] = r
                    path[depth * 3 + 2] = c
                    val clearBonus = result.cleared * 540.0 + if (result.cleared >= 2) 260.0 else 0.0
                    search(result.board, used or (1 shl pieceIndex), depth + 1, clearValue + clearBonus)
                }
            }
            if (!found) {
                val score = evaluate(current) + clearValue - (tray.size - depth) * 12_000.0
                if (score > bestScore) {
                    bestScore = score
                    bestDepth = depth
                    System.arraycopy(path, 0, bestPath, 0, depth * 3)
                }
            }
        }

        search(board, 0, 0, 0.0)
        return List(bestDepth) { i -> Move(bestPath[i * 3], bestPath[i * 3 + 1], bestPath[i * 3 + 2]) }
    }
}
