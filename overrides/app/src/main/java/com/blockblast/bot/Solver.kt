package com.blockblast.bot

class Move(val piece: Int, val r: Int, val c: Int)

/**
 * 8x8 Block Blast solver.
 *
 * Search priority:
 * 1. Place as many pieces from the current tray as possible.
 * 2. Prefer sequences that clear more rows/columns.
 * 3. Preserve connected empty space and future placement options.
 */
object Solver {
    private const val NOT_LAST_COL = 0x7F7F7F7F7F7F7F7FL
    private val NOT_FIRST_COL = 0xFEFEFEFEFEFEFEFEuL.toLong()
    private val ROW = LongArray(8) { 0xFFL shl (8 * it) }
    private val COL = LongArray(8) { 0x0101010101010101L shl it }

    private const val PIECE_BONUS = 100_000.0
    private const val LINE_BONUS = 320.0
    private const val MOBILITY_LIMIT = 4

    var lastCleared = 0
        private set

    private data class SearchState(val board: Long, val usedPieces: Int)
    private data class Cell(val row: Int, val col: Int)
    private data class Orientation(val rows: Int, val cols: Int, val mask: Long)
    private data class ShapeFamily(val size: Int, val orientations: List<Orientation>)
    private data class PlacementResult(val board: Long, val cleared: Int)

    private var pieces: List<Piece> = emptyList()
    private val currentPath = IntArray(9)
    private val bestPath = IntArray(9)
    private var bestDepth = 0
    private var bestScore = Double.NEGATIVE_INFINITY
    private val visited = HashMap<SearchState, Int>()

    private val futureShapeFamilies: List<ShapeFamily> by lazy { buildFutureShapeFamilies() }

    private fun placeDetailed(boardBefore: Long, mask: Long): PlacementResult {
        val board = boardBefore or mask
        var clearMask = 0L
        var cleared = 0

        for (i in 0..7) {
            if ((board and ROW[i]) == ROW[i]) {
                clearMask = clearMask or ROW[i]
                cleared++
            }
            if ((board and COL[i]) == COL[i]) {
                clearMask = clearMask or COL[i]
                cleared++
            }
        }

        return PlacementResult(board and clearMask.inv(), cleared)
    }

    fun apply(board: Long, piece: Piece, row: Int, col: Int): Long? {
        if (row < 0 || col < 0 || row + piece.rows > 8 || col + piece.cols > 8) return null
        val mask = piece.base shl (row * 8 + col)
        if ((board and mask) != 0L) return null

        val result = placeDetailed(board, mask)
        lastCleared = result.cleared
        return result.board
    }

    private fun neighbors(mask: Long): Long =
        ((mask ushr 1) and NOT_LAST_COL) or
            ((mask shl 1) and NOT_FIRST_COL) or
            (mask ushr 8) or
            (mask shl 8)

    private fun connectedSpacePenalty(board: Long): Double {
        var remaining = board.inv()
        var penalty = 0.0

        while (remaining != 0L) {
            var component = 0L
            var frontier = java.lang.Long.lowestOneBit(remaining)

            while (frontier != 0L) {
                component = component or frontier
                frontier = neighbors(frontier) and remaining and component.inv()
            }

            remaining = remaining and component.inv()
            when (java.lang.Long.bitCount(component)) {
                1 -> penalty += 42.0
                2 -> penalty += 22.0
                3 -> penalty += 8.0
            }
        }

        return penalty
    }

    /**
     * Fast future-space estimate. The previous evaluator enumerated every
     * free polyomino up to five cells for every terminal search state. That
     * made a three-piece search spend most of its time rechecking the same
     * thousands of placements. Empty pairs and 2x2/3x3 windows are a cheap,
     * stable proxy for future placement freedom.
     */
    private fun futureMobilityScore(board: Long): Double {
        val empty = board.inv()
        var adjacentPairs = 0
        var openSquares = 0
        var openTriples = 0

        for (row in 0..7) {
            for (col in 0..7) {
                val bit = 1L shl (row * 8 + col)
                if ((empty and bit) == 0L) continue

                if (col < 7 && (empty and (bit shl 1)) != 0L) adjacentPairs++
                if (row < 7 && (empty and (bit shl 8)) != 0L) adjacentPairs++

                if (row < 7 && col < 7) {
                    val square = bit or (bit shl 1) or (bit shl 8) or (bit shl 9)
                    if ((empty and square) == square) openSquares++
                }

                if (row < 6 && col < 6) {
                    var triple = true
                    for (dy in 0..2) {
                        for (dx in 0..2) {
                            val cell = 1L shl ((row + dy) * 8 + col + dx)
                            if ((empty and cell) == 0L) triple = false
                        }
                    }
                    if (triple) openTriples++
                }
            }
        }

        return adjacentPairs * 1.15 + openSquares * 4.5 + openTriples * 8.0
    }

    private fun evaluate(board: Long, clearedLines: Int): Double {
        val occupied = java.lang.Long.bitCount(board)
        var score = -occupied * 3.0 + clearedLines * LINE_BONUS

        for (i in 0..7) {
            val rowCount = java.lang.Long.bitCount(board and ROW[i])
            val colCount = java.lang.Long.bitCount(board and COL[i])
            score += linePotential(rowCount) + linePotential(colCount)
        }

        score -= connectedSpacePenalty(board)
        score += futureMobilityScore(board)
        return score
    }

    private fun linePotential(filled: Int): Double = when (filled) {
        5 -> 8.0
        6 -> 20.0
        7 -> 38.0
        else -> 0.0
    }

    private fun sameShape(a: Piece, b: Piece): Boolean =
        a.base == b.base && a.rows == b.rows && a.cols == b.cols

    private fun search(board: Long, used: Int, depth: Int, clearedLines: Int) {
        val state = SearchState(board, used)
        val previousClears = visited[state]
        if (previousClears != null && previousClears >= clearedLines) return
        visited[state] = clearedLines

        var foundMove = false

        for (i in pieces.indices) {
            if ((used and (1 shl i)) != 0) continue
            val piece = pieces[i]

            var duplicate = false
            for (j in 0 until i) {
                if ((used and (1 shl j)) == 0 && sameShape(piece, pieces[j])) {
                    duplicate = true
                    break
                }
            }
            if (duplicate) continue

            for (row in 0..(8 - piece.rows)) {
                for (col in 0..(8 - piece.cols)) {
                    val mask = piece.base shl (row * 8 + col)
                    if ((board and mask) != 0L) continue

                    foundMove = true
                    val placed = placeDetailed(board, mask)
                    currentPath[depth * 3] = i
                    currentPath[depth * 3 + 1] = row
                    currentPath[depth * 3 + 2] = col

                    search(
                        placed.board,
                        used or (1 shl i),
                        depth + 1,
                        clearedLines + placed.cleared
                    )
                }
            }
        }

        if (!foundMove) {
            val score = depth * PIECE_BONUS + evaluate(board, clearedLines)
            if (score > bestScore) {
                bestScore = score
                bestDepth = depth
                System.arraycopy(currentPath, 0, bestPath, 0, depth * 3)
            }
        }
    }

    fun solve(board: Long, availablePieces: List<Piece>): List<Move> {
        pieces = availablePieces.take(3)
        visited.clear()
        bestScore = Double.NEGATIVE_INFINITY
        bestDepth = 0
        search(board, 0, 0, 0)

        return List(bestDepth) { index ->
            Move(bestPath[index * 3], bestPath[index * 3 + 1], bestPath[index * 3 + 2])
        }
    }

    private fun normalize(cells: Collection<Cell>): List<Cell> {
        val minRow = cells.minOf { it.row }
        val minCol = cells.minOf { it.col }
        return cells.map { Cell(it.row - minRow, it.col - minCol) }
            .sortedWith(compareBy<Cell> { it.row }.thenBy { it.col })
    }

    private fun transform(cells: List<Cell>, rotation: Int, reflect: Boolean): List<Cell> {
        val transformed = cells.map { cell ->
            var row = cell.row
            var col = if (reflect) -cell.col else cell.col
            repeat(rotation) {
                val nextRow = col
                val nextCol = -row
                row = nextRow
                col = nextCol
            }
            Cell(row, col)
        }
        return normalize(transformed)
    }

    private fun shapeKey(cells: List<Cell>): String =
        cells.joinToString(";") { "${it.row},${it.col}" }

    private fun canonical(cells: List<Cell>): List<Cell> {
        var best = normalize(cells)
        var bestKey = shapeKey(best)

        for (reflect in listOf(false, true)) {
            for (rotation in 0..3) {
                val candidate = transform(cells, rotation, reflect)
                val key = shapeKey(candidate)
                if (key < bestKey) {
                    best = candidate
                    bestKey = key
                }
            }
        }
        return best
    }

    private fun buildFutureShapeFamilies(): List<ShapeFamily> {
        val directions = listOf(
            Cell(-1, 0), Cell(1, 0), Cell(0, -1), Cell(0, 1)
        )
        var layer = listOf(listOf(Cell(0, 0)))
        val families = ArrayList<ShapeFamily>()

        for (size in 1..5) {
            if (size > 1) {
                val unique = LinkedHashMap<String, List<Cell>>()
                for (shape in layer) {
                    val occupied = shape.toHashSet()
                    for (cell in shape) {
                        for (direction in directions) {
                            val next = Cell(cell.row + direction.row, cell.col + direction.col)
                            if (next in occupied) continue
                            val canonicalShape = canonical(shape + next)
                            unique.putIfAbsent(shapeKey(canonicalShape), canonicalShape)
                        }
                    }
                }
                layer = unique.values.toList()
            }

            for (shape in layer) {
                val orientations = ArrayList<Orientation>()
                val seen = HashSet<String>()

                for (reflect in listOf(false, true)) {
                    for (rotation in 0..3) {
                        val orientation = transform(shape, rotation, reflect)
                        if (!seen.add(shapeKey(orientation))) continue

                        val rows = orientation.maxOf { it.row } + 1
                        val cols = orientation.maxOf { it.col } + 1
                        var mask = 0L
                        for (cell in orientation) {
                            mask = mask or (1L shl (cell.row * 8 + cell.col))
                        }
                        orientations.add(Orientation(rows, cols, mask))
                    }
                }

                families.add(ShapeFamily(size, orientations))
            }
        }

        return families
    }
}
