package com.blockblast.bot

class Move(val piece: Int, val r: Int, val c: Int)

/** 8x8 board encoded as a 64-bit Long (bit = row * 8 + column). */
object Solver {
    private const val NOC7 = 0x7F7F7F7F7F7F7F7FL
    private val NOC0 = 0xFEFEFEFEFEFEFEFEuL.toLong()
    private const val INNERV = 0x00FFFFFFFFFFFFFFL
    private val ROW = LongArray(8) { 0xFFL shl (8 * it) }
    private val COL = LongArray(8) { 0x0101010101010101L shl it }

    // Existing board-shape heuristic weights, kept stable for predictable gameplay.
    private const val W_POP = 4.0
    private const val W_ISO = 120.0
    private const val W_TR = 10.0

    /*
     * eval() is bounded to a range smaller than 9,100 points:
     *   occupied cells: at most 64 * 4
     *   isolated empty cells: at most 64 * 120
     *   horizontal/vertical transitions: at most 112 * 10
     *
     * A 12,000-point bonus therefore makes placing one additional piece
     * strictly more important than any possible heuristic difference.
     */
    private const val DEPTH_BONUS = 12_000.0

    var lastCleared = 0
        private set

    private data class SearchState(val board: Long, val usedPieces: Int)

    private var ps: List<Piece> = emptyList()
    private val cur = IntArray(9)
    private val bestArr = IntArray(9)
    private var bestN = 0
    private var best = Double.NEGATIVE_INFINITY
    private val visited = HashSet<SearchState>()

    private fun place(b0: Long, m: Long): Long {
        val b = b0 or m
        var clr = 0L
        var n = 0
        for (i in 0..7) {
            if ((b and ROW[i]) == ROW[i]) { clr = clr or ROW[i]; n++ }
            if ((b and COL[i]) == COL[i]) { clr = clr or COL[i]; n++ }
        }
        lastCleared = n
        return b and clr.inv()
    }

    /** Places a piece at its top-left board coordinate; returns null if invalid. */
    fun apply(b: Long, p: Piece, r: Int, c: Int): Long? {
        if (r < 0 || c < 0 || r + p.rows > 8 || c + p.cols > 8) return null
        val m = p.base shl (r * 8 + c)
        if ((b and m) != 0L) return null
        return place(b, m)
    }

    private fun eval(b: Long): Double {
        val e = b.inv()
        val nb = ((e ushr 1) and NOC7) or ((e shl 1) and NOC0) or (e ushr 8) or (e shl 8)
        val iso = e and nb.inv()
        val h = (b xor (b ushr 1)) and NOC7
        val v = (b xor (b ushr 8)) and INNERV
        return -W_POP * java.lang.Long.bitCount(b) -
            W_ISO * java.lang.Long.bitCount(iso) -
            W_TR * (java.lang.Long.bitCount(h) + java.lang.Long.bitCount(v))
    }

    private fun sameShape(a: Piece, b: Piece): Boolean =
        a.base == b.base && a.rows == b.rows && a.cols == b.cols

    private fun dfs(b: Long, used: Int, depth: Int) {
        // The same board with the same remaining pieces has identical future choices.
        if (!visited.add(SearchState(b, used))) return

        var any = false
        for (i in ps.indices) {
            if (((used shr i) and 1) == 1) continue
            val p = ps[i]

            // Identical unused pieces are interchangeable. Explore only the first one
            // to avoid evaluating the same sequence in multiple permutations.
            var duplicate = false
            for (j in 0 until i) {
                if (((used shr j) and 1) == 0 && sameShape(p, ps[j])) {
                    duplicate = true
                    break
                }
            }
            if (duplicate) continue

            for (r in 0..(8 - p.rows)) {
                for (c in 0..(8 - p.cols)) {
                    val m = p.base shl (r * 8 + c)
                    if ((b and m) != 0L) continue

                    any = true
                    val nb = place(b, m)
                    cur[depth * 3] = i
                    cur[depth * 3 + 1] = r
                    cur[depth * 3 + 2] = c
                    dfs(nb, used or (1 shl i), depth + 1)
                }
            }
        }

        if (!any) {
            // First maximize the number of pieces placed, then optimize board shape.
            val score = depth * DEPTH_BONUS + eval(b)
            if (score > best) {
                best = score
                bestN = depth
                System.arraycopy(cur, 0, bestArr, 0, depth * 3)
            }
        }
    }

    /**
     * Searches every legal sequence for the next tray (up to three pieces).
     * Returns the longest legal sequence; ties are resolved by board quality.
     */
    fun solve(board: Long, pieces: List<Piece>): List<Move> {
        ps = pieces.take(3)
        best = Double.NEGATIVE_INFINITY
        bestN = 0
        visited.clear()
        dfs(board, 0, 0)
        return List(bestN) { k ->
            Move(bestArr[k * 3], bestArr[k * 3 + 1], bestArr[k * 3 + 2])
        }
    }
}
