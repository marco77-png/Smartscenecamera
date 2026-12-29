package com.marco.smartscenecamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabel
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var sceneName: TextView
    private lateinit var sceneHint: TextView
    private lateinit var flashButton: Button
    private lateinit var lensButton: Button
    private lateinit var autoButton: Button
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    private var autoMode = true
    private var torchEnabled = false
    private var currentScene = "ANALYSING"
    private var lastAnalysis = 0L
    private var lastExposure = Int.MIN_VALUE
    private val executor = Executors.newSingleThreadExecutor()
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS) }

    private data class SceneProfile(
        val title: String,
        val description: String,
        val exposure: Float
    )

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildCameraUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else permission.launch(Manifest.permission.CAMERA)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun text(value: String, size: Float, color: Int = Color.WHITE): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
        }

    private fun buildCameraUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(0x66000000)
        }
        top.addView(text("SMARTSCENE", 17f), LinearLayout.LayoutParams(0, dp(42), 1f))
        flashButton = Button(this).apply {
            text = "FLASH OFF"
            isAllCaps = false
            setOnClickListener {
                torchEnabled = !torchEnabled
                camera?.cameraControl?.enableTorch(torchEnabled)
                text = if (torchEnabled) "FLASH ON" else "FLASH OFF"
            }
        }
        lensButton = Button(this).apply {
            text = "FLIP"
            isAllCaps = false
            setOnClickListener {
                cameraSelector = if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA)
                    CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                torchEnabled = false
                startCamera()
            }
        }
        top.addView(flashButton)
        top.addView(lensButton)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), dp(24))
            setBackgroundColor(0xB8000000.toInt())
        }
        val sceneCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        sceneName = text("AI AUTO • ANALYSING SCENE", 17f)
        sceneHint = text("Point your camera at a view", 13f, 0xFFD6DCE5.toInt())
        sceneCard.addView(sceneName, LinearLayout.LayoutParams(-1, -2))
        sceneCard.addView(sceneHint, LinearLayout.LayoutParams(-1, -2))
        bottom.addView(sceneCard, LinearLayout.LayoutParams(-1, -2))

        val zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(8))
        }
        listOf("0.6×", "1×", "2×").forEachIndexed { index, label ->
            val ratio = listOf(0.6f, 1f, 2f)[index]
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { setZoom(ratio) }
            }
            zoomRow.addView(b, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                setMargins(dp(5), 0, dp(5), 0)
            })
        }
        bottom.addView(zoomRow)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        autoButton = Button(this).apply {
            text = "AUTO ON"
            isAllCaps = false
            setOnClickListener {
                autoMode = !autoMode
                text = if (autoMode) "AUTO ON" else "AUTO OFF"
                if (autoMode) {
                    lastExposure = Int.MIN_VALUE
                    sceneHint.text = "Automatic scene optimisation is active"
                } else sceneHint.text = "Scene detection stays on • auto adjustments paused"
            }
        }
        val shutter = Button(this).apply {
            text = "●  TAKE PHOTO"
            textSize = 16f
            isAllCaps = false
            setOnClickListener { takePhoto() }
        }
        actions.addView(autoButton, LinearLayout.LayoutParams(0, dp(58), 1f).apply { setMargins(dp(4), 0, dp(6), 0) })
        actions.addView(shutter, LinearLayout.LayoutParams(0, dp(58), 1.5f).apply { setMargins(dp(6), 0, dp(4), 0) })
        bottom.addView(actions)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        previewView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) focusAt(event.x, event.y)
            true
        }
        setContentView(root)
    }

    private fun setZoom(requested: Float) {
        val info = camera?.cameraInfo ?: return
        val state = info.zoomState.value ?: return
        val ratio = requested.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        camera?.cameraControl?.setZoomRatio(ratio)
    }

    private fun focusAt(x: Float, y: Float) {
        val active = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        active.cameraControl.startFocusAndMetering(action)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetResolution(android.util.Size(480, 360))
                    .build()
                analysis.setAnalyzer(executor) { frame ->
                    val now = System.currentTimeMillis()
                    if (now - lastAnalysis < 900L || frame.image == null) {
                        frame.close()
                        return@setAnalyzer
                    }
                    lastAnalysis = now
                    val image = InputImage.fromMediaImage(frame.image!!, frame.imageInfo.rotationDegrees)
                    labeler.process(image)
                        .addOnSuccessListener { labels ->
                            val profile = classifyScene(labels)
                            runOnUiThread { updateScene(profile) }
                        }
                        .addOnCompleteListener { frame.close() }
                }
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, cameraSelector, preview, imageCapture, analysis)
                camera?.cameraControl?.enableTorch(torchEnabled)
                sceneHint.text = "Live scene analysis • tap anywhere to focus"
            } catch (e: Exception) {
                Toast.makeText(this, "Camera start failed: ${e.localizedMessage ?: "unknown error"}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun classifyScene(labels: List<ImageLabel>): SceneProfile {
        val scores = labels.filter { it.confidence >= 0.22f }
            .associate { it.text.lowercase() to it.confidence }
        fun has(vararg terms: String) = scores.keys.any { name -> terms.any { name.contains(it) } }
        return when {
            has("sunset", "sunrise", "dusk", "dawn") -> SceneProfile("SUNSET / GOLDEN HOUR", "Warm light • protect bright sky tones", -0.5f)
            has("portrait", "person", "people", "face", "human") -> SceneProfile("PORTRAIT", "People detected • face-priority focus", 0f)
            has("landscape", "mountain", "beach", "ocean", "sea", "valley", "waterfall") -> SceneProfile("LANDSCAPE", "Wide scene • preserve highlight detail", -0.2f)
            has("flower", "blossom", "plant", "tree", "garden", "vegetation") -> SceneProfile("NATURE", "Natural colours • detail-focused scene", 0.1f)
            has("food", "dish", "meal", "fruit", "vegetable") -> SceneProfile("FOOD", "Food scene • balanced exposure", 0.2f)
            has("night", "dark", "moon", "star") -> SceneProfile("LOW LIGHT", "Low light • hold steady for a clear photo", 0.5f)
            has("document", "paper", "book", "text") -> SceneProfile("DOCUMENT", "Document view • tap text to focus", 0.1f)
            has("sky", "cloud") -> SceneProfile("SKY / CLOUDS", "Bright sky • protect cloud detail", -0.3f)
            has("animal", "dog", "cat", "bird", "pet") -> SceneProfile("ANIMALS", "Moving subject • keep it comfortably in frame", 0f)
            else -> SceneProfile("GENERAL PHOTO", "AI is reading the scene • automatic mode", 0f)
        }
    }

    private fun updateScene(profile: SceneProfile) {
        sceneName.text = "AI AUTO  •  ${profile.title}"
        sceneHint.text = if (autoMode) profile.description else "Detected: ${profile.title} • auto adjustments paused"
        if (autoMode && profile.title != currentScene) {
            currentScene = profile.title
            applyExposure(profile.exposure)
        }
    }

    private fun applyExposure(value: Float) {
        val active = camera ?: return
        val state = active.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return
        val index = (value / step).roundToInt()
            .coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
        if (index != lastExposure) {
            lastExposure = index
            active.cameraControl.setExposureCompensationIndex(index)
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SmartScene_${System.currentTimeMillis()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SmartSceneCamera")
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).build()
        capture.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                Toast.makeText(this@MainActivity, "Photo saved • Pictures/SmartSceneCamera", Toast.LENGTH_SHORT).show()
            }
            override fun onError(exception: ImageCaptureException) {
                Toast.makeText(this@MainActivity, "Capture failed: ${exception.message}", Toast.LENGTH_LONG).show()
            }
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
        if (::sceneName.isInitialized) labeler.close()
    }
}
