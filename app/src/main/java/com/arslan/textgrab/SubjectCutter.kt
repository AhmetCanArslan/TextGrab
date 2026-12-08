package com.arslan.textgrab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import java.nio.FloatBuffer

object SubjectCutter {
    private const val SIDE = 320
    private const val KEEP = 0.5f
    private const val MIN_SHARE = 0.01f
    private const val EDGE_CELLS = 2
    private const val EDGE_LOW = 0.35f
    private const val EDGE_HIGH = 0.65f
    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    private val env = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null

    @Synchronized
    private fun load(context: Context): OrtSession = session
        ?: env.createSession(context.assets.open("subject/u2netp.onnx").use { it.readBytes() }).also { session = it }

    fun cut(context: Context, source: Bitmap): List<Pair<Bitmap, Point>> {
        val prob = predict(load(context), source)
        val labels = IntArray(SIDE * SIDE)
        val stack = IntArray(SIDE * SIDE)
        val boxes = ArrayList<Rect>()
        for (start in prob.indices) {
            if (prob[start] < KEEP || labels[start] != 0) continue
            val label = boxes.size + 1
            var minX = SIDE
            var minY = SIDE
            var maxX = 0
            var maxY = 0
            var size = 0
            var top = 0
            stack[top++] = start
            labels[start] = label
            while (top > 0) {
                val i = stack[--top]
                val x = i % SIDE
                val y = i / SIDE
                minX = minOf(minX, x)
                minY = minOf(minY, y)
                maxX = maxOf(maxX, x)
                maxY = maxOf(maxY, y)
                size++
                for (n in intArrayOf(i - 1, i + 1, i - SIDE, i + SIDE)) {
                    if (n < 0 || n >= prob.size || (n % SIDE - x) * (n % SIDE - x) > 1) continue
                    if (prob[n] < KEEP || labels[n] != 0) continue
                    labels[n] = label
                    stack[top++] = n
                }
            }
            boxes.add(if (size >= SIDE * SIDE * MIN_SHARE) Rect(minX, minY, maxX, maxY) else Rect())
        }
        return boxes.mapIndexedNotNull { k, box ->
            if (box.right == 0 && box.bottom == 0) null else cutout(source, prob, labels, k + 1, box)
        }
    }

    private fun predict(session: OrtSession, source: Bitmap): FloatArray {
        val scaled = Bitmap.createScaledBitmap(source, SIDE, SIDE, true)
        val pixels = IntArray(SIDE * SIDE).also { scaled.getPixels(it, 0, SIDE, 0, 0, SIDE, SIDE) }
        if (scaled !== source) scaled.recycle()
        val plane = SIDE * SIDE
        val data = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            data[i] = (Color.red(p) / 255f - MEAN[0]) / STD[0]
            data[plane + i] = (Color.green(p) / 255f - MEAN[1]) / STD[1]
            data[2 * plane + i] = (Color.blue(p) / 255f - MEAN[2]) / STD[2]
        }
        val out = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong())).use { input ->
            session.run(mapOf(session.inputNames.first() to input)).use { result ->
                (result[0] as OnnxTensor).floatBuffer.let { FloatArray(plane).also { a -> it.get(a) } }
            }
        }
        val low = out.min()
        val range = (out.max() - low).coerceAtLeast(1e-6f)
        return FloatArray(plane) { (out[it] - low) / range }
    }

    private fun cutout(source: Bitmap, prob: FloatArray, labels: IntArray, label: Int, box: Rect): Pair<Bitmap, Point> {
        box.inset(-EDGE_CELLS, -EDGE_CELLS)
        box.intersect(0, 0, SIDE - 1, SIDE - 1)
        val gw = box.width() + 1
        val gh = box.height() + 1
        val grid = IntArray(gw * gh) { i ->
            val cell = (box.top + i / gw) * SIDE + box.left + i % gw
            val owner = labels[cell]
            if (owner != 0 && owner != label) 0 else Color.argb((prob[cell] * 255).toInt(), 0, 0, 0)
        }
        val sx = source.width / SIDE.toFloat()
        val sy = source.height / SIDE.toFloat()
        val left = (box.left * sx).toInt()
        val top = (box.top * sy).toInt()
        val w = (((box.right + 1) * sx).toInt() - left).coerceIn(1, source.width - left)
        val h = (((box.bottom + 1) * sy).toInt() - top).coerceIn(1, source.height - top)
        val mask = Bitmap.createScaledBitmap(Bitmap.createBitmap(grid, gw, gh, Bitmap.Config.ARGB_8888), w, h, true)
        val alpha = IntArray(w * h).also { mask.getPixels(it, 0, w, 0, 0, w, h) }
        val pixels = IntArray(w * h).also { source.getPixels(it, 0, w, left, top, w, h) }
        for (i in pixels.indices) {
            val a = ((Color.alpha(alpha[i]) / 255f - EDGE_LOW) / (EDGE_HIGH - EDGE_LOW)).coerceIn(0f, 1f)
            pixels[i] = (pixels[i] and 0xFFFFFF) or ((a * a * (3 - 2 * a) * 255).toInt() shl 24)
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888) to Point(left, top)
    }
}
