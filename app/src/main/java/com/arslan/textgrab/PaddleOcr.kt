package com.arslan.textgrab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object PaddleOcr {
    private const val DETECT_SIDE = 1280
    private const val BINARY_THRESHOLD = 0.3f
    private const val BOX_THRESHOLD = 0.5f
    private const val UNCLIP_RATIO = 1.6f
    private const val MIN_BOX_SIDE = 3
    private const val REC_HEIGHT = 48
    private const val REC_MIN_WIDTH = 320

    private val env = OrtEnvironment.getEnvironment()
    private val sessions = HashMap<String, OrtSession>()
    private val characters = ConcurrentHashMap<String, List<String>>()

    @Synchronized
    fun release() {
        sessions.values.forEach { it.close() }
        sessions.clear()
    }

    @Synchronized
    fun load(context: Context, name: String): OrtSession = sessions.getOrPut(name) {
        val session = env.createSession(context.assets.open("paddle/$name.onnx").use { it.readBytes() })
        session.metadata.customMetadata["character"]?.let { list ->
            characters[name] = listOf("") + list.split('\n').dropLastWhile { it.isEmpty() } + " "
        }
        session
    }

    fun detect(context: Context, bitmap: Bitmap): List<Rect> {
        val scale = min(1f, DETECT_SIDE.toFloat() / max(bitmap.width, bitmap.height))
        val w = max(32, (bitmap.width * scale / 32).roundToInt() * 32)
        val h = max(32, (bitmap.height * scale / 32).roundToInt() * 32)
        val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val map = run(load(context, "det"), tensor(scaled, w, h, w))
        if (scaled !== bitmap) scaled.recycle()
        val mask = BooleanArray(w * h) { map[it] > BINARY_THRESHOLD }
        val seen = BooleanArray(w * h)
        val boxes = ArrayList<Rect>()
        val stack = IntArray(w * h)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var size = 0
            var top = 0
            var sum = 0f
            var l = w; var t = h; var r = 0; var b = 0
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val p = stack[--top]
                val x = p % w
                val y = p / w
                size++
                sum += map[p]
                l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
                for (n in intArrayOf(p - 1, p + 1, p - w, p + w)) {
                    if (n < 0 || n >= mask.size || seen[n] || !mask[n] || (n % w - x) * (n % w - x) > 1) continue
                    seen[n] = true
                    stack[top++] = n
                }
            }
            val bw = r - l + 1
            val bh = b - t + 1
            if (min(bw, bh) < MIN_BOX_SIDE || sum / size < BOX_THRESHOLD) continue
            val grow = bw * bh * UNCLIP_RATIO / (2f * (bw + bh))
            boxes.add(
                Rect(
                    ((l - grow) * bitmap.width / w).toInt().coerceAtLeast(0),
                    ((t - grow) * bitmap.height / h).toInt().coerceAtLeast(0),
                    ceil((r + 1 + grow) * bitmap.width / w).toInt().coerceAtMost(bitmap.width),
                    ceil((b + 1 + grow) * bitmap.height / h).toInt().coerceAtMost(bitmap.height),
                )
            )
        }
        return boxes
    }

    fun recognize(context: Context, model: String, bitmap: Bitmap, box: Rect): ScriptOcr.Line? {
        val width = ceil(REC_HEIGHT.toFloat() * box.width() / box.height()).toInt().coerceAtLeast(1)
        val padded = max(width, REC_MIN_WIDTH)
        val crop = Bitmap.createBitmap(bitmap, box.left, box.top, box.width(), box.height())
        val scaled = Bitmap.createScaledBitmap(crop, width, REC_HEIGHT, true)
        val probs = run(load(context, model), tensor(scaled, width, REC_HEIGHT, padded))
        val characters = characters.getValue(model)
        if (scaled !== crop) scaled.recycle()
        if (crop !== bitmap) crop.recycle()
        val classes = characters.size
        val steps = probs.size / classes
        val step = padded.toFloat() / steps * box.width() / width
        val words = ArrayList<Pair<String, RectF>>()
        val word = StringBuilder()
        var first = 0
        var last = 0
        var previous = 0
        var confSum = 0f
        var count = 0
        val flush = {
            if (word.isNotEmpty()) {
                val right = min(box.left + (last + 1) * step, box.right.toFloat())
                words.add(logical(word) to RectF(box.left + first * step, box.top.toFloat(), right, box.bottom.toFloat()))
                word.clear()
            }
        }
        for (t in 0 until steps) {
            var best = 0
            for (c in 1 until classes) if (probs[t * classes + c] > probs[t * classes + best]) best = c
            if (best != 0 && best != previous) {
                confSum += probs[t * classes + best]
                count++
                if (characters[best] == " ") flush() else {
                    if (word.isEmpty()) first = t
                    word.append(characters[best])
                    last = t
                }
            }
            previous = best
        }
        flush()
        if (words.isEmpty()) return null
        val lineBox = RectF(words[0].second).apply { words.forEach { union(it.second) } }
        return ScriptOcr.Line(lineBox, words, 0, confSum / count)
    }

    private fun logical(visual: CharSequence): String {
        if (visual.none { Character.getDirectionality(it) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC }) return visual.toString()
        return Regex("\\d+").replace(visual.reversed()) { it.value.reversed() }
    }

    private fun tensor(bitmap: Bitmap, width: Int, height: Int, paddedWidth: Int): OnnxTensor {
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val plane = height * paddedWidth
        val data = FloatArray(3 * plane)
        for (y in 0 until height) for (x in 0 until width) {
            val p = pixels[y * width + x]
            val i = y * paddedWidth + x
            data[i] = (p and 0xFF) / 127.5f - 1f
            data[plane + i] = (p shr 8 and 0xFF) / 127.5f - 1f
            data[2 * plane + i] = (p shr 16 and 0xFF) / 127.5f - 1f
        }
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, height.toLong(), paddedWidth.toLong()))
    }

    private fun run(session: OrtSession, input: OnnxTensor): FloatArray = input.use {
        session.run(mapOf(session.inputNames.first() to it)).use { result ->
            (result[0] as OnnxTensor).floatBuffer.let { buffer -> FloatArray(buffer.remaining()).also { buffer.get(it) } }
        }
    }
}
