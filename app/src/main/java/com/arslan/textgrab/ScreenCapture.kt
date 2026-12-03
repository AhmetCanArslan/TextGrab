package com.arslan.textgrab

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.Toast
import com.arslan.textgrab.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object CaptureHolder {
    private const val MAX_AGE_MS = 30_000L

    class Capture(val bitmap: Bitmap, val reading: Deferred<OcrEngine.Reading>)

    private var capture: Capture? = null
    private var putAt = 0L

    @Synchronized
    fun put(c: Capture) {
        capture?.reading?.cancel()
        capture = c
        putAt = SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun take(): Capture? {
        val c = capture ?: return null
        capture = null
        if (SystemClock.elapsedRealtime() - putAt <= MAX_AGE_MS) return c
        c.reading.cancel()
        return null
    }
}

object ScreenCapture {
    private const val CONNECT_TIMEOUT_MS = 2_000L
    private const val CAPTURE_RETRY_MS = 400L
    private const val CONSENT_DISMISS_MS = 400L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    val viaAccessibility: Boolean get() = Build.VERSION.SDK_INT >= 30

    fun isEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val component = ComponentName(context, CaptureService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == component }
    }

    fun captureAndOpen(context: Context, delayMs: Long = 0L): Job {
        val app = context.applicationContext
        job?.cancel()
        return scope.launch {
            val launcher: Context
            val bitmap: Bitmap?
            if (Build.VERSION.SDK_INT >= 30) {
                val service = connect(app)
                if (service == null) {
                    Toast.makeText(app, R.string.a11y_not_ready, Toast.LENGTH_LONG).show()
                    return@launch
                }
                launcher = service
                if (delayMs > 0) {
                    OcrEngine.warmUp()
                    delay(delayMs)
                }
                bitmap = retryOnce { service.capture() }
            } else {
                launcher = app
                OcrEngine.warmUp()
                if (!ProjectionCapture.isReady) {
                    if (!ProjectionCapture.request(app)) return@launch
                    delay(CONSENT_DISMISS_MS)
                } else if (delayMs > 0) {
                    delay(delayMs)
                }
                bitmap = retryOnce { ProjectionCapture.capture(app) }
            }
            if (bitmap == null) {
                Toast.makeText(app, R.string.capture_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val reading = scope.async(Dispatchers.Main) { OcrEngine.read(bitmap) }
            CaptureHolder.put(CaptureHolder.Capture(bitmap, reading))
            runCatching { launcher.startActivity(viewerIntent(app)) }.onFailure {
                CaptureHolder.take()?.reading?.cancel()
                OcrEngine.release()
            }
        }.also { job = it }
    }

    private suspend fun retryOnce(capture: suspend () -> Bitmap?): Bitmap? =
        capture() ?: run {
            delay(CAPTURE_RETRY_MS)
            capture()
        }

    fun prewarm(context: Context) {
        if (job?.isActive == true) return
        val themed = ContextThemeWrapper(context.applicationContext, R.style.Theme_TextGrab)
        Looper.myQueue().addIdleHandler {
            if (job?.isActive != true) {
                runCatching { ActivityMainBinding.inflate(LayoutInflater.from(themed)) }
                scope.launch {
                    runCatching { OcrEngine.read(Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)) }
                    OcrEngine.release()
                }
            }
            false
        }
    }

    private suspend fun connect(context: Context): CaptureService? {
        if (!isEnabled(context)) return null
        return withTimeoutOrNull(CONNECT_TIMEOUT_MS) { CaptureService.instance.filterNotNull().first() }
    }

    private fun viewerIntent(context: Context) = Intent(context, CaptureViewerActivity::class.java)
        .putExtra(MainActivity.EXTRA_CAPTURED_SCREEN, true)
        .addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION
        )
}
