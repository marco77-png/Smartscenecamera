package com.marco.smartscenecamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
    private lateinit var sceneTitle: TextView
    private lateinit var sceneAdvice: TextView
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS) }
    private var lastAnalysis = 0L
    private var currentScene = ""

    private data class ScenePreset(
        val name: String,
        val advice: String,
        val exposure: Float
    )

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Camera permission is needed to use the camera.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF090B10.toInt())
        }
        val header = TextView(this).apply {
            text = "SMARTSCENE"
            textSize = 17f
            letterSpacing = 0.16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(20, 18, 20, 14)
        }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // A subtle center focus guide. Scene recognition analyses the complete preview,
        // rather than pretending ML Kit has produced an object-bounding box.
        val previewFrame = FrameLayout(this)
        previewFrame.addView(previewView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val focusGuide = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(dp(1), 0x99FFFFFF.toInt())
                cornerRadius = dp(12).toFloat()
            }
            alpha = 0.7f
        }
        val guideSize = dp(150)
        val guideParams = FrameLayout.LayoutParams(guideSize, guideSize, Gravity.CENTER)
        previewFrame.addView(focusGuide, guideParams)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(16), dp(20), dp(22))
        }
        sceneTitle = TextView(this).apply {
            text = "ANALYSING SCENE…"
            textSize = 18f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(5))
        }
        sceneAdvice = TextView(this).apply {
            text = "Point at a view. SmartScene will suggest a camera look."
            textSize = 13f
            setTextColor(0xFFB9C0CE.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(14))
        }
        val capture = Button(this).apply {
            text = "CAPTURE PHOTO"
            textSize = 15f
            isAllCaps = false
            setOnClickListener { takePhoto() }
        }
        panel.addView(sceneTitle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        panel.addView(sceneAdvice, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        panel.addView(capture, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(header)
        root.addView(previewFrame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(panel)
        setContentView(root)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { proxy ->
                    val now = System.currentTimeMillis()
                    if (now - lastAnalysis < 700L) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    lastAnalysis = now
                    val mediaImage = proxy.image
                    if (mediaImage == null) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    val input = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
                    labeler.process(input)
                        .addOnSuccessListener { labels ->
                            val preset = detectScene(labels)
                            runOnUiThread { showScene(preset) }
                        }
                        .addOnFailureListener {
                            runOnUiThread {
                                if (currentScene.isEmpty()) {
                                    sceneTitle.text = "SCANNING SCENE"
                                    sceneAdvice.text = "Keep the camera pointed at the view."
                                }
                            }
                        }
                        .addOnCompleteListener { proxy.close() }
                }

                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, analysis
                )
            } catch (e: Exception) {
                Toast.makeText(this, "Camera couldn't start: " + (e.localizedMessage ?: "unknown error"), Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun detectScene(labels: List<ImageLabel>): ScenePreset {
        val names = labels
            .filter { it.confidence >= 0.28f }
            .sortedByDescending { it.confidence }
            .take(8)
            .map { it.text.lowercase() }
            .toSet()

        fun has(vararg words: String) = words.any { word -> names.any { it.contains(word) } }

        return when {
            has("sunset", "sunrise", "dusk", "dawn", "twilight") ->
                ScenePreset("SUNSET / SUNRISE", "Warm sky detected • protect bright colours", -0.7f)
            has("flower", "blossom", "petal", "bouquet", "tulip", "rose") ->
                ScenePreset("FLOWERS", "Nature detail • focus on the subject", 0.3f)
            has("night", "darkness", "night sky", "moon", "stars") ->
                ScenePreset("NIGHT", "Low light • hold steady and let in more light", 0.7f)
            has("food", "dish", "cuisine", "meal", "fruit", "vegetable") ->
                ScenePreset("FOOD", "Food scene • keep colour and detail balanced", 0.2f)
            has("dog", "cat", "bird", "animal", "pet", "wildlife") ->
                ScenePreset("PETS / ANIMALS", "Moving subject • keep focus on the subject", 0.1f)
            has("person", "face", "portrait", "people", "human") ->
                ScenePreset("PORTRAIT", "Portrait scene • focus on the person", 0f)
            has("document", "text", "paper", "book", "receipt") ->
                ScenePreset("DOCUMENT", "Text scene • keep the page evenly lit", 0.2f)
            has("mountain", "beach", "ocean", "sea", "landscape", "valley", "forest", "waterfall") ->
                ScenePreset("LANDSCAPE", "Wide view • preserve sky and scenery detail", -0.1f)
            has("sky", "cloud", "clouds") ->
                ScenePreset("SKY / CLOUDS", "Sky detected • preserve bright cloud detail", -0.3f)
            has("plant", "tree", "garden", "nature", "grass") ->
                ScenePreset("NATURE", "Outdoor detail • keep natural colours", 0.1f)
            else -> ScenePreset("GENERAL SCENE", "No clear scene yet • analysing the full view", 0f)
        }
    }

    private fun showScene(preset: ScenePreset) {
        sceneTitle.text = "AUTO SCENE  •  ${preset.name}"
        sceneAdvice.text = preset.advice
        if (preset.name != currentScene) {
            currentScene = preset.name
            applyScenePreset(preset)
        }
    }

    private fun applyScenePreset(preset: ScenePreset) {
        val activeCamera = camera ?: return
        val exposureState = activeCamera.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return
        val range = exposureState.exposureCompensationRange
        val step = exposureState.exposureCompensationStep.toFloat()
        if (step <= 0f) return
        val requestedIndex = (preset.exposure / step).roundToInt()
        val safeIndex = requestedIndex.coerceIn(range.lower, range.upper)
        activeCamera.cameraControl.setExposureCompensationIndex(safeIndex)

        // Center focus is a supported fallback because image-label classification
        // returns scene labels, not object coordinates.
        val point = previewView.meteringPointFactory.createPoint(
            previewView.width / 2f, previewView.height / 2f
        )
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        activeCamera.cameraControl.startFocusAndMetering(action)
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SmartScene_" + System.currentTimeMillis() + ".jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SmartSceneCamera")
            }
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).build()
        capture.takePicture(output, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    Toast.makeText(this@MainActivity, "Saved to Pictures/SmartSceneCamera", Toast.LENGTH_SHORT).show()
                }
                override fun onError(exception: ImageCaptureException) {
                    Toast.makeText(this@MainActivity, "Capture failed: " + exception.message, Toast.LENGTH_LONG).show()
                }
            })
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        if (::sceneTitle.isInitialized) labeler.close()
    }
}
