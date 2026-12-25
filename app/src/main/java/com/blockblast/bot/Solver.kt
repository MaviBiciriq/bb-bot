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

    private val NOT_A_FILE = 0x0101010101010101L.inv()
    private val NOT_H_FILE = 0x7F7F7F7F7F7F7F7FL
    private const val MAX_NODES = 120_000

    /** Score rewards clears, open space, and 3x3 room while penalizing holes and fragmented lines. */
    private fun evaluate(board: Long): Double {
        var score = -java.lang.Long.bitCount(board) * 38.0
        var transitions = 0
        for (i in 0..7) {
            val rowMask = rows[i]
            val colMask = columns[i]
            val rowBits = ((board and rowMask) ushr (i * 8)).toInt()
            val rowCount = Integer.bitCount(rowBits)
            val colCount = java.lang.Long.bitCount(board and colMask)
            score += nearClearValue(rowCount) + nearClearValue(colCount)

            // Horizontal transitions count fragmented gaps in each row.
            transitions += Integer.bitCount((rowBits xor (rowBits shr 1)) and 0x7F)
        }
        // Vertical transitions across all columns at once.
        val vDiff = (board xor (board ushr 8)) and 0x00FFFFFFFFFFFFFFL
        transitions += java.lang.Long.bitCount(vDiff)
        score -= transitions * 5.5

        // Pure bitboard check for empty cells with no empty orthogonal neighbor.
        val empty = board.inv()
        val hasEmptyNeighbor = (empty shl 8) or (empty ushr 8) or
            ((empty and NOT_H_FILE) shl 1) or ((empty and NOT_A_FILE) ushr 1)
        val isolated = empty and hasEmptyNeighbor.inv()
        score -= java.lang.Long.bitCount(isolated) * 420.0

        // Reward boards that can still accept at least one 3x3 block.
        var fits3x3 = false
        var r = 0
        while (r <= 5 && !fits3x3) {
            var c = 0
            while (c <= 5) {
                val mask3 = 0x0000000000070707L shl (r * 8 + c)
                if ((board and mask3) == 0L) {
                    fits3x3 = true
                    break
                }
                c++
            }
            r++
        }
        if (fits3x3) score += 160.0 else score -= 240.0

        return score
    }

    private fun nearClearValue(filled: Int): Double = when {
        filled >= 7 -> 48.0 + (filled - 7) * 24.0
        filled == 6 -> 16.0
        filled == 5 -> 5.0
        else -> 0.0
    }

    fun solve(board: Long, pieces: List<Piece>): List<Move> {
        val tray = pieces.take(3)
        if (tray.isEmpty()) return emptyList()
        val path = IntArray(9)
        val bestPath = IntArray(9)
        var bestDepth = 0
        var bestScore = Double.NEGATIVE_INFINITY
        var nodes = 0

        fun sameShape(a: Piece, b: Piece): Boolean =
            a.base == b.base && a.rows == b.rows && a.cols == b.cols

        fun search(current: Long, used: Int, depth: Int, clearValue: Double) {
            if (nodes >= MAX_NODES && bestDepth > 0) return
            nodes++
            var found = false
            for (pieceIndex in tray.indices) {
                if ((used and (1 shl pieceIndex)) != 0) continue
                val piece = tray[pieceIndex]
                // Skip duplicate shapes already explored at this depth.
                var dup = false
                for (prev in 0 until pieceIndex) {
                    if ((used and (1 shl prev)) == 0 && sameShape(tray[prev], piece)) {
                        dup = true
                        break
                    }
                }
                if (dup) continue

                val maxR = 8 - piece.rows
                val maxC = 8 - piece.cols
                for (r in 0..maxR) for (c in 0..maxC) {
                    val shape = shiftedMask(piece, r, c)
                    if ((current and shape) != 0L) continue
                    found = true
                    val result = place(current, shape)
                    path[depth * 3] = pieceIndex
                    path[depth * 3 + 1] = r
                    path[depth * 3 + 2] = c
                    val clearBonus = result.cleared * 540.0 +
                        if (result.cleared >= 2) (result.cleared - 1) * 280.0 else 0.0
                    search(result.board, used or (1 shl pieceIndex), depth + 1, clearValue + clearBonus)
                    if (nodes >= MAX_NODES && bestDepth > 0) return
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
