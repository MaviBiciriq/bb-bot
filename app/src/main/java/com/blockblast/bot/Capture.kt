package com.blockblast.bot

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import java.nio.ByteOrder

class Frame(val px: IntArray, val stride: Int, val w: Int, val h: Int)

/** Ekranı küçültülmüş (610 px genişlik) olarak yakalar. */
class Capture(proj: MediaProjection, screenW: Int, screenH: Int, dpi: Int) {
    val aw = 610
    val ah = (screenH.toLong() * aw / screenW).toInt()
    val sx = screenW.toFloat() / aw
    val sy = screenH.toFloat() / ah

    private val reader: ImageReader = ImageReader.newInstance(aw, ah, PixelFormat.RGBA_8888, 2)
    private val vd: VirtualDisplay = proj.createVirtualDisplay(
        "bb", aw, ah, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
    )
    private val arr = IntArray(aw * ah)
    private var have = false
    private val keep = 0xFF00FF00.toInt()

    /** Son bilinen kareyi döndürür (ekran durağansa yeni kare gelmez). */
    fun poll(): Frame? {
        val img = reader.acquireLatestImage()
        if (img != null) {
            try {
                val pl = img.planes[0]
                val buf = pl.buffer.order(ByteOrder.nativeOrder()).asIntBuffer()
                val rs = pl.rowStride / 4
                for (y in 0 until ah) {
                    buf.position(y * rs)
                    buf.get(arr, y * aw, aw)
                }
                for (i in arr.indices) {
                    val c = arr[i]
                    arr[i] = (c and keep) or ((c and 255) shl 16) or ((c shr 16) and 255)
                }
                have = true
            } finally {
                img.close()
            }
        }
        return if (have) Frame(arr, aw, aw, ah) else null
    }

    fun release() {
        try { vd.release() } catch (_: Exception) {}
        try { reader.close() } catch (_: Exception) {}
    }
}
