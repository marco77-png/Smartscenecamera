package com.marco.smartscenecamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabel
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var detectionOverlay: DetectionOverlay
    private lateinit var sceneTitle: TextView
    private lateinit var sceneAdvice: TextView
    private lateinit var autoFrameButton: Button
    private var autoFrameEnabled = false
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS) }
    private val objectDetector by lazy {
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build()
        )
    }
    private var lastAnalysis = 0L
    private var lastLabelAnalysis = 0L
    private var currentScene = ""

    private data class ScenePreset(val name: String, val advice: String, val exposure: Float)

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Camera permission is needed to use the camera.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else permission.launch(Manifest.permission.CAMERA)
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
            setTextColor(Color.WHITE)
            setPadding(20, 18, 20, 14)
        }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        detectionOverlay = DetectionOverlay(this)
        val previewFrame = FrameLayout(this)
        previewFrame.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        previewFrame.addView(detectionOverlay, FrameLayout.LayoutParams(-1, -1))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(14), dp(20), dp(20))
        }
        sceneTitle = TextView(this).apply {
            text = "AI SCANNING…"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(5))
        }
        sceneAdvice = TextView(this).apply {
            text = "Point at a scene. AI boxes will appear around detected objects."
            textSize = 13f
            setTextColor(0xFFB9C0CE.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(12))
        }
        autoFrameButton = Button(this).apply {
            text = "AUTO FRAME: OFF"
            isAllCaps = false
            setOnClickListener {
                autoFrameEnabled = !autoFrameEnabled
                text = if (autoFrameEnabled) "AUTO FRAME: ON" else "AUTO FRAME: OFF"
                if (!autoFrameEnabled) camera?.cameraControl?.setZoomRatio(1f)
            }
        }
        val capture = Button(this).apply {
            text = "CAPTURE PHOTO"
            isAllCaps = false
            setOnClickListener { takePhoto() }
        }
        panel.addView(sceneTitle, LinearLayout.LayoutParams(-1, -2))
        panel.addView(sceneAdvice, LinearLayout.LayoutParams(-1, -2))
        panel.addView(autoFrameButton, LinearLayout.LayoutParams(-1, -2))
        panel.addView(capture, LinearLayout.LayoutParams(-1, -2))
        root.addView(header)
        root.addView(previewFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(panel)
        setContentView(root)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { proxy ->
                    val now = System.currentTimeMillis()
                    if (now - lastAnalysis < 250L) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    lastAnalysis = now
                    val mediaImage = proxy.image
                    if (mediaImage == null) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    val rotation = proxy.imageInfo.rotationDegrees
                    val input = InputImage.fromMediaImage(mediaImage, rotation)
                    val labelsTask = if (now - lastLabelAnalysis >= 1200L) {
                        lastLabelAnalysis = now
                        labeler.process(input).addOnSuccessListener { labels ->
                            val preset = detectScene(labels)
                            runOnUiThread { showScene(preset) }
                        }
                    } else Tasks.forResult(emptyList<ImageLabel>())
                    val objectsTask = objectDetector.process(input)

                    objectsTask.addOnSuccessListener { objects ->
                        val frameWidth = if (rotation == 90 || rotation == 270) proxy.height else proxy.width
                        val frameHeight = if (rotation == 90 || rotation == 270) proxy.width else proxy.height
                        val boxes = objects.mapNotNull { obj ->
                            val bounds = obj.boundingBox
                            val title = obj.labels.maxByOrNull { it.confidence }?.text
                                ?: "Object"
                            val confidence = obj.labels.maxByOrNull { it.confidence }?.confidence
                            val label = if (confidence != null) "$title ${(confidence * 100).roundToInt()}%" else title
                            DetectionOverlay.Box(
                                RectF(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat()),
                                label
                            )
                        }
                        val mainObject = objects.maxByOrNull {
                            it.boundingBox.width().toLong() * it.boundingBox.height().toLong()
                        }
                        runOnUiThread {
                            detectionOverlay.setBoxes(boxes, frameWidth, frameHeight)
                            if (autoFrameEnabled && mainObject != null) {
                                adjustZoomForSubject(mainObject.boundingBox, frameWidth, frameHeight)
                            }
                        }
                    }
                    Tasks.whenAllComplete(labelsTask, objectsTask).addOnCompleteListener { proxy.close() }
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

    // Gently adjusts zoom toward the largest centred subject; it does not pan.
    private fun adjustZoomForSubject(bounds: android.graphics.Rect, imageWidth: Int, imageHeight: Int) {
        val activeCamera = camera ?: return
        if (imageWidth <= 0 || imageHeight <= 0) return
        val centerX = bounds.exactCenterX() / imageWidth.toFloat()
        val centerY = bounds.exactCenterY() / imageHeight.toFloat()
        if (centerX !in 0.28f..0.72f || centerY !in 0.25f..0.75f) {
            sceneAdvice.text = "Subject found • move it closer to the centre for Auto Frame"
            return
        }
        val subjectFraction = max(
            bounds.width().toFloat() / imageWidth,
            bounds.height().toFloat() / imageHeight
        ).coerceAtLeast(0.01f)
        val desired = (0.42f / subjectFraction).coerceIn(1f, 2.5f)
        val maxZoom = activeCamera.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        val target = desired.coerceAtMost(maxZoom)
        val current = activeCamera.cameraInfo.zoomState.value?.zoomRatio ?: 1f
        val smoothed = current + (target - current) * 0.22f
        if (kotlin.math.abs(smoothed - current) > 0.035f) {
            activeCamera.cameraControl.setZoomRatio(smoothed)
        }
    }

    private fun detectScene(labels: List<ImageLabel>): ScenePreset {
        val names = labels.filter { it.confidence >= 0.28f }
            .sortedByDescending { it.confidence }.take(8).map { it.text.lowercase() }.toSet()
        fun has(vararg words: String) = words.any { word -> names.any { it.contains(word) } }
        return when {
            has("sunset", "sunrise", "dusk", "dawn", "twilight") -> ScenePreset("SUNSET / SUNRISE", "Warm sky detected • preserving bright colours", -0.7f)
            has("flower", "blossom", "petal", "bouquet", "tulip", "rose") -> ScenePreset("FLOWERS", "Nature detail • AI is locating visible objects", 0.3f)
            has("night", "darkness", "night sky", "moon", "stars") -> ScenePreset("NIGHT", "Low light • hold steady", 0.7f)
            has("food", "dish", "cuisine", "meal", "fruit", "vegetable") -> ScenePreset("FOOD", "Food scene • balanced exposure", 0.2f)
            has("dog", "cat", "bird", "animal", "pet", "wildlife") -> ScenePreset("PETS / ANIMALS", "Moving subject • keep it in frame", 0.1f)
            has("person", "face", "portrait", "people", "human") -> ScenePreset("PORTRAIT", "Portrait scene • focus on the person", 0f)
            has("document", "text", "paper", "book", "receipt") -> ScenePreset("DOCUMENT", "Text scene • keep page evenly lit", 0.2f)
            has("mountain", "beach", "ocean", "sea", "landscape", "valley", "forest", "waterfall") -> ScenePreset("LANDSCAPE", "Wide view • preserve scenery detail", -0.1f)
            has("sky", "cloud", "clouds") -> ScenePreset("SKY / CLOUDS", "Sky detected • protect cloud detail", -0.3f)
            has("plant", "tree", "garden", "nature", "grass") -> ScenePreset("NATURE", "Outdoor detail • natural colours", 0.1f)
            else -> ScenePreset("GENERAL SCENE", "AI is analysing the full view", 0f)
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
        val state = activeCamera.cameraInfo.exposureState
        if (state.isExposureCompensationSupported) {
            val step = state.exposureCompensationStep.toFloat()
            if (step > 0f) {
                val index = (preset.exposure / step).roundToInt()
                    .coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
                activeCamera.cameraControl.setExposureCompensationIndex(index)
            }
        }
        if (previewView.width > 0 && previewView.height > 0) {
            val point = previewView.meteringPointFactory.createPoint(previewView.width / 2f, previewView.height / 2f)
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
            activeCamera.cameraControl.startFocusAndMetering(action)
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SmartScene_" + System.currentTimeMillis() + ".jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SmartSceneCamera")
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).build()
        capture.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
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
        if (::sceneTitle.isInitialized) {
            labeler.close()
            objectDetector.close()
        }
    }

    private class DetectionOverlay(context: android.content.Context) : View(context) {
        data class Box(val rect: RectF, val label: String)
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(64, 220, 170)
            style = Paint.Style.STROKE
            strokeWidth = 3.5f * resources.displayMetrics.density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * resources.displayMetrics.density
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xDD10251F.toInt()
            style = Paint.Style.FILL
        }
        private var boxes: List<Box> = emptyList()
        private var sourceWidth = 0
        private var sourceHeight = 0
        private var lastSeenAt = 0L

        fun setBoxes(newBoxes: List<Box>, width: Int, height: Int) {
            val now = System.currentTimeMillis()
            sourceWidth = width
            sourceHeight = height
            if (newBoxes.isNotEmpty()) {
                // Blend each new rectangle with the closest previous rectangle of the same label.
                boxes = newBoxes.map { fresh ->
                    val old = boxes.filter { it.label.substringBefore(' ') == fresh.label.substringBefore(' ') }
                        .minByOrNull { previous ->
                            kotlin.math.abs(previous.rect.centerX() - fresh.rect.centerX()) +
                                kotlin.math.abs(previous.rect.centerY() - fresh.rect.centerY())
                        }
                    if (old == null) fresh else {
                        val a = 0.42f
                        Box(RectF(
                            old.rect.left + (fresh.rect.left - old.rect.left) * a,
                            old.rect.top + (fresh.rect.top - old.rect.top) * a,
                            old.rect.right + (fresh.rect.right - old.rect.right) * a,
                            old.rect.bottom + (fresh.rect.bottom - old.rect.bottom) * a
                        ), fresh.label)
                    }
                }
                lastSeenAt = now
            } else if (now - lastSeenAt > 1100L) {
                boxes = emptyList()
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (sourceWidth <= 0 || sourceHeight <= 0) return
            val scale = max(width.toFloat() / sourceWidth, height.toFloat() / sourceHeight)
            val dx = (width - sourceWidth * scale) / 2f
            val dy = (height - sourceHeight * scale) / 2f
            boxes.forEach { item ->
                val r = RectF(
                    item.rect.left * scale + dx,
                    item.rect.top * scale + dy,
                    item.rect.right * scale + dx,
                    item.rect.bottom * scale + dy
                )
                canvas.drawRoundRect(r, 12f, 12f, boxPaint)
                val tagWidth = textPaint.measureText(item.label) + 20f
                val tagTop = (r.top - 34f).coerceAtLeast(0f)
                canvas.drawRoundRect(r.left, tagTop, r.left + tagWidth, tagTop + 28f, 7f, 7f, tagPaint)
                canvas.drawText(item.label, r.left + 10f, tagTop + 19f, textPaint)
            }
        }
    }
}
