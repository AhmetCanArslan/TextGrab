package com.arslan.textgrab

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs

object CyrillicLookAlikes {
    private const val LATIN = "ABEKMHOPCTYXaceopyxk"
    private const val CYRILLIC = "АВЕКМНОРСТУХасеорухк"
    private const val CAPITALS_IN_LATIN = "BKMHT"
    private const val X_HEIGHT = "ae"
    private const val DESCENDERS = "py"
    private const val CAPITAL_RATIO = 1.2f

    private val LETTERS = Regex("\\p{L}{3,}")

    fun restore(bitmap: Bitmap, element: Text.Element): String {
        val symbols = element.symbols
        if (symbols.size != element.text.length) return element.text
        return LETTERS.replace(element.text) { run ->
            restore(bitmap, run.value, symbols.slice(run.range).mapNotNull { it.boundingBox })
        }
    }

    private fun restore(bitmap: Bitmap, letters: String, boxes: List<Rect>): String {
        if (boxes.size != letters.length || letters.any { it !in LATIN }) return letters
        if (letters.none { it in CAPITALS_IN_LATIN } || letters.none { it in X_HEIGHT }) return letters
        val heights = boxes.map { inkHeight(bitmap, it) }
        val xHeight = heights.filterIndexed { i, _ -> letters[i] in X_HEIGHT }.average()
        val capital = letters.indices.map { letters[it] !in DESCENDERS && heights[it] > CAPITAL_RATIO * xHeight }
        if (letters.indices.none { letters[it] in CAPITALS_IN_LATIN && !capital[it] }) return letters
        return letters.indices.joinToString("") { i ->
            val letter = CYRILLIC[LATIN.indexOf(letters[i])]
            if (capital[i]) letter.uppercase() else letter.lowercase()
        }
    }

    private fun inkHeight(bitmap: Bitmap, box: Rect): Int {
        val area = Rect(box).apply { inset(box.width() / 8, 0) }
        if (!area.intersect(0, 0, bitmap.width, bitmap.height)) return 0
        val width = area.width()
        val pixels = IntArray(width * area.height())
        bitmap.getPixels(pixels, 0, width, area.left, area.top, width, area.height())
        val lights = IntArray(pixels.size) { (Color.red(pixels[it]) + Color.green(pixels[it]) + Color.blue(pixels[it])) / 3 }
        val counts = IntArray(256)
        for (light in lights) counts[light]++
        val background = counts.indices.maxBy { counts[it] }
        val contrast = lights.max() - lights.min()
        if (contrast == 0) return 0
        val inked = { i: Int -> abs(lights[i] - background) * 2 > contrast }
        return lights.indices.last(inked) / width - lights.indices.first(inked) / width + 1
    }
}
