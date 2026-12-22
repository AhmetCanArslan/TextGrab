package com.arslan.textgrab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

class ScriptOcr private constructor(
    private val model: String,
    val margin: Float,
    private val lookAlikes: String,
    private val latinTwins: String,
    private val isScript: (Char) -> Boolean,
) {
    class Line(val box: RectF, val words: List<Pair<String, RectF>>, val blockId: Int, val confidence: Float)

    companion object {
        private const val MIN_LINE_CONFIDENCE = 0.6f

        private const val SURE_LINE_CONFIDENCE = 0.8f

        private const val SHORT_LINE_CONFIDENCE = 0.9f

        val ARABIC = ScriptOcr("arabic", margin = -0.1f, lookAlikes = "", latinTwins = "") {
            it.code.let { c ->
                c in 0x0600..0x06FF || c in 0x0750..0x077F || c in 0x08A0..0x08FF ||
                    c in 0xFB50..0xFDFF || c in 0xFE70..0xFEFF
            }
        }

        val CYRILLIC = ScriptOcr(
            "cyrillic",
            margin = 0.17f,
            lookAlikes = "АВЕЗКМНОРСТУХІасеорухзікмнтвЅЈѕј",
            latinTwins = "ABE3KMHOPCTYXIaceopyx3i",
        ) { it.code in 0x0400..0x052F }

        private val LETTERS = Regex("\\p{L}+")

        private val SYMBOLS = Regex("[^\\p{L}\\p{M}\\p{N}\\p{InArabic}]+")

        val all = listOf(ARABIC, CYRILLIC)

        suspend fun detect(context: Context, bitmap: Bitmap): List<Rect> = withContext(Dispatchers.Default) {
            argb(bitmap) { pixels ->
                PaddleOcr.detect(context, pixels).also { all.forEach { PaddleOcr.load(context, it.model) } }
            }
        }

        suspend fun read(context: Context, bitmap: Bitmap, boxes: List<Rect>): List<Pair<ScriptOcr, List<Line>>> =
            withContext(Dispatchers.Default) {
                argb(bitmap) { pixels ->
                    all.map { script ->
                        async { script to script.blocks(boxes.mapNotNull { PaddleOcr.recognize(context, script.model, pixels, it) }.map(script::unmix).mapNotNull(script::accept)) }
                    }.awaitAll()
                }
            }

        private inline fun <T> argb(bitmap: Bitmap, block: (Bitmap) -> T): T {
            val pixels = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap
            else bitmap.copy(Bitmap.Config.ARGB_8888, false)
            try {
                return block(pixels)
            } finally {
                if (pixels !== bitmap) pixels.recycle()
            }
        }
    }

    fun isDistinct(line: Line): Boolean =
        line.words.any { it.first.any(::isDistinct) }

    private fun isDistinct(c: Char): Boolean = isScript(c) && c !in lookAlikes

    private fun unmix(line: Line): Line =
        Line(line.box, line.words.map { (text, box) -> LETTERS.replace(text) { unmix(it.value) } to box }, line.blockId, line.confidence)

    private fun unmix(letters: String): String {
        if (letters.none(isScript)) return letters
        if (letters.all { isScript(it) || it in latinTwins }) return swap(letters, latinTwins, lookAlikes)
        val latin = swap(swap(letters, lookAlikes, latinTwins), "ги", "ru")
        return if (latin.any(::isDistinct)) letters else latin
    }

    private fun swap(letters: String, from: String, to: String): String =
        letters.map { to.getOrElse(from.indexOf(it)) { _ -> it } }.joinToString("")

    private fun blocks(lines: List<Line>): List<Line> {
        val sorted = lines.sortedBy { it.box.top }
        var block = 0
        return sorted.mapIndexed { i, line ->
            val above = sorted.getOrNull(i - 1)
            if (above != null && line.box.top - above.box.bottom > above.box.height()) block++
            Line(line.box, line.words, block, line.confidence)
        }
    }

    private fun accept(line: Line): Line? {
        val words = line.words
        val confidence = line.confidence
        if (confidence < MIN_LINE_CONFIDENCE) return null
        val (native, foreign) = words.flatMap { it.first.split(SYMBOLS) }.partition { it.any(isScript) }
        if (foreign.any { it.any(Char::isLetter) } && !isDistinct(line)) return null
        val text = native.joinToString("")
        val letters = text.count { it.isLetter() }
        val count = text.count(isScript)
        if (letters == 0 || count * 2 < letters) return null
        val purity = if (confidence < SURE_LINE_CONFIDENCE) 0.9f else 0.7f
        if (count < 3 || count < purity * text.length) return null
        if (count < 4 && confidence < SHORT_LINE_CONFIDENCE) return null
        return line
    }
}

