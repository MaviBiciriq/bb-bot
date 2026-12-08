package com.blockblast.bot

import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Bot(
    private val cap: Capture,
    private val prefs: SharedPreferences,
    private val status: (String) -> Unit
) {
    // Learned touch offsets, measured relative to one board cell.
    private var offX = prefs.getFloat("fx", 0f)
    private var offY = prefs.getFloat("fy", 0f)
    private var biasX = prefs.getFloat("bx", 0f)
    private var biasY = prefs.getFloat("by", 0f)
    private var gainX = prefs.getFloat("gx", 1f)
    private var gainY = prefs.getFloat("gy", 1f)

    private var calibrated = false
    private var okStreak = 0
    private var unchanged = 0
    private var rounds = 0
    private var expectFull = true
    private var lastMode = 0
    private var dbg = ""

    private val guesses = floatArrayOf(0f, 1.5f, 3f, -1.5f, 2.25f, 0.75f, 4f)
    private val biasGuesses = floatArrayOf(
        0f, 0f, 0f, -0.5f, 0f, 0.5f, -0.5f,
        0f, 0f, 0.5f, 0f, 0.5f, -0.5f, -0.5f
    )

    private fun now() = System.currentTimeMillis()

    private fun info(): String =
        "Tur $rounds • ${if (calibrated) "kalibre" else "doğrulamalı"} mod\n$dbg"

    fun loop(alive: () -> Boolean) {
        var noBoard = 0
        var lastPlay = 0L
        var fullWait = 0L

        while (alive()) {
            try {
                if (TapService.instance == null) {
                    status("Erişilebilirlik kapalı • Ayarlardan aç")
                    Thread.sleep(800)
                    continue
                }

                val frame = cap.poll()
                if (frame == null) {
                    Thread.sleep(60)
                    continue
                }

                val screen = Vision.analyze(frame)
                if (screen == null) {
                    noBoard++
                    status("Oyun tahtası aranıyor…")

                    if (noBoard >= 3 && now() - lastPlay > 3000) {
                        val playPoint = Vision.findPlay(frame)
                        if (playPoint != null) {
                            TapService.instance?.tap(playPoint[0] * cap.sx, playPoint[1] * cap.sy)
                            lastPlay = now()
                            expectFull = true
                            status("Yeni oyun başlatıldı")
                            Thread.sleep(1500)
                        }
                    }

                    Thread.sleep(250)
                    continue
                }

                noBoard = 0
                if (screen.banner || screen.pieces.isEmpty()) {
                    status(if (screen.banner) "Oyun bitti • Yeni oyun bekleniyor" else "Parçalar bekleniyor")
                    Thread.sleep(120)
                    continue
                }

                if (expectFull && screen.pieces.size < 3) {
                    if (fullWait == 0L) fullWait = now()
                    if (now() - fullWait < 900) {
                        Thread.sleep(45)
                        continue
                    }
                }

                Thread.sleep(55)
                val secondFrame = cap.poll() ?: continue
                val secondScreen = Vision.analyze(secondFrame) ?: continue
                if (!same(screen, secondScreen)) continue

                fullWait = 0L
                playRound(secondScreen)
            } catch (_: InterruptedException) {
                return
            } catch (error: Exception) {
                status("Hata: ${error.message ?: error.javaClass.simpleName}")
                Thread.sleep(500)
            }
        }
    }

    private fun same(a: Screen, b: Screen): Boolean {
        if (a.board != b.board || a.pieces.size != b.pieces.size) return false
        if (abs(a.left - b.left) > 2f || abs(a.top - b.top) > 2f ||
            abs(a.cell - b.cell) > 1.5f || abs(a.cellY - b.cellY) > 1.5f
        ) return false
        for (i in a.pieces.indices) {
            val p = a.pieces[i]
            val q = b.pieces[i]
            if (p.base != q.base || p.rows != q.rows || p.cols != q.cols ||
                abs(p.x0 - q.x0) > 3 || abs(p.y0 - q.y0) > 3
            ) return false
        }
        return true
    }

    /**
     * Re-plan after every accepted piece. The tray is re-read each time, so the
     * third move never relies on stale coordinates from the original screenshot.
     */
    private fun playRound(start: Screen) {
        var current = start
        var placedCount = 0
        val tap = TapService.instance ?: return
        expectFull = false

        while (placedCount < 3 && current.pieces.isNotEmpty()) {
            val plan = Solver.solve(current.board, current.pieces)
            val move = plan.firstOrNull()
            if (move == null) {
                status("Kalan parçalar için geçerli hamle yok\n${info()}")
                return
            }

            val piece = current.pieces.getOrNull(move.piece)
            if (piece == null) {
                status("Parça algılama uyuşmadı • Yeni kare bekleniyor")
                return
            }

            val expectedBoard = Solver.apply(current.board, piece, move.r, move.c)
            if (expectedBoard == null) {
                status("Geçersiz hamle engellendi • Tahta yeniden okunuyor")
                return
            }
            val expectedClears = Solver.lastCleared

            // Reject a bad board estimate before any gesture is sent to the screen.
            if (!validBoardGeometry(current) ||
                move.r !in 0..(8 - piece.rows) ||
                move.c !in 0..(8 - piece.cols)
            ) {
                status("Tahta sınırları doğrulanamadı • Hamle iptal edildi")
                return
            }

            // Grab the occupied cell closest to the piece bounding-box center.
            val centerX = (piece.x0 + piece.x1 + 1) / 2f
            val centerY = (piece.y0 + piece.y1 + 1) / 2f
            val cellW = (piece.x1 - piece.x0 + 1f) / piece.cols
            val cellH = (piece.y1 - piece.y0 + 1f) / piece.rows

            var grabX = centerX
            var grabY = centerY
            var nearest = Float.MAX_VALUE

            for (row in 0 until piece.rows) {
                for (col in 0 until piece.cols) {
                    if (!piece.cells[row][col]) continue
                    val x = piece.x0 + (col + 0.5f) * cellW
                    val y = piece.y0 + (row + 0.5f) * cellH
                    val distance = (x - centerX) * (x - centerX) +
                        (y - centerY) * (y - centerY)
                    if (distance < nearest) {
                        nearest = distance
                        grabX = x
                        grabY = y
                    }
                }
            }

            // Bias is learned from prior placements, but it may never move the
            // target outside the legal area for this piece's bounding box.
            val minTargetX = current.left + piece.cols * 0.5f * current.cell
            val maxTargetX = current.left + (8f - piece.cols * 0.5f) * current.cell
            val minTargetY = current.top + piece.rows * 0.5f * current.cellY
            val maxTargetY = current.top + (8f - piece.rows * 0.5f) * current.cellY

            val targetX = (
                current.left + (move.c + piece.cols / 2f) * current.cell +
                    biasX.coerceIn(-0.35f, 0.35f) * current.cell
                ).coerceIn(minTargetX, maxTargetX)
            val targetY = (
                current.top + (move.r + piece.rows / 2f) * current.cell +
                    biasY.coerceIn(-0.35f, 0.35f) * current.cellY
                ).coerceIn(minTargetY, maxTargetY)

            val dragResult = dragTo(tap, current, piece, grabX, grabY, targetX, targetY)
            if (dragResult < 0) {
                status("Sürükleme başarısız • Hamle durduruldu")
                return
            }
            lastMode = dragResult

            // Do not assume the move worked. Wait until the tray visibly loses exactly
            // one piece and two stable frames agree on the new board/tray.
            val next = readNextScreen(current, timeoutMs = 4500)
            if (next == null) {
                status("Parça tüketimi doğrulanamadı • Kalan hamleler güvenlik için durduruldu")
                return
            }

            val actualMatches = next.board == expectedBoard
            learn(current.board, piece, move.r, move.c, next.board)
            placedCount++

            dbg = if (actualMatches) {
                "Parça $placedCount yerleşti • Temizlenen çizgi: $expectedClears"
            } else {
                "Tahta farklı güncellendi • Gerçek tahta üzerinden yeniden hesaplanıyor"
            }
            status("✓ $dbg\n${info()}")

            // This is the critical correction: use the newly detected board and
            // newly detected remaining pieces for the next iteration.
            current = next
            Thread.sleep(if (expectedClears > 0) 90L else 60L)
        }

        rounds++
        expectFull = current.pieces.isEmpty()
        status(
            when {
                expectFull -> "Tepsi tamamlandı • Yeni parçalar bekleniyor\n${info()}"
                current.pieces.size == 3 -> "Yeni tepsi algılandı • Sıradaki tur hazır\n${info()}"
                else -> "Yerleştirilebilir parçalar bitti\n${info()}"
            }
        )
    }

    private fun validBoardGeometry(screen: Screen): Boolean {
        if (!screen.cell.isFinite() || !screen.cellY.isFinite() ||
            screen.cell < 2f || screen.cellY < 2f
        ) return false

        val right = screen.left + 8f * screen.cell
        val bottom = screen.top + 8f * screen.cellY
        val aspect = screen.cell / screen.cellY

        return screen.left >= 0f && screen.top >= 0f &&
            right <= cap.aw.toFloat() && bottom <= cap.ah.toFloat() &&
            aspect in 0.84f..1.16f &&
            screen.left + screen.cell * 4f > 0f &&
            screen.top + screen.cellY * 4f > 0f
    }

    private fun readNextScreen(before: Screen, timeoutMs: Long): Screen? {
        val deadline = now() + timeoutMs
        var previous: Screen? = null
        var stableSince = 0L

        while (now() < deadline) {
            val frame = cap.poll()
            val candidate = if (frame != null) Vision.analyze(frame) else null

            val boardChanged = candidate != null && candidate.board != before.board
            val trayLostOne = candidate != null && boardChanged &&
                candidate.pieces.size == before.pieces.size - 1

            // Block Blast can refill the tray immediately after its third piece.
            val trayRefilled = candidate != null && boardChanged &&
                before.pieces.size == 1 &&
                candidate.pieces.size == 3

            val consumedOne = candidate != null &&
                !candidate.banner &&
                (trayLostOne || trayRefilled)

            if (consumedOne && candidate != null) {
                val prev = previous
                if (prev != null && same(prev, candidate)) {
                    if (stableSince == 0L) stableSince = now()
                    if (now() - stableSince >= 120L) return candidate
                } else {
                    previous = candidate
                    stableSince = 0L
                }
            } else {
                previous = null
                stableSince = 0L
            }

            Thread.sleep(55)
        }

        return null
    }

    /**
     * Drag with closed-loop visual correction. The finger destination is always
     * clamped to the detected board interior; the board placement itself has
     * already been checked by Solver.apply().
     */
    /**
     * Closed-loop placement. The touch point is offset from the piece's bounding
     * box center by the exact grab position for THIS piece. All motion happens
     * in capture coordinates, then sx/sy are applied once at the gesture boundary.
     */
    private fun dragTo(
        tap: TapService,
        screen: Screen,
        piece: Piece,
        grabX: Float,
        grabY: Float,
        targetX: Float,
        targetY: Float
    ): Int {
        val firstFrame = cap.poll() ?: return -1
        val baseline = firstFrame.px.copyOf()
        val color = pieceColor(baseline, firstFrame.stride, piece)

        val pieceCenterX = (piece.x0 + piece.x1 + 1f) * 0.5f
        val pieceCenterY = (piece.y0 + piece.y1 + 1f) * 0.5f
        val grabOffsetX = grabX - pieceCenterX
        val grabOffsetY = grabY - pieceCenterY

        // Old calibration values can be stale after an app/game layout change.
        // They are therefore only a small residual, never a multi-cell shift.
        val residualX = offX.coerceIn(-0.25f, 0.25f) * screen.cell
        val residualY = offY.coerceIn(-0.25f, 0.25f) * screen.cellY

        val maxX = (cap.aw - 2).toFloat().coerceAtLeast(1f)
        val maxY = (cap.ah - 2).toFloat().coerceAtLeast(1f)
        var fingerX = (targetX + grabOffsetX + residualX).coerceIn(1f, maxX)
        var fingerY = (targetY + grabOffsetY + residualY).coerceIn(1f, maxY)

        val sourceX = grabX.coerceIn(1f, maxX) * cap.sx
        val sourceY = grabY.coerceIn(1f, maxY) * cap.sy

        if (!tap.holdStart(sourceX, sourceY, fingerX * cap.sx, fingerY * cap.sy, 130)) {
            tap.holdEnd()
            return -1
        }

        var lastFingerX = fingerX
        var lastFingerY = fingerY
        var lastPieceX = Float.NaN
        var lastPieceY = Float.NaN
        var converged = false

        try {
            for (iteration in 0 until 4) {
                val measurement = measure(screen, baseline, color)
                if (measurement == null) {
                    dbg = "Parça hareketi ölçülemedi • Hamle iptal edildi"
                    return -1
                }

                val errorX = targetX - measurement[0]
                val errorY = targetY - measurement[1]

                if (!lastPieceX.isNaN()) {
                    val deltaFingerX = fingerX - lastFingerX
                    val deltaFingerY = fingerY - lastFingerY

                    if (abs(deltaFingerX) > 0.25f * screen.cell) {
                        val gain = (measurement[0] - lastPieceX) / deltaFingerX
                        if (gain in 0.55f..1.8f) gainX = gain
                    }
                    if (abs(deltaFingerY) > 0.25f * screen.cellY) {
                        val gain = (measurement[1] - lastPieceY) / deltaFingerY
                        if (gain in 0.55f..1.8f) gainY = gain
                    }
                }

                dbg = "Hedef hizalanıyor • hata %.2f / %.2f".format(errorX, errorY)

                if (abs(errorX) <= 0.22f * screen.cell &&
                    abs(errorY) <= 0.22f * screen.cellY
                ) {
                    converged = true
                    offX = ((fingerX - (targetX + grabOffsetX)) / screen.cell)
                        .coerceIn(-0.25f, 0.25f)
                    offY = ((fingerY - (targetY + grabOffsetY)) / screen.cellY)
                        .coerceIn(-0.25f, 0.25f)
                    break
                }

                if (iteration == 3) break

                lastFingerX = fingerX
                lastFingerY = fingerY
                lastPieceX = measurement[0]
                lastPieceY = measurement[1]

                val correctionX = errorX / gainX.coerceIn(0.65f, 1.35f)
                val correctionY = errorY / gainY.coerceIn(0.65f, 1.35f)
                fingerX = (fingerX + correctionX).coerceIn(1f, maxX)
                fingerY = (fingerY + correctionY).coerceIn(1f, maxY)

                if (!tap.holdMove(fingerX * cap.sx, fingerY * cap.sy, 80)) {
                    dbg = "Sürükleme hareketi reddedildi • Hamle iptal edildi"
                    return -1
                }
            }
        } finally {
            // Never leave an accessibility gesture held, including early returns.
            tap.holdEnd()
        }

        if (!converged) {
            dbg = "Hedefe hizalanamadı • Parça bırakılmadı"
            return -1
        }

        save()
        return 2
    }

    private fun measure(screen: Screen, baseline: IntArray, color: Int): FloatArray? {
        var previous: FloatArray? = null

        // Two consecutive detections are enough; avoid the old 7-frame x 6-loop wait.
        for (sample in 0 until 3) {
            val frame = cap.poll()
            if (frame != null) {
                val current = findPiece(frame, baseline, color, screen)
                if (current != null) {
                    val prev = previous
                    if (prev != null &&
                        abs(current[0] - prev[0]) < 3f &&
                        abs(current[1] - prev[1]) < 3f &&
                        abs(current[2] - prev[2]) < 5f &&
                        abs(current[3] - prev[3]) < 5f
                    ) return current
                    previous = current
                } else {
                    previous = null
                }
            }

            if (sample < 2) Thread.sleep(28)
        }

        return null
    }

    /** Finds the dragged piece only inside the board region, not elsewhere on screen. */
    private fun findPiece(
        frame: Frame,
        baseline: IntArray,
        color: Int,
        screen: Screen
    ): FloatArray? {
        val width = frame.w
        val stride = frame.stride
        val xStart = max(0, (screen.left - 0.75f * screen.cell).toInt())
        val xEnd = min(width - 1, (screen.left + 8.75f * screen.cell).toInt())
        val yStart = max(0, (screen.top - 0.75f * screen.cellY).toInt())
        val yEnd = min(frame.h - 1, (screen.top + 8.75f * screen.cellY).toInt())

        val columnCounts = IntArray(width)
        val rowCounts = IntArray(frame.h)
        var changedPixels = 0

        var y = yStart
        while (y <= yEnd) {
            var x = xStart
            while (x <= xEnd) {
                val pixel = frame.px[y * stride + x]
                if (Vision.l1(pixel, color) < 60 &&
                    Vision.l1(pixel, baseline[y * stride + x]) > 60
                ) {
                    columnCounts[x]++
                    rowCounts[y]++
                    changedPixels++
                }
                x += 2
            }
            y += 2
        }

        if (changedPixels < 40) return null

        var minX = xStart
        while (minX <= xEnd && columnCounts[minX] < 3) minX++
        var maxX = xEnd
        while (maxX >= xStart && columnCounts[maxX] < 3) maxX--
        var minY = yStart
        while (minY <= yEnd && rowCounts[minY] < 3) minY++
        var maxY = yEnd
        while (maxY >= yStart && rowCounts[maxY] < 3) maxY--

        if (maxX <= minX || maxY <= minY) return null
        if (maxX - minX + 1 > 6.5f * screen.cell ||
            maxY - minY + 1 > 6.5f * screen.cellY
        ) return null

        return floatArrayOf(
            (minX + maxX) / 2f,
            (minY + maxY) / 2f,
            maxX - minX + 1f,
            maxY - minY + 1f
        )
    }

    private fun pieceColor(pixels: IntArray, stride: Int, piece: Piece): Int {
        var red = 0
        var green = 0
        var blue = 0
        var count = 0

        val cellW = (piece.x1 - piece.x0 + 1f) / piece.cols
        val cellH = (piece.y1 - piece.y0 + 1f) / piece.rows

        for (row in 0 until piece.rows) {
            for (col in 0 until piece.cols) {
                if (!piece.cells[row][col]) continue
                val centerX = (piece.x0 + (col + 0.5f) * cellW).toInt()
                val centerY = (piece.y0 + (row + 0.5f) * cellH).toInt()

                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val x = (centerX + dx).coerceIn(0, cap.aw - 1)
                        val y = (centerY + dy).coerceIn(0, cap.ah - 1)
                        val pixel = pixels[y * stride + x]
                        red += (pixel shr 16) and 255
                        green += (pixel shr 8) and 255
                        blue += pixel and 255
                        count++
                    }
                }
            }
        }

        if (count == 0) return 0
        return ((red / count) shl 16) or ((green / count) shl 8) or (blue / count)
    }

    private fun step(delta: Int): Float =
        if (abs(delta) >= 2) delta.toFloat() else delta * 0.5f

    /** Compare the predicted board with the real board and adjust touch calibration. */
    private fun learn(before: Long, piece: Piece, row: Int, col: Int, actual: Long): Boolean {
        val expected = Solver.apply(before, piece, row, col)
        if (expected != null && expected == actual) {
            okStreak++
            unchanged = 0
            if (okStreak >= 3) calibrated = true
            save()
            return true
        }

        calibrated = false
        okStreak = 0

        if (actual == before) {
            unchanged++
            if (lastMode >= 1) {
                val index = (unchanged % (biasGuesses.size / 2)) * 2
                biasX = biasGuesses[index]
                biasY = biasGuesses[index + 1]
            } else {
                offY = guesses[unchanged % guesses.size]
                offX = 0f
            }
            save()
            return false
        }

        var bestRowDelta = 0
        var bestColDelta = 0
        var found = false

        for (rowDelta in -4..4) {
            for (colDelta in -4..4) {
                if (rowDelta == 0 && colDelta == 0) continue
                val candidate = Solver.apply(
                    before, piece, row + rowDelta, col + colDelta
                ) ?: continue

                if (candidate == actual &&
                    (!found || abs(rowDelta) + abs(colDelta) <
                        abs(bestRowDelta) + abs(bestColDelta))
                ) {
                    bestRowDelta = rowDelta
                    bestColDelta = colDelta
                    found = true
                }
            }
        }

        if (found) {
            if (lastMode >= 1) {
                biasY = (biasY - step(bestRowDelta)).coerceIn(-2f, 2f)
                biasX = (biasX - step(bestColDelta)).coerceIn(-2f, 2f)
            } else {
                offY = (offY - step(bestRowDelta)).coerceIn(-3f, 3f)
                offX = (offX - step(bestColDelta)).coerceIn(-3f, 3f)
            }
            save()
        }

        return false
    }

    private fun save() {
        prefs.edit()
            .putFloat("fx", offX)
            .putFloat("fy", offY)
            .putFloat("bx", biasX)
            .putFloat("by", biasY)
            .putFloat("gx", gainX)
            .putFloat("gy", gainY)
            .apply()
    }
}
