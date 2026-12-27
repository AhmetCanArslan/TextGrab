package com.arslan.textgrab

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.os.Build
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class SelectableOcrView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    interface Listener {
        fun onSelectionChanged(text: String?)

        fun onCodeTapped(code: QrScanner.Code)

        fun onRegionSelected(region: Rect) {}

        fun onColorPicked(color: Int) {}
    }

    private val regionPath = Path()
    private val regionBounds = RectF()
    private var regionDrawing = false
    private val regionClosed = Path()
    private var tipX = 0f
    private var tipY = 0f

    private var regionPhase = 0f
    private var regionDim = 0f

    private var regionFinish = -1f
    private val heldRect = Path()
    private val heldBounds = RectF()
    private var heldAlpha = 0f
    private var heldEdges = 0
    private class HeldObject(
        val cutout: Bitmap, val at: Point,
        val shadow: Bitmap, val shadowAt: Point,
        val rim: Bitmap, val rimAt: Point,
        val halo: Bitmap, val haloAt: Point,
        val center: android.graphics.PointF,
    )
    private var objects = emptyList<HeldObject>()
    private var objectLift = 0f
    private val objectGlow = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = OBJECT_LIFT_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener {
            objectLift = it.animatedValue as Float
            invalidate()
        }
    }
    private val objectPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val objectShadow = Paint(Paint.FILTER_BITMAP_FLAG)
    private val objectRim = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rimColors = intArrayOf(Color.TRANSPARENT, Color.WHITE, Color.WHITE, Color.TRANSPARENT)
    private val rimStops = floatArrayOf(0f, 0.45f, 0.8f, 1f)
    private var selectedObject = -1
    private var selectFade = 0f
    private var matrixAnimator: ValueAnimator? = null
    private var finishAnimator: ValueAnimator? = null

    private val regionFx = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = REGION_SWEEP_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener {
            regionPhase = it.animatedValue as Float
            regionDim = min(1f, regionDim + REGION_DIM_STEP)
            invalidate()
        }
    }

    private var pinched = false

    var listener: Listener? = null

    var colorPicking = false

    private var picking = false
    private var pickX = 0f
    private var pickY = 0f
    private var pickColor = 0
    private var loupeAlpha = 0f
    private var loupeAnimator: ValueAnimator? = null
    private var loupeSide = -1f
    private var loupeBelow = false
    private var loupeSideAnimator: ValueAnimator? = null
    private val loupeMatrix = Matrix()
    private val loupePath = Path()
    private val loupeBitmapPaint = Paint()
    private val loupeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val loupeOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOutline, Color.GRAY)
    }

    var capturePreview = false
        set(value) {
            if (field == value) return
            field = value
            backdrop = bitmap?.takeIf { value }?.let { BlurredBackdrop(it) }
            refit()
        }

    var topInset = 0f
        set(value) {
            if (field == value) return
            field = value
            if (isUserZoomed) onTransformed() else refit()
        }

    var translationBlocks: List<Translator.Block> = emptyList()

    var translations: List<String?>? = null
        set(value) {
            if (field === value) return
            field = value
            if (value != null) {
                drawnTranslations = value
                overlayColors = lineColors()
                overlayStyles = computeOverlayStyles(value)
                overlayBlocks = layoutBlocks(translationBlocks, overlayColors.orEmpty())
            }
            if (selStart != -1) notifySelection()
            fadeOverlayTo(if (value != null) 1f else 0f)
            invalidate()
        }

    private var drawnTranslations: List<String?>? = null

    private var overlayColors: List<Pair<Int, Int>>? = null

    private var overlayStyles: List<Pair<Float, Float>>? = null

    private class DrawnBlock(
        val box: RectF,
        val bg: Int,
        val layout: StaticLayout,
        val paint: TextPaint,
        val lines: List<Int>,
    )

    private var overlayBlocks: List<DrawnBlock> = emptyList()

    private var lineColorCache: List<Pair<Int, Int>>? = null

    private var overlayAlpha = 0f
    private var overlayAnimator: ValueAnimator? = null

    private var bitmap: Bitmap? = null
    private var result: OcrEngine.Result? = null
    private var lines: LineIndex? = null
    private var codes: List<QrScanner.Code> = emptyList()
    private var backdrop: BlurredBackdrop? = null

    private var captureProgress = 1f
    private var captureAnimator: ValueAnimator? = null

    private var entryPending = false

    private val imageMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private var fitScale = 1f
    private var currentScale = 1f

    private var selStart = -1
    private var selEnd = -1

    private var dragMode = DragMode.NONE
    private var dragAnchorWord = -1

    private var dragOffsetX = 0f
    private var dragOffsetY = 0f

    private enum class DragMode { NONE, SWEEP, HANDLE_START, HANDLE_END }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        alpha = 40
        style = Paint.Style.FILL
    }
    private val hintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        alpha = 90
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val accentColor = MaterialColors.getColor(
        this, androidx.appcompat.R.attr.colorPrimary, Color.WHITE
    )
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorUtils.setAlphaComponent(accentColor, SELECTION_ALPHA)
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        style = Paint.Style.FILL
    }
    private val handleStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val codeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorUtils.setAlphaComponent(accentColor, CODE_FILL_ALPHA)
        style = Paint.Style.FILL
    }
    private val overlayBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val overlayTextPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val sizePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sizeBounds = Rect()
    private val backgroundPaint = Paint().apply {
        color = MaterialColors.getColor(
            this@SelectableOcrView,
            com.google.android.material.R.attr.colorSurfaceContainerLowest,
            Color.BLACK
        )
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val edgeHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(dp(2f), 0f, 0f, Color.argb(90, 0, 0, 0))
    }
    private val regionDimPaint = Paint().apply { color = Color.argb(REGION_DIM_ALPHA, 0, 0, 0) }
    private val regionSweep = android.graphics.SweepGradient(0f, 0f, REGION_COLORS, null)
    private val sweepMatrix = Matrix()
    private val regionStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        shader = regionSweep
    }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val tmpRect = RectF()

    private val minPinchSpan get() = dp(48f)

    private val handleRadius get() = dp(7f)
    private val handleTouchRadius get() = dp(26f)

    private val fitFraction get() = if (capturePreview) CAPTURE_FIT_FRACTION else 1f
    private val effectiveTopInset get() = if (capturePreview) topInset else 0f

    private val topGapShare get() = if (capturePreview) 0.2f else 0.5f

    fun setImage(bmp: Bitmap) {
        bitmap = bmp
        result = null
        lines = null
        codes = emptyList()
        lineColorCache = null
        backdrop = if (capturePreview) BlurredBackdrop(bmp) else null
        selStart = -1
        selEnd = -1
        translations = null
        dropHeld()
        if (width > 0 && height > 0) resetFit()
        invalidate()
    }

    fun setContent(bmp: Bitmap, ocr: OcrEngine.Result, qr: List<QrScanner.Code> = emptyList()) {
        val sameImage = bitmap === bmp
        val index = LineIndex(ocr.words)
        val oldWords = result?.words.orEmpty()
        val moved = { word: Int ->
            oldWords.getOrNull(word)?.box?.let { index.nearestWord(it.centerX(), it.centerY()) } ?: -1
        }
        val start = moved(selStart)
        val end = moved(selEnd)
        dragAnchorWord = moved(dragAnchorWord)
        bitmap = bmp
        result = ocr
        lines = index
        codes = qr
        lineColorCache = null
        if (!sameImage) backdrop = if (capturePreview) BlurredBackdrop(bmp) else null
        selStart = min(start, end)
        selEnd = max(start, end)
        translations = null
        if (!sameImage && width > 0 && height > 0) resetFit()
        invalidate()
    }

    fun clear() {
        resetRegion()
        dropHeld()
        captureAnimator?.cancel()
        captureAnimator = null
        overlayAnimator?.cancel()
        overlayAnimator = null
        overlayAlpha = 0f
        drawnTranslations = null
        overlayBlocks = emptyList()
        lineColorCache = null
        captureProgress = 1f
        entryPending = false
        bitmap = null
        result = null
        lines = null
        codes = emptyList()
        backdrop = null
        selStart = -1
        selEnd = -1
        translations = null
        invalidate()
    }

    fun selectAll() {
        val r = result ?: return
        if (r.isEmpty) return
        selStart = 0
        selEnd = r.words.size - 1
        notifySelection()
        invalidate()
    }

    fun clearSelection() {
        if (selStart == -1) return
        selStart = -1
        selEnd = -1
        notifySelection()
        invalidate()
    }

    fun hasSelection() = selStart != -1

    val selectedLines: Set<Int>?
        get() {
            val r = result ?: return null
            if (selStart == -1) return null
            return (selStart..selEnd).mapTo(HashSet()) { r.words[it].lineId }
        }

    val selectedText: String?
        get() {
            val r = result ?: return null
            if (selStart == -1) return null
            val t = translations ?: return r.textOf(selStart, selEnd)

            val originals = r.lineTexts
            val sb = StringBuilder()
            var prev: OcrEngine.Word? = null
            for (i in selStart..selEnd) {
                val w = r.words[i]
                if (prev != null && prev.lineId == w.lineId) continue
                if (prev != null) sb.append(if (prev.rowId != w.rowId) "\n" else " ")
                sb.append(t.getOrNull(w.lineId) ?: originals[w.lineId])
                prev = w
            }
            return sb.toString()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (bitmap != null) resetFit()
        if (selStart != -1) notifySelection()
    }

    private fun refit() {
        if (bitmap == null || width == 0 || height == 0) return
        resetFit()
        if (selStart != -1) notifySelection()
        invalidate()
    }

    private class Fit(val scale: Float, val tx: Float, val ty: Float)

    private fun restFit(bmp: Bitmap): Fit {
        val availHeight = max(1f, height - effectiveTopInset)
        val scale = min(width.toFloat() / bmp.width, availHeight / bmp.height) * fitFraction
        return Fit(scale, (width - bmp.width * scale) / 2f, fittedTop(bmp.height * scale))
    }

    private fun coverFit(bmp: Bitmap): Fit {
        val scale = max(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        return Fit(
            scale,
            (width - bmp.width * scale) / 2f,
            (height - bmp.height * scale) / 2f,
        )
    }

    private fun resetFit() {
        val bmp = bitmap ?: return
        val rest = restFit(bmp)

        fitScale = rest.scale
        val fit = if (captureProgress >= 1f) rest else {
            val cover = coverFit(bmp)
            val p = captureProgress
            Fit(
                cover.scale + (rest.scale - cover.scale) * p,
                cover.tx + (rest.tx - cover.tx) * p,
                cover.ty + (rest.ty - cover.ty) * p,
            )
        }
        currentScale = fit.scale
        imageMatrix.reset()
        imageMatrix.postScale(fit.scale, fit.scale)
        imageMatrix.postTranslate(fit.tx, fit.ty)
        syncInverse()
    }

    fun playCaptureEntry() {
        captureAnimator?.cancel()
        captureProgress = 0f
        entryPending = true
        if (width > 0 && height > 0) resetFit()
        invalidate()
    }

    fun playCaptureExit(onEnd: () -> Unit) {
        if (bitmap == null || width == 0 || height == 0 || captureProgress <= 0f) {
            onEnd()
            return
        }
        entryPending = false
        animateCaptureTo(0f, EMPHASIZED_ACCELERATE, onEnd)
    }

    val isAnimatingCapture get() = captureAnimator != null

    val canPlayCaptureExit
        get() = bitmap != null && captureProgress > 0f && width > 0 && height > 0 && !isUserZoomed

    private val isUserZoomed get() = abs(currentScale - fitScale) > ZOOM_EPSILON

    private fun animateCaptureTo(
        target: Float,
        easing: PathInterpolator,
        onEnd: () -> Unit = {},
    ) {
        captureAnimator?.cancel()
        val start = captureProgress
        var cancelled = false
        captureAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = (CAPTURE_TRANSITION_MS * abs(target - start)).toLong().coerceAtLeast(1L)
            interpolator = easing
            addUpdateListener {
                captureProgress = it.animatedValue as Float
                resetFit()
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    captureAnimator = null
                    if (cancelled) return
                    captureProgress = target
                    resetFit()
                    invalidate()
                    onEnd()
                }
            })
            start()
        }
    }

    private fun fittedTop(contentHeight: Float) =
        effectiveTopInset + (height - effectiveTopInset - contentHeight) * topGapShare

    private fun clampTranslation() {
        val rect = mappedImageRect() ?: return
        val dx = if (rect.width() <= width) {
            (width - rect.width()) / 2f - rect.left
        } else when {
            rect.left > 0 -> -rect.left
            rect.right < width -> width - rect.right
            else -> 0f
        }
        val inset = effectiveTopInset
        val dy = if (rect.height() <= height - inset) {
            fittedTop(rect.height()) - rect.top
        } else when {
            rect.top > inset -> inset - rect.top
            rect.bottom < height -> height - rect.bottom
            else -> 0f
        }
        imageMatrix.postTranslate(dx, dy)
    }

    private fun onTransformed() {
        clampTranslation()
        syncInverse()
        invalidate()
        if (selStart != -1) notifySelection()
    }

    private var zoomAnimator: ValueAnimator? = null

    private fun animateZoomTo(target: Float, focusX: Float, focusY: Float) {
        zoomAnimator?.cancel()
        zoomAnimator = ValueAnimator.ofFloat(currentScale, target).apply {
            duration = ZOOM_ANIM_MS
            interpolator = EMPHASIZED_DECELERATE
            addUpdateListener { zoomTo(it.animatedValue as Float, focusX, focusY) }
            start()
        }
    }

    private fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        val factor = target / currentScale
        currentScale = target
        imageMatrix.postScale(factor, factor, focusX, focusY)
        onTransformed()
    }

    private fun syncInverse() {
        imageMatrix.invert(inverseMatrix)
    }

    private fun mappedImageRect(): RectF? {
        val bmp = bitmap ?: return null
        return RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()).also { imageMatrix.mapRect(it) }
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap
        val blur = backdrop

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)
        if (bmp != null && blur != null) blur.draw(canvas, width, height, captureProgress)
        if (bmp == null) return

        if (blur != null) {
            val radius = dp(PREVIEW_CORNER_RADIUS_DP) * captureProgress
            clipPath.rewind()
            clipPath.addRoundRect(mappedImageRect()!!, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawBitmap(bmp, imageMatrix, bitmapPaint)
            canvas.restore()
        } else {
            canvas.drawBitmap(bmp, imageMatrix, bitmapPaint)
        }

        if (entryPending) {
            entryPending = false
            post { if (captureProgress < 1f) animateCaptureTo(1f, EMPHASIZED_DECELERATE) }
        }

        if (heldAlpha > 0f) drawHeld(canvas)
        if (heldAlpha > 0f && objects.isNotEmpty()) drawObjects(canvas)

        if (regionDrawing) {
            drawRegion(canvas)
            return
        }

        val r = result ?: return
        val layer = canvas.saveLayerAlpha(null, (captureProgress * 255).toInt())
        drawCodes(canvas)
        val t = drawnTranslations
        val colors = overlayColors
        val styles = overlayStyles
        if (t != null && colors != null && styles != null && overlayAlpha > 0f) {
            canvas.save()
            canvas.concat(imageMatrix)
            drawTranslations(canvas, r, t, colors, styles, overlayAlpha)
            canvas.restore()
            if (selStart != -1) drawSelection(canvas, r)
        } else if (selStart == -1) drawHints(canvas, r) else drawSelection(canvas, r)
        canvas.restoreToCount(layer)
    }

    private fun drawRegion(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val f = regionFinish
        val out = if (f < 0f) 0f else ((f - 0.55f) / 0.45f).coerceIn(0f, 1f)
        regionDimPaint.alpha = (REGION_DIM_ALPHA * regionDim).toInt()
        canvas.drawRect(0f, 0f, w, h, regionDimPaint)
        regionDimPaint.alpha = REGION_DIM_ALPHA
        regionPath.computeBounds(regionBounds, true)
        val b = regionBounds

        if (f >= 0f) {
            canvas.save()
            canvas.clipPath(heldRectPath())
            bitmap?.let { canvas.drawBitmap(it, imageMatrix, bitmapPaint) }
            val band = b.width() * 0.6f + dp(40f)
            val x = b.left - band + (b.width() + band * 2) * EMPHASIZED_DECELERATE.getInterpolation(min(1f, f / 0.8f))
            shimmerPaint.shader = android.graphics.LinearGradient(
                x - band / 2, b.top, x + band / 2, b.bottom,
                intArrayOf(Color.TRANSPARENT, Color.argb((110 * (1f - out)).toInt(), 255, 255, 255), Color.TRANSPARENT),
                null, android.graphics.Shader.TileMode.CLAMP,
            )
            canvas.drawRect(b, shimmerPaint)
            canvas.restore()
        }

        sweepMatrix.setRotate(regionPhase * 360f)
        sweepMatrix.postTranslate(b.centerX(), b.centerY())
        regionSweep.setLocalMatrix(sweepMatrix)
        val grow = 1f + max(0f, f) * 0.6f
        val fade = if (f < 0f) 1f else 1f - EMPHASIZED_ACCELERATE.getInterpolation(f)
        for ((width, alpha) in REGION_GLOW) {
            regionStroke.strokeWidth = dp(width) * grow
            regionStroke.alpha = (alpha * fade).toInt()
            canvas.drawPath(if (f >= 0f) regionClosed else regionPath, regionStroke)
        }
        if (f >= 0f) drawHeldRect(canvas, 1f - fade)
        if (f < 0f) {
            val r = dp(22f)
            tipPaint.shader = android.graphics.RadialGradient(
                tipX, tipY, r, intArrayOf(Color.WHITE, Color.argb(120, 255, 255, 255), Color.TRANSPARENT),
                floatArrayOf(0f, 0.25f, 1f), android.graphics.Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(tipX, tipY, r, tipPaint)
        }
    }

    private fun startRegion(x: Float, y: Float) {
        finishAnimator?.cancel()
        regionFinish = -1f
        regionPath.rewind()
        regionPath.moveTo(x, y)
        tipX = x
        tipY = y
        regionDrawing = true
        if (!regionFx.isStarted) regionFx.start()
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun resetRegion() {
        finishAnimator?.cancel()
        finishAnimator = null
        regionFx.cancel()
        regionFinish = -1f
        regionDim = 0f
        regionDrawing = false
        regionPath.rewind()
        invalidate()
    }

    private fun finishRegion() {
        regionPath.computeBounds(regionBounds, true)
        val region = bitmapRegion(regionBounds) ?: return resetRegion()
        regionClosed.set(regionPath)
        regionClosed.close()
        heldBounds.set(region)
        objects = emptyList()
        performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
        )
        var cancelled = false
        finishAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = REGION_FINISH_MS
            addUpdateListener {
                regionFinish = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    finishAnimator = null
                    heldAlpha = regionDim
                    resetRegion()
                    listener?.onRegionSelected(region)
                }
            })
            start()
        }
    }

    private fun onRegionTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startRegion(event.x, event.y)
            MotionEvent.ACTION_MOVE -> if (regionDrawing) {
                for (i in 0 until event.historySize) {
                    regionPath.lineTo(event.getHistoricalX(i), event.getHistoricalY(i))
                }
                regionPath.lineTo(event.x, event.y)
                tipX = event.x
                tipY = event.y
            }
            MotionEvent.ACTION_UP -> if (regionDrawing) finishRegion()
            MotionEvent.ACTION_CANCEL -> resetRegion()
        }
        invalidate()
    }

    fun focusRegion(visible: RectF) {
        val b = heldBounds
        val top = max(visible.top, topInset)
        val availW = visible.width()
        val availH = visible.bottom - top
        if (b.isEmpty || availW <= 0f || availH <= 0f) return
        val scale = min(min(availW / b.width(), availH / b.height()) * REGION_FOCUS_FILL, fitScale * MAX_ZOOM)
        val target = Matrix()
        target.setScale(scale, scale)
        target.postTranslate(visible.centerX() - b.centerX() * scale, top + availH / 2f - b.centerY() * scale)
        animateMatrixTo(target)
    }

    fun highlightObjects(cutouts: List<Pair<Bitmap, Point>>) {
        val shadowBlur = Paint().apply { maskFilter = BlurMaskFilter(dp(OBJECT_SHADOW_DP) / currentScale, BlurMaskFilter.Blur.NORMAL) }
        val rimBlur = Paint().apply { maskFilter = BlurMaskFilter(dp(OBJECT_RIM_DP) / currentScale, BlurMaskFilter.Blur.OUTER) }
        val haloBlur = Paint().apply { maskFilter = BlurMaskFilter(dp(OBJECT_HALO_DP) / currentScale, BlurMaskFilter.Blur.OUTER) }
        objects = cutouts.map { (cutout, at) ->
            val shadowOffset = IntArray(2)
            val rimOffset = IntArray(2)
            val haloOffset = IntArray(2)
            HeldObject(
                cutout, at,
                cutout.extractAlpha(shadowBlur, shadowOffset), Point(at.x + shadowOffset[0], at.y + shadowOffset[1]),
                cutout.extractAlpha(rimBlur, rimOffset), Point(at.x + rimOffset[0], at.y + rimOffset[1]),
                cutout.extractAlpha(haloBlur, haloOffset), Point(at.x + haloOffset[0], at.y + haloOffset[1]),
                massCenter(cutout).apply { offset(at.x.toFloat(), at.y.toFloat()) },
            )
        }
        selectedObject = -1
        selectFade = 0f
        objectLift = 0f
        objectGlow.start()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun massCenter(cutout: Bitmap): android.graphics.PointF {
        val w = cutout.width
        val pixels = IntArray(w * cutout.height).also { cutout.getPixels(it, 0, w, 0, 0, w, cutout.height) }
        var sum = 0f
        var x = 0f
        var y = 0f
        pixels.forEachIndexed { i, p ->
            val a = Color.alpha(p).toFloat()
            sum += a
            x += a * (i % w)
            y += a * (i / w)
        }
        return android.graphics.PointF(x / sum, y / sum)
    }

    fun objectAt(x: Float, y: Float): Int {
        val p = floatArrayOf(x, y).also { inverseMatrix.mapPoints(it) }
        return objects.indexOfFirst { o ->
            val px = p[0].toInt() - o.at.x
            val py = p[1].toInt() - o.at.y
            px in 0 until o.cutout.width && py in 0 until o.cutout.height && Color.alpha(o.cutout.getPixel(px, py)) > OBJECT_HIT_ALPHA
        }
    }

    fun objectBounds(index: Int): RectF {
        val o = objects[index]
        return RectF(o.at.x.toFloat(), o.at.y.toFloat(), (o.at.x + o.cutout.width).toFloat(), (o.at.y + o.cutout.height).toFloat())
            .also { imageMatrix.mapRect(it) }
    }

    fun selectObject(index: Int) {
        selectedObject = index
        animateObjects(OBJECT_LIFT_MS) { selectFade = it }
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    private fun animateObjects(ms: Long, apply: (Float) -> Unit) {
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = EMPHASIZED_DECELERATE
            addUpdateListener {
                apply(it.animatedValue as Float)
                invalidate()
            }
            start()
        }
    }

    private fun drawObjects(canvas: Canvas) {
        val picked = objects.getOrNull(selectedObject)
        if (picked != null) {
            regionDimPaint.alpha = (OBJECT_DIM_ALPHA * selectFade * heldAlpha).toInt()
            canvas.drawPaint(regionDimPaint)
            regionDimPaint.alpha = REGION_DIM_ALPHA
        }
        canvas.save()
        canvas.concat(imageMatrix)
        objects.forEach { o ->
            if (o === picked) drawLifted(canvas, o, selectFade) else if (picked == null) drawGlow(canvas, o, objectLift)
        }
        canvas.restore()
    }

    private fun drawLifted(canvas: Canvas, o: HeldObject, f: Float) {
        val rise = EMPHASIZED_DECELERATE.getInterpolation(f)
        val scale = 1f + OBJECT_LIFT * rise
        canvas.save()
        canvas.scale(scale, scale, o.center.x, o.center.y)
        objectShadow.alpha = (OBJECT_SHADOW_ALPHA * rise * heldAlpha).toInt()
        canvas.drawBitmap(o.shadow, o.shadowAt.x.toFloat(), o.shadowAt.y + dp(OBJECT_SHADOW_DROP_DP) * rise / currentScale, objectShadow)
        objectPaint.alpha = (255 * heldAlpha).toInt()
        canvas.drawBitmap(o.cutout, o.at.x.toFloat(), o.at.y.toFloat(), objectPaint)
        drawGlow(canvas, o, objectLift)
        canvas.restore()
    }

    private fun drawGlow(canvas: Canvas, o: HeldObject, f: Float) {
        if (f >= 1f) return
        val fade = min(1f, f / OBJECT_GLOW_IN) * min(1f, (1f - f) / OBJECT_GLOW_OUT) * heldAlpha
        objectRim.shader = null
        objectRim.color = Color.WHITE
        objectRim.alpha = (OBJECT_HALO_ALPHA * fade).toInt()
        canvas.drawBitmap(o.halo, o.haloAt.x.toFloat(), o.haloAt.y.toFloat(), objectRim)
        sweepMatrix.setRotate(OBJECT_RIM_START + 360f * EMPHASIZED_DECELERATE.getInterpolation(f), o.center.x, o.center.y)
        objectRim.shader = android.graphics.SweepGradient(o.center.x, o.center.y, rimColors, rimStops).also { it.setLocalMatrix(sweepMatrix) }
        objectRim.alpha = (255 * fade).toInt()
        canvas.drawBitmap(o.halo, o.haloAt.x.toFloat(), o.haloAt.y.toFloat(), objectRim)
        canvas.drawBitmap(o.rim, o.rimAt.x.toFloat(), o.rimAt.y.toFloat(), objectRim)
    }

    fun releaseRegion() {
        objectGlow.cancel()
        val from = Matrix(imageMatrix)
        resetFit()
        val rest = Matrix(imageMatrix)
        imageMatrix.set(from)
        syncInverse()
        animateMatrixTo(rest)
        ValueAnimator.ofFloat(heldAlpha, 0f).apply {
            duration = REGION_FOCUS_MS
            interpolator = EMPHASIZED_ACCELERATE
            addUpdateListener {
                heldAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun animateMatrixTo(target: Matrix) {
        val from = FloatArray(9).also { imageMatrix.getValues(it) }
        val to = FloatArray(9).also { target.getValues(it) }
        val now = FloatArray(9)
        matrixAnimator?.cancel()
        matrixAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = REGION_FOCUS_MS
            interpolator = EMPHASIZED_DECELERATE
            addUpdateListener {
                val f = it.animatedValue as Float
                for (i in 0..8) now[i] = from[i] + (to[i] - from[i]) * f
                imageMatrix.setValues(now)
                currentScale = now[Matrix.MSCALE_X]
                syncInverse()
                invalidate()
            }
            start()
        }
    }

    fun grabEdge(x: Float, y: Float): Boolean {
        if (heldAlpha <= 0f || heldBounds.isEmpty) return false
        tmpRect.set(heldBounds)
        imageMatrix.mapRect(tmpRect)
        val t = dp(EDGE_GRAB_DP)
        val r = tmpRect
        if (x < r.left - t || x > r.right + t || y < r.top - t || y > r.bottom + t) return false
        val horizontal = when {
            abs(x - r.left) < t && abs(x - r.left) <= abs(x - r.right) -> EDGE_LEFT
            abs(x - r.right) < t -> EDGE_RIGHT
            else -> 0
        }
        val vertical = when {
            abs(y - r.top) < t && abs(y - r.top) <= abs(y - r.bottom) -> EDGE_TOP
            abs(y - r.bottom) < t -> EDGE_BOTTOM
            else -> 0
        }
        heldEdges = horizontal or vertical
        if (heldEdges == 0) return false
        objects = emptyList()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
        return true
    }

    fun dragEdge(x: Float, y: Float) {
        val bmp = bitmap ?: return
        val p = floatArrayOf(x, y).also { inverseMatrix.mapPoints(it) }
        val gap = dp(MIN_REGION_DP) / currentScale
        val b = heldBounds
        if (heldEdges and EDGE_LEFT != 0) b.left = p[0].coerceIn(0f, b.right - gap)
        if (heldEdges and EDGE_RIGHT != 0) b.right = p[0].coerceIn(b.left + gap, bmp.width.toFloat())
        if (heldEdges and EDGE_TOP != 0) b.top = p[1].coerceIn(0f, b.bottom - gap)
        if (heldEdges and EDGE_BOTTOM != 0) b.bottom = p[1].coerceIn(b.top + gap, bmp.height.toFloat())
        invalidate()
    }

    fun releaseEdge(): Rect {
        heldEdges = 0
        performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
        )
        return Rect().also { heldBounds.roundOut(it) }
    }

    private fun dropHeld() {
        objectGlow.cancel()
        matrixAnimator?.cancel()
        heldAlpha = 0f
        heldBounds.setEmpty()
        objects = emptyList()
    }

    private fun heldRectPath(): Path {
        tmpRect.set(heldBounds)
        imageMatrix.mapRect(tmpRect)
        heldRect.rewind()
        heldRect.addRoundRect(tmpRect, dp(REGION_RECT_CORNER_DP), dp(REGION_RECT_CORNER_DP), Path.Direction.CW)
        return heldRect
    }

    private fun drawHeld(canvas: Canvas) {
        canvas.save()
        canvas.clipOutPath(heldRectPath())
        regionDimPaint.alpha = (REGION_DIM_ALPHA * heldAlpha).toInt()
        canvas.drawPaint(regionDimPaint)
        regionDimPaint.alpha = REGION_DIM_ALPHA
        canvas.restore()
        drawHeldRect(canvas, heldAlpha)
        val r = tmpRect
        val long = dp(HANDLE_LENGTH_DP) / 2f
        val thick = dp(HANDLE_THICK_DP) / 2f
        edgeHandlePaint.alpha = (HANDLE_ALPHA * heldAlpha).toInt()
        for ((cx, cy, along) in listOf(
            Triple(r.centerX(), r.top, true), Triple(r.centerX(), r.bottom, true),
            Triple(r.left, r.centerY(), false), Triple(r.right, r.centerY(), false),
        )) {
            val hw = if (along) long else thick
            val hh = if (along) thick else long
            canvas.drawRoundRect(cx - hw, cy - hh, cx + hw, cy + hh, thick, thick, edgeHandlePaint)
        }
    }

    private fun drawHeldRect(canvas: Canvas, strength: Float) {
        val path = heldRectPath()
        sweepMatrix.setRotate(regionPhase * 360f)
        sweepMatrix.postTranslate(tmpRect.centerX(), tmpRect.centerY())
        regionSweep.setLocalMatrix(sweepMatrix)
        for ((width, alpha) in REGION_GLOW) {
            regionStroke.strokeWidth = dp(width)
            regionStroke.alpha = (alpha * strength).toInt()
            canvas.drawPath(path, regionStroke)
        }
    }

    private fun bitmapRegion(viewBox: RectF): Rect? {
        val bmp = bitmap ?: return null
        if (viewBox.width() < dp(MIN_REGION_DP) || viewBox.height() < dp(MIN_REGION_DP)) return null
        val mapped = RectF(viewBox).also { inverseMatrix.mapRect(it) }
        val out = Rect()
        mapped.roundOut(out)
        if (!out.intersect(0, 0, bmp.width, bmp.height) || out.width() < 2 || out.height() < 2) return null
        return out
    }

    fun snapshot(region: Rect): Bitmap? {
        val shot = Bitmap.createBitmap(bitmap ?: return null, region.left, region.top, region.width(), region.height())
        val r = result ?: return shot
        val t = translations ?: return shot
        val colors = overlayColors ?: return shot
        val styles = overlayStyles ?: return shot
        val translated = shot.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(translated)
        canvas.translate(-region.left.toFloat(), -region.top.toFloat())
        drawTranslations(canvas, r, t, colors, styles, 1f)
        return translated
    }

    private fun drawTranslations(
        canvas: Canvas,
        r: OcrEngine.Result,
        texts: List<String?>,
        colors: List<Pair<Int, Int>>,
        styles: List<Pair<Float, Float>>,
        opacity: Float,
    ) {
        val alpha = (opacity * 255f).toInt().coerceIn(0, 255)
        val inBlock = BooleanArray(r.lineBoxes.size)
        for (b in overlayBlocks) {
            val pad = b.layout.paint.textSize * 0.15f
            tmpRect.set(b.box)
            tmpRect.inset(-pad, -pad)
            overlayBgPaint.color = b.bg
            overlayBgPaint.alpha = alpha
            canvas.drawRoundRect(tmpRect, pad, pad, overlayBgPaint)
            b.paint.alpha = alpha
            canvas.save()
            canvas.translate(b.box.left, b.box.top)
            b.layout.draw(canvas)
            canvas.restore()
        }
        for (b in overlayBlocks) for (i in b.lines) inBlock[i] = true
        r.lineBoxes.forEachIndexed { i, box ->
            if (inBlock[i]) return@forEachIndexed
            val text = texts.getOrNull(i) ?: return@forEachIndexed
            val (bg, fg) = colors[i]
            val pad = box.height() * 0.12f
            tmpRect.set(box)
            tmpRect.inset(-pad, -pad)
            overlayBgPaint.color = bg
            overlayBgPaint.alpha = alpha
            canvas.drawRoundRect(tmpRect, pad, pad, overlayBgPaint)
            if (text.isEmpty()) return@forEachIndexed

            overlayTextPaint.color = fg
            overlayTextPaint.alpha = alpha
            overlayTextPaint.textSize = styles[i].first
            overlayTextPaint.textScaleX = styles[i].second
            val fm = overlayTextPaint.fontMetrics
            val baseline = box.centerY() - (fm.ascent + fm.descent) / 2f
            val rtl = isRtl(text)
            val centered = isCentered(listOf(box))
            overlayTextPaint.textAlign = when {
                centered -> Paint.Align.CENTER
                rtl -> Paint.Align.RIGHT
                else -> Paint.Align.LEFT
            }
            val x = when {
                centered -> box.centerX()
                rtl -> box.right
                else -> box.left
            }
            canvas.drawText(text, x, baseline, overlayTextPaint)
        }
    }

    private fun isRtl(text: String): Boolean {
        for (c in text) when (Character.getDirectionality(c)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
        }
        return false
    }

    private fun layoutBlocks(blocks: List<Translator.Block>, colors: List<Pair<Int, Int>>): List<DrawnBlock> {
        val r = result ?: return emptyList()
        return blocks.mapNotNull { block ->
            val ids = block.lines.filter { it in r.lineBoxes.indices && it in colors.indices }
            if (ids.isEmpty() || block.text.isBlank()) return@mapNotNull null
            val box = RectF(r.lineBoxes[ids[0]]).apply { ids.forEach { union(r.lineBoxes[it]) } }
            val width = box.width().toInt()
            if (width <= 0) return@mapNotNull null
            val sizes = ids.map { fontSize(r.lineTexts[it], r.lineBoxes[it].height()) }.sorted()
            val start = sizes[sizes.size / 2]
            val align = if (isCentered(ids.map { r.lineBoxes[it] })) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
            val paint = TextPaint(overlayTextPaint).apply {
                color = ids.groupingBy { colors[it].second }.eachCount().maxBy { it.value }.key
                textScaleX = 1f
                textAlign = Paint.Align.LEFT
            }
            var size = start
            var layout: StaticLayout
            while (true) {
                paint.textSize = size
                layout = StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, width)
                    .setAlignment(align)
                    .setIncludePad(false)
                    .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                    .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
                    .build()
                if (layout.height <= box.height() * 1.05f || size <= start * MIN_TEXT_SHRINK) break
                size *= 0.92f
            }
            if (layout.height > box.height()) box.bottom = box.top + layout.height
            DrawnBlock(box, colors[ids[0]].first, layout, paint, ids)
        }
    }

    private fun computeOverlayStyles(texts: List<String?>): List<Pair<Float, Float>> {
        val r = result ?: return emptyList()
        val paint = Paint(overlayTextPaint)
        val bases = r.lineBoxes.mapIndexed { i, box -> fontSize(r.lineTexts[i], box.height()) }
        val sizes = r.lineBoxes.mapIndexed { i, box ->
            val text = texts.getOrNull(i)
            val base = bases[i]
            if (text.isNullOrEmpty()) return@mapIndexed Float.MAX_VALUE
            paint.textSize = base
            val w = paint.measureText(text)
            if (w > box.width()) base * max(box.width() / w, MIN_TEXT_SHRINK) else base
        }
        val blockSize = HashMap<Int, Float>()
        sizes.forEachIndexed { i, s ->
            val b = r.lineBlocks[i]
            blockSize[b] = min(blockSize[b] ?: Float.MAX_VALUE, s)
        }
        return r.lineBoxes.mapIndexed { i, box ->
            val text = texts.getOrNull(i)
            if (text.isNullOrEmpty()) return@mapIndexed 0f to 1f
            val size = min(blockSize.getValue(r.lineBlocks[i]), bases[i])
            paint.textSize = size
            val w = paint.measureText(text)
            size to if (w > box.width()) max(box.width() / w, MIN_TEXT_SCALE_X) else 1f
        }
    }

    private fun fontSize(text: String, boxHeight: Float): Float {
        sizePaint.textSize = SIZE_PROBE
        sizePaint.getTextBounds(text, 0, text.length, sizeBounds)
        return if (sizeBounds.height() > 0) boxHeight * SIZE_PROBE / sizeBounds.height() else boxHeight * 0.8f
    }

    private fun isCentered(boxes: List<RectF>): Boolean {
        val w = bitmap?.width ?: return false
        val tolerance = w * CENTER_TOLERANCE
        if (boxes.maxOf { it.centerX() } - boxes.minOf { it.centerX() } > tolerance) return false
        if (boxes.size > 1) return boxes.maxOf { it.left } - boxes.minOf { it.left } > tolerance
        return abs(boxes[0].centerX() - w / 2f) < tolerance
    }

    private fun fadeOverlayTo(target: Float) {
        overlayAnimator?.cancel()
        if (overlayAlpha == target) {
            if (target == 0f) {
                drawnTranslations = null
                overlayBlocks = emptyList()
            }
            return
        }
        overlayAnimator = ValueAnimator.ofFloat(overlayAlpha, target).apply {
            duration = (OVERLAY_FADE_MS * abs(target - overlayAlpha)).toLong().coerceAtLeast(1L)
            interpolator = if (target > 0f) EMPHASIZED_DECELERATE else EMPHASIZED_ACCELERATE
            addUpdateListener {
                overlayAlpha = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    overlayAnimator = null
                    if (overlayAlpha == 0f) {
                        drawnTranslations = null
                        overlayBlocks = emptyList()
                        overlayStyles = null
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    private fun lineColors(): List<Pair<Int, Int>> =
        lineColorCache ?: computeOverlayColors().also { lineColorCache = it }

    private fun computeOverlayColors(): List<Pair<Int, Int>> {
        val src = bitmap ?: return emptyList()
        val r = result ?: return emptyList()

        val bmp = if (Build.VERSION.SDK_INT >= 26 && src.config == Bitmap.Config.HARDWARE)
            src.copy(Bitmap.Config.ARGB_8888, false) else src
        return r.lineBoxes.map { box ->
            val bg = borderColor(bmp, box)
            bg to inkColor(bmp, box, bg)
        }.also { if (bmp !== src) bmp.recycle() }
    }

    private fun inkColor(bmp: Bitmap, box: RectF, bg: Int): Int {
        val left = box.left.toInt().coerceIn(0, bmp.width - 1)
        val right = box.right.toInt().coerceIn(0, bmp.width - 1)
        val top = box.top.toInt().coerceIn(0, bmp.height - 1)
        val bottom = box.bottom.toInt().coerceIn(0, bmp.height - 1)
        val far = ArrayList<Int>()
        for (y in top..bottom step max(1, (bottom - top) / 12)) {
            for (x in left..right step max(1, (right - left) / 64)) {
                val c = bmp.getPixel(x, y)
                if (colorDistance(c, bg) > INK_MIN_DISTANCE) far.add(c)
            }
        }
        val bucket = far.groupBy { (Color.red(it) shr 5 shl 10) or (Color.green(it) shr 5 shl 5) or (Color.blue(it) shr 5) }
            .values.maxByOrNull { it.size } ?: return if (ColorUtils.calculateLuminance(bg) > 0.5) Color.BLACK else Color.WHITE
        return Color.rgb(bucket.sumOf { Color.red(it) } / bucket.size, bucket.sumOf { Color.green(it) } / bucket.size, bucket.sumOf { Color.blue(it) } / bucket.size)
    }

    private fun colorDistance(a: Int, b: Int): Int =
        abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))

    private fun borderColor(bmp: Bitmap, box: RectF): Int {
        val margin = max(2f, box.height() * 0.15f)
        val left = (box.left - margin).toInt().coerceIn(0, bmp.width - 1)
        val right = (box.right + margin).toInt().coerceIn(0, bmp.width - 1)
        val top = (box.top - margin).toInt().coerceIn(0, bmp.height - 1)
        val bottom = (box.bottom + margin).toInt().coerceIn(0, bmp.height - 1)
        var red = 0L; var green = 0L; var blue = 0L; var n = 0
        fun sample(x: Int, y: Int) {
            val c = bmp.getPixel(x, y)
            red += Color.red(c); green += Color.green(c); blue += Color.blue(c); n++
        }
        val stepX = max(1, (right - left) / 24)
        val stepY = max(1, (bottom - top) / 6)
        for (x in left..right step stepX) { sample(x, top); sample(x, bottom) }
        for (y in top..bottom step stepY) { sample(left, y); sample(right, y) }
        return Color.rgb((red / n).toInt(), (green / n).toInt(), (blue / n).toInt())
    }

    private fun drawHints(canvas: Canvas, r: OcrEngine.Result) {
        val colors = lineColors()
        r.lineBoxes.forEachIndexed { i, box ->
            val ink = colors.getOrNull(i)?.second ?: Color.WHITE
            hintPaint.color = ColorUtils.setAlphaComponent(ink, HINT_FILL_ALPHA)
            hintStroke.color = ColorUtils.setAlphaComponent(ink, HINT_STROKE_ALPHA)
            tmpRect.set(box)
            imageMatrix.mapRect(tmpRect)
            tmpRect.inset(-dp(2f), -dp(2f))
            val radius = tmpRect.height() * 0.25f
            canvas.drawRoundRect(tmpRect, radius, radius, hintPaint)
            canvas.drawRoundRect(tmpRect, radius, radius, hintStroke)
        }
    }

    private fun drawCodes(canvas: Canvas) {
        for (code in codes) {
            tmpRect.set(code.box)
            imageMatrix.mapRect(tmpRect)
            tmpRect.inset(-dp(4f), -dp(4f))
            canvas.drawRoundRect(tmpRect, dp(8f), dp(8f), codeFillPaint)
            canvas.drawRoundRect(tmpRect, dp(8f), dp(8f), handleStemPaint)
        }
    }

    private fun drawSelection(canvas: Canvas, r: OcrEngine.Result) {
        var first: RectF? = null
        var last: RectF? = null
        var i = selStart
        while (i <= selEnd) {
            val union = RectF(r.words[i].box)
            var j = i
            while (j + 1 <= selEnd && r.words[j + 1].lineId == r.words[i].lineId) {
                union.union(r.words[++j].box)
            }
            imageMatrix.mapRect(union)
            union.inset(-dp(3f), -dp(3f))
            canvas.drawRoundRect(union, dp(4f), dp(4f), selectionPaint)
            if (first == null) first = union
            last = union
            i = j + 1
        }
        first?.let {
            canvas.drawLine(it.left, it.top, it.left, it.bottom, handleStemPaint)
            canvas.drawCircle(it.left, it.top - handleRadius * 0.7f, handleRadius, handlePaint)
        }
        last?.let {
            canvas.drawLine(it.right, it.top, it.right, it.bottom, handleStemPaint)
            canvas.drawCircle(it.right, it.bottom + handleRadius * 0.7f, handleRadius, handlePaint)
        }
    }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean =
                dragMode == DragMode.NONE && detector.currentSpan >= minPinchSpan

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (dragMode != DragMode.NONE) return true

                if (detector.previousSpan < minPinchSpan || detector.currentSpan < minPinchSpan) {
                    return true
                }
                val step = detector.scaleFactor
                if (!step.isFinite() || step <= 0f) return true

                val target = (currentScale * step.coerceIn(MIN_SCALE_STEP, MAX_SCALE_STEP))
                    .coerceIn(fitScale, fitScale * MAX_ZOOM)
                zoomTo(target, detector.focusX, detector.focusY)
                return true
            }
        })

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onScroll(
                e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float,
            ): Boolean {
                if (dragMode != DragMode.NONE || scaleDetector.isInProgress) return false
                if (e1 != null && !pinched && bitmap != null && currentScale <= fitScale + ZOOM_EPSILON) {
                    clearSelection()
                    startRegion(e1.x, e1.y)
                    regionPath.lineTo(e2.x, e2.y)
                    tipX = e2.x
                    tipY = e2.y
                    invalidate()
                    return true
                }
                imageMatrix.postTranslate(-dx, -dy)
                onTransformed()
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val hit = wordAt(e.x, e.y)
                if (hit != -1) {
                    selStart = hit
                    selEnd = hit
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    notifySelection()
                } else {
                    clearSelection()
                    codeAt(e.x, e.y)?.let {
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        listener?.onCodeTapped(it)
                    }
                }
                invalidate()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                animateZoomTo(if (isUserZoomed) fitScale else fitScale * DOUBLE_TAP_ZOOM, e.x, e.y)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val hit = wordAt(e.x, e.y)
                if (hit != -1) {
                    dragMode = DragMode.SWEEP
                    dragAnchorWord = hit
                    selStart = hit
                    selEnd = hit
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    notifySelection()
                    invalidate()
                    return
                }
                if (bitmap != null) startPicking(e.x, e.y)
            }
        })

    init {
        gestureDetector.setIsLongpressEnabled(true)
        scaleDetector.isQuickScaleEnabled = false
        scaleDetector.isStylusScaleEnabled = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isAnimatingCapture || regionFinish >= 0f) return true
        if (colorPicking && event.actionMasked == MotionEvent.ACTION_DOWN && bitmap != null) {
            startPicking(event.x, event.y)
            return true
        }
        if (picking) {
            onPickTouch(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinched = false
                zoomAnimator?.cancel()
                matrixAnimator?.cancel()
            }
            MotionEvent.ACTION_POINTER_DOWN -> pinched = true
        }
        if (regionDrawing) {
            if (event.pointerCount == 1) {
                onRegionTouch(event)
            } else {
                if (regionDrawing) resetRegion()
                scaleDetector.onTouchEvent(event)
            }
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = when {
                    hitsHandle(event.x, event.y, start = true) -> DragMode.HANDLE_START
                    hitsHandle(event.x, event.y, start = false) -> DragMode.HANDLE_END
                    else -> DragMode.NONE
                }
                if (dragMode != DragMode.NONE) {
                    val start = dragMode == DragMode.HANDLE_START
                    val box = handleWordRect(start)
                    dragOffsetX = (if (start) box.left else box.right) - event.x
                    dragOffsetY = box.centerY() - event.y
                    parent?.requestDisallowInterceptTouchEvent(true)

                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode != DragMode.NONE && event.pointerCount == 1) {
                    onSelectionDrag(event.x, event.y)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode != DragMode.NONE) {
                    dragMode = DragMode.NONE
                    dragAnchorWord = -1
                    if (selStart != -1) notifySelection()
                    return true
                }
            }
        }
        var handled = scaleDetector.onTouchEvent(event)
        handled = gestureDetector.onTouchEvent(event) || handled
        return handled || super.onTouchEvent(event)
    }

    private fun onSelectionDrag(x: Float, y: Float) {
        val nearest = if (dragMode == DragMode.SWEEP) nearestWord(x, y)
        else nearestWord(x + dragOffsetX, y + dragOffsetY)
        if (nearest == -1) return
        val oldStart = selStart
        val oldEnd = selEnd
        when (dragMode) {
            DragMode.SWEEP -> {
                selStart = min(dragAnchorWord, nearest)
                selEnd = max(dragAnchorWord, nearest)
            }
            DragMode.HANDLE_START -> {
                if (nearest <= selEnd) selStart = nearest else {
                    selStart = selEnd
                    selEnd = nearest
                    dragMode = DragMode.HANDLE_END
                }
            }
            DragMode.HANDLE_END -> {
                if (nearest >= selStart) selEnd = nearest else {
                    selEnd = selStart
                    selStart = nearest
                    dragMode = DragMode.HANDLE_START
                }
            }
            DragMode.NONE -> return
        }
        if (selStart != oldStart || selEnd != oldEnd) {
            performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 27) HapticFeedbackConstants.TEXT_HANDLE_MOVE
                else HapticFeedbackConstants.CONTEXT_CLICK
            )
            notifySelection()
            invalidate()
        }
    }

    private fun onPickTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> pickAt(event.x, event.y)
            MotionEvent.ACTION_UP -> {
                picking = false
                fadeLoupeTo(0f)
                performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                listener?.onColorPicked(pickColor)
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                picking = false
                fadeLoupeTo(0f)
            }
        }
    }

    private fun startPicking(x: Float, y: Float) {
        picking = true
        parent?.requestDisallowInterceptTouchEvent(true)
        pickAt(x, y)
        loupeSideAnimator?.cancel()
        loupeSide = if (loupeBelow) 1f else -1f
        fadeLoupeTo(1f)
    }

    private fun pickAt(x: Float, y: Float) {
        val bmp = bitmap ?: return
        val p = toBitmapSpace(x, y)
        val color = bmp.getPixel(p[0].toInt().coerceIn(0, bmp.width - 1), p[1].toInt().coerceIn(0, bmp.height - 1))
        pickColor = color
        pickX = x
        pickY = y
        val reach = topInset + dp(LOUPE_RADIUS_DP) * 2 + dp(LOUPE_GAP_DP)
        val below = if (loupeBelow) y < reach + dp(LOUPE_GAP_DP) else y < reach
        if (below != loupeBelow) {
            loupeBelow = below
            loupeSideAnimator?.cancel()
            loupeSideAnimator = ValueAnimator.ofFloat(loupeSide, if (below) 1f else -1f).apply {
                duration = LOUPE_FLIP_MS
                interpolator = EMPHASIZED_DECELERATE
                addUpdateListener {
                    loupeSide = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        invalidate()
    }

    private fun fadeLoupeTo(target: Float) {
        loupeAnimator?.cancel()
        loupeAnimator = ValueAnimator.ofFloat(loupeAlpha, target).apply {
            duration = LOUPE_FADE_MS
            interpolator = if (target > 0f) EMPHASIZED_DECELERATE else EMPHASIZED_ACCELERATE
            addUpdateListener {
                loupeAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        val bmp = bitmap ?: return
        if (loupeAlpha <= 0f) return
        val r = dp(LOUPE_RADIUS_DP)
        val cx = pickX.coerceIn(r, width - r)
        val cy = pickY + (r + dp(LOUPE_GAP_DP)) * loupeSide
        val grow = 0.6f + 0.4f * loupeAlpha
        canvas.save()
        canvas.scale(grow, grow, pickX, pickY)
        canvas.saveLayerAlpha(null, (loupeAlpha * 255).toInt())
        loupePath.rewind()
        loupePath.addCircle(cx, cy, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(loupePath)
        loupeMatrix.set(imageMatrix)
        loupeMatrix.postScale(LOUPE_ZOOM, LOUPE_ZOOM, pickX, pickY)
        loupeMatrix.postTranslate(cx - pickX, cy - pickY)
        canvas.drawBitmap(bmp, loupeMatrix, loupeBitmapPaint)
        canvas.restore()
        val ink = if (ColorUtils.calculateLuminance(pickColor) > 0.5) Color.BLACK else Color.WHITE
        loupeRing.color = ink
        loupeRing.strokeWidth = dp(1.5f)
        canvas.drawCircle(cx, cy, dp(5f), loupeRing)
        loupeRing.color = pickColor
        loupeRing.strokeWidth = dp(5f)
        canvas.drawCircle(cx, cy, r, loupeRing)
        loupeOutline.strokeWidth = dp(1f)
        canvas.drawCircle(cx, cy, r + dp(2f), loupeOutline)
        canvas.restore()
        canvas.restore()
    }

    private fun toBitmapSpace(x: Float, y: Float): FloatArray =
        floatArrayOf(x, y).also { inverseMatrix.mapPoints(it) }

    private fun wordAt(vx: Float, vy: Float): Int {
        val index = lines ?: return -1
        val (x, y) = toBitmapSpace(vx, vy)
        return index.wordAt(x, y, slop = dp(6f) / currentScale)
    }

    private fun codeAt(vx: Float, vy: Float): QrScanner.Code? {
        val (x, y) = toBitmapSpace(vx, vy)
        val slop = dp(6f) / currentScale
        return codes.firstOrNull {
            x >= it.box.left - slop && x <= it.box.right + slop &&
                y >= it.box.top - slop && y <= it.box.bottom + slop
        }
    }

    private fun nearestWord(vx: Float, vy: Float): Int {
        val index = lines ?: return -1
        val (x, y) = toBitmapSpace(vx, vy)
        return index.nearestWord(x, y)
    }

    private fun handleWordRect(start: Boolean): RectF {
        val words = result!!.words
        return RectF(words[if (start) selStart else selEnd].box).also {
            imageMatrix.mapRect(it)
            it.inset(-dp(3f), -dp(3f))
        }
    }

    private fun hitsHandle(x: Float, y: Float, start: Boolean): Boolean {
        if (selStart == -1 || result == null) return false
        val rect = handleWordRect(start)
        val hx = if (start) rect.left else rect.right
        val hy = if (start) rect.top - handleRadius * 0.7f else rect.bottom + handleRadius * 0.7f
        return abs(x - hx) < handleTouchRadius && abs(y - hy) < handleTouchRadius
    }

    private fun notifySelection() {
        listener?.onSelectionChanged(selectedText)
    }

    companion object {
        private const val SELECTION_ALPHA = 0x66
        private const val HINT_FILL_ALPHA = 40
        private const val HINT_STROKE_ALPHA = 90
        private const val CODE_FILL_ALPHA = 0x33
        private const val REGION_DIM_ALPHA = 0x80
        private const val MIN_REGION_DP = 24f
        private const val EDGE_GRAB_DP = 28f
        private const val HANDLE_LENGTH_DP = 22f
        private const val HANDLE_THICK_DP = 4f
        private const val HANDLE_ALPHA = 230
        private const val EDGE_LEFT = 1
        private const val EDGE_RIGHT = 2
        private const val EDGE_TOP = 4
        private const val EDGE_BOTTOM = 8
        private const val REGION_SWEEP_MS = 1600L
        private const val REGION_FINISH_MS = 650L
        private const val REGION_FOCUS_MS = 650L
        private const val REGION_FOCUS_FILL = 0.85f
        private const val REGION_RECT_CORNER_DP = 12f
        private const val REGION_DIM_STEP = 0.08f
        private val REGION_COLORS = intArrayOf(
            0xFF4285F4.toInt(), 0xFFA142F4.toInt(), 0xFFEA4335.toInt(),
            0xFFFBBC05.toInt(), 0xFF34A853.toInt(), 0xFF4285F4.toInt(),
        )
        private val REGION_GLOW = listOf(22f to 35, 12f to 80, 6f to 170, 3f to 255)
        private const val OBJECT_LIFT_MS = 1400L
        private const val OBJECT_GLOW_IN = 0.2f
        private const val OBJECT_GLOW_OUT = 0.35f
        private const val OBJECT_HALO_ALPHA = 150
        private const val OBJECT_LIFT = 0.025f
        private const val OBJECT_DIM_ALPHA = 90
        private const val OBJECT_SHADOW_DP = 10f
        private const val OBJECT_SHADOW_DROP_DP = 6f
        private const val OBJECT_SHADOW_ALPHA = 150
        private const val OBJECT_RIM_DP = 2f
        private const val OBJECT_HALO_DP = 8f
        private const val OBJECT_RIM_START = -90f
        private const val OBJECT_HIT_ALPHA = 64

        const val CAPTURE_TRANSITION_MS = 420f

        private const val ZOOM_EPSILON = 0.001f

        private const val MAX_ZOOM = 12f
        private const val DOUBLE_TAP_ZOOM = 2.5f
        private const val ZOOM_ANIM_MS = 320L

        private const val MIN_SCALE_STEP = 0.5f
        private const val MAX_SCALE_STEP = 2f

        val EMPHASIZED_DECELERATE = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)

        val EMPHASIZED_ACCELERATE = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)

        private const val OVERLAY_FADE_MS = 180f

        private const val MIN_TEXT_SHRINK = 0.6f
        private const val SIZE_PROBE = 100f
        private const val CENTER_TOLERANCE = 0.03f
        private const val INK_MIN_DISTANCE = 120
        private const val MIN_TEXT_SCALE_X = 0.7f

        private const val CAPTURE_FIT_FRACTION = 0.87f
        private const val PREVIEW_CORNER_RADIUS_DP = 24f

        private const val LOUPE_RADIUS_DP = 32f
        private const val LOUPE_ZOOM = 4f
        private const val LOUPE_FADE_MS = 200L
        private const val LOUPE_GAP_DP = 72f
        private const val LOUPE_FLIP_MS = 450L
    }
}
