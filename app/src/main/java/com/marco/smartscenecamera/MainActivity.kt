package com.marco.smartscenecamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: SubjectOverlay
    private lateinit var status: TextView
    private lateinit var autoButton: Button
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var selector = CameraSelector.DEFAULT_BACK_CAMERA
    private var autoFrame = true
    private var flash = false
    private var lastZoomAt = 0L
    private val executor = Executors.newSingleThreadExecutor()
    private val detector by lazy {
        ObjectDetection.getClient(ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build())
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startCamera() else Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun label(value: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); gravity = Gravity.CENTER
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        overlay = SubjectOverlay(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12)); setBackgroundColor(0x66000000)
        }
        header.addView(label("SMARTSCENE", 17f), LinearLayout.LayoutParams(0, dp(46), 1f))
        val flashButton = Button(this).apply {
            text = "FLASH OFF"; isAllCaps = false
            setOnClickListener { flash = !flash; camera?.cameraControl?.enableTorch(flash); text = if (flash) "FLASH ON" else "FLASH OFF" }
        }
        val flip = Button(this).apply {
            text = "FLIP"; isAllCaps = false
            setOnClickListener {
                selector = if (selector == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                startCamera()
            }
        }
        header.addView(flashButton); header.addView(flip)
        root.addView(header, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(20)); setBackgroundColor(0xB8000000.toInt())
        }
        status = label("AI IS LOOKING FOR YOUR SUBJECT", 14f)
        footer.addView(status, LinearLayout.LayoutParams(-1, dp(34)))
        val zooms = LinearLayout(this).apply { gravity = Gravity.CENTER }
        listOf("0.6×", "1×", "2×").forEachIndexed { i, s ->
            zooms.addView(Button(this).apply { text = s; isAllCaps = false; setOnClickListener {
                autoFrame = false; autoButton.text = "AUTO FRAME OFF"; setZoom(listOf(.6f, 1f, 2f)[i])
            } }, LinearLayout.LayoutParams(dp(76), dp(46)).apply { setMargins(dp(5), dp(3), dp(5), dp(8)) })
        }
        footer.addView(zooms)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        autoButton = Button(this).apply {
            text = "AUTO FRAME ON"; isAllCaps = false
            setOnClickListener { autoFrame = !autoFrame; text = if (autoFrame) "AUTO FRAME ON" else "AUTO FRAME OFF" }
        }
        val shutter = Button(this).apply {
            text = "●  TAKE PHOTO"; textSize = 16f; isAllCaps = false
            setOnClickListener { takePhoto() }
        }
        controls.addView(autoButton, LinearLayout.LayoutParams(0, dp(58), 1f).apply { setMargins(dp(4), 0, dp(6), 0) })
        controls.addView(shutter, LinearLayout.LayoutParams(0, dp(58), 1.5f).apply { setMargins(dp(6), 0, dp(4), 0) })
        footer.addView(controls)
        root.addView(footer, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun setZoom(value: Float) {
        val state = camera?.cameraInfo?.zoomState?.value ?: return
        camera?.cameraControl?.setZoomRatio(value.coerceIn(state.minZoomRatio, state.maxZoomRatio))
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val p = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(480, 360))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(executor) { proxy ->
                    val media = proxy.image
                    if (media == null) { proxy.close(); return@setAnalyzer }
                    detector.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
                        .addOnSuccessListener { objects ->
                            val boxes = objects.map { obj ->
                                val b = obj.boundingBox
                                val name = obj.labels.maxByOrNull { it.confidence }?.text?.uppercase() ?: "SUBJECT"
                                SubjectOverlay.Box(b.left.toFloat() / proxy.width, b.top.toFloat() / proxy.height,
                                    b.right.toFloat() / proxy.width, b.bottom.toFloat() / proxy.height, name,
                                    b.width().toFloat() * b.height())
                            }
                            runOnUiThread { updateObjects(boxes, proxy.width, proxy.height) }
                        }
                        .addOnCompleteListener { proxy.close() }
                }
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, p, capture, analysis)
                camera?.cameraControl?.enableTorch(flash)
            } catch (e: Exception) {
                Toast.makeText(this, "Camera error: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateObjects(boxes: List<SubjectOverlay.Box>, width: Int, height: Int) {
        val valid = boxes.filter { it.area > width * height * .008f }
        val chosen = valid.maxByOrNull { it.area }
        overlay.setBoxes(if (chosen == null) emptyList() else listOf(chosen))
        if (chosen == null) {
            status.text = "SEARCHING FOR A SUBJECT"
            return
        }
        status.text = "TRACKING  •  ${chosen.name}"
        if (autoFrame && System.currentTimeMillis() - lastZoomAt > 1100L) {
            val fraction = max((chosen.r - chosen.l), (chosen.b - chosen.t)).coerceAtLeast(.08f)
            val desired = (0.46f / fraction).coerceIn(1f, 2.8f)
            val state = camera?.cameraInfo?.zoomState?.value
            if (state != null) {
                val bounded = desired.coerceIn(state.minZoomRatio, min(state.maxZoomRatio, 2.8f))
                val next = state.zoomRatio + (bounded - state.zoomRatio).coerceIn(-.18f, .18f)
                camera?.cameraControl?.setZoomRatio(next)
                lastZoomAt = System.currentTimeMillis()
            }
        }
    }

    private fun takePhoto() {
        val c = capture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "SmartScene_${System.currentTimeMillis()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SmartSceneCamera")
        }
        val options = ImageCapture.OutputFileOptions.Builder(contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values).build()
        c.takePicture(options, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                Toast.makeText(this@MainActivity, "Photo saved to Pictures/SmartSceneCamera", Toast.LENGTH_SHORT).show()
            }
            override fun onError(exception: ImageCaptureException) {
                Toast.makeText(this@MainActivity, "Capture failed: ${exception.message}", Toast.LENGTH_LONG).show()
            }
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
        if (::preview.isInitialized) detector.close()
    }

    private class SubjectOverlay(context: android.content.Context) : View(context) {
        data class Box(val l: Float, val t: Float, val r: Float, val b: Float, val name: String, val area: Float)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3.5f }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 34f; style = Paint.Style.FILL
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        private var boxes: List<Box> = emptyList()
        fun setBoxes(value: List<Box>) { boxes = value; postInvalidateOnAnimation() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            boxes.forEach { box ->
                val left = box.l * width; val top = box.t * height; val right = box.r * width; val bottom = box.b * height
                canvas.drawRoundRect(left, top, right, bottom, 16f, 16f, paint)
                canvas.drawText(box.name, left, max(36f, top - 12f), textPaint)
            }
        }
    }
}
