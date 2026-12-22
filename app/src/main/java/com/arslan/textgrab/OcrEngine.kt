package com.arslan.textgrab

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

object OcrEngine {
    private val scope = MainScope()

    data class Word(
        val text: String,
        val box: RectF,
        val lineId: Int,
        val rowId: Int,
    )

    data class Result(
        val words: List<Word>,
        val lineBoxes: List<RectF>,

        val lineBlocks: List<Int>,
    ) {
        val isEmpty get() = words.isEmpty()

        fun textOf(start: Int, end: Int): String {
            val sb = StringBuilder()
            for (i in start..end) {
                if (i > start) {
                    sb.append(if (words[i - 1].rowId != words[i].rowId) "\n" else " ")
                }
                sb.append(words[i].text)
            }
            return sb.toString()
        }

        fun textIn(region: RectF): String {
            val inside = words.filter { region.contains(it.box.centerX(), it.box.centerY()) }
            return inside.withIndex().joinToString("") { (i, w) ->
                val gap = if (i == 0) "" else if (inside[i - 1].rowId != w.rowId) "\n" else " "
                gap + w.text
            }
        }

        val fullText: String get() = if (isEmpty) "" else textOf(0, words.size - 1)

        val lineTexts: List<String>
            get() {
                val byLine = words.groupBy { it.lineId }
                return lineBoxes.indices.map { id ->
                    byLine[id]?.joinToString(" ") { it.text }.orEmpty()
                }
            }
    }

    class Reading(val result: Result, val codes: List<QrScanner.Code>, val lines: List<Line>, val regions: Deferred<List<Rect>>)

    class Line(
        val box: RectF,
        val words: List<Pair<String, RectF>>,
        val blockId: Int,
        val confidence: Float,
    )

    private class Scored(
        val lines: List<Line>,
        val score: Float,
        val meanConfidence: Float,
    )

    private const val MIN_CONFIDENCE = 0.45f

    private const val LATIN_TRUSTED_CONFIDENCE = 0.8f

    private const val UNKNOWN_CONFIDENCE = 0.7f

    private const val SHORT_CONFIDENCE = 0.8f

    private const val SURE_CONFIDENCE = 0.9f

    private const val SETTLED_CONFIDENCE = 0.7f

    private const val SCRIPT_KEEP_MS = 60_000L

    private val WORD_PART = Regex("[\\p{L}\\p{N}]{3,}")

    private val cjkOptions = listOf(
        ChineseTextRecognizerOptions.Builder().build(),
        JapaneseTextRecognizerOptions.Builder().build(),
        KoreanTextRecognizerOptions.Builder().build(),
    )

    private var latin: TextRecognizer? = null

    private fun latin(): TextRecognizer =
        latin ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { latin = it }

    private var reading = 0
    private var releasePending = false
    private var scriptRelease: Job? = null

    fun warmUp() {
        if (latin != null) return
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val image = InputImage.fromBitmap(bmp, 0)
        QrScanner.warmUp(image)
        latin().process(image)
            .addOnCompleteListener { bmp.recycle() }
    }

    fun release() {
        if (reading > 0) {
            releasePending = true
            return
        }
        releasePending = false
        latin?.close()
        latin = null
        scriptRelease = scope.launch {
            delay(SCRIPT_KEEP_MS)
            PaddleOcr.release()
        }
        QrScanner.release()
    }

    suspend fun read(bitmap: Bitmap): Reading {
        scriptRelease?.cancel()
        val regions = detectRegions(bitmap)
        reading++
        try {
            return coroutineScope {
                val codes = async {
                    try {
                        QrScanner.scan(bitmap)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("TextGrab", "QR scan failed", e)
                        emptyList()
                    }
                }
                val lines = recognize(bitmap)
                val found = codes.await()
                Reading(buildResult(outside(lines, found)), found, lines, regions)
            }
        } finally {
            reading--
            if (reading == 0 && releasePending) release()
        }
    }

    suspend fun refine(bitmap: Bitmap, read: Reading): Result? {
        reading++
        try {
            val scripts = readScripts(bitmap, read)
            val lines = scripts.fold(read.lines) { lines, (reader, script) -> merge(lines, reader, script) }
            return if (lines === read.lines) null else buildResult(outside(lines, read.codes))
        } finally {
            reading--
            if (reading == 0 && releasePending) release()
        }
    }

    private fun outside(lines: List<Line>, codes: List<QrScanner.Code>): List<Line> =
        lines.filterNot { line ->
            codes.any { it.box.contains(line.box.centerX(), line.box.centerY()) }
        }

    private suspend fun recognize(bitmap: Bitmap): List<Line> {
        val image = InputImage.fromBitmap(bitmap, 0)
        var best = score(bitmap, latin().run(image))
        if (best.lines.isEmpty() || best.meanConfidence < LATIN_TRUSTED_CONFIDENCE) {
            for (options in cjkOptions) {
                val candidate = TextRecognition.getClient(options).use { score(bitmap, it.run(image)) }
                if (candidate.score > best.score) best = candidate
            }
        }
        return best.lines
    }

    private fun detectRegions(bitmap: Bitmap): Deferred<List<Rect>> {
        reading++
        return scope.async {
            try {
                ScriptOcr.detect(App.instance, bitmap)
            } finally {
                reading--
                if (reading == 0 && releasePending) release()
            }
        }
    }

    private suspend fun readScripts(bitmap: Bitmap, read: Reading): List<Pair<ScriptOcr, List<ScriptOcr.Line>>> = try {
        val open = read.regions.await().filterNot { box ->
            read.lines.any { overlaps(it.box, RectF(box)) && it.confidence >= SETTLED_CONFIDENCE && it.box.width() * 2 > box.width() }
        }
        ScriptOcr.read(App.instance, bitmap, open)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("TextGrab", "Script recognition failed", e)
        emptyList()
    }

    private fun merge(lines: List<Line>, reader: ScriptOcr, script: List<ScriptOcr.Line>): List<Line> {
        if (script.isEmpty()) return lines
        val surer = script.filter { a ->
            lines.none { overlaps(it.box, a.box) && it.confidence + reader.margin >= a.confidence }
        }
        val kept = if (surer.any(reader::isDistinct)) surer else emptyList()
        if (kept.isEmpty()) return lines
        val blockBase = (lines.maxOfOrNull { it.blockId } ?: -1) + 1
        return lines.filterNot { l -> kept.any { overlaps(l.box, it.box) } } +
            kept.map { Line(it.box, it.words, blockBase + it.blockId, it.confidence) }
    }

    private fun overlaps(a: RectF, b: RectF): Boolean {
        val w = min(a.right, b.right) - max(a.left, b.left)
        val h = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (w <= 0f || h <= 0f) return false
        val smaller = min(a.width() * a.height(), b.width() * b.height())
        return w * h > 0.3f * smaller
    }

    private suspend fun TextRecognizer.run(image: InputImage): Text =
        suspendCancellableCoroutine { cont ->
            process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }

    private fun score(bitmap: Bitmap, text: Text): Scored {
        val lines = ArrayList<Line>()
        var score = 0f
        var confSum = 0f
        var confCount = 0
        for ((blockId, block) in text.textBlocks.withIndex()) {
            for (line in block.lines) {
                val words = ArrayList<Pair<String, RectF>>()
                val inText = line.elements.any { e -> e.text.count { it.isLetterOrDigit() } >= 3 }
                var lineConf = 0f
                for (e in line.elements) {
                    val box = e.boundingBox ?: continue
                    val t = CyrillicLookAlikes.restore(bitmap, e).trim()

                    val conf = e.confidence.takeIf { it > 0f }
                    if (conf != null) {
                        confSum += conf
                        confCount++
                    }
                    if (isNoise(t, conf, inText)) continue
                    words.add(t to RectF(box))
                    lineConf += conf ?: UNKNOWN_CONFIDENCE
                    score += t.count { it.isLetterOrDigit() } * (conf ?: UNKNOWN_CONFIDENCE)
                }
                if (words.isEmpty()) continue
                if (isIconRow(words, lineConf / words.size)) continue

                val lineBox = RectF(words[0].second).apply { words.forEach { union(it.second) } }
                val weakest = line.elements
                    .filter { it.confidence > 0f }
                    .flatMap(::partConfidences)
                    .minOrNull()
                lines.add(Line(lineBox, words, blockId, weakest ?: (lineConf / words.size)))
            }
        }
        val mean = if (confCount > 0) confSum / confCount else 1f
        return Scored(lines, score, mean)
    }

    private fun partConfidences(element: Text.Element): List<Float> {
        val letters = element.symbols.joinToString("") { it.text.take(1) }
        return WORD_PART.findAll(letters)
            .map { part -> element.symbols.slice(part.range).map { it.confidence }.average().toFloat() }
            .toList()
    }

    private fun isNoise(t: String, conf: Float?, inText: Boolean): Boolean {
        if (t.isEmpty()) return true
        val c = conf ?: UNKNOWN_CONFIDENCE
        if (c < MIN_CONFIDENCE) return true
        val letters = t.count { it.isLetterOrDigit() }

        if (letters * 2 < t.length && c < SURE_CONFIDENCE) return true
        if (t.length <= 2 && c < SHORT_CONFIDENCE && !(inText && letters == t.length)) return true
        return false
    }

    private fun isIconRow(words: List<Pair<String, RectF>>, confidence: Float): Boolean =
        confidence < SHORT_CONFIDENCE && words.all { it.first.count(Char::isLetterOrDigit) <= 2 }

    private fun buildResult(lines: List<Line>): Result {
        val byTop = lines.sortedBy { it.box.centerY() }
        val rows = ArrayList<MutableList<Line>>()
        for (line in byTop) {
            val row = rows.lastOrNull()
            if (row != null && sameRow(row[0].box, line.box)) row.add(line) else rows.add(mutableListOf(line))
        }
        val words = ArrayList<Word>()
        val lineBoxes = ArrayList<RectF>()
        val lineBlocks = ArrayList<Int>()
        var lineId = 0
        rows.forEachIndexed { rowId, row ->
            val rtl = row.map { isRtl(it.words) }
            val rowRtl = rtl.count { it } * 2 > row.size
            val ordered = row.indices.sortedBy { if (rowRtl) -row[it].box.right else row[it].box.left }
            for (i in ordered) {
                val line = row[i]
                lineBoxes.add(line.box)
                lineBlocks.add(line.blockId)
                val inOrder = if (rtl[i]) line.words.sortedByDescending { it.second.right }
                else line.words.sortedBy { it.second.left }
                for ((t, box) in inOrder) {
                    words.add(Word(t, box, lineId, rowId))
                }
                lineId++
            }
        }
        return Result(words, lineBoxes, lineBlocks)
    }

    private fun isRtl(words: List<Pair<String, RectF>>): Boolean {
        for ((t, _) in words) for (c in t) {
            when (Character.getDirectionality(c)) {
                Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
            }
        }
        return false
    }

    private fun sameRow(a: RectF, b: RectF): Boolean {
        val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        return overlap > 0.5f * min(a.height(), b.height())
    }
}
