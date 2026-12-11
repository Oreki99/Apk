package app.rawframe.pipeline

import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.pow

/** Android's SENSOR_INFO_COLOR_FILTER_ARRANGEMENT order. 0 = R, 1 = G, 2 = B. */
private val CFA = arrayOf(
    intArrayOf(0, 1, 1, 2), // RGGB
    intArrayOf(1, 0, 2, 1), // GRBG
    intArrayOf(1, 2, 0, 1), // GBRG
    intArrayOf(2, 1, 1, 0), // BGGR
)

/** Lens shading gains, row-major, 4 per point: R, Gr (red row), Gb (blue row), B. */
class ShadingMap(val columns: Int, val rows: Int, val gains: FloatArray)

class DevelopParams(
    val cfa: Int,
    /** Black level for each position of the 2x2 mosaic, row-major. */
    val black: FloatArray,
    val white: Float,
    /** White balance multipliers for R, G, B. */
    val wb: FloatArray,
    /** Row-major 3x3: white-balanced camera RGB to linear Rec.709. */
    val matrix: FloatArray,
    /** null leaves vignetting exactly as the lens delivers it. */
    val shading: ShadingMap? = null,
)

/**
 * The whole look, in order: black level, white balance, Malvar-He-Cutler demosaic,
 * colour matrix, Rec.709 curve. No denoise, sharpening, tone mapping or frame merging.
 */
class RawDeveloper(
    private val raw: ShortArray,
    private val width: Int,
    private val height: Int,
    private val p: DevelopParams,
) {
    private val curve = ByteArray(CURVE_SIZE) {
        (Rec709.encode(it / (CURVE_SIZE - 1f)) * 255f + 0.5f).toInt().toByte()
    }

    fun writeJpeg(out: OutputStream, exif: ExifData, threads: Int = Runtime.getRuntime().availableProcessors()) {
        val encoder = JpegEncoder(out, width, height, listOf(exif.toSegment(width, height), IccProfile.rec709Segment()))
        val pool = Executors.newFixedThreadPool(threads)
        try {
            var y = 0
            while (y < height) {
                val jobs = ArrayList<Callable<Pair<ByteArray, Int>>>()
                var next = y
                while (next < height && jobs.size < threads) {
                    val start = next
                    val count = minOf(STRIP, height - start)
                    jobs.add(Callable { developStrip(start, count) to count })
                    next += count
                }
                for (f in pool.invokeAll(jobs)) {
                    val (rgb, count) = f.get()
                    encoder.writeRows(rgb, count)
                }
                y = next
            }
            encoder.finish()
        } finally {
            pool.shutdown()
        }
    }

    /** Interleaved 8-bit RGB for rows [top, top + count). */
    fun developStrip(top: Int, count: Int): ByteArray {
        val stride = width + 4
        val plane = FloatArray(stride * (count + 4))
        for (j in 0 until count + 4) {
            val y = mirror(top + j - 2, height)
            for (i in 0 until stride) {
                val x = mirror(i - 2, width)
                plane[j * stride + i] = sample(x, y)
            }
        }

        val pattern = CFA[p.cfa]
        val m = p.matrix
        val out = ByteArray(width * count * 3)
        var o = 0
        val s = stride
        for (j in 0 until count) {
            val y = top + j
            for (x in 0 until width) {
                val c = (j + 2) * s + x + 2
                val v = plane[c]
                val n = plane[c - s]
                val so = plane[c + s]
                val w = plane[c - 1]
                val e = plane[c + 1]
                val n2 = plane[c - 2 * s]
                val s2 = plane[c + 2 * s]
                val w2 = plane[c - 2]
                val e2 = plane[c + 2]
                val diag = plane[c - s - 1] + plane[c - s + 1] + plane[c + s - 1] + plane[c + s + 1]
                val colour = pattern[(y and 1) * 2 + (x and 1)]
                var r: Float
                var g: Float
                var b: Float
                if (colour == 1) {
                    g = v
                    val horizontal = (5f * v + 4f * (w + e) - diag - (w2 + e2) + 0.5f * (n2 + s2)) / 8f
                    val vertical = (5f * v + 4f * (n + so) - diag - (n2 + s2) + 0.5f * (w2 + e2)) / 8f
                    if (pattern[(y and 1) * 2 + ((x + 1) and 1)] == 0) {
                        r = horizontal; b = vertical
                    } else {
                        r = vertical; b = horizontal
                    }
                } else {
                    g = (4f * v + 2f * (n + so + w + e) - (n2 + s2 + w2 + e2)) / 8f
                    val other = (6f * v + 2f * diag - 1.5f * (n2 + s2 + w2 + e2)) / 8f
                    if (colour == 0) {
                        r = v; b = other
                    } else {
                        r = other; b = v
                    }
                }
                r = clamp(r)
                g = clamp(g)
                b = clamp(b)
                out[o++] = encode(m[0] * r + m[1] * g + m[2] * b)
                out[o++] = encode(m[3] * r + m[4] * g + m[5] * b)
                out[o++] = encode(m[6] * r + m[7] * g + m[8] * b)
            }
        }
        return out
    }

    /** One photosite: linear, white balanced, clipped at white so highlights stay neutral. */
    private fun sample(x: Int, y: Int): Float {
        val pos = (y and 1) * 2 + (x and 1)
        val colour = CFA[p.cfa][pos]
        val black = p.black[pos]
        var v = ((raw[y * width + x].toInt() and 0xFFFF) - black) / (p.white - black)
        p.shading?.let {
            val channel = when (colour) {
                0 -> 0
                2 -> 3
                else -> if (CFA[p.cfa][(y and 1) * 2 + ((x + 1) and 1)] == 0) 1 else 2
            }
            v *= gainAt(it, x, y, channel)
        }
        v *= p.wb[colour]
        return if (v > 1f) 1f else v
    }

    private fun gainAt(map: ShadingMap, x: Int, y: Int, channel: Int): Float {
        val fx = x.toFloat() / (width - 1) * (map.columns - 1)
        val fy = y.toFloat() / (height - 1) * (map.rows - 1)
        val x0 = fx.toInt().coerceAtMost(map.columns - 2).coerceAtLeast(0)
        val y0 = fy.toInt().coerceAtMost(map.rows - 2).coerceAtLeast(0)
        val x1 = minOf(x0 + 1, map.columns - 1)
        val y1 = minOf(y0 + 1, map.rows - 1)
        val tx = fx - x0
        val ty = fy - y0
        fun g(cx: Int, cy: Int) = map.gains[(cy * map.columns + cx) * 4 + channel]
        val a = g(x0, y0) + (g(x1, y0) - g(x0, y0)) * tx
        val b = g(x0, y1) + (g(x1, y1) - g(x0, y1)) * tx
        return a + (b - a) * ty
    }

    private fun clamp(v: Float) = if (v < 0f) 0f else if (v > 1f) 1f else v

    private fun encode(v: Float): Byte = curve[(clamp(v) * (CURVE_SIZE - 1) + 0.5f).toInt()]

    private fun mirror(i: Int, n: Int) = if (i < 0) -i else if (i >= n) 2 * n - 2 - i else i

    private companion object {
        const val STRIP = 64
        const val CURVE_SIZE = 65536
    }
}

/** ITU-R BT.709 transfer function. */
object Rec709 {
    fun encode(l: Float): Float = if (l < 0.018f) 4.5f * l else 1.099f * l.pow(0.45f) - 0.099f
    fun decode(v: Float): Float = if (v < 0.081f) v / 4.5f else ((v + 0.099f) / 1.099f).pow(1f / 0.45f)
}
