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
    private var biasX = prefs.getFloat("bx", 0f).coerceIn(-1.5f, 1.5f)
    private var biasY = prefs.getFloat("by", 0f).coerceIn(-1.5f, 1.5f)
    private var liftX = prefs.getFloat("lx", 0f).coerceIn(-3.5f, 3.5f)
    private var liftY = prefs.getFloat("ly", 0f).coerceIn(-3.5f, 3.5f)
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
                    Thread.sleep(180)
                    continue
                }
                if (batchRemaining == 0) {
                    if (screen.pieces.size < 3) {
                        if (screen.pieces.size == lastPartialCount) partialTrayFrames++ else {
                            lastPartialCount = screen.pieces.size
                            partialTrayFrames = 1
                        }
                        if (partialTrayFrames < 6) {
                            status("Yeni parçalar bekleniyor (${screen.pieces.size}/3)")
                            Thread.sleep(180)
                            continue
                        }
                    }
                    partialTrayFrames = 0
                    lastPartialCount = 0
                    batchRemaining = screen.pieces.size
                    rounds++
                }

                // Ignore moving animations and transient pixel noise.
                Thread.sleep(110)
                val second = capture.poll() ?: continue
                val stable = Vision.analyze(second) ?: continue
                if (!same(screen, stable)) continue

                val plan = Solver.solve(stable.board, stable.pieces)
                if (plan.isEmpty()) {
                    status("Geçerli hamle yok · tahta dolmaya yakın")
                    Thread.sleep(500)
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
                    Thread.sleep(380)
                }
            } catch (_: InterruptedException) {
                return
            } catch (e: Exception) {
                status("Bot durakladı: ${e.message ?: "bilinmeyen hata"}")
                Thread.sleep(500)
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
            } else {
                learnSmallOffset(screen.board, piece, move.r, move.c, actual)
                status("Bırakma doğrulanmadı; sonraki hamle bekletildi")
            }
            return false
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

    /** Moves the finger, measures the visible piece while held, then releases at the target. */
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
        // Apply previously learned finger-to-sprite drag lift so we start close to target.
        val fingerX = (targetX - liftX * screen.cell).coerceIn(0f, (capture.aw - 1).toFloat())
        val fingerY = (targetY - liftY * screen.cell).coerceIn(0f, (capture.ah - 1).toFloat())
        if (!tap.holdStart(gripX * capture.sx, gripY * capture.sy, fingerX * capture.sx, fingerY * capture.sy, 220)) {
            tap.holdEnd()
            return false
        }

        var ok = false
        try {
            var fx = fingerX; var fy = fingerY
            var errorX = 0f; var errorY = 0f
            var lastMeasured: FloatArray? = null
            for (attempt in 0..5) {
                Thread.sleep(90)
                val frame = capture.poll() ?: continue
                val measured = findMovingPiece(frame, baseline, color, screen) ?: continue
                lastMeasured = measured
                // measured is already the center of the lifted sprite on screen.
                errorX = targetX - measured[0]
                errorY = targetY - measured[1]
                if (abs(errorX) < screen.cell * 0.22f && abs(errorY) < screen.cell * 0.22f) {
                    ok = true
                    break
                }
                if (attempt == 5) break
                fx = (fx + errorX * 0.85f).coerceIn(0f, (capture.aw - 1).toFloat())
                fy = (fy + errorY * 0.85f).coerceIn(0f, (capture.ah - 1).toFloat())
                if (!tap.holdMove(fx * capture.sx, fy * capture.sy, 90)) break
            }
            // Gently learn the visual lift offset between the finger and the lifted piece
            // using the fx/fy that produced lastMeasured (before any final micro-correction).
            if (lastMeasured != null) {
                val obsLiftX = ((lastMeasured[0] - fx) / screen.cell).coerceIn(-3.5f, 3.5f)
                val obsLiftY = ((lastMeasured[1] - fy) / screen.cell).coerceIn(-3.5f, 3.5f)
                liftX = (liftX * 0.5f + obsLiftX * 0.5f).coerceIn(-3.5f, 3.5f)
                liftY = (liftY * 0.5f + obsLiftY * 0.5f).coerceIn(-3.5f, 3.5f)
                prefs.edit().putFloat("lx", liftX).putFloat("ly", liftY).apply()
            }
            if (ok && (abs(errorX) > 1f || abs(errorY) > 1f)) {
                fx = (fx + errorX).coerceIn(0f, (capture.aw - 1).toFloat())
                fy = (fy + errorY).coerceIn(0f, (capture.ah - 1).toFloat())
                tap.holdMove(fx * capture.sx, fy * capture.sy, 65)
            }
        } finally {
            tap.holdEnd()
        }
        return ok
    }

    private fun lum(c: Int): Int =
        (((c shr 16) and 255) * 3 + ((c shr 8) and 255) * 6 + (c and 255)) / 10

    private fun findMovingPiece(frame: Frame, base: IntArray, color: Int, screen: Screen): FloatArray? {
        val left = max(0, (screen.left - 2f * screen.cell).toInt())
        val right = min(frame.w - 1, (screen.left + 10f * screen.cell).toInt())
        val top = max(0, (screen.top - 3f * screen.cell).toInt())
        val bottom = min(frame.h - 1, (screen.top + 11f * screen.cell).toInt())
        val minLum = lum(color) - 45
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
                if (Vision.l1(p, color) < 68 && Vision.l1(p, base[idx]) > 48 && lum(p) >= minLum) {
                    columns[x]++; rows[y]++; count++
                }
                x += 2
            }
            y += 2
        }
        if (count < 24) return null
        var x0 = -1; var x1 = -1
        for (x in left..right) {
            if (columns[x] >= 2) { if (x0 < 0) x0 = x; x1 = x }
        }
        var y0 = -1; var y1 = -1
        for (ry in top..bottom) {
            if (rows[ry] >= 2) { if (y0 < 0) y0 = ry; y1 = ry }
        }
        if (x0 < 0 || y0 < 0) return null
        if (x1 - x0 > screen.cell * 6.5f || y1 - y0 > screen.cell * 6.5f) return null
        return floatArrayOf((x0 + x1) / 2f, (y0 + y1) / 2f)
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
            Thread.sleep(90)
        }
        return null
    }

    /** Learn a small persistent correction only when the observed board proves a nearby miss. */
    private fun learnSmallOffset(board: Long, piece: Piece, row: Int, column: Int, actual: Long) {
        for (dr in -2..2) for (dc in -2..2) {
            if (dr == 0 && dc == 0) continue
            val shifted = Solver.apply(board, piece, row + dr, column + dc)
            if (shifted == actual) {
                biasY = (biasY - dr).coerceIn(-1.5f, 1.5f)
                biasX = (biasX - dc).coerceIn(-1.5f, 1.5f)
                prefs.edit().putFloat("bx", biasX).putFloat("by", biasY).apply()
                return
            }
        }
    }
}
