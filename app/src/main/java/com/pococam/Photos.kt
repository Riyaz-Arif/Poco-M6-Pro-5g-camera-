package com.pococam

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.net.Uri
import android.provider.MediaStore
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlin.math.max

/** A captured frame before processing. */
class Shot(val bitmap: Bitmap, val rotation: Int)

object Photos {
    fun values() = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "PocoCam_${System.currentTimeMillis()}")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/PocoCam")
    }

    /** Rotate upright, mirror selfies, and crop for zoom beyond what the camera offers. */
    fun upright(shot: Shot, mirror: Boolean, extraZoom: Float): Bitmap {
        val src = shot.bitmap
        val cw = (src.width / extraZoom).toInt()
        val ch = (src.height / extraZoom).toInt()
        val m = Matrix().apply {
            postRotate(shot.rotation.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val out = Bitmap.createBitmap(src, (src.width - cw) / 2, (src.height - ch) / 2, cw, ch, m, true)
        if (out !== src) src.recycle()
        return if (out.isMutable) out else out.copy(Bitmap.Config.ARGB_8888, true).also { out.recycle() }
    }

    fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    fun portrait(b: Bitmap, px: IntArray, blur: Float) {
        val scale = 768f / max(b.width, b.height)
        val input = Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true)
        val segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
        val result = Tasks.await(segmenter.process(InputImage.fromBitmap(input, 0)))
        val buffer = result.buffer.apply { rewind() }
        val mask = FloatArray(result.width * result.height) { buffer.float }
        segmenter.close()
        if (mask.count { it > 0.7f } < mask.size / 50) return // no person found: leave sharp
        val small = Bitmap.createScaledBitmap(b, input.width / 2, input.height / 2, true)
        Processing.portrait(px, b.width, b.height, pixels(small), small.width, small.height,
            mask, result.width, result.height, (blur * 6).toInt().coerceAtLeast(1))
    }

    /** Applies the colour look and AR effect, then saves to the gallery. */
    fun save(context: Context, photo: Bitmap, look: Processing.Look, ar: ArFx, arTime: Float): Uri {
        val canvas = Canvas(photo)
        if (look != Processing.Look.NATURAL) {
            val copy = photo.copy(Bitmap.Config.ARGB_8888, false)
            canvas.drawBitmap(copy, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(look.matrix) })
            copy.recycle()
        }
        drawAr(canvas, ar, photo.width.toFloat(), photo.height.toFloat(), arTime)
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values())!!
        resolver.openOutputStream(uri)!!.use { photo.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        photo.recycle()
        return uri
    }
}
