package `in`.asitpurohit.studio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import org.webrtc.JavaI420Buffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

class BgProcessor {

    private val segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
    )

    @Volatile var bgMode: String = "off"
    @Volatile var customBg: Bitmap? = null
    @Volatile private var latestMask: Bitmap? = null
    private val segBusy = AtomicBoolean(false)

    private var rawPixels = IntArray(0)
    private var rotPixels = IntArray(0)
    private var rawBmp: Bitmap? = null
    private var outBmp: Bitmap? = null
    private var blurSmallBmp: Bitmap? = null

    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    fun process(proxy: ImageProxy): Bitmap {
        val w = proxy.width
        val h = proxy.height
        val rot = proxy.imageInfo.rotationDegrees

        val uprightW = if (rot == 90 || rot == 270) h else w
        val uprightH = if (rot == 90 || rot == 270) w else h

        val src = yuvToUprightBitmap(proxy, w, h, rot, uprightW, uprightH)
        scheduleSegmentation(src, uprightW, uprightH)

        val out = ensureOutBitmap(uprightW, uprightH)
        val c = Canvas(out)

        val imgBg = customBg
        if (bgMode == "image" && imgBg != null) {
            drawCenterCrop(c, imgBg, uprightW, uprightH)
        } else {
            val scaleDiv = when (bgMode) {
                "blur1" -> 10
                "blur3" -> 28
                else -> 16
            }
            val bw = max(24, uprightW / scaleDiv)
            val bh = max(24, uprightH / scaleDiv)
            val small = ensureBlurBitmap(bw, bh)
            val sc = Canvas(small)
            sc.drawBitmap(src, null, Rect(0, 0, bw, bh), filterPaint)
            boxBlur(small, 2)
            c.drawBitmap(small, null, Rect(0, 0, uprightW, uprightH), filterPaint)
        }

        val mask = latestMask
        if (mask != null) {
            val layer = c.saveLayer(0f, 0f, uprightW.toFloat(), uprightH.toFloat(), null)
            c.drawBitmap(src, 0f, 0f, null)
            c.drawBitmap(mask, null, Rect(0, 0, uprightW, uprightH), maskPaint)
            c.restoreToCount(layer)
        } else {
            c.drawBitmap(src, 0f, 0f, null)
        }
        return out
    }

    private fun scheduleSegmentation(src: Bitmap, w: Int, h: Int) {
        if (!segBusy.compareAndSet(false, true)) return
        val sw = 192
        val sh = max(108, (h * sw) / w)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        segmenter.process(InputImage.fromBitmap(small, 0))
            .addOnSuccessListener { seg ->
                val mw = seg.width
                val mh = seg.height
                val buf = seg.buffer
                buf.rewind()
                val alphas = IntArray(mw * mh)
                for (i in alphas.indices) {
                    val conf = buf.float
                    val a = (((conf - 0.35f) / 0.40f).coerceIn(0f, 1f) * 255f).toInt()
                    alphas[i] = (a shl 24) or 0x00FFFFFF
                }
                latestMask = Bitmap.createBitmap(alphas, mw, mh, Bitmap.Config.ARGB_8888)
            }
            .addOnCompleteListener {
                small.recycle()
                segBusy.set(false)
            }
    }

    private fun yuvToUprightBitmap(
        proxy: ImageProxy, w: Int, h: Int, rot: Int, outW: Int, outH: Int
    ): Bitmap {
        val needed = w * h
        if (rawPixels.size != needed) rawPixels = IntArray(needed)
        val planes = proxy.planes
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        val yRow = planes[0].rowStride
        val uRow = planes[1].rowStride
        val vRow = planes[2].rowStride
        val uPix = planes[1].pixelStride
        val vPix = planes[2].pixelStride

        for (y in 0 until h) {
            val yOff = y * yRow
            val uvRow = y shr 1
            val uOff = uvRow * uRow
            val vOff = uvRow * vRow
            val dstRow = y * w
            for (x in 0 until w) {
                val yy = (yBuf.get(yOff + x).toInt() and 0xFF) - 16
                val uvCol = x shr 1
                val u = (uBuf.get(uOff + uvCol * uPix).toInt() and 0xFF) - 128
                val v = (vBuf.get(vOff + uvCol * vPix).toInt() and 0xFF) - 128
                val y1192 = 1192 * max(0, yy)
                var r = (y1192 + 1634 * v) shr 10
                var g = (y1192 - 833 * v - 400 * u) shr 10
                var b = (y1192 + 2066 * u) shr 10
                r = r.coerceIn(0, 255)
                g = g.coerceIn(0, 255)
                b = b.coerceIn(0, 255)
                rawPixels[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        if (rot == 0) {
            val b = ensureRawBitmap(w, h)
            b.setPixels(rawPixels, 0, w, 0, 0, w, h)
            return b
        }

        if (rotPixels.size != outW * outH) rotPixels = IntArray(outW * outH)
        when (rot) {
            90 -> {
                for (y in 0 until h) {
                    val srcRow = y * w
                    val dstX = h - 1 - y
                    for (x in 0 until w) {
                        rotPixels[x * outW + dstX] = rawPixels[srcRow + x]
                    }
                }
            }
            270 -> {
                for (y in 0 until h) {
                    val srcRow = y * w
                    for (x in 0 until w) {
                        rotPixels[(w - 1 - x) * outW + y] = rawPixels[srcRow + x]
                    }
                }
            }
            180 -> {
                val last = needed - 1
                for (i in 0 until needed) rotPixels[last - i] = rawPixels[i]
            }
        }
        val b = ensureRawBitmap(outW, outH)
        b.setPixels(rotPixels, 0, outW, 0, 0, outW, outH)
        return b
    }

    private fun drawCenterCrop(c: Canvas, bg: Bitmap, dstW: Int, dstH: Int) {
        val scale = max(dstW.toFloat() / bg.width, dstH.toFloat() / bg.height)
        val sw = bg.width * scale
        val sh = bg.height * scale
        val left = (dstW - sw) / 2f
        val top = (dstH - sh) / 2f
        val m = Matrix().apply {
            setScale(scale, scale)
            postTranslate(left, top)
        }
        c.drawBitmap(bg, m, filterPaint)
    }

    private fun boxBlur(bmp: Bitmap, radius: Int) {
        val w = bmp.width
        val h = bmp.height
        val pix = IntArray(w * h)
        val tmp = IntArray(w * h)
        bmp.getPixels(pix, 0, w, 0, 0, w, h)
        val div = radius * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0
                for (k in -radius..radius) {
                    val c = pix[row + (x + k).coerceIn(0, w - 1)]
                    r += (c shr 16) and 0xFF
                    g += (c shr 8) and 0xFF
                    b += c and 0xFF
                }
                tmp[row + x] = (0xFF shl 24) or ((r / div) shl 16) or ((g / div) shl 8) or (b / div)
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var r = 0; var g = 0; var b = 0
                for (k in -radius..radius) {
                    val c = tmp[(y + k).coerceIn(0, h - 1) * w + x]
                    r += (c shr 16) and 0xFF
                    g += (c shr 8) and 0xFF
                    b += c and 0xFF
                }
                pix[y * w + x] = (0xFF shl 24) or ((r / div) shl 16) or ((g / div) shl 8) or (b / div)
            }
        }
        bmp.setPixels(pix, 0, w, 0, 0, w, h)
    }

    fun bitmapToI420(bmp: Bitmap): JavaI420Buffer {
        val w = bmp.width
        val h = bmp.height
        val i420 = JavaI420Buffer.allocate(w, h)
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        val yData = i420.dataY
        val uData = i420.dataU
        val vData = i420.dataV
        val yStride = i420.strideY
        val uStride = i420.strideU
        val vStride = i420.strideV

        for (y in 0 until h) {
            val row = y * w
            val yRow = y * yStride
            for (x in 0 until w) {
                val p = argb[row + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val yVal = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
                yData.put(yRow + x, yVal.toByte())
                if ((y and 1) == 0 && (x and 1) == 0) {
                    val uvIdx = (y shr 1) * uStride + (x shr 1)
                    val vIdx = (y shr 1) * vStride + (x shr 1)
                    val uVal = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    val vVal = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    uData.put(uvIdx, uVal.toByte())
                    vData.put(vIdx, vVal.toByte())
                }
            }
        }
        return i420
    }

    private fun ensureRawBitmap(w: Int, h: Int): Bitmap {
        val cur = rawBmp
        if (cur != null && cur.width == w && cur.height == h) return cur
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { rawBmp = it }
    }

    private fun ensureOutBitmap(w: Int, h: Int): Bitmap {
        val cur = outBmp
        if (cur != null && cur.width == w && cur.height == h) return cur
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { outBmp = it }
    }

    private fun ensureBlurBitmap(w: Int, h: Int): Bitmap {
        val cur = blurSmallBmp
        if (cur != null && cur.width == w && cur.height == h) return cur
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { blurSmallBmp = it }
    }

    fun close() {
        segmenter.close()
    }
}
