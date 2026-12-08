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
                    if (now() - fullWait < 2500) {
                        Thread.sleep(80)
                        continue
                    }
                }

                Thread.sleep(110)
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
            val minTargetY = current.top + piece.rows * 0.5f * current.cell
            val maxTargetY = current.top + (8f - piece.rows * 0.5f) * current.cell

            val targetX = (
                current.left + (move.c + piece.cols / 2f) * current.cell +
                    biasX.coerceIn(-1.5f, 1.5f) * current.cell
                ).coerceIn(minTargetX, maxTargetX)
            val targetY = (
                current.top + (move.r + piece.rows / 2f) * current.cell +
                    biasY.coerceIn(-1.5f, 1.5f) * current.cell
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
            Thread.sleep(if (expectedClears > 0) 240L else 140L)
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
        if (!screen.cell.isFinite() || screen.cell <= 0f) return false
        val right = screen.left + 8f * screen.cell
        val bottom = screen.top + 8f * screen.cell
        return screen.left >= 0f && screen.top >= 0f &&
            right <= cap.aw.toFloat() && bottom <= cap.ah.toFloat()
    }

    private fun readNextScreen(before: Screen, timeoutMs: Long): Screen? {
        val deadline = now() + timeoutMs
        var previous: Screen? = null
        var stableSince = 0L

        while (now() < deadline) {
            val frame = cap.poll()
            val candidate = if (frame != null) Vision.analyze(frame) else null

            val trayLostOne = candidate != null &&
                candidate.pieces.size == before.pieces.size - 1

            // Block Blast can refill the tray immediately after its third piece.
            // Accept a stable 1 -> 3 transition only when the board also changed.
            val trayRefilled = candidate != null &&
                before.pieces.size == 1 &&
                candidate.pieces.size == 3 &&
                candidate.board != before.board

            val consumedOne = candidate != null &&
                !candidate.banner &&
                (trayLostOne || trayRefilled)

            if (consumedOne && candidate != null) {
                val prev = previous
                if (prev != null && same(prev, candidate)) {
                    if (stableSince == 0L) stableSince = now()
                    if (now() - stableSince >= 180L) return candidate
                } else {
                    previous = candidate
                    stableSince = 0L
                }
            } else {
                previous = null
                stableSince = 0L
            }

            Thread.sleep(90)
        }

        return null
    }

    /**
     * Drag with closed-loop visual correction. The finger destination is always
     * clamped to the detected board interior; the board placement itself has
     * already been checked by Solver.apply().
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
        val cell = screen.cell

        val safeMinX = (screen.left + 0.20f * cell).coerceIn(0f, (cap.aw - 1).toFloat())
        val safeMaxX = (screen.left + 7.80f * cell).coerceIn(safeMinX, (cap.aw - 1).toFloat())
        val safeMinY = (screen.top + 0.20f * cell).coerceIn(0f, (cap.ah - 1).toFloat())
        val safeMaxY = (screen.top + 7.80f * cell).coerceIn(safeMinY, (cap.ah - 1).toFloat())

        var fingerX = (targetX + offX * cell).coerceIn(safeMinX, safeMaxX)
        var fingerY = (targetY + offY * cell).coerceIn(safeMinY, safeMaxY)

        val sourceX = (grabX * cap.sx).coerceIn(0f, (cap.aw * cap.sx - 1f).coerceAtLeast(0f))
        val sourceY = (grabY * cap.sy).coerceIn(0f, (cap.ah * cap.sy - 1f).coerceAtLeast(0f))

        if (!tap.holdStart(sourceX, sourceY, fingerX * cap.sx, fingerY * cap.sy, 160)) {
            tap.holdEnd()
            return -1
        }

        var lastFingerX = fingerX
        var lastFingerY = fingerY
        var lastPieceX = Float.NaN
        var lastPieceY = Float.NaN
        var measured = false
        var converged = false

        for (iteration in 0 until 6) {
            val measurement = measure(screen, baseline, color) ?: break
            measured = true

            val errorX = targetX - measurement[0]
            val errorY = targetY - measurement[1]

            if (!lastPieceX.isNaN()) {
                val deltaFingerX = fingerX - lastFingerX
                val deltaFingerY = fingerY - lastFingerY

                if (abs(deltaFingerX) > 0.3f * cell) {
                    val gain = (measurement[0] - lastPieceX) / deltaFingerX
                    if (gain in 0.3f..4f) gainX = gain
                }
                if (abs(deltaFingerY) > 0.3f * cell) {
                    val gain = (measurement[1] - lastPieceY) / deltaFingerY
                    if (gain in 0.3f..4f) gainY = gain
                }
            }

            dbg = "Hedef (%.1f, %.1f) • Kazanç (%.2f, %.2f)".format(
                measurement[0], measurement[1], gainX, gainY
            )

            if (abs(errorX) < 0.18f * cell && abs(errorY) < 0.18f * cell) {
                converged = true
                break
            }

            lastFingerX = fingerX
            lastFingerY = fingerY
            lastPieceX = measurement[0]
            lastPieceY = measurement[1]

            fingerX = (fingerX + errorX / gainX).coerceIn(safeMinX, safeMaxX)
            fingerY = (fingerY + errorY / gainY).coerceIn(safeMinY, safeMaxY)

            if (!tap.holdMove(fingerX * cap.sx, fingerY * cap.sy, 120)) break
        }

        if (measured) {
            offX = ((fingerX - targetX) / cell).coerceIn(-3f, 3f)
            offY = ((fingerY - targetY) / cell).coerceIn(-3f, 3f)
        } else {
            dbg = "Görsel ölçüm alınamadı • Yerleşim ekrandan doğrulanacak"
        }

        tap.holdEnd()
        return if (!measured) 0 else if (converged) 2 else 1
    }

    private fun measure(screen: Screen, baseline: IntArray, color: Int): FloatArray? {
        var previous: FloatArray? = null

        repeat(7) {
            Thread.sleep(65)
            val frame = cap.poll() ?: return@repeat
            val current = findPiece(frame, baseline, color, screen)
            if (current != null) {
                val prev = previous
                if (prev != null && abs(current[0] - prev[0]) < 2f &&
                    abs(current[1] - prev[1]) < 2f
                ) return current
                previous = current
            } else {
                previous = null
            }
        }

        return previous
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
        val xStart = max(0, (screen.left - 0.35f * screen.cell).toInt())
        val xEnd = min(width - 1, (screen.left + 8.35f * screen.cell).toInt())
        val yStart = max(0, (screen.top - 0.35f * screen.cell).toInt())
        val yEnd = min(frame.h - 1, (screen.top + 8.35f * screen.cell).toInt())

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
            maxY - minY + 1 > 6.5f * screen.cell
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
