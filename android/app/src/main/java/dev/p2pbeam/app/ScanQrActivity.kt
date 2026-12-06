package dev.p2pbeam.app

import android.content.Intent
import android.os.Bundle
import android.util.Size
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScanQrActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_QR_TEXT = "qr_text"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val finished = AtomicBoolean(false)
    private val qrReader = QRCodeReader()
    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val previewView = PreviewView(this)
        setContentView(previewView)

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(resolutionSelector)
                .build()

            analysis.setAnalyzer(executor) { imageProxy ->
                try {
                    if (!finished.get()) {
                        val match = decodeQrFromImage(imageProxy)
                        if (!match.isNullOrBlank() && finished.compareAndSet(false, true)) {
                            runOnUiThread {
                                setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, match))
                                finish()
                            }
                        }
                    }
                } finally {
                    imageProxy.close()
                }
            }

            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun decodeQrFromImage(imageProxy: ImageProxy): String? {
        if (imageProxy.planes.isEmpty()) return null
        val width = imageProxy.width
        val height = imageProxy.height
        if (width <= 0 || height <= 0) return null

        val yBytes = extractYPlane(imageProxy.planes[0], width, height)
        val source = PlanarYUVLuminanceSource(yBytes, width, height, 0, 0, width, height, false)
        return tryDecodeSource(source) ?: tryDecodeSource(source.invert())
    }

    private fun tryDecodeSource(source: LuminanceSource): String? {
        return try {
            try {
                qrReader.decode(BinaryBitmap(HybridBinarizer(source)), decodeHints).text
            } catch (_: ReaderException) {
                qrReader.reset()
                qrReader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), decodeHints).text
            }
        } catch (_: ReaderException) {
            null
        } finally {
            qrReader.reset()
        }
    }

    private fun extractYPlane(plane: ImageProxy.PlaneProxy, width: Int, height: Int): ByteArray {
        val buf = plane.buffer
        buf.rewind()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(width * height)

        if (pixelStride == 1 && rowStride == width) {
            buf.get(out, 0, minOf(out.size, buf.remaining()))
            return out
        }

        if (pixelStride == 1) {
            for (y in 0 until height) {
                val rowStart = y * rowStride
                if (rowStart >= buf.limit()) break
                buf.position(rowStart)
                val toCopy = minOf(width, buf.remaining())
                buf.get(out, y * width, toCopy)
            }
            return out
        }

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * rowStride + x * pixelStride
                if (idx < buf.limit()) {
                    out[y * width + x] = buf.get(idx)
                }
            }
        }
        return out
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }
}
