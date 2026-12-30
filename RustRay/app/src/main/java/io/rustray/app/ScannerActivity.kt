package io.rustray.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScannerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SCAN_RESULT = "io.rustray.app.extra.SCAN_RESULT"
        const val EXTRA_OPEN_GALLERY = "io.rustray.app.extra.OPEN_GALLERY"
        private const val TARGET_WIDTH = 1280
        private const val TARGET_HEIGHT = 720
    }

    private lateinit var previewView: PreviewView
    private lateinit var previewContainer: FrameLayout
    private lateinit var scanOverlay: ScanOverlayView
    private lateinit var idleOverlay: LinearLayout
    private lateinit var scanHint: TextView
    private lateinit var toggleButton: ImageButton
    private lateinit var torchButton: ImageButton
    private lateinit var galleryButton: ImageButton
    private val mainHandler = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val galleryExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val resultFound = AtomicBoolean(false)
    private val qrReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8",
            ),
        )
    }
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var scanning = false
    private var hasFlash = false
    private var torchEnabled = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) bindCamera() else showStoppedState()
    }

    private val galleryLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) decodeGalleryImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildViews()
        if (intent.getBooleanExtra(EXTRA_OPEN_GALLERY, false)) {
            openGallery()
        } else {
            startScan()
        }
    }

    private fun buildViews() {
        val background = ContextCompat.getColor(this, R.color.bg)
        val foreground = ContextCompat.getColor(this, R.color.text)
        val accent = AppearancePrefs.accentColor(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(background)
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(8), 0)
        }
        val back = actionButton(R.drawable.ic_scanner_back, "Back").apply {
            setOnClickListener { finish() }
        }
        toolbar.addView(back, LinearLayout.LayoutParams(dp(48), dp(56)))
        toolbar.addView(TextView(this).apply {
            text = getString(R.string.scanner_title)
            textSize = 18f
            setTextColor(foreground)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, dp(56), 1f))

        toggleButton = actionButton(R.drawable.ic_stop_24dp, getString(R.string.scanner_stop)).apply {
            setOnClickListener { if (scanning) stopScan() else startScan() }
        }
        torchButton = actionButton(R.drawable.ic_scanner_flash_off, getString(R.string.scanner_flashlight)).apply {
            visibility = View.GONE
            setOnClickListener { toggleTorch() }
        }
        galleryButton = actionButton(R.drawable.ic_scanner_gallery, getString(R.string.scanner_gallery)).apply {
            setOnClickListener { openGallery() }
        }
        toolbar.addView(toggleButton, LinearLayout.LayoutParams(dp(48), dp(56)))
        toolbar.addView(torchButton, LinearLayout.LayoutParams(dp(48), dp(56)))
        toolbar.addView(galleryButton, LinearLayout.LayoutParams(dp(48), dp(56)))
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))

        previewContainer = FrameLayout(this)
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        previewContainer.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        scanOverlay = ScanOverlayView(this, accent).apply { visibility = View.GONE }
        previewContainer.addView(scanOverlay, FrameLayout.LayoutParams(-1, -1))
        scanHint = TextView(this).apply {
            text = getString(R.string.scanner_scan_qr_code)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            visibility = View.GONE
        }
        val scanHintParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        )
        previewContainer.addView(scanHint, scanHintParams)
        scanHint.translationY = dp(149).toFloat()

        idleOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(background)
            isClickable = true
            setOnClickListener { startScan() }
            addView(ImageView(this@ScannerActivity).apply {
                setImageResource(R.drawable.ic_scan_24dp)
                imageTintList = android.content.res.ColorStateList.valueOf(foreground)
                contentDescription = getString(R.string.scanner_scan_qr_code)
            }, LinearLayout.LayoutParams(dp(80), dp(80)))
            addView(TextView(this@ScannerActivity).apply {
                text = getString(R.string.scanner_scan_qr_code)
                textSize = 18f
                setTextColor(foreground)
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            })
            addView(TextView(this@ScannerActivity).apply {
                text = getString(R.string.scanner_tap_to_start)
                textSize = 14f
                setTextColor(foreground)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(4), dp(12), 0)
            })
        }
        previewContainer.addView(idleOverlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(previewContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun actionButton(icon: Int, description: String) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = description
        imageTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this@ScannerActivity, R.color.text),
        )
        background = android.util.TypedValue().let { value ->
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)
            ContextCompat.getDrawable(this@ScannerActivity, value.resourceId)
        }
        scaleType = android.widget.ImageView.ScaleType.CENTER
        isFocusable = true
    }

    private fun startScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            bindCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun bindCamera() {
        scanning = true
        resultFound.set(false)
        idleOverlay.visibility = View.GONE
        scanOverlay.visibility = View.VISIBLE
        scanHint.visibility = View.VISIBLE
        toggleButton.setImageResource(R.drawable.ic_stop_24dp)
        toggleButton.contentDescription = getString(R.string.scanner_stop)

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!scanning || isFinishing || isDestroyed) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(TARGET_WIDTH, TARGET_HEIGHT))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { useCase ->
                        useCase.setAnalyzer(analysisExecutor) { image ->
                            analyzeFrame(image)
                        }
                    }
                camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                hasFlash = camera?.cameraInfo?.hasFlashUnit() == true
                torchButton.visibility = if (hasFlash) View.VISIBLE else View.GONE
                torchButton.isEnabled = true
                if (torchEnabled && hasFlash) camera?.cameraControl?.enableTorch(true)
            } catch (_: Exception) {
                stopScan()
                Toast.makeText(this, R.string.scanner_camera_failed, Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopScan() {
        scanning = false
        torchEnabled = false
        camera?.cameraControl?.enableTorch(false)
        camera = null
        cameraProvider?.unbindAll()
        showStoppedState()
    }

    private fun showStoppedState() {
        scanning = false
        idleOverlay.visibility = View.VISIBLE
        scanOverlay.visibility = View.GONE
        scanHint.visibility = View.GONE
        toggleButton.setImageResource(R.drawable.ic_scan_24dp)
        toggleButton.contentDescription = getString(R.string.scanner_start)
        torchButton.isEnabled = false
        torchButton.setImageResource(R.drawable.ic_scanner_flash_off)
    }

    private fun toggleTorch() {
        if (!scanning || !hasFlash) return
        torchEnabled = !torchEnabled
        camera?.cameraControl?.enableTorch(torchEnabled)
        torchButton.setImageResource(
            if (torchEnabled) R.drawable.ic_scanner_flash_on else R.drawable.ic_scanner_flash_off,
        )
    }

    private fun openGallery() {
        galleryLauncher.launch("image/*")
    }

    private fun analyzeFrame(image: ImageProxy) {
        try {
            if (resultFound.get()) return
            val plane = image.planes[0]
            val text = decodeCameraFrame(
                plane.buffer,
                image.width,
                image.height,
                plane.rowStride,
            )
            if (!text.isNullOrBlank() && resultFound.compareAndSet(false, true)) {
                mainHandler.post { finishWithResult(text) }
            }
        } catch (_: Exception) {
            // Ignore frames without a decodable QR code.
        } finally {
            image.close()
        }
    }

    private fun decodeCameraFrame(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
    ): String? {
        if (width <= 0 || height <= 0 || rowStride < width) return null
        val sourceBuffer = buffer.duplicate()
        val required = (height - 1L) * rowStride + width
        if (required > sourceBuffer.remaining()) return null
        val bytes = ByteArray(sourceBuffer.remaining())
        sourceBuffer.get(bytes)
        val source = PlanarYUVLuminanceSource(
            bytes, rowStride, height, 0, 0, width, height, false,
        )
        return try {
            qrReader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: Exception) {
            null
        } finally {
            qrReader.reset()
        }
    }

    private fun decodeGalleryImage(uri: android.net.Uri) {
        galleryExecutor.execute {
            val decoded = runCatching { QRCodeDecoder.decode(contentResolver, uri) }.getOrNull()
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (decoded.isNullOrBlank()) {
                    Toast.makeText(this, R.string.scanner_decode_failed, Toast.LENGTH_SHORT).show()
                } else {
                    finishWithResult(decoded)
                }
            }
        }
    }

    private fun finishWithResult(text: String) {
        if (isFinishing || isDestroyed) return
        setResult(RESULT_OK, Intent().putExtra(EXTRA_SCAN_RESULT, text))
        finish()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        cameraProvider?.unbindAll()
        analysisExecutor.shutdownNow()
        galleryExecutor.shutdown()
        super.onDestroy()
    }

    private class ScanOverlayView(
        context: android.content.Context,
        accent: Int,
    ) : View(context) {
        private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            style = Paint.Style.STROKE
            strokeWidth = 4f * resources.displayMetrics.density
            strokeCap = Paint.Cap.SQUARE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val size = 250f * resources.displayMetrics.density
            val left = (width - size) / 2f
            val top = (height - size) / 2f
            val right = left + size
            val bottom = top + size
            val length = 28f * resources.displayMetrics.density
            val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            canvas.drawRect(left, top, right, bottom, clearPaint)
            canvas.restoreToCount(layer)
            canvas.drawLine(left, top, left + length, top, cornerPaint)
            canvas.drawLine(left, top, left, top + length, cornerPaint)
            canvas.drawLine(right - length, top, right, top, cornerPaint)
            canvas.drawLine(right, top, right, top + length, cornerPaint)
            canvas.drawLine(left, bottom - length, left, bottom, cornerPaint)
            canvas.drawLine(left, bottom, left + length, bottom, cornerPaint)
            canvas.drawLine(right - length, bottom, right, bottom, cornerPaint)
            canvas.drawLine(right, bottom - length, right, bottom, cornerPaint)
        }
    }
}
