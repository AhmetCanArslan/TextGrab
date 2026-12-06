package com.arslan.textgrab

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.annotation.SuppressLint
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.arslan.textgrab.databinding.ActivityCameraBinding
import java.io.File

class CameraActivity : AppCompatActivity() {
    companion object {
        fun photoFile(context: Context) = File(context.cacheDir, "camera/photo.jpg")
    }

    private lateinit var binding: ActivityCameraBinding
    private var controller: LifecycleCameraController? = null
    private val hideExposure = Runnable { fadeExposure(false) }

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, R.string.camera_permission_denied, Toast.LENGTH_LONG).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            SystemBarStyle.dark(Color.TRANSPARENT),
            SystemBarStyle.dark(Color.TRANSPARENT)
        )
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.controls) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.btnClose.setOnClickListener { finish() }
        binding.btnShutter.setOnClickListener { takePhoto() }
        binding.btnTorch.isVisible =
            packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
        binding.btnTorch.addOnCheckedChangeListener { _, checked ->
            controller?.enableTorch(checked)
        }

        binding.exposure.addOnChangeListener { _, value, fromUser ->
            if (fromUser) controller?.cameraControl?.setExposureCompensationIndex(value.toInt())
            binding.exposure.removeCallbacks(hideExposure)
            binding.exposure.postDelayed(hideExposure, 3000)
        }

        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) startCamera()
        else if (savedInstanceState == null) requestPermission.launch(Manifest.permission.CAMERA)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun startCamera() {
        val controller = LifecycleCameraController(this).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE)
            val wide = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()
            previewResolutionSelector = wide
            imageCaptureResolutionSelector = wide
        }
        controller.initializationFuture.addListener({
            runCatching {
                if (!controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    controller.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                }
            }
        }, ContextCompat.getMainExecutor(this))
        binding.preview.controller = controller
        binding.preview.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) {
                binding.focusRing.x = e.x - binding.focusRing.width / 2f
                binding.focusRing.y = e.y - binding.focusRing.height / 2f
            }
            false
        }
        controller.tapToFocusState.observe(this) { state ->
            if (state == CameraController.TAP_TO_FOCUS_STARTED) showFocus() else hideFocus()
        }
        controller.bindToLifecycle(this)
        this.controller = controller
    }

    private fun showFocus() {
        binding.focusRing.animate().cancel()
        binding.focusRing.scaleX = 1.4f
        binding.focusRing.scaleY = 1.4f
        binding.focusRing.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(0)
            .setDuration(300).setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE).start()
        val exposure = controller?.cameraInfo?.exposureState ?: return
        if (!exposure.isExposureCompensationSupported) return
        binding.exposure.valueFrom = exposure.exposureCompensationRange.lower.toFloat()
        binding.exposure.valueTo = exposure.exposureCompensationRange.upper.toFloat()
        binding.exposure.value = exposure.exposureCompensationIndex.toFloat()
        fadeExposure(true)
        binding.exposure.removeCallbacks(hideExposure)
        binding.exposure.postDelayed(hideExposure, 3000)
    }

    private fun hideFocus() {
        binding.focusRing.animate().alpha(0f).setStartDelay(500).setDuration(200)
            .setInterpolator(SelectableOcrView.EMPHASIZED_ACCELERATE).start()
    }

    private fun fadeExposure(show: Boolean) {
        if (show) binding.exposure.isInvisible = false
        binding.exposure.animate().alpha(if (show) 1f else 0f).setDuration(200)
            .setInterpolator(
                if (show) SelectableOcrView.EMPHASIZED_DECELERATE
                else SelectableOcrView.EMPHASIZED_ACCELERATE
            )
            .withEndAction { binding.exposure.isInvisible = !show }
            .start()
    }

    private fun takePhoto() {
        val controller = controller ?: return
        val file = photoFile(this)
        file.parentFile?.mkdirs()
        binding.btnShutter.isEnabled = false
        controller.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (callingActivity != null) {
                        setResult(RESULT_OK)
                    } else {
                        startActivity(
                            Intent(this@CameraActivity, MainActivity::class.java)
                                .setAction(MainActivity.ACTION_CAMERA_PHOTO)
                        )
                    }
                    finish()
                }

                override fun onError(e: ImageCaptureException) {
                    android.util.Log.e("TextGrab", "Photo capture failed", e)
                    file.delete()
                    binding.btnShutter.isEnabled = true
                    Toast.makeText(
                        this@CameraActivity, R.string.camera_failed, Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
    }
}
