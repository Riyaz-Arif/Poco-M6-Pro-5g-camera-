package com.pococam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Pure image maths on ARGB IntArrays (no Android classes, so it can be tested on a PC). */
object Processing {

    /** 4x5 colour matrices, same layout as android.graphics.ColorMatrix. Original looks. */
    enum class Look(val label: String, val matrix: FloatArray) {
        NATURAL("Natural", floatArrayOf(
            1f,0f,0f,0f,0f,  0f,1f,0f,0f,0f,  0f,0f,1f,0f,0f,  0f,0f,0f,1f,0f)),
        VIVID("Vivid", floatArrayOf(
            1.22f,-0.17f,-0.02f,0f,-2f,  -0.06f,1.12f,-0.02f,0f,-2f,  -0.06f,-0.17f,1.27f,0f,-2f,  0f,0f,0f,1f,0f)),
        PORCELAIN("Porcelain", floatArrayOf(
            1.04f,0.02f,0f,0f,8f,  0f,1.02f,0.01f,0f,6f,  0f,0.02f,1.02f,0f,8f,  0f,0f,0f,1f,0f)),
        TEXTURE("Texture", floatArrayOf(
            1.12f,0f,0f,0f,-12f,  0f,1.08f,0f,0f,-10f,  0f,0f,1.02f,0f,-8f,  0f,0f,0f,1f,0f)),
        GOLDEN("Golden", floatArrayOf(
            1.10f,0.04f,0f,0f,4f,  0f,1.03f,0f,0f,1f,  0f,0f,0.88f,0f,0f,  0f,0f,0f,1f,0f)),
        COOL("Cool", floatArrayOf(
            0.93f,0f,0f,0f,0f,  0f,1.01f,0f,0f,0f,  0f,0f,1.12f,0f,3f,  0f,0f,0f,1f,0f)),
        MONO("Mono", floatArrayOf(
            .33f,.59f,.11f,0f,-4f,  .33f,.59f,.11f,0f,-4f,  .33f,.59f,.11f,0f,-4f,  0f,0f,0f,1f,0f))
    }

    private fun luma(p: Int) = ((p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29) shr 8
    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v
    private fun rgb(r: Int, g: Int, b: Int) = -0x1000000 or (r shl 16) or (g shl 8) or b

    /** Local tone mapping: lifts dark areas and holds back bright ones, using a blurred brightness map. */
    fun toneMap(px: IntArray, w: Int, h: Int, strength: Float) {
        val cell = max(1, max(w, h) / 128)
        val gw = (w + cell - 1) / cell
        val gh = (h + cell - 1) / cell
        val sum = FloatArray(gw * gh)
        val n = IntArray(gw * gh)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y / cell) * gw + x / cell
            sum[i] += luma(px[y * w + x]).toFloat(); n[i]++
        }
        for (i in sum.indices) sum[i] /= n[i]
        val base = boxBlurF(sum, gw, gh, 3)
        // gain per local brightness: >1 in shadows, <1 in highlights
        val gain = FloatArray(256) { l ->
            val t = l / 255f
            val lifted = t.pow(1f - 0.45f * strength)
            val out = lifted - 0.12f * strength * t * t * t
            if (l == 0) 1f else min(2.2f, out / t)
        }
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, gh - 1f)
            val y0 = fy.toInt(); val y1 = min(y0 + 1, gh - 1); val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, gw - 1f)
                val x0 = fx.toInt(); val x1 = min(x0 + 1, gw - 1); val tx = fx - x0
                val top = base[y0 * gw + x0] * (1 - tx) + base[y0 * gw + x1] * tx
                val bot = base[y1 * gw + x0] * (1 - tx) + base[y1 * gw + x1] * tx
                var g = gain[clamp((top * (1 - ty) + bot * ty).toInt())]
                val p = px[y * w + x]
                val r = p shr 16 and 255; val gr = p shr 8 and 255; val b = p and 255
                val mx = max(r, max(gr, b))
                if (mx * g > 255f) g = max(1f, 255f / mx) // never clip while brightening
                px[y * w + x] = rgb(clamp((r * g).toInt()), clamp((gr * g).toInt()), clamp((b * g).toInt()))
            }
        }
    }

    private fun boxBlurF(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += src[y * w + (x + k).coerceIn(0, w - 1)]
            tmp[y * w + x] = s / (2 * r + 1)
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += tmp[(y + k).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = s / (2 * r + 1)
        }
        return out
    }

    /** Night mode: aligns each new frame to the first one and averages, skipping moving pixels. */
    class NightStacker(private val w: Int, private val h: Int, first: IntArray) {
        private val ref = first.copyOf()
        private val sr = ShortArray(w * h)
        private val sg = ShortArray(w * h)
        private val sb = ShortArray(w * h)
        private val count = ByteArray(w * h)

        init { accumulate(first, 0, 0, false) }

        fun add(frame: IntArray) {
            val (dx, dy) = offset(frame)
            accumulate(frame, dx, dy, true)
        }

        /** Returns (dx,dy) such that frame[x+dx, y+dy] matches ref[x, y]. Coarse search, then fine. */
        fun offset(frame: IntArray): Pair<Int, Int> {
            fun cost(dx: Int, dy: Int, step: Int): Double {
                var s = 0L; var n = 0
                var y = h / 8
                while (y < h * 7 / 8) {
                    var x = w / 8
                    while (x < w * 7 / 8) {
                        val xx = x + dx; val yy = y + dy
                        if (xx in 0 until w && yy in 0 until h) {
                            s += abs(luma(ref[y * w + x]) - luma(frame[yy * w + xx])); n++
                        }
                        x += step
                    }
                    y += step
                }
                return if (n == 0) Double.MAX_VALUE else s.toDouble() / n
            }
            var bx = 0; var by = 0
            var radius = max(8, max(w, h) / 80)
            var move = max(1, radius / 6)
            val sample = max(1, max(w, h) / 320)
            while (true) {
                var best = cost(bx, by, sample); var nx = bx; var ny = by
                for (dy in by - radius..by + radius step move) for (dx in bx - radius..bx + radius step move) {
                    val c = cost(dx, dy, sample)
                    if (c < best) { best = c; nx = dx; ny = dy }
                }
                bx = nx; by = ny
                if (move == 1) break
                radius = move
                move = max(1, move / 4)
            }
            return bx to by
        }

        private fun accumulate(f: IntArray, dx: Int, dy: Int, reject: Boolean) {
            for (y in 0 until h) {
                val yy = y + dy
                if (yy < 0 || yy >= h) continue
                for (x in 0 until w) {
                    val xx = x + dx
                    if (xx < 0 || xx >= w) continue
                    val i = y * w + x
                    val p = f[yy * w + xx]
                    if (reject && abs(luma(p) - luma(ref[i])) > 40) continue // ghost rejection
                    sr[i] = (sr[i] + (p shr 16 and 255)).toShort()
                    sg[i] = (sg[i] + (p shr 8 and 255)).toShort()
                    sb[i] = (sb[i] + (p and 255)).toShort()
                    count[i]++
                }
            }
        }

        fun result(): IntArray {
            for (i in ref.indices) {
                val n = count[i].toInt()
                ref[i] = rgb((sr[i] + n / 2) / n, (sg[i] + n / 2) / n, (sb[i] + n / 2) / n)
            }
            return ref
        }
    }

    /**
     * Portrait: blurs pixels where the person mask (0..1, mw x mh) is low.
     * `small` is a downscaled copy of the photo (sw x sh); blurring it is fast.
     */
    fun portrait(px: IntArray, w: Int, h: Int, small: IntArray, sw: Int, sh: Int,
                 mask: FloatArray, mw: Int, mh: Int, radius: Int) {
        var blur = small
        repeat(3) { blur = boxBlur(blur, sw, sh, radius) }
        for (y in 0 until h) {
            val my = y * mh / h
            val syf = ((y + 0.5f) * sh / h - 0.5f).coerceIn(0f, sh - 1f)
            val y0 = syf.toInt(); val y1 = min(y0 + 1, sh - 1); val ty = ((syf - y0) * 256).toInt()
            for (x in 0 until w) {
                val m = ((mask[my * mw + x * mw / w] - 0.3f) / 0.4f).coerceIn(0f, 1f)
                if (m >= 1f) continue
                val sxf = ((x + 0.5f) * sw / w - 0.5f).coerceIn(0f, sw - 1f)
                val x0 = sxf.toInt(); val x1 = min(x0 + 1, sw - 1); val tx = ((sxf - x0) * 256).toInt()
                val b = mix(mix(blur[y0 * sw + x0], blur[y0 * sw + x1], tx),
                            mix(blur[y1 * sw + x0], blur[y1 * sw + x1], tx), ty)
                px[y * w + x] = mix(b, px[y * w + x], (m * 256).toInt())
            }
        }
    }

    private fun mix(a: Int, b: Int, t: Int): Int {
        val u = 256 - t
        return rgb(((a shr 16 and 255) * u + (b shr 16 and 255) * t) shr 8,
                   ((a shr 8 and 255) * u + (b shr 8 and 255) * t) shr 8,
                   ((a and 255) * u + (b and 255) * t) shr 8)
    }

    private fun boxBlur(src: IntArray, w: Int, h: Int, r: Int): IntArray {
        fun pass(s: IntArray, d: IntArray, len: Int, lines: Int, step: Int, stride: Int) {
            for (l in 0 until lines) {
                val start = l * stride
                var rs = 0; var gs = 0; var bs = 0
                for (k in -r..r) { val p = s[start + k.coerceIn(0, len - 1) * step]; rs += p shr 16 and 255; gs += p shr 8 and 255; bs += p and 255 }
                val n = 2 * r + 1
                for (i in 0 until len) {
                    d[start + i * step] = rgb(rs / n, gs / n, bs / n)
                    val a = s[start + min(i + r + 1, len - 1) * step]
                    val o = s[start + max(i - r, 0) * step]
                    rs += (a shr 16 and 255) - (o shr 16 and 255)
                    gs += (a shr 8 and 255) - (o shr 8 and 255)
                    bs += (a and 255) - (o and 255)
                }
            }
        }
        val tmp = IntArray(src.size); val out = IntArray(src.size)
        pass(src, tmp, w, h, 1, w)
        pass(tmp, out, h, w, w, 1)
        return out
    }
}
