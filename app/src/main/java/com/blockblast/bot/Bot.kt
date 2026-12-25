package com.blockblast.bot

import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Screen-driven controller. It plans one placement, executes it, then reads the board back. */
class Bot(
    private val capture: Capture,
    private val prefs: SharedPreferences,
    private val status: (String) -> Unit
) {
    private var biasX = prefs.getFloat("bx", 0f).coerceIn(-0.45f, 0.45f)
    private var biasY = prefs.getFloat("by", 0f).coerceIn(-0.45f, 0.45f)
    private var gainX = prefs.getFloat("gx2", 1.15f).coerceIn(0.7f, 3.0f)
    private var gainY = prefs.getFloat("gy2", 1.35f).coerceIn(0.7f, 3.0f)
    private var liftX = prefs.getFloat("lx2", 0f).coerceIn(-3.5f, 3.5f)
    private var liftY = prefs.getFloat("ly2", -1.2f).coerceIn(-3.5f, 3.5f)
    private var hasGainX = prefs.getBoolean("cal2x", false)
    private var hasGainY = prefs.getBoolean("cal2y", false)
    private var rounds = 0
    private var batchRemaining = 0
    private var partialTrayFrames = 0
    private var lastPartialCount = 0
    private var noBoardFrames = 0
    private var lastRestart = 0L
    private var failedMoves = 0

    fun loop(alive: () -> Boolean) {
        while (alive()) {
            try {
                val tap = TapService.instance
                if (tap == null) {
                    status("Erişilebilirlik servisini aç")
                    Thread.sleep(700)
                    continue
                }

                val first = capture.poll()
                if (first == null) { Thread.sleep(70); continue }
                val screen = Vision.analyze(first)
                if (screen == null) {
                    noBoardFrames++
                    status("Tahta aranıyor…")
                    maybeRestart(first, tap)
                    Thread.sleep(220)
                    continue
                }
                noBoardFrames = 0
                if (screen.banner) {
                    status("Oyun sonu ekranı algılandı")
                    noBoardFrames = 3
                    maybeRestart(first, tap)
                    Thread.sleep(350)
                    continue
                }

                if (screen.pieces.isEmpty()) {
                    batchRemaining = 0
                    partialTrayFrames = 0
                    lastPartialCount = 0
                    status("Yeni parçalar bekleniyor")
                    Thread.sleep(80)
                    continue
                }
                if (batchRemaining == 0) {
                    if (screen.pieces.size < 3) {
                        if (screen.pieces.size == lastPartialCount) partialTrayFrames++ else {
                            lastPartialCount = screen.pieces.size
                            partialTrayFrames = 1
                        }
                        if (partialTrayFrames < 2) {
                            status("Yeni parçalar bekleniyor (${screen.pieces.size}/3)")
                            Thread.sleep(70)
                            continue
                        }
                    }
                    partialTrayFrames = 0
                    lastPartialCount = 0
                    batchRemaining = screen.pieces.size
                    rounds++
                }

                // Short stabilization check against moving animations and transient pixel noise.
                Thread.sleep(45)
                val second = capture.poll() ?: continue
                val stable = Vision.analyze(second) ?: continue
                if (!same(screen, stable)) continue

                val plan = Solver.solve(stable.board, stable.pieces)
                if (plan.isEmpty()) {
                    status("Geçerli hamle yok · tahta dolmaya yakın")
                    Thread.sleep(350)
                    continue
                }
                if (playOne(stable, plan.first(), tap)) {
                    failedMoves = 0
                } else {
                    failedMoves++
                    if (failedMoves >= 4) {
                        status("4 hamle doğrulanamadı; bot güvenli biçimde durdu")
                        return
                    }
                    Thread.sleep(160)
                }
            } catch (_: InterruptedException) {
                return
            } catch (e: Exception) {
                status("Bot durakladı: ${e.message ?: "bilinmeyen hata"}")
                Thread.sleep(350)
            }
        }
    }

    private fun maybeRestart(frame: Frame, tap: TapService) {
        if (noBoardFrames < 3 || System.currentTimeMillis() - lastRestart < 8000) return
        val point = Vision.findPlay(frame) ?: return
        Thread.sleep(100)
        val next = capture.poll() ?: return
        val confirm = Vision.findPlay(next) ?: return
        if (abs(point[0] - confirm[0]) > 12f || abs(point[1] - confirm[1]) > 12f) return
        if (tap.tap(point[0] * capture.sx, point[1] * capture.sy)) {
            lastRestart = System.currentTimeMillis()
            batchRemaining = 0
            status("Yeni oyun açılıyor")
            Thread.sleep(1200)
        }
    }

    private fun same(a: Screen, b: Screen): Boolean {
        if (a.board != b.board || a.pieces.size != b.pieces.size) return false
        if (abs(a.left - b.left) > 2f || abs(a.top - b.top) > 2f || abs(a.cell - b.cell) > 1.5f) return false
        for (i in a.pieces.indices) {
            val p = a.pieces[i]; val q = b.pieces[i]
            if (p.base != q.base || p.rows != q.rows || p.cols != q.cols ||
                abs(p.x0 - q.x0) > 3 || abs(p.y0 - q.y0) > 3) return false
        }
        return true
    }

    private fun playOne(screen: Screen, move: Move, tap: TapService): Boolean {
        val piece = screen.pieces.getOrNull(move.piece) ?: return false
        val expected = Solver.apply(screen.board, piece, move.r, move.c) ?: return false
        val cleared = Solver.lastCleared
        val grip = gripPoint(piece) ?: run { status("Parçanın tutma noktası bulunamadı"); return false }
        val targetX = screen.left + (move.c + piece.cols / 2f + biasX) * screen.cell
        val targetY = screen.top + (move.r + piece.rows / 2f + biasY) * screen.cell
        if (!dragTo(tap, screen, piece, grip[0], grip[1], targetX, targetY)) {
            status("Sürükleme tamamlanamadı; hamle durduruldu")
            return false
        }

        val actual = readStableBoard(3500)
        if (actual == null) {
            status("Tahta değişimi okunamadı; yeni hamle yapılmadı")
            return false
        }
        if (actual != expected) {
            if (actual == screen.board) {
                status("Parça geri döndü; tekrar denenecek")
                return false
            }
            // Board changed (e.g. slight offset or line-clear animation); nudge bias gently and keep playing.
            learnSmallOffset(screen.board, piece, move.r, move.c, actual)
            batchRemaining = max(0, batchRemaining - 1)
            status("✓ Hamle yapıldı (farklı oturdu) · tur $rounds")
            return true
        }

        batchRemaining = max(0, batchRemaining - 1)
        status("✓ Hamle doğrulandı · ${if (cleared > 0) "$cleared çizgi temizlendi" else "tur $rounds"}")
        return true
    }

    private fun gripPoint(piece: Piece): FloatArray? {
        val boxCenterX = (piece.x0 + piece.x1 + 1) / 2f
        val boxCenterY = (piece.y0 + piece.y1 + 1) / 2f
        val tileW = (piece.x1 - piece.x0 + 1f) / piece.cols
        val tileH = (piece.y1 - piece.y0 + 1f) / piece.rows
        var best = Float.POSITIVE_INFINITY
        var point: FloatArray? = null
        for (r in 0 until piece.rows) for (c in 0 until piece.cols) {
            if (!piece.cells[r][c]) continue
            val x = piece.x0 + (c + 0.5f) * tileW
            val y = piece.y0 + (r + 0.5f) * tileH
            val d = (x - boxCenterX) * (x - boxCenterX) + (y - boxCenterY) * (y - boxCenterY)
            if (d < best) { best = d; point = floatArrayOf(x, y) }
        }
        return point
    }

    /**
     * Moves the finger using an online-calibrated affine drag model:
     *   sprite = grip + (finger - grip) * gain + lift * cell
     * When uncalibrated, starts with a short safe upward probe so accelerated drags
     * never shoot the piece off-screen before we measure it.
     */
    private fun dragTo(
        tap: TapService,
        screen: Screen,
        piece: Piece,
        gripX: Float,
        gripY: Float,
        targetX: Float,
        targetY: Float
    ): Boolean {
        val before = capture.poll() ?: return false
        val baseline = before.px.copyOf()
        val color = pieceColor(baseline, before.stride, before.w, before.h, piece)
        val calibrated = hasGainX && hasGainY
        val margin = 18f
        val maxW = (capture.aw - 1 - margin).coerceAtLeast(margin)
        val maxH = (capture.ah - 1 - margin).coerceAtLeast(margin)

        // Start with a short safe upward probe when uncalibrated so the piece stays visible.
        val rawStartX = if (calibrated) {
            gripX + (targetX - gripX - liftX * screen.cell) / gainX
        } else {
            gripX + ((targetX - gripX) * 0.25f).coerceIn(-screen.cell * 1.4f, screen.cell * 1.4f)
        }
        val rawStartY = if (calibrated) {
            gripY + (targetY - gripY - liftY * screen.cell) / gainY
        } else {
            gripY - screen.cell * 1.8f
        }
        val fingerX = rawStartX.coerceIn(margin, maxW)
        val fingerY = rawStartY.coerceIn(margin, maxH)
        val startMs = if (calibrated) 130L else 160L
        if (!tap.holdStart(gripX * capture.sx, gripY * capture.sy, fingerX * capture.sx, fingerY * capture.sy, startMs)) {
            tap.holdEnd()
            return false
        }

        var ok = false
        try {
            var fx = fingerX; var fy = fingerY
            var prevFx = Float.NaN; var prevFy = Float.NaN
            var prevSx = Float.NaN; var prevSy = Float.NaN
            var missedCount = 0

            val maxAttempts = 5
            for (attempt in 0..maxAttempts) {
                Thread.sleep(45)
                val frame = capture.poll() ?: continue
                val measured = findMovingPiece(frame, baseline, color, screen, wide = missedCount > 0)
                if (measured == null) {
                    missedCount++
                    // If we lost sight of the piece (e.g. overshoot), pull finger gently back toward board center.
                    if (missedCount >= 2 && attempt < maxAttempts) {
                        val safeX = (fx + (screen.left + 4f * screen.cell - fx) * 0.35f).coerceIn(margin, maxW)
                        val safeY = (fy + (gripY - screen.cell * 2.0f - fy) * 0.35f).coerceIn(margin, maxH)
                        fx = safeX; fy = safeY
                        if (!tap.holdMove(fx * capture.sx, fy * capture.sy, 60)) break
                    }
                    continue
                }
                missedCount = 0

                // Online secant estimate of the game's drag acceleration/gain.
                if (!prevFx.isNaN()) {
                    val dfx = fx - prevFx
                    val dfy = fy - prevFy
                    if (abs(dfx) >= screen.cell * 0.32f) {
                        val mgx = (measured[0] - prevSx) / dfx
                        if (mgx in 0.7f..3.0f) {
                            gainX = if (hasGainX) gainX * 0.45f + mgx * 0.55f else mgx
                            gainX = gainX.coerceIn(0.7f, 3.0f)
                            hasGainX = true
                        }
                    }
                    if (abs(dfy) >= screen.cell * 0.32f) {
                        val mgy = (measured[1] - prevSy) / dfy
                        if (mgy in 0.7f..3.0f) {
                            gainY = if (hasGainY) gainY * 0.45f + mgy * 0.55f else mgy
                            gainY = gainY.coerceIn(0.7f, 3.0f)
                            hasGainY = true
                        }
                    }
                }
                // Update constant lift offset using current gain estimate.
                val obsLiftX = ((measured[0] - gripX - (fx - gripX) * gainX) / screen.cell).coerceIn(-3.5f, 3.5f)
                val obsLiftY = ((measured[1] - gripY - (fy - gripY) * gainY) / screen.cell).coerceIn(-3.5f, 3.5f)
                liftX = (liftX * 0.5f + obsLiftX * 0.5f).coerceIn(-3.5f, 3.5f)
                liftY = (liftY * 0.5f + obsLiftY * 0.5f).coerceIn(-3.5f, 3.5f)

                prevFx = fx; prevFy = fy
                prevSx = measured[0]; prevSy = measured[1]

                val errorX = targetX - measured[0]
                val errorY = targetY - measured[1]
                // Drop immediately as soon as the piece is decisively inside the target cell.
                if (abs(errorX) < screen.cell * 0.40f && abs(errorY) < screen.cell * 0.40f) {
                    ok = true
                    break
                }
                if (attempt == maxAttempts) {
                    if (abs(errorX) < screen.cell * 0.48f && abs(errorY) < screen.cell * 0.48f) {
                        ok = true
                    }
                    break
                }

                // Move finger inversely proportional to measured gain, with safe step clamping.
                val maxStep = if (hasGainX && hasGainY) screen.cell * 5.0f else screen.cell * 2.4f
                val stepX = ((errorX / gainX) * 0.90f).coerceIn(-maxStep, maxStep)
                val stepY = ((errorY / gainY) * 0.90f).coerceIn(-maxStep, maxStep)
                fx = (fx + stepX).coerceIn(margin, maxW)
                fy = (fy + stepY).coerceIn(margin, maxH)
                if (!tap.holdMove(fx * capture.sx, fy * capture.sy, 55)) break
            }

            if (hasGainX || hasGainY || !prevSx.isNaN()) {
                prefs.edit()
                    .putFloat("gx2", gainX)
                    .putFloat("gy2", gainY)
                    .putFloat("lx2", liftX)
                    .putFloat("ly2", liftY)
                    .putBoolean("cal2x", hasGainX)
                    .putBoolean("cal2y", hasGainY)
                    .apply()
            }
        } finally {
            tap.holdEnd()
        }
        return ok
    }

    private fun lum(c: Int): Int =
        (((c shr 16) and 255) * 3 + ((c shr 8) and 255) * 6 + (c and 255)) / 10

    private fun findMovingPiece(
        frame: Frame,
        base: IntArray,
        color: Int,
        screen: Screen,
        wide: Boolean = false
    ): FloatArray? {
        val left = if (wide) 0 else max(0, (screen.left - 2.5f * screen.cell).toInt())
        val right = if (wide) frame.w - 1 else min(frame.w - 1, (screen.left + 10.5f * screen.cell).toInt())
        val top = if (wide) 0 else max(0, (screen.top - 3.5f * screen.cell).toInt())
        val bottom = if (wide) frame.h - 1 else min(frame.h - 1, (screen.top + 12.5f * screen.cell).toInt())
        val minLum = lum(color) - 48
        val columns = IntArray(frame.w)
        val rows = IntArray(frame.h)
        var count = 0
        var y = top
        while (y <= bottom) {
            val rowOff = y * frame.stride
            var x = left
            while (x <= right) {
                val idx = rowOff + x
                val p = frame.px[idx]
                if (Vision.l1(p, color) < 72 && Vision.l1(p, base[idx]) > 46 && lum(p) >= minLum) {
                    columns[x]++; rows[y]++; count++
                }
                x += 2
            }
            y += 2
        }
        if (count < 20) return null
        val xBand = strongestBand(columns, left, right, max(6, (screen.cell * 0.45f).toInt())) ?: return null
        val yBand = strongestBand(rows, top, bottom, max(6, (screen.cell * 0.45f).toInt())) ?: return null
        if (xBand[1] - xBand[0] > screen.cell * 6.5f || yBand[1] - yBand[0] > screen.cell * 6.5f) return null
        return floatArrayOf((xBand[0] + xBand[1]) / 2f, (yBand[0] + yBand[1]) / 2f)
    }

    /** Return [start, end] of the highest-mass contiguous active band, ignoring isolated sparkle/shadow noise. */
    private fun strongestBand(hist: IntArray, from: Int, to: Int, maxGap: Int): IntArray? {
        var bestSum = 0
        var best0 = -1
        var best1 = -1
        var curSum = 0
        var cur0 = -1
        var last = -1
        for (i in from..to) {
            if (hist[i] >= 2) {
                if (cur0 < 0) {
                    cur0 = i; curSum = hist[i]
                } else if (i - last > maxGap) {
                    if (curSum > bestSum) { bestSum = curSum; best0 = cur0; best1 = last }
                    cur0 = i; curSum = hist[i]
                } else {
                    curSum += hist[i]
                }
                last = i
            }
        }
        if (cur0 >= 0 && curSum > bestSum) { bestSum = curSum; best0 = cur0; best1 = last }
        return if (best0 >= 0) intArrayOf(best0, best1) else null
    }

    private fun pieceColor(px: IntArray, stride: Int, w: Int, h: Int, piece: Piece): Int {
        var r = 0; var g = 0; var b = 0; var n = 0
        val tileW = (piece.x1 - piece.x0 + 1f) / piece.cols
        val tileH = (piece.y1 - piece.y0 + 1f) / piece.rows
        for (row in 0 until piece.rows) for (col in 0 until piece.cols) {
            if (!piece.cells[row][col]) continue
            val x = (piece.x0 + (col + 0.5f) * tileW).toInt()
            val y = (piece.y0 + (row + 0.5f) * tileH).toInt()
            for (dy in -2..2) {
                val py = (y + dy).coerceIn(0, h - 1)
                for (dx in -2..2) {
                    val sx = (x + dx).coerceIn(0, w - 1)
                    val p = px[py * stride + sx]
                    r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255; n++
                }
            }
        }
        if (n == 0) return 0
        return ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
    }

    private fun readStableBoard(timeoutMs: Long): Long? {
        val until = System.currentTimeMillis() + timeoutMs
        var previous: Long? = null
        while (System.currentTimeMillis() < until) {
            val frame = capture.poll()
            val screen = if (frame == null) null else Vision.analyze(frame)
            if (screen != null && !screen.banner) {
                if (previous == screen.board) return screen.board
                previous = screen.board
            } else previous = null
            Thread.sleep(45)
        }
        return null
    }

    /** Nudge bias gently when the observed board proves a nearby miss. */
    private fun learnSmallOffset(board: Long, piece: Piece, row: Int, column: Int, actual: Long) {
        for (dr in -2..2) for (dc in -2..2) {
            if (dr == 0 && dc == 0) continue
            val shifted = Solver.apply(board, piece, row + dr, column + dc)
            if (shifted == actual) {
                biasY = (biasY - dr * 0.25f).coerceIn(-0.45f, 0.45f)
                biasX = (biasX - dc * 0.25f).coerceIn(-0.45f, 0.45f)
                prefs.edit().putFloat("bx", biasX).putFloat("by", biasY).apply()
                return
            }
        }
    }
}
