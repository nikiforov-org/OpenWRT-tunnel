package org.nikiforov.xtunnel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.abs

// The QR codes of a server page's links: each code read goes into the profile of its name (Store.importLink); the
// page stays open for the next link of the profile until "Done"
class ScanActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surface: SurfaceView
    private lateinit var message: TextView
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null
    private var ready = false
    private var wanted = false                       // the camera opened or being opened
    private var size = Size(1280, 720)
    private val reader2 = QRCodeReader()
    private val seen = HashSet<String>()
    private var changed = false
    @Volatile private var decoding = false

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Store.init(this)
        val frame = FrameLayout(this).apply { setBackgroundColor(0xff000000.toInt()) }
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        frame.addView(surface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        val square = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(18f).toFloat()
                setStroke(dp(3f), getColor(R.color.amber))
            }
        }
        frame.addView(square, FrameLayout.LayoutParams(dp(240f), dp(240f), Gravity.CENTER))
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xcc000000.toInt())
            setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
        }
        message = TextView(this).apply {
            text = getString(R.string.scan_hint)
            textSize = 15f
            setTextColor(0xffffffff.toInt())
        }
        panel.addView(message)
        panel.addView(Ui.button(this, getString(R.string.done)) { finish() }.apply { setTextColor(getColor(R.color.amber)) })
        frame.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        frame.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val bottom = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom else insets.systemWindowInsetBottom
            panel.setPadding(dp(20f), dp(16f), dp(20f), dp(16f) + bottom)
            insets
        }
        setContentView(frame)
        worker = HandlerThread("scan").also { it.start() }
        handler = Handler(worker.looper)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) open()
        else message.text = getString(R.string.no_camera)
    }

    override fun onResume() {
        super.onResume()
        open()
    }

    override fun onPause() {
        close()
        super.onPause()
    }

    override fun onDestroy() {
        close()
        worker.quitSafely()
        if (changed) XTunnelService.send(this, XTunnelService.APPLY)
        super.onDestroy()
    }

    override fun surfaceCreated(h: SurfaceHolder) {
        ready = true
        open()
    }

    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {}

    override fun surfaceDestroyed(h: SurfaceHolder) {
        ready = false
        close()
    }

    // the back camera, an output size near 1280x720 (both the preview and the frames to decode). The camera's
    // callbacks come on the main thread (the state of the page), the frames on the worker
    @SuppressLint("MissingPermission")
    private fun open() {
        if (!ready || wanted || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val cm = getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
            ?: cm.cameraIdList.firstOrNull() ?: return run { message.text = getString(R.string.no_camera) }
        val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val yuv = map.getOutputSizes(ImageFormat.YUV_420_888).filter { it.width <= 1920 && it.height <= 1080 }
        val pre = map.getOutputSizes(SurfaceHolder::class.java).toSet()
        size = yuv.filter { it in pre }.minByOrNull { abs(it.width * it.height - 1280 * 720) } ?: yuv.minByOrNull { abs(it.width * it.height - 1280 * 720) } ?: size
        fit()
        surface.holder.setFixedSize(size.width, size.height)
        wanted = true
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        r.setOnImageAvailableListener({ decode(it) }, handler)
        reader = r
        val main = Handler(mainLooper)
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (!wanted || reader !== r) {             // closed meanwhile
                    d.close()
                    return
                }
                camera = d
                start(d, r, main)
            }

            override fun onDisconnected(d: CameraDevice) {
                d.close()
                if (camera === d) camera = null
            }

            override fun onError(d: CameraDevice, error: Int) {
                d.close()
                if (camera === d) camera = null
                message.text = getString(R.string.no_camera)
            }
        }, main)
    }

    // the preview at the aspect of the frames, turned upright (the page is portrait), cut to the screen
    private fun fit() {
        val w = resources.displayMetrics.widthPixels
        val h = resources.displayMetrics.heightPixels
        val ratio = size.width.toFloat() / size.height
        val lp = surface.layoutParams as FrameLayout.LayoutParams
        if (h.toFloat() / w > ratio) {
            lp.height = h
            lp.width = (h / ratio).toInt()
        } else {
            lp.width = w
            lp.height = (w * ratio).toInt()
        }
        surface.layoutParams = lp
    }

    @Suppress("DEPRECATION")
    private fun start(d: CameraDevice, r: ImageReader, main: Handler) {
        val targets = listOf(surface.holder.surface, r.surface)
        d.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (camera !== d) {
                    s.close()
                    return
                }
                session = s
                try {
                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    targets.forEach { req.addTarget(it) }
                    req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    s.setRepeatingRequest(req.build(), null, main)
                } catch (e: Exception) {
                    message.text = getString(R.string.no_camera)
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (camera === d) message.text = getString(R.string.no_camera)
            }
        }, main)
    }

    // the reader is closed on the worker, after a frame being decoded there: a frame's buffer is freed with its reader
    private fun close() {
        wanted = false
        try { session?.close() } catch (e: Exception) {}
        session = null
        try { camera?.close() } catch (e: Exception) {}
        camera = null
        val r = reader
        reader = null
        if (r != null) handler.post { r.close() }
    }

    // the luminance plane of the latest frame into ZXing's QR reader
    private fun decode(r: ImageReader) {
        if (r !== reader) return
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        if (decoding) {
            img.close()
            return
        }
        decoding = true
        val plane = img.planes[0]
        val w = img.width
        val h = img.height
        val stride = plane.rowStride
        val buf = plane.buffer
        val data = ByteArray(buf.remaining())
        buf.get(data)
        img.close()
        try {
            val text = reader2.decode(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(data, stride, h, 0, 0, w, h, false)))).text
            if (text != null) runOnUiThread { found(text) }
        } catch (e: ReaderException) {
        } catch (e: Exception) {
        } finally {
            reader2.reset()
            decoding = false
        }
    }

    private fun found(text: String) {
        if (!seen.add(text)) return
        val (msg, ch) = Store.importLink(text)
        if (ch) changed = true
        message.text = msg + "\n" + getString(R.string.scan_next)
        message.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.VIRTUAL_KEY)
    }
}
