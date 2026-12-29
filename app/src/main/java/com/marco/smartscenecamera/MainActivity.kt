package com.marco.smartscenecamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: SubjectOverlay
    private lateinit var status: TextView
    private lateinit var autoButton: TextView
    private lateinit var root: FrameLayout
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var selector = CameraSelector.DEFAULT_BACK_CAMERA
    private var autoFrame = true
    private var flash = false
    private var lastZoomAt = 0L
    private var smoothedZoom = 1f
    private var target: SubjectOverlay.Box? = null
    private var lastSeenAt = 0L
    private var selectedZoom = 1f
    private val executor = Executors.newSingleThreadExecutor()
    private val detector by lazy {
        ObjectDetection.getClient(ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects().enableClassification().build())
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startCamera() else Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun panel(color: Int = 0xD915171B.toInt(), radius: Int = 24) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    private fun text(value: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun chip(value: String, active: Boolean = false): TextView = text(value, 13f,
        if (active) Color.BLACK else Color.WHITE, true).apply {
        background = panel(if (active) Color.WHITE else 0x66303339, 30)
        setPadding(dp(17), dp(11), dp(17), dp(11))
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        overlay = SubjectOverlay(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(10))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB8000000.toInt(), 0x00000000))
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        brand.addView(text("SMARTSCENE", 17f, Color.WHITE, true))
        brand.addView(text("AI CAMERA", 9f, 0xFFB9BEC8.toInt(), true))
        top.addView(brand, LinearLayout.LayoutParams(0, dp(48), 1f))
        val flashChip = chip("FLASH OFF")
        flashChip.setOnClickListener {
            flash = !flash; camera?.cameraControl?.enableTorch(flash)
            flashChip.text = if (flash) "FLASH ON" else "FLASH OFF"
        }
        val flipChip = chip("↻")
        flipChip.setOnClickListener {
            selector = if (selector == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            target = null; startCamera()
        }
        top.addView(flashChip, LinearLayout.LayoutParams(-2, dp(42)).apply { setMargins(0, 0, dp(8), 0) })
        top.addView(flipChip, LinearLayout.LayoutParams(dp(46), dp(42)))
        root.addView(top, FrameLayout.LayoutParams(-1, dp(76), Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(18), dp(16), dp(18), dp(22))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00101010, 0xF20C0D10.toInt(), 0xFF090A0C.toInt())).apply { cornerRadii = floatArrayOf(dp(26).toFloat(),dp(26).toFloat(),dp(26).toFloat(),dp(26).toFloat(),0f,0f,0f,0f) }
        }
        val stateRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val liveDot = text("●", 11f, 0xFF8DDAA2.toInt(), true)
        stateRow.addView(liveDot, LinearLayout.LayoutParams(dp(20), dp(30)))
        status = text("FINDING YOUR SUBJECT", 12f, 0xFFE7E9ED.toInt(), true)
        status.gravity = Gravity.CENTER_VERTICAL
        stateRow.addView(status, LinearLayout.LayoutParams(0, dp(30), 1f))
        stateRow.addView(text("AUTO COMPOSITION", 9f, 0xFF9298A3.toInt(), true))
        bottom.addView(stateRow)

        val zoomRow = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(14)) }
        val zoomChips = listOf("0.6×", "1×", "2×")
        val zoomValues = listOf(.6f, 1f, 2f)
        val zoomViews = mutableListOf<TextView>()
        zoomChips.forEachIndexed { i, z ->
            val v = chip(z, i == 1); zoomViews.add(v)
            v.setOnClickListener {
                autoFrame = false; updateAutoButton(); selectedZoom = zoomValues[i]; setZoom(selectedZoom)
                zoomViews.forEachIndexed { j, item -> item.background = panel(if (i == j) Color.WHITE else 0x66303339, 30); item.setTextColor(if (i == j) Color.BLACK else Color.WHITE) }
            }
            zoomRow.addView(v, LinearLayout.LayoutParams(dp(66), dp(42)).apply { setMargins(dp(6), 0, dp(6), 0) })
        }
        bottom.addView(zoomRow)

        val actionRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        autoButton = text("AUTO\nON", 11f, Color.WHITE, true).apply {
            background = panel(0xFF282C33.toInt(), 18); setPadding(dp(13), 0, dp(13), 0)
            setOnClickListener {
                autoFrame = !autoFrame
                if (autoFrame) { target = null; smoothedZoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f }
                updateAutoButton()
            }
        }
        actionRow.addView(autoButton, LinearLayout.LayoutParams(dp(76), dp(62)).apply { setMargins(0, 0, dp(14), 0) })
        val shutterWrap = FrameLayout(this).apply {
            background = panel(Color.WHITE, 40)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setOnClickListener { takePhoto() }
        }
        val shutter = View(this).apply { background = GradientDrawable().apply { setColor(Color.WHITE); setStroke(dp(2), 0xFF25272B.toInt()); cornerRadius = dp(40).toFloat() } }
        shutterWrap.addView(shutter, FrameLayout.LayoutParams(-1, -1))
        actionRow.addView(shutterWrap, LinearLayout.LayoutParams(dp(66), dp(66)))
        val take = text("TAKE PHOTO", 11f, Color.WHITE, true)
        actionRow.addView(take, LinearLayout.LayoutParams(0, dp(62), 1f).apply { setMargins(dp(14), 0, 0, 0) })
        shutterWrap.setOnClickListener { takePhoto() }; take.setOnClickListener { takePhoto() }
        bottom.addView(actionRow)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun updateAutoButton() {
        autoButton.text = if (autoFrame) "AUTO\nON" else "AUTO\nOFF"
        autoButton.setTextColor(if (autoFrame) 0xFF9BE6B0.toInt() else Color.WHITE)
    }

    private fun setZoom(value: Float) {
        val state = camera?.cameraInfo?.zoomState?.value ?: return
        val safe = value.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        camera?.cameraControl?.setZoomRatio(safe)
        smoothedZoom = safe
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val p = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                val analysis = ImageAnalysis.Builder().setTargetResolution(android.util.Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(executor) { proxy ->
                    val media = proxy.image
                    if (media == null) { proxy.close(); return@setAnalyzer }
                    val w = proxy.width; val h = proxy.height
                    detector.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
                        .addOnSuccessListener { objects ->
                            val boxes = objects.map { obj ->
                                val b = obj.boundingBox
                                val name = obj.labels.maxByOrNull { it.confidence }?.text?.uppercase() ?: "SUBJECT"
                                SubjectOverlay.Box(b.left.toFloat()/w, b.top.toFloat()/h, b.right.toFloat()/w,
                                    b.bottom.toFloat()/h, name, b.width().toFloat()*b.height())
                            }
                            runOnUiThread { updateObjects(boxes) }
                        }.addOnCompleteListener { proxy.close() }
                }
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, p, capture, analysis)
                camera?.cameraControl?.enableTorch(flash)
                smoothedZoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
            } catch (e: Exception) {
                Toast.makeText(this, "Camera error: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateObjects(boxes: List<SubjectOverlay.Box>) {
        val valid = boxes.filter { it.area > .0025f }
        val now = System.currentTimeMillis()
        val previous = target
        val chosen = if (previous == null) {
            valid.maxByOrNull { it.area * centerPreference(it) }
        } else {
            valid.maxByOrNull { candidate ->
                val distance = kotlin.math.sqrt((candidate.cx-previous.cx)*(candidate.cx-previous.cx) +
                    (candidate.cy-previous.cy)*(candidate.cy-previous.cy))
                val sizeRatio = min(candidate.area, previous.area) / max(candidate.area, previous.area).coerceAtLeast(1f)
                (1f / (1f + distance * 5f)) * (0.65f + sizeRatio * .35f) * (0.7f + centerPreference(candidate)*.3f)
            } ?: if (now-lastSeenAt < 650L) previous else null
        }
        if (chosen == null) {
            if (now-lastSeenAt > 650L) { target = null; overlay.setTarget(null); status.text = "FINDING YOUR SUBJECT" }
            return
        }
        lastSeenAt = now
        val stable = if (previous == null) chosen else SubjectOverlay.Box(
            previous.l + (chosen.l-previous.l)*.38f, previous.t+(chosen.t-previous.t)*.38f,
            previous.r+(chosen.r-previous.r)*.38f, previous.b+(chosen.b-previous.b)*.38f,
            chosen.name, chosen.area)
        target = stable
        overlay.setTarget(stable)
        status.text = "TRACKING  ·  ${stable.name}"
        if (autoFrame) {
            val fraction = max(stable.r-stable.l, stable.b-stable.t).coerceAtLeast(.10f)
            val desired = (0.40f / fraction).coerceIn(1f, 2.35f)
            val state = camera?.cameraInfo?.zoomState?.value
            if (state != null && now-lastZoomAt > 100L) {
                val maxZoom = min(state.maxZoomRatio, 2.35f)
                val bounded = desired.coerceIn(state.minZoomRatio, maxZoom)
                val error = bounded-smoothedZoom
                if (abs(error) > .025f) {
                    smoothedZoom += error.coerceIn(-.075f, .075f)
                    camera?.cameraControl?.setZoomRatio(smoothedZoom)
                }
                lastZoomAt = now
            }
        }
    }

    private fun centerPreference(b: SubjectOverlay.Box): Float {
        val dx = b.cx-.5f; val dy = b.cy-.5f
        return (1f - min(1f, kotlin.math.sqrt(dx*dx+dy*dy)*1.35f)).coerceAtLeast(.15f)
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
                Toast.makeText(this@MainActivity, "Saved to Pictures/SmartSceneCamera", Toast.LENGTH_SHORT).show()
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
        data class Box(val l: Float, val t: Float, val r: Float, val b: Float, val name: String, val area: Float) {
            val cx get() = (l+r)/2f
            val cy get() = (t+b)/2f
        }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE; style=Paint.Style.STROKE; strokeWidth=dp(2.5f); strokeCap=Paint.Cap.ROUND }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0x448FFFFFF.toInt(); style=Paint.Style.STROKE; strokeWidth=dp(7f) }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE; textSize=dp(12f); typeface=Typeface.create("sans-serif-medium",Typeface.BOLD) }
        private var target: Box? = null
        private fun dp(v: Float) = v*resources.displayMetrics.density
        fun setTarget(value: Box?) { target=value; postInvalidateOnAnimation() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val b=target ?: return
            val l=b.l*width; val t=b.t*height; val r=b.r*width; val bot=b.b*height
            canvas.drawRoundRect(l,t,r,bot,dp(14f),dp(14f),glow)
            canvas.drawRoundRect(l,t,r,bot,dp(14f),dp(14f),line)
            val corner=dp(18f); val thick=dp(3f)
            val p=Paint(line).apply { strokeWidth=thick }
            canvas.drawLine(l,t+corner,l,t,p); canvas.drawLine(l,t,l+corner,t,p)
            canvas.drawLine(r-corner,t,r,t,p); canvas.drawLine(r,t,r,t+corner,p)
            canvas.drawLine(l,bot-corner,l,bot,p); canvas.drawLine(l,bot,l+corner,bot,p)
            canvas.drawLine(r-corner,bot,r,bot,p); canvas.drawLine(r,bot-corner,r,bot,p)
            val label=b.name
            val tw=labelPaint.measureText(label)
            val bg=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xCC111318.toInt() }
            val labelTop=max(dp(88f),t-dp(30f))
            canvas.drawRoundRect(l,labelTop,l+tw+dp(22f),labelTop+dp(24f),dp(8f),dp(8f),bg)
            canvas.drawText(label,l+dp(11f),labelTop+dp(16f),labelPaint)
            val cx=(l+r)/2; val cy=(t+bot)/2
            val dot=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xFF9BE6B0.toInt(); style=Paint.Style.FILL }
            canvas.drawCircle(cx,cy,dp(3f),dot)
        }
    }
}
