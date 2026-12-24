package com.arslan.textgrab

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Environment
import android.provider.MediaStore
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import java.io.File
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.view.updateLayoutParams
import android.view.Gravity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import androidx.core.view.doOnLayout
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.nl.translate.TranslateLanguage
import com.arslan.textgrab.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

open class MainActivity : AppCompatActivity(), SelectableOcrView.Listener {
    companion object {
        private var searchApps: List<Triple<android.content.pm.ResolveInfo, CharSequence, android.graphics.drawable.Drawable>>? = null
        private var searchAppsSeq = 0
        private val searchAppsLock = kotlinx.coroutines.sync.Mutex()
        const val EXTRA_CAPTURED_SCREEN = "com.arslan.textgrab.CAPTURED_SCREEN"
        const val ACTION_CAMERA_PHOTO = "com.arslan.textgrab.action.CAMERA_PHOTO"

        private const val STATE_LAUNCHED_FOR_CAMERA = "launched_for_camera"
        private const val TOP_BAR_MORPH_MS = 350L
        private const val TOP_BAR_SLIDE_MS = 350L
        private const val BUTTON_PRESS_SCALE = 0.88f
        private const val SPRING_TENSION = 2.5f
        private const val SPRING_MS = 320L
        private const val STATE_CAMERA_OPEN = "camera_open"

        private const val BACK_PEEK = 0.4f
        private const val SHEET_SLIDE_MS = 220L

        private const val SPLASH_FADE_MS = 150L

        private const val TOOLBAR_DELAY = 0.35f
        private const val TOOLBAR_DURATION = 0.5f
        private const val TOOLBAR_SLIDE = 0.4f

        private const val TOOLBAR_SLIDE_FALLBACK_PX = 96

        private val OPENABLE_SCHEMES = setOf("http", "https", "mailto", "tel", "sms", "smsto", "geo")
    }

    private lateinit var binding: ActivityMainBinding
    private var currentBitmap: Bitmap? = null
    private var currentResult: OcrEngine.Result? = null
    private var launchedWithImage = false
    private var translateJob: Job? = null
    private var ocrJob: Job? = null
    private var selectionJob: Job? = null

    private var contentReady = false

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) openImage(uri)
        }

    private var pendingSave: Bitmap? = null

    private val requestStorage =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val shot = pendingSave
            pendingSave = null
            if (granted && shot != null) saveRegion(shot)
            else if (shot != null) Snackbar.make(binding.root, R.string.region_save_failed, Snackbar.LENGTH_SHORT).show()
        }

    private val cameraFile by lazy { CameraActivity.photoFile(this) }

    private var launchedForCamera = false
    private var cameraOpen = false
    private var viewingPickedImage = false

    private val takePhoto =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            cameraOpen = false
            when {
                result.resultCode == RESULT_OK -> openImage(Uri.fromFile(cameraFile))
                launchedForCamera -> finish()
                binding.viewerGroup.isVisible -> Unit
                this is CaptureViewerActivity -> finish()
                else -> showHome()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        val capturing = intent?.getBooleanExtra(EXTRA_CAPTURED_SCREEN, false) == true
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        lifecycleScope.launch { imageSearchApps() }

        splash.setKeepOnScreenCondition { !contentReady }

        if (capturing) {
            splash.setOnExitAnimationListener { provider -> provider.remove() }
        } else if (Build.VERSION.SDK_INT < 31) {
            splash.setOnExitAnimationListener { provider ->
                provider.view.animate()
                    .alpha(0f)
                    .setDuration(SPLASH_FADE_MS)
                    .withEndAction { provider.remove() }
            }
        }
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val base = resources.getDimensionPixelSize(R.dimen.home_top_space)
            binding.homeGroup.updatePadding(top = base + bars.top, bottom = base + bars.bottom)
            insets
        }

        binding.ocrView.listener = this

        binding.topBar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            binding.ocrView.topInset = v.bottom.toFloat()

            binding.ocrProgress.translationY = v.bottom.toFloat()
        }

        binding.btnPick.setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        binding.btnCamera.isVisible =
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
        binding.btnCamera.setOnClickListener { launchCamera() }
        binding.btnSourceCamera.isVisible = binding.btnCamera.isVisible
        binding.btnColorPick.addOnCheckedChangeListener { _, checked -> binding.ocrView.colorPicking = checked }
        for (button in binding.topBar.descendants.filterIsInstance<com.google.android.material.button.MaterialButton>()) {
            button.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        springScale(v, BUTTON_PRESS_SCALE, SelectableOcrView.EMPHASIZED_DECELERATE)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        springScale(v, 1f, OvershootInterpolator(SPRING_TENSION))
                }
                false
            }
        }
        binding.btnSourcePick.setOnClickListener { binding.btnPick.performClick() }
        binding.btnSourceCamera.setOnClickListener {
            cameraOpen = true
            takePhoto.launch(Intent(this, CameraActivity::class.java))
        }
        OcrEngine.warmUp()

        binding.btnAccessibility.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.a11y_disclosure_title)
                .setMessage(R.string.a11y_disclosure_body)
                .setNegativeButton(R.string.a11y_decline, null)
                .setPositiveButton(R.string.a11y_accept) { _, _ ->
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                }
                .show()
        }

        binding.btnSetAssistant.setOnClickListener {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            }.onFailure {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS)) }
            }
        }

        val adbCommand = "adb shell am broadcast --receiver-foreground " +
            "-a ${CaptureReceiver.ACTION_CAPTURE} -p $packageName"
        binding.adbCommand.text = adbCommand
        binding.adbRow.setOnClickListener { copyToClipboard(adbCommand) }

        val adbCameraCommand =
            "adb shell am start -n $packageName/${CameraActivity::class.java.name}"
        binding.adbCameraCommand.text = adbCameraCommand
        binding.adbCameraRow.isVisible = binding.btnCamera.isVisible
        binding.adbCameraRow.setOnClickListener { copyToClipboard(adbCameraCommand) }
        applySegmentShapes(binding.hintRow, binding.adbRow, binding.adbCameraRow)

        binding.rowTargetLanguage.setOnClickListener { chooseTargetLanguage() }
        binding.rowLanguagePacks.setOnClickListener {
            LanguagePacksSheet(this) { refreshTranslationRows() }.show()
        }
        binding.rowEngine.setOnClickListener {
            startActivity(Intent(this, TranslationEnginesActivity::class.java))
        }

        val updatePrefs = getSharedPreferences(UpdateChecker.PREFS, MODE_PRIVATE)
        binding.switchAutoUpdate.isChecked = updatePrefs.getBoolean(UpdateChecker.KEY_AUTO_CHECK, false)
        binding.rowAutoUpdate.setOnClickListener {
            binding.switchAutoUpdate.toggle()
            updatePrefs.edit().putBoolean(UpdateChecker.KEY_AUTO_CHECK, binding.switchAutoUpdate.isChecked).apply()
        }
        if (savedInstanceState == null && this !is CaptureViewerActivity && binding.switchAutoUpdate.isChecked) {
            lifecycleScope.launch {
                val release = withContext(Dispatchers.IO) { runCatching { UpdateChecker.fetchLatest() }.getOrNull() }
                if (release != null && UpdateChecker.shouldOffer(this@MainActivity, release)) {
                    UpdateChecker.showDialog(this@MainActivity, release)
                }
            }
        }

        binding.rowCheckUpdate.setOnClickListener { row ->
            row.isEnabled = false
            binding.updateProgress.show()
            lifecycleScope.launch {
                val release = withContext(Dispatchers.IO) { runCatching { UpdateChecker.fetchLatest() }.getOrNull() }
                binding.updateProgress.hide()
                row.isEnabled = true
                when {
                    release == null -> Snackbar.make(binding.root, R.string.update_check_failed, Snackbar.LENGTH_SHORT).show()
                    UpdateChecker.isNewer(release.tag, BuildConfig.VERSION_NAME) -> UpdateChecker.showDialog(this@MainActivity, release)
                    else -> Snackbar.make(binding.root, R.string.update_up_to_date, Snackbar.LENGTH_SHORT).show()
                }
            }
        }

        binding.rowContactDeveloper.setOnClickListener {
            val address = getString(R.string.contact_developer_email)
            val subject = Uri.encode(getString(R.string.contact_developer_subject))
            runCatching { startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$address?subject=$subject"))) }
                .onFailure { Snackbar.make(binding.root, R.string.contact_developer_no_app, Snackbar.LENGTH_SHORT).show() }
        }
        binding.rowDonate.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.buymeacoffee_url)))) }
        }
        binding.btnBack.setOnClickListener { onBackFromViewer() }
        binding.btnTextMode.setOnClickListener { showTextSheet() }
        binding.btnTranslateAll.setOnClickListener {
            if (binding.ocrView.translations != null) resetTranslation() else translateScreen()
        }
        binding.btnTranslateAll.setOnLongClickListener {
            chooseTargetLanguage()
            true
        }

        binding.toolbarCopy.setOnClickListener {
            withSelectedText {
                copyToClipboard(it)
                binding.ocrView.clearSelection()
            }
        }
        binding.toolbarSelectAll.setOnClickListener { binding.ocrView.selectAll() }
        binding.toolbarShare.setOnClickListener { withSelectedText(::shareText) }
        binding.toolbarTranslate.setOnClickListener {
            val lines = binding.ocrView.selectedLines ?: return@setOnClickListener
            binding.ocrView.clearSelection()
            translateScreen(lines)
        }
        binding.toolbarSearch.setOnClickListener { withSelectedText(::searchWeb) }

        onBackPressedDispatcher.addCallback(this) {
            when {
                binding.ocrView.hasSelection() -> binding.ocrView.clearSelection()
                binding.viewerGroup.isVisible -> onBackFromViewer()
                else -> closeScreen()
            }
        }

        if (savedInstanceState != null) {
            if (intent.action == ACTION_CAMERA_PHOTO) intent.action = Intent.ACTION_MAIN
            cameraOpen = savedInstanceState.getBoolean(STATE_CAMERA_OPEN)
            launchedForCamera = cameraOpen && savedInstanceState.getBoolean(STATE_LAUNCHED_FOR_CAMERA)
        }
        handleIntent(intent)

        binding.root.post { contentReady = true }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LAUNCHED_FOR_CAMERA, launchedForCamera)
        outState.putBoolean(STATE_CAMERA_OPEN, cameraOpen)
    }

    override fun onResume() {
        super.onResume()
        refreshSetup()
        refreshTranslationRows()
    }

    override fun onStop() {
        super.onStop()
        if (ocrJob?.isActive == true || translateJob?.isActive == true) return
        OcrEngine.release()
        Translator.release()
    }

    private fun refreshSetup() {
        binding.btnAccessibility.isVisible = ScreenCapture.viaAccessibility && !ScreenCapture.isEnabled(this)
        binding.btnSetAssistant.isVisible = !isAssistantApp()
        val needsSetup = binding.btnAccessibility.isVisible || binding.btnSetAssistant.isVisible
        binding.setupHeader.isVisible = needsSetup
        binding.setupCard.isVisible = needsSetup
        applySegmentShapes(binding.btnAccessibility, binding.btnSetAssistant)
    }

    private fun applySegmentShapes(vararg rows: MaterialCardView) {
        val shown = rows.filter { it.isVisible }
        shown.forEachIndexed { index, row ->
            val shape = when {
                shown.size == 1 -> com.google.android.material.R.style.ShapeAppearance_Material3_ListItem_Single
                index == 0 -> com.google.android.material.R.style.ShapeAppearance_Material3_ListItem_First
                index == shown.lastIndex -> com.google.android.material.R.style.ShapeAppearance_Material3_ListItem_Last
                else -> com.google.android.material.R.style.ShapeAppearance_Material3_ListItem_Middle
            }
            row.shapeAppearanceModel = ShapeAppearanceModel.builder(this, shape, 0).build()
        }
    }

    private fun refreshTranslationRows() {
        binding.textTargetLanguage.text = Translator.displayName(Translator.defaultTarget(this))
        val engine = EngineSettings.selected(this)
        binding.textEngine.text = getString(engine.title).let {
            if (engine.isCloud) getString(R.string.engine_row_summary_cloud, it) else it
        }

        binding.rowLanguagePacks.isVisible = !engine.isCloud
        lifecycleScope.launch {
            val count = runCatching { Translator.downloadedLanguages().size }.getOrNull() ?: return@launch
            binding.textLanguagePacks.text = getString(R.string.language_packs_summary, count)
        }
    }

    private fun isAssistantApp(): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val roles = getSystemService(android.app.role.RoleManager::class.java) ?: return false
        return roles.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)
    }

    override fun onDestroy() {
        clearViewerContent()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }

        val photoTaken = intent.action == ACTION_CAMERA_PHOTO
        val captureRequested = intent.getBooleanExtra(EXTRA_CAPTURED_SCREEN, false)
        intent.removeExtra(EXTRA_CAPTURED_SCREEN)
        intent.action = Intent.ACTION_MAIN
        intent.data = null

        when {
            uri != null -> {
                launchedWithImage = true
                openImage(uri)
            }
            captureRequested -> {
                val captured = CaptureHolder.take()
                if (captured != null) {
                    if (this is CaptureViewerActivity && captured.bitmap.width > captured.bitmap.height) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                    launchedWithImage = true
                    openCapture(captured)
                } else if (this is CaptureViewerActivity) finish() else showHome()
            }
            else -> {
                CaptureHolder.take()?.reading?.cancel()
                when {
                    photoTaken -> {
                        launchedForCamera = true
                        openImage(Uri.fromFile(cameraFile))
                    }
                    cameraOpen -> showCameraPending()
                    else -> showHome()
                }
            }
        }
    }

    private fun launchCamera() {
        cameraOpen = true
        showCameraPending()
        takePhoto.launch(Intent(this, CameraActivity::class.java))
    }

    private fun showCameraPending() {
        clearViewerContent()
        viewingPickedImage = false
        binding.homeGroup.isVisible = false
        binding.viewerGroup.isVisible = false
        binding.progressGroup.isVisible = false
    }

    private fun openImage(uri: Uri) {
        viewingPickedImage = true
        setCapturePreview(true)

        showViewer(loading = true)
        startOcr {
            try {
                val bitmap = try {
                    ImageLoader.load(this@MainActivity, uri)
                } finally {
                    if (uri.path == cameraFile.path) cameraFile.delete()
                }
                showImage(bitmap)
                binding.ocrView.playCaptureEntry()
                playToolbarEntry()
                recognize(bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("TextGrab", "Failed to open $uri", e)
                showHome()
                Snackbar.make(
                    binding.root,
                    getString(R.string.load_failed, e.localizedMessage ?: ""),
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openCapture(capture: CaptureHolder.Capture) {
        viewingPickedImage = false
        setCapturePreview(true)
        clearOpenTransition()

        showImage(capture.bitmap)
        binding.ocrView.playCaptureEntry()
        playToolbarEntry()
        startOcr { recognize(capture.bitmap, capture.reading) }
    }

    private fun setCapturePreview(on: Boolean) {
        binding.ocrView.capturePreview = on
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = !on && !night
    }

    private fun clearOpenTransition() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun closeScreen() = if (this is CaptureViewerActivity) finishAndRemoveTask() else finish()

    private fun hideFromRecents() {
        if (this !is CaptureViewerActivity) return
        getSystemService(ActivityManager::class.java)?.appTasks?.forEach { it.setExcludeFromRecents(true) }
    }

    private fun finishWithoutTransition() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
            finish()
        } else {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun playToolbarEntry() {
        val bar = binding.topBar
        bar.alpha = 0f
        bar.translationY = -bar.height.coerceAtLeast(TOOLBAR_SLIDE_FALLBACK_PX) * TOOLBAR_SLIDE
        bar.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay((SelectableOcrView.CAPTURE_TRANSITION_MS * TOOLBAR_DELAY).toLong())
            .setDuration((SelectableOcrView.CAPTURE_TRANSITION_MS * TOOLBAR_DURATION).toLong())
            .setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)

        binding.ocrProgress.alpha = 0f
        binding.ocrProgress.animate()
            .alpha(1f)
            .setStartDelay((SelectableOcrView.CAPTURE_TRANSITION_MS * TOOLBAR_DELAY).toLong())
            .setDuration((SelectableOcrView.CAPTURE_TRANSITION_MS * TOOLBAR_DURATION).toLong())
            .setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)
    }

    private fun startOcr(block: suspend () -> Unit) {
        ocrJob?.cancel()
        ocrJob = lifecycleScope.launch { block() }
    }

    private fun showImage(bitmap: Bitmap) {
        resetTranslation()
        binding.mainActions.isVisible = true
        binding.selectionActions.isVisible = false
        for (v in arrayOf(binding.topBar, binding.ocrProgress)) {
            v.animate().cancel()
            v.alpha = 1f
        }

        binding.topBar.translationY = 0f
        currentResult = null
        currentBitmap = bitmap
        binding.ocrView.setImage(bitmap)
        showViewer(loading = false)
    }

    private suspend fun recognize(bitmap: Bitmap, pending: Deferred<OcrEngine.Reading>? = null) {
        binding.ocrProgress.show()
        try {
            val reading = if (pending != null) {
                try {
                    pending.await()
                } finally {
                    pending.cancel()
                }
            } else {
                OcrEngine.read(bitmap)
            }
            val result = reading.result
            currentResult = result
            binding.ocrView.setContent(bitmap, result, reading.codes)
            val refined = OcrEngine.refine(bitmap, reading)
            if (refined != null) {
                currentResult = refined
                binding.ocrView.setContent(bitmap, refined, reading.codes)
            } else if (result.isEmpty && reading.codes.isEmpty()) {
                Snackbar.make(binding.root, R.string.no_text_found, Snackbar.LENGTH_LONG).show()
            }
        } finally {
            binding.ocrProgress.hide()
        }
    }

    private fun showHome() {
        clearViewerContent()
        setCapturePreview(false)
        binding.homeGroup.isVisible = true
        binding.viewerGroup.isVisible = false
        binding.progressGroup.isVisible = false
        launchedWithImage = false
        viewingPickedImage = false
    }

    private fun showViewer(loading: Boolean) {
        binding.homeGroup.isVisible = false
        binding.viewerGroup.isVisible = true
        binding.progressGroup.isVisible = loading
        if (loading) {
            binding.mainActions.isVisible = true
            binding.selectionActions.isVisible = false

            clearViewerContent()
        }
    }

    private fun clearViewerContent() {
        ocrJob?.cancel()
        ocrJob = null
        resetTranslation()
        binding.mainActions.isVisible = true
        binding.selectionActions.isVisible = false
        binding.ocrProgress.hide()
        binding.ocrView.clear()
        currentBitmap = null
        currentResult = null
        translations.clear()
        translatedResult = null
    }

    private fun onBackFromViewer() {
        val closes = launchedWithImage || viewingPickedImage
        if (closes && binding.ocrView.canPlayCaptureExit) {
            val fadeOut = (SelectableOcrView.CAPTURE_TRANSITION_MS * TOOLBAR_DURATION).toLong()
            for (v in arrayOf(binding.topBar, binding.ocrProgress)) {
                v.animate()
                    .alpha(0f)
                    .setStartDelay(0)
                    .setDuration(fadeOut)
                    .setInterpolator(SelectableOcrView.EMPHASIZED_ACCELERATE)
            }
            ocrJob?.cancel()
            binding.ocrProgress.hide()
            hideFromRecents()
            binding.ocrView.playCaptureExit { finishWithoutTransition() }
            return
        }

        clearViewerContent()
        if (closes) closeScreen() else showHome()
    }

    private fun withSelectedText(action: (String) -> Unit) {
        selectionJob?.cancel()
        selectionJob = lifecycleScope.launch {
            ocrJob?.join()
            binding.ocrView.selectedText?.let(action)
        }
    }

    override fun onSelectionChanged(text: String?) {
        val selecting = text != null
        if (binding.selectionActions.isVisible == selecting) return
        morphTopBar {
            binding.mainActions.isGone = selecting
            binding.selectionActions.isVisible = selecting
        }
    }

    override fun onCodeTapped(code: QrScanner.Code) {
        val text = code.text
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_text, null)
        view.findViewById<TextView>(R.id.sheetTitle).setText(R.string.qr_code)
        view.findViewById<TextView>(R.id.sheetText).text = text
        view.findViewById<View>(R.id.sheetCopy).setOnClickListener {
            copyToClipboard(text)
            sheet.dismiss()
        }
        view.findViewById<View>(R.id.sheetShare).setOnClickListener { shareText(text) }
        val link = Uri.parse(text.trim()).takeIf { it.scheme?.lowercase() in OPENABLE_SCHEMES }
        view.findViewById<View>(R.id.sheetOpen).apply {
            isVisible = link != null
            setOnClickListener {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, link)) }
                    .onSuccess { sheet.dismiss() }
            }
        }
        sheet.setContentView(view)
        sheet.show()
    }

    override fun onRegionSelected(region: Rect) {
        lifecycleScope.launch { showRegionSheet(region) }
    }

    private suspend fun showRegionSheet(region: Rect) {
        val found = imageSearchApps()
        val source = currentBitmap ?: return
        val shot = Bitmap.createBitmap(source, region.left, region.top, region.width(), region.height())
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_region, null)
        val text = currentResult?.textIn(RectF(region)).orEmpty()
        for (id in intArrayOf(R.id.regionTextCard, R.id.regionSearchText)) {
            view.findViewById<View>(id).isVisible = text.isNotEmpty()
        }
        view.findViewById<TextView>(R.id.regionText).text = text
        var bar: android.widget.PopupWindow? = null
        var cutouts = emptyList<Pair<Bitmap, android.graphics.Point>>()
        var adjusting = false
        var reopening = false
        lifecycleScope.launch {
            cutouts = withContext(Dispatchers.Default) {
                runCatching { SubjectCutter.cut(this@MainActivity, shot) }
                    .onFailure { android.util.Log.w("TextGrab", "Subject cut failed", it) }
                    .getOrDefault(emptyList())
            }
            if (cutouts.isEmpty() || !sheet.isShowing) return@launch
            binding.ocrView.highlightObjects(cutouts.map { (cut, at) ->
                cut to android.graphics.Point(region.left + at.x, region.top + at.y)
            })
        }
        view.findViewById<View>(R.id.regionCopy).setOnClickListener {
            lifecycleScope.launch {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newUri(contentResolver, getString(R.string.app_name), shotUri(shot)))
                if (Build.VERSION.SDK_INT < 33) Snackbar.make(binding.root, R.string.copied, Snackbar.LENGTH_SHORT).show()
            }
            sheet.dismiss()
        }
        view.findViewById<View>(R.id.regionSearchText).setOnClickListener {
            searchWeb(text)
            sheet.dismiss()
        }
        val engines = view.findViewById<android.view.ViewGroup>(R.id.regionEngines)
        for (app in found.ifEmpty { listOf(null) }) {
            val button = layoutInflater.inflate(R.layout.item_share_target, engines, false)
            val icon = button.findViewById<ImageView>(R.id.targetIcon)
            val label = button.findViewById<TextView>(R.id.targetLabel)
            if (app != null) {
                val name = app.second
                label.text = name
                icon.setImageDrawable(app.third)
                button.contentDescription = getString(R.string.region_search_image, name)
            } else {
                label.text = getString(R.string.region_search_image_any)
                icon.setImageResource(R.drawable.ic_search)
            }
            button.setOnClickListener {
                shareRegion(shot, app?.first?.activityInfo?.let { android.content.ComponentName(it.packageName, it.name) })
                sheet.dismiss()
            }
            engines.addView(button)
        }
        view.findViewById<View>(R.id.regionShare).setOnClickListener {
            shareRegion(shot)
            sheet.dismiss()
        }
        view.findViewById<View>(R.id.regionSave).setOnClickListener {
            if (Build.VERSION.SDK_INT < 29 && ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingSave = shot
                requestStorage.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                saveRegion(shot)
            }
            sheet.dismiss()
        }
        sheet.setContentView(view)
        sheet.findViewById<View>(com.google.android.material.R.id.touch_outside)?.setOnTouchListener { _, e ->
            val at = IntArray(2).also { binding.ocrView.getLocationOnScreen(it) }
            val x = e.rawX - at[0]
            val y = e.rawY - at[1]
            if (e.actionMasked == MotionEvent.ACTION_DOWN) adjusting = binding.ocrView.grabEdge(x, y)
            if (adjusting) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> bar?.dismiss()
                    MotionEvent.ACTION_MOVE -> binding.ocrView.dragEdge(x, y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        adjusting = false
                        reopening = true
                        sheet.dismiss()
                        onRegionSelected(binding.ocrView.releaseEdge())
                    }
                }
                return@setOnTouchListener true
            }
            val index = binding.ocrView.objectAt(x, y)
            if (index < 0) return@setOnTouchListener false
            if (e.actionMasked != MotionEvent.ACTION_UP) return@setOnTouchListener true
            bar?.dismiss()
            binding.ocrView.selectObject(index)
            bar = showObjectBar(sheet, cutouts[index].first, found, binding.ocrView.objectBounds(index).apply { offset(at[0].toFloat(), at[1].toFloat()) })
            true
        }
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        slideAwayOnBack(sheet)
        sheet.window?.setDimAmount(0f)
        val fullWidth = sheet.behavior.maxWidth
        val placeSheet = View.OnLayoutChangeListener { root, _, _, _, _, _, _, _, _ ->
            val panel = sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return@OnLayoutChangeListener
            bar?.dismiss()
            val side = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            sheet.behavior.maxWidth = if (side) root.width / 2 else fullWidth
            panel.updateLayoutParams<androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams> {
                gravity = if (side) Gravity.END else Gravity.CENTER_HORIZONTAL
            }
            panel.post {
                val visible = when {
                    !side -> RectF(0f, 0f, root.width.toFloat(), (root.height - panel.height).toFloat())
                    panel.left > root.width - panel.right -> RectF(0f, 0f, panel.left.toFloat(), root.height.toFloat())
                    else -> RectF(panel.right.toFloat(), 0f, root.width.toFloat(), root.height.toFloat())
                }
                binding.ocrView.focusRegion(visible)
            }
        }
        sheet.setOnShowListener {
            binding.root.addOnLayoutChangeListener(placeSheet)
            binding.root.requestLayout()
        }
        slideTopBar(visible = false)
        sheet.setOnDismissListener {
            binding.root.removeOnLayoutChangeListener(placeSheet)
            bar?.dismiss()
            if (reopening) return@setOnDismissListener
            binding.ocrView.releaseRegion()
            slideTopBar(visible = true)
        }
        sheet.show()
    }

    private fun showObjectBar(sheet: BottomSheetDialog, cut: Bitmap, found: List<Triple<android.content.pm.ResolveInfo, CharSequence, android.graphics.drawable.Drawable>>, bounds: RectF): android.widget.PopupWindow {
        val content = layoutInflater.inflate(R.layout.popup_object, null)
        val engines = content.findViewById<android.view.ViewGroup>(R.id.objectEngines)
        for (app in found.ifEmpty { listOf(null) }) {
            val button = layoutInflater.inflate(R.layout.item_object_search, engines, false) as com.google.android.material.button.MaterialButton
            if (app != null) {
                button.icon = app.third.constantState?.newDrawable(resources) ?: app.third
                button.iconTint = null
                button.contentDescription = getString(R.string.region_search_image, app.second)
            }
            button.setOnClickListener {
                shareRegion(cut, app?.first?.activityInfo?.let { android.content.ComponentName(it.packageName, it.name) })
                sheet.dismiss()
            }
            engines.addView(button)
        }
        val popup = android.widget.PopupWindow(content, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        content.measure(View.MeasureSpec.makeMeasureSpec(binding.root.width, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
        val above = bounds.top - content.measuredHeight
        val y = if (above > binding.root.rootWindowInsets.stableInsetTop) above else bounds.bottom
        val x = (bounds.centerX() - content.measuredWidth / 2f).coerceIn(0f, (binding.root.width - content.measuredWidth).toFloat())
        val bar = content.findViewById<View>(R.id.objectBar)
        bar.alpha = 0f
        bar.scaleX = 0.8f
        bar.scaleY = 0.8f
        bar.pivotY = if (y == above) content.measuredHeight.toFloat() else 0f
        bar.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(SPRING_MS).setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)
        val act = { action: () -> Unit ->
            View.OnClickListener {
                action()
                sheet.dismiss()
            }
        }
        content.findViewById<View>(R.id.objectCopy).setOnClickListener(act {
            lifecycleScope.launch {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newUri(contentResolver, getString(R.string.app_name), shotUri(cut)))
                if (Build.VERSION.SDK_INT < 33) Snackbar.make(binding.root, R.string.copied, Snackbar.LENGTH_SHORT).show()
            }
        })
        content.findViewById<View>(R.id.objectSearch).setOnClickListener {
            val searchBar = content.findViewById<View>(R.id.objectSearchBar)
            if (searchBar.isVisible) return@setOnClickListener
            searchBar.isVisible = true
            content.measure(View.MeasureSpec.makeMeasureSpec(binding.root.width, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
            val newY = if (y == above) bounds.top - content.measuredHeight else y
            val newX = (bounds.centerX() - content.measuredWidth / 2f).coerceIn(0f, (binding.root.width - content.measuredWidth).toFloat())
            popup.update(newX.toInt(), newY.toInt(), content.measuredWidth, content.measuredHeight)
            searchBar.alpha = 0f
            searchBar.translationY = -searchBar.measuredHeight / 2f
            searchBar.scaleX = 0.8f
            searchBar.scaleY = 0.8f
            searchBar.pivotY = 0f
            searchBar.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(SPRING_MS).setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)
        }
        content.findViewById<View>(R.id.objectShare).setOnClickListener(act { shareRegion(cut) })
        content.findViewById<View>(R.id.objectSave).setOnClickListener(act { saveRegion(cut) })
        popup.showAtLocation(sheet.window!!.decorView, android.view.Gravity.NO_GRAVITY, x.toInt(), y.toInt())
        return popup
    }

    private fun springScale(view: View, scale: Float, easing: android.animation.TimeInterpolator) {
        view.animate().scaleX(scale).scaleY(scale).setStartDelay(0).setDuration(SPRING_MS).setInterpolator(easing)
    }

    private fun morphTopBar(change: () -> Unit) {
        android.transition.TransitionManager.beginDelayedTransition(
            binding.topBar.parent as android.view.ViewGroup,
            android.transition.TransitionSet()
                .addTransition(android.transition.ChangeBounds())
                .addTransition(android.transition.Fade())
                .setDuration(TOP_BAR_MORPH_MS)
                .setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE),
        )
        change()
    }

    override fun onColorPicked(color: Int) {
        binding.btnColorPick.isChecked = false
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_color, null)
        view.findViewById<ImageView>(R.id.colorSwatch).setImageDrawable(android.graphics.drawable.ColorDrawable(color))
        val hsl = FloatArray(3).also { androidx.core.graphics.ColorUtils.colorToHSL(color, it) }
        val values = listOf(
            "#" + (color and 0xFFFFFF).toString(16).padStart(6, '0').uppercase(),
            "rgb(${Color.red(color)}, ${Color.green(color)}, ${Color.blue(color)})",
            "hsl(${hsl[0].roundToInt()}, ${(hsl[1] * 100).roundToInt()}%, ${(hsl[2] * 100).roundToInt()}%)",
        )
        val group = view.findViewById<android.view.ViewGroup>(R.id.colorValues)
        for (value in values) {
            val chip = com.google.android.material.chip.Chip(this)
            chip.text = value
            chip.setChipIconResource(R.drawable.ic_copy)
            chip.setOnClickListener {
                copyToClipboard(value)
                sheet.dismiss()
            }
            group.addView(chip)
        }
        sheet.setContentView(view)
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        slideAwayOnBack(sheet)
        sheet.show()
    }

    private fun slideAwayOnBack(sheet: BottomSheetDialog) {
        fun panel() = sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        sheet.onBackPressedDispatcher.addCallback(sheet, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackProgressed(backEvent: androidx.activity.BackEventCompat) {
                val p = panel() ?: return
                p.translationY = p.height * BACK_PEEK * SelectableOcrView.EMPHASIZED_DECELERATE.getInterpolation(backEvent.progress)
            }

            override fun handleOnBackCancelled() {
                panel()?.animate()?.translationY(0f)?.setDuration(SHEET_SLIDE_MS)
                    ?.setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)
            }

            override fun handleOnBackPressed() {
                val p = panel() ?: return sheet.dismiss()
                isEnabled = false
                p.animate().translationY(p.height.toFloat()).setDuration(SHEET_SLIDE_MS)
                    .setInterpolator(SelectableOcrView.EMPHASIZED_ACCELERATE)
                    .withEndAction { sheet.dismiss() }
            }
        })
    }

    private suspend fun imageSearchApps() = withContext(Dispatchers.IO) {
        searchAppsLock.withLock {
            val changed = packageManager.getChangedPackages(searchAppsSeq)
            searchApps?.takeIf { changed == null }?.let { return@withLock it }
            fun send(type: String) = Intent(Intent.ACTION_SEND).setType(type)
            fun apps(intent: Intent) = packageManager.queryIntentActivities(intent, 0).map { it.activityInfo.packageName }
            val general = (apps(send("video/mp4")) + apps(send("application/pdf")) +
                apps(Intent(Intent.ACTION_ATTACH_DATA).setType("image/png")) + packageName).toHashSet()
            packageManager.queryIntentActivities(send("image/png"), 0)
                .filter { it.activityInfo.packageName !in general }
                .distinctBy { it.activityInfo.packageName }
                .map { Triple(it, it.activityInfo.applicationInfo.loadLabel(packageManager), it.loadIcon(packageManager)) }
                .sortedBy { it.second.toString().lowercase() }
                .also {
                    searchApps = it
                    changed?.let { c -> searchAppsSeq = c.sequenceNumber }
                }
        }
    }

    private fun slideTopBar(visible: Boolean) {
        val bar = binding.topBar
        bar.animate()
            .alpha(if (visible) 1f else 0f)
            .translationY(if (visible) 0f else -bar.bottom.toFloat())
            .setStartDelay(0)
            .setDuration(TOP_BAR_SLIDE_MS)
            .setInterpolator(if (visible) SelectableOcrView.EMPHASIZED_DECELERATE else SelectableOcrView.EMPHASIZED_ACCELERATE)
    }

    private suspend fun shotUri(shot: Bitmap): Uri = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, "shots").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "TextGrab_${System.currentTimeMillis()}.png")
        file.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
    }

    private fun shareRegion(shot: Bitmap, target: android.content.ComponentName? = null) {
        lifecycleScope.launch {
            val uri = shotUri(shot)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(null, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val direct = target?.let { Intent(send).setComponent(it) }
            if (direct == null || runCatching { startActivity(direct) }.isFailure) {
                startActivity(Intent.createChooser(send, null))
            }
        }
    }

    private fun saveRegion(shot: Bitmap) {
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { writeToGallery(shot) }
                    .onFailure { android.util.Log.w("TextGrab", "Saving region failed", it) }
                    .isSuccess
            }
            Snackbar.make(
                binding.root,
                if (saved) R.string.region_saved else R.string.region_save_failed,
                Snackbar.LENGTH_SHORT,
            ).show()
        }
    }

    private fun writeToGallery(shot: Bitmap) {
        val name = "TextGrab_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/TextGrab")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "TextGrab"
                ).apply { mkdirs() }
                @Suppress("DEPRECATION")
                put(MediaStore.Images.Media.DATA, File(dir, name).absolutePath)
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore refused the image")
        try {
            contentResolver.openOutputStream(uri)?.use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
                ?: error("No output stream")
            if (Build.VERSION.SDK_INT >= 29) {
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))

        if (Build.VERSION.SDK_INT < 33) {
            Snackbar.make(binding.root, R.string.copied, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun shareText(text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, null))
    }

    private fun searchWeb(text: String) {
        val search = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(android.app.SearchManager.QUERY, text)
        }
        if (search.resolveActivity(packageManager) != null) {
            startActivity(search)
        } else {
            val browse = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://duckduckgo.com/?q=${Uri.encode(text)}")
            )
            runCatching { startActivity(browse) }
        }
    }

    private fun showTextSheet() {
        val text = currentResult?.fullText
        if (text.isNullOrBlank()) {
            Snackbar.make(binding.root, R.string.no_text_found, Snackbar.LENGTH_SHORT).show()
            return
        }
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_text, null)
        view.findViewById<TextView>(R.id.sheetText).text = text
        view.findViewById<View>(R.id.sheetCopy).setOnClickListener {
            copyToClipboard(text)
            sheet.dismiss()
        }
        view.findViewById<View>(R.id.sheetShare).setOnClickListener { shareText(text) }
        sheet.setContentView(view)
        sheet.show()
    }

    private fun translateScreen(lines: Set<Int>? = null) {
        val target = Translator.defaultTarget(this)
        translateJob?.cancel()
        if (ocrJob?.isActive == true) binding.ocrView.clearSelection()
        translateJob = lifecycleScope.launch {
            ocrJob?.join()
            val result = currentResult ?: return@launch
            if (result.isEmpty) {
                Snackbar.make(binding.root, R.string.no_text_found, Snackbar.LENGTH_SHORT).show()
                return@launch
            }
            binding.ocrProgress.show()
            var downloadNote: Snackbar? = null
            try {
                if (translatedResult !== result) {
                    translations.clear()
                    translatedResult = result
                }
                val key = "${EngineSettings.selectedId(this@MainActivity)}|$target|${lines?.sorted()}"
                val outcome = translations[key] ?: Translator.translate(this@MainActivity, result, target, lines) {
                    downloadNote = Snackbar.make(
                        binding.root, R.string.downloading_models, Snackbar.LENGTH_INDEFINITE
                    ).also { it.show() }
                }.also { translations[key] = it }
                if (currentResult !== result) return@launch
                if (outcome.sources.isEmpty()) {
                    Snackbar.make(
                        binding.root,
                        getString(R.string.already_in_language, Translator.displayName(target)),
                        Snackbar.LENGTH_LONG
                    ).setAction(R.string.change_language) { chooseTargetLanguage() }.show()
                    return@launch
                }
                binding.ocrView.translationBlocks = outcome.blocks
                binding.ocrView.translations = outcome.lines
                setTranslateActive(true)
                Snackbar.make(
                    binding.root,
                    getString(
                        R.string.translated_from,
                        outcome.sources.joinToString(", ") { Translator.displayName(it) },
                        Translator.displayName(target)
                    ),
                    Snackbar.LENGTH_LONG
                ).setAction(R.string.change_language) { chooseTargetLanguage() }.show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("TextGrab", "Translation failed", e)
                Snackbar.make(
                    binding.root,
                    getString(R.string.translation_failed, e.localizedMessage ?: ""),
                    Snackbar.LENGTH_LONG
                ).show()
            } finally {
                downloadNote?.dismiss()
                binding.ocrProgress.hide()
            }
        }
    }

    private val translations = HashMap<String, Translator.Outcome>()
    private var translatedResult: OcrEngine.Result? = null

    private fun resetTranslation() {
        translateJob?.cancel()
        translateJob = null
        binding.ocrView.translations = null
        setTranslateActive(false)
    }

    private fun setTranslateActive(active: Boolean) {
        binding.btnTranslateAll.isChecked = active
        binding.btnTranslateAll.contentDescription =
            getString(if (active) R.string.show_original else R.string.translate)
    }

    private fun chooseTargetLanguage() {
        val codes = Translator.languages.sortedBy { Translator.displayName(it) }
        val names = codes.map { Translator.displayName(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.translate_to)
            .setSingleChoiceItems(names, codes.indexOf(Translator.defaultTarget(this))) { dialog, which ->
                dialog.dismiss()
                Translator.saveTarget(this, codes[which])
                refreshTranslationRows()
                if (binding.viewerGroup.isVisible) translateScreen()
            }
            .show()
    }
}
