package `in`.asitpurohit.studio

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.URL
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var previewView: PreviewView
    private lateinit var fxPreview: ImageView
    private lateinit var statusTxt: TextView
    private lateinit var infoTxt: TextView
    private lateinit var scanBtn: Button
    private lateinit var recBtn: Button

    private val netExec = Executors.newCachedThreadPool()
    private val camExec = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    )

    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var fxRecorder: BitmapVideoRecorder? = null
    private val bgProcessor = BgProcessor()
    private var lastFrameW = 720
    private var lastFrameH = 1280
    private var selectedQuality: Quality = Quality.FHD

    private var scanningQr = true
    private var serverBase: String? = null
    private var minZoom = 1f
    private var maxZoom = 5f

    private var eglBase: EglBase? = null
    private var pcFactory: PeerConnectionFactory? = null
    private var peerConn: PeerConnection? = null
    private val offerToken = java.util.concurrent.atomic.AtomicInteger(0)
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioTrack: AudioTrack? = null

    @Volatile private var running = true
    @Volatile private var isConnected = false
    private var lastNeedOffer = 0
    private var lastRecSeq = 0
    private var lastCamSeq = 0
    private var lastFocusSeq = 0
    private var lastBgImgSeq = 0
    private var lastTakeActSeq = 0
    private var lastTakeUri: Uri? = null
    private var lastTakeName: String = ""

    private lateinit var sensorManager: SensorManager
    private var lastOrientSent = 0L
    private var lastRot = -1
    private var lastTilt = -1
    private var lastRoll = -1

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true &&
            grants[Manifest.permission.RECORD_AUDIO] == true
        ) {
            initWebRtc()
            startCamera()
        } else {
            statusTxt.text = "Camera & Mic permission required"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        trustLocalHttps()

        previewView = findViewById(R.id.previewView)
        fxPreview = findViewById(R.id.fxPreview)
        statusTxt = findViewById(R.id.statusTxt)
        infoTxt = findViewById(R.id.infoTxt)
        scanBtn = findViewById(R.id.scanBtn)
        recBtn = findViewById(R.id.recBtn)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val saved = getSharedPreferences("studio", MODE_PRIVATE).getString("server", null)
        if (saved != null) {
            serverBase = saved
            scanningQr = true
            statusTxt.text = "Connecting to $saved (or scan QR)"
        }

        scanBtn.setOnClickListener {
            scanningQr = true
            statusTxt.text = "Point camera at Mac QR (long-press to type IP)"
        }
        scanBtn.setOnLongClickListener {
            val inp = EditText(this).apply {
                hint = "e.g. 10.118.79.199"
                setText(serverBase?.removePrefix("https://")?.substringBefore(":") ?: "")
            }
            AlertDialog.Builder(this)
                .setTitle("Enter Mac IP")
                .setView(inp)
                .setPositiveButton("Connect") { _, _ ->
                    val raw = inp.text.toString().trim()
                    if (raw.isNotEmpty()) {
                        val url = if (raw.startsWith("http")) raw else "https://$raw:8443"
                        scanningQr = false
                        serverBase = url.trimEnd('/')
                        getSharedPreferences("studio", MODE_PRIVATE).edit().putString("server", serverBase).apply()
                        statusTxt.text = "Connecting to $serverBase"
                        startNetworkLoop(forceReconnect = true)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }

        recBtn.setOnClickListener {
            if (activeRecording != null || fxRecorder != null) stopRecording() else startRecording()
        }

        setupTapToFocus()
        startDiscoveryLoop()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            initWebRtc()
            startCamera()
        } else {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        previewView.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val pt = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                val action = FocusMeteringAction.Builder(pt).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                camera?.cameraControl?.startFocusAndMetering(action)
            }
            true
        }
    }

    private fun initWebRtc() {
        val egl = EglBase.create().also { eglBase = it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(applicationContext)
            .setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()
        pcFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(SoftwareVideoEncoderFactory())
            .setVideoDecoderFactory(SoftwareVideoDecoderFactory())
            .createPeerConnectionFactory()

        videoSource = pcFactory?.createVideoSource(false)
        videoSource?.capturerObserver?.onCapturerStarted(true)
        videoTrack = pcFactory?.createVideoTrack("ARDAMSv0", videoSource)
        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
        }
        val audioSource = pcFactory?.createAudioSource(audioConstraints)
        audioTrack = pcFactory?.createAudioTrack("ARDAMSa0", audioSource)
    }

    @OptIn(ExperimentalGetImage::class)
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(selectedQuality))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            val resSel = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy(Size(960, 540), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resSel)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()

            analysis.setAnalyzer(camExec) { proxy ->
                if (scanningQr) {
                    val img = proxy.image
                    if (img != null) {
                        val input = InputImage.fromMediaImage(img, proxy.imageInfo.rotationDegrees)
                        scanner.process(input)
                            .addOnSuccessListener { codes ->
                                val hit = codes.firstOrNull()?.rawValue?.trim()
                                if (!hit.isNullOrEmpty() && hit.startsWith("http")) {
                                    scanningQr = false
                                    serverBase = hit.trimEnd('/')
                                    getSharedPreferences("studio", MODE_PRIVATE).edit().putString("server", serverBase).apply()
                                    runOnUiThread { statusTxt.text = "Paired: $serverBase" }
                                    startNetworkLoop(forceReconnect = true)
                                }
                            }
                            .addOnFailureListener { e ->
                                runOnUiThread { statusTxt.text = "QR err: ${e.localizedMessage}" }
                            }
                            .addOnCompleteListener { proxy.close() }
                    } else {
                        proxy.close()
                    }
                } else {
                    try {
                        pushFrameToWebRtc(proxy)
                    } catch (_: Throwable) {
                    } finally {
                        proxy.close()
                    }
                }
            }

            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, videoCapture, analysis)
            camera?.cameraInfo?.zoomState?.observe(this) { zs ->
                minZoom = zs.minZoomRatio
                maxZoom = zs.maxZoomRatio
            }
            updateMicInfo()
            if (serverBase != null) startNetworkLoop()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun pushFrameToWebRtc(proxy: ImageProxy) {
        val src = videoSource ?: return
        if (bgProcessor.bgMode != "off") {
            val bmp = bgProcessor.process(proxy)
            lastFrameW = bmp.width
            lastFrameH = bmp.height
            fxRecorder?.drawFrame(bmp)
            runOnUiThread {
                if (bgProcessor.bgMode != "off") fxPreview.setImageBitmap(bmp)
            }
            val i420 = bgProcessor.bitmapToI420(bmp)
            val frame = VideoFrame(i420, 0, System.nanoTime())
            src.capturerObserver.onFrameCaptured(frame)
            frame.release()
            return
        }
        val planes = proxy.planes
        if (planes.size < 3) return
        val w = proxy.width
        val h = proxy.height
        val i420 = JavaI420Buffer.allocate(w, h)
        copyPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, i420.dataY, i420.strideY, w, h)
        copyPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride, i420.dataU, i420.strideU, w / 2, h / 2)
        copyPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride, i420.dataV, i420.strideV, w / 2, h / 2)
        val frame = VideoFrame(i420, proxy.imageInfo.rotationDegrees, System.nanoTime())
        src.capturerObserver.onFrameCaptured(frame)
        frame.release()
    }

    private var rowBuf = ByteArray(0)
    private var dstRowBuf = ByteArray(0)

    private fun copyPlane(
        src: ByteBuffer, srcStride: Int, pixelStride: Int,
        dst: ByteBuffer, dstStride: Int, w: Int, h: Int
    ) {
        src.rewind()
        dst.rewind()
        if (pixelStride == 1 && srcStride == w && dstStride == w) {
            dst.put(src)
            return
        }
        val needRow = maxOf(srcStride, w * pixelStride)
        if (rowBuf.size < needRow) rowBuf = ByteArray(needRow)
        if (dstRowBuf.size < w) dstRowBuf = ByteArray(w)

        for (y in 0 until h) {
            src.position(y * srcStride)
            dst.position(y * dstStride)
            if (pixelStride == 1) {
                src.get(rowBuf, 0, w)
                dst.put(rowBuf, 0, w)
            } else {
                val span = (w - 1) * pixelStride + 1
                src.get(rowBuf, 0, span)
                var si = 0
                for (x in 0 until w) {
                    dstRowBuf[x] = rowBuf[si]
                    si += pixelStride
                }
                dst.put(dstRowBuf, 0, w)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (activeRecording != null || fxRecorder != null) return
        if (bgProcessor.bgMode != "off") {
            val rec = BitmapVideoRecorder(contentResolver, lastFrameW, lastFrameH)
            if (rec.start()) {
                fxRecorder = rec
                recBtn.text = "Stop"
                statusTxt.text = "Recording FX to Gallery…"
                netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", true)) }
            } else {
                statusTxt.text = "FX record failed"
            }
            return
        }
        val vc = videoCapture ?: return
        val name = "Studio-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/StudioMonitor")
        }
        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(cv)
            .build()
        activeRecording = vc.output.prepareRecording(this, out)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(this)) { ev ->
                when (ev) {
                    is VideoRecordEvent.Start -> {
                        recBtn.text = "Stop"
                        statusTxt.text = "Recording…"
                        netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", true).put("paused", false)) }
                    }
                    is VideoRecordEvent.Pause -> {
                        statusTxt.text = "Paused"
                        netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", true).put("paused", true)) }
                    }
                    is VideoRecordEvent.Resume -> {
                        statusTxt.text = "Recording…"
                        netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", true).put("paused", false)) }
                    }
                    is VideoRecordEvent.Finalize -> {
                        activeRecording = null
                        recBtn.text = "Record"
                        val uri = ev.outputResults.outputUri
                        if (ev.hasError()) {
                            statusTxt.text = "Record error: ${ev.error}"
                            netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", false).put("paused", false)) }
                        } else {
                            statusTxt.text = "Choose where to save on Mac…"
                            netExec.execute {
                                postJson("/api/rec_state", JSONObject().put("recording", false).put("paused", false))
                                notifyTakeReady(uri, "$name.mp4")
                            }
                        }
                    }
                }
            }
    }

    private fun stopRecording() {
        val fx = fxRecorder
        if (fx != null) {
            fxRecorder = null
            recBtn.text = "Record"
            statusTxt.text = "Finalizing FX…"
            netExec.execute {
                fx.stop()
                postJson("/api/rec_state", JSONObject().put("recording", false))
                val uri = fx.outUri
                if (uri != null) {
                    notifyTakeReady(uri, fx.outName)
                } else {
                    runOnUiThread { statusTxt.text = "Record error" }
                }
            }
            return
        }
        activeRecording?.stop()
        activeRecording = null
    }

    private fun pauseRecording() {
        val fx = fxRecorder
        if (fx != null) {
            fx.paused = true
            statusTxt.text = "Paused"
            netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", true).put("paused", true)) }
            return
        }
        activeRecording?.pause()
    }

    private fun resumeRecording() {
        val fx = fxRecorder
        if (fx != null) {
            fx.paused = false
            statusTxt.text = "Recording FX…"
            netExec.execute { postJson("/api/rec_state", JSONObject().put("recording", true).put("paused", false)) }
            return
        }
        activeRecording?.resume()
    }

    private fun notifyTakeReady(uri: Uri, name: String) {
        val size = try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
        } catch (_: Exception) { 0L }
        lastTakeUri = uri
        lastTakeName = name
        postJson("/api/take_ready", JSONObject().put("name", name).put("size", size))
        runOnUiThread { statusTxt.text = "Take ready — choose on Mac" }
    }

    private fun handleTakeAction(action: String) {
        val uri = lastTakeUri ?: return
        val name = lastTakeName.ifEmpty { "studio-take.mp4" }
        when (action) {
            "mac" -> {
                runOnUiThread { statusTxt.text = "Sending to Mac…" }
                val base = serverBase ?: return
                try {
                    val enc = java.net.URLEncoder.encode(name, "UTF-8")
                    val conn = URL("$base/api/upload?name=$enc&mode=mac").openConnection() as HttpsURLConnection
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setChunkedStreamingMode(65536)
                    conn.setRequestProperty("Content-Type", "video/mp4")
                    contentResolver.openInputStream(uri)?.use { inp ->
                        conn.outputStream.use { out ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    val code = conn.responseCode
                    if (code == 200) {
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                        lastTakeUri = null
                        runOnUiThread { statusTxt.text = "Moved to Mac Downloads ✓" }
                    } else {
                        runOnUiThread { statusTxt.text = "Mac upload failed ($code)" }
                    }
                } catch (_: Exception) {
                    runOnUiThread { statusTxt.text = "Mac upload failed" }
                }
            }
            "phone" -> {
                lastTakeUri = null
                runOnUiThread { statusTxt.text = "Saved to Gallery ✓" }
            }
            "phone_merge" -> {
                runOnUiThread { statusTxt.text = "Merging Mac mic…" }
                val base = serverBase ?: return
                try {
                    val enc = java.net.URLEncoder.encode(name, "UTF-8")
                    val conn = URL("$base/api/upload?name=$enc&mode=phone").openConnection() as HttpsURLConnection
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setChunkedStreamingMode(65536)
                    conn.setRequestProperty("Content-Type", "video/mp4")
                    contentResolver.openInputStream(uri)?.use { inp ->
                        conn.outputStream.use { out ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    val respTxt = BufferedReader(InputStreamReader(conn.inputStream)).readText()
                    val obj = JSONObject(respTxt)
                    val dlUrl = obj.optString("url", "")
                    val dlName = obj.optString("name", name)
                    if (dlUrl.isNotEmpty()) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Video.Media.DISPLAY_NAME, dlName)
                            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/StudioMonitor")
                        }
                        val outUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                        if (outUri != null) {
                            val dlConn = URL(base + dlUrl).openConnection() as HttpsURLConnection
                            dlConn.inputStream.use { inp ->
                                contentResolver.openOutputStream(outUri)?.use { out ->
                                    val buf = ByteArray(65536)
                                    while (true) {
                                        val n = inp.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                    }
                                }
                            }
                            try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                            lastTakeUri = null
                            runOnUiThread { statusTxt.text = "Saved (Mac Mic) to Gallery ✓" }
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread { statusTxt.text = "Mac mic merge failed" }
                }
            }
            "review" -> {
                runOnUiThread { statusTxt.text = "Sending preview to Mac…" }
                val base = serverBase ?: return
                try {
                    val enc = java.net.URLEncoder.encode(name, "UTF-8")
                    val conn = URL("$base/api/upload?name=$enc&mode=review").openConnection() as HttpsURLConnection
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setChunkedStreamingMode(65536)
                    conn.setRequestProperty("Content-Type", "video/mp4")
                    contentResolver.openInputStream(uri)?.use { inp ->
                        conn.outputStream.use { out ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    val code = conn.responseCode
                    runOnUiThread {
                        statusTxt.text = if (code == 200) "Reviewing on Mac…" else "Preview upload failed ($code)"
                    }
                } catch (_: Exception) {
                    runOnUiThread { statusTxt.text = "Preview upload failed" }
                }
            }
            "dl_fixed" -> {
                runOnUiThread { statusTxt.text = "Saving merged video…" }
                val base = serverBase ?: return
                try {
                    val enc = java.net.URLEncoder.encode(name, "UTF-8")
                    val cv = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, name)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/StudioMonitor")
                    }
                    val outUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                    if (outUri != null) {
                        val dlConn = URL("$base/api/fixed_take/$enc").openConnection() as HttpsURLConnection
                        dlConn.inputStream.use { inp ->
                            contentResolver.openOutputStream(outUri)?.use { out ->
                                val buf = ByteArray(65536)
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                        lastTakeUri = null
                        runOnUiThread { statusTxt.text = "Saved (Mac Mic) to Gallery ✓" }
                    }
                } catch (_: Exception) {
                    runOnUiThread { statusTxt.text = "Save failed" }
                }
            }
            "discard" -> {
                try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                lastTakeUri = null
                runOnUiThread { statusTxt.text = "Discarded" }
            }
        }
    }

    private var netStarted = false
    private fun startNetworkLoop(forceReconnect: Boolean = false) {
        if (netStarted) {
            if (forceReconnect) netExec.execute { createAndSendOffer() }
            return
        }
        netStarted = true
        netExec.execute {
            runOnUiThread { statusTxt.text = "Connecting to Mac…" }
            val st = getJson("/api/status")
            if (st != null) {
                lastNeedOffer = st.optInt("need_offer", 0)
                lastRecSeq = st.optInt("rec_seq", 0)
                lastCamSeq = st.optInt("cam_seq", 0)
                lastFocusSeq = st.optInt("cam_focus_seq", 0)
                lastTakeActSeq = st.optInt("take_act_seq", 0)
                sendBattery()
                updateMicInfo()
                createAndSendOffer()
            } else {
                scanningQr = true
                runOnUiThread { statusTxt.text = "Point camera at Mac QR" }
            }
            while (running) {
                try {
                    Thread.sleep(600)
                    val cur = getJson("/api/status") ?: continue
                    val needSeq = cur.optInt("need_offer", 0)
                    if (needSeq < lastNeedOffer) lastNeedOffer = needSeq
                    if (needSeq > lastNeedOffer) {
                        lastNeedOffer = needSeq
                        createAndSendOffer()
                    }
                    val rSeq = cur.optInt("rec_seq", 0)
                    if (rSeq < lastRecSeq) lastRecSeq = rSeq
                    if (rSeq > lastRecSeq) {
                        lastRecSeq = rSeq
                        val cmd = cur.optString("rec_cmd", "")
                        val busy = activeRecording != null || fxRecorder != null
                        runOnUiThread {
                            if (cmd == "start" && !busy) startRecording()
                            else if (cmd == "stop" && busy) stopRecording()
                            else if (cmd == "pause" && busy) pauseRecording()
                            else if (cmd == "resume" && busy) resumeRecording()
                        }
                    }
                    val newBgMode = cur.optString("bg_mode", "off")
                    if (newBgMode != bgProcessor.bgMode) {
                        bgProcessor.bgMode = newBgMode
                        runOnUiThread {
                            fxPreview.visibility = if (newBgMode != "off") View.VISIBLE else View.GONE
                        }
                    }
                    val imgSeq = cur.optInt("bg_img_seq", 0)
                    if (imgSeq > lastBgImgSeq) {
                        lastBgImgSeq = imgSeq
                        fetchBgImage()
                    }
                    val takeActSeq = cur.optInt("take_act_seq", 0)
                    if (takeActSeq > lastTakeActSeq) {
                        lastTakeActSeq = takeActSeq
                        val act = cur.optString("take_action", "")
                        if (act.isNotEmpty()) handleTakeAction(act)
                    }
                    if (cur.optInt("cam_seq", 0) > lastCamSeq) {
                        lastCamSeq = cur.optInt("cam_seq", 0)
                        if (!cur.isNull("cam_zoom")) {
                            val z = cur.optDouble("cam_zoom", 1.0).toFloat().coerceIn(minZoom, maxZoom)
                            runOnUiThread { camera?.cameraControl?.setZoomRatio(z) }
                        }
                        if (!cur.isNull("cam_torch")) {
                            val torch = cur.optBoolean("cam_torch", false)
                            runOnUiThread { camera?.cameraControl?.enableTorch(torch) }
                        }
                        if (!cur.isNull("cam_ev")) {
                            val ev = cur.optInt("cam_ev", 0)
                            runOnUiThread {
                                val cam = camera ?: return@runOnUiThread
                                val range = cam.cameraInfo.exposureState.exposureCompensationRange
                                cam.cameraControl.setExposureCompensationIndex(ev.coerceIn(range.lower, range.upper))
                            }
                        }
                        val fSeq = cur.optInt("cam_focus_seq", 0)
                        if (fSeq > lastFocusSeq) {
                            lastFocusSeq = fSeq
                            val fx = cur.optDouble("cam_fx", 0.5).toFloat().coerceIn(0.05f, 0.95f)
                            val fy = cur.optDouble("cam_fy", 0.5).toFloat().coerceIn(0.05f, 0.95f)
                            runOnUiThread {
                                val w = previewView.width.toFloat()
                                val h = previewView.height.toFloat()
                                if (w > 0f && h > 0f) {
                                    val pt = previewView.meteringPointFactory.createPoint(fx * w, fy * h)
                                    val action = FocusMeteringAction.Builder(pt).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                                    camera?.cameraControl?.startFocusAndMetering(action)
                                }
                            }
                        }
                        val qStr = cur.optString("cam_qual", "")
                        if (qStr.isNotEmpty() && activeRecording == null) {
                            val newQ = when {
                                qStr.startsWith("3840") -> Quality.UHD
                                qStr.startsWith("1280") -> Quality.HD
                                else -> Quality.FHD
                            }
                            if (newQ != selectedQuality) {
                                selectedQuality = newQ
                                runOnUiThread { startCamera() }
                            }
                        }
                        val iso = cur.optInt("cam_iso", 0)
                        val shutter = cur.optInt("cam_shutter", 0)
                        val wb = cur.optString("cam_wb", "auto")
                        val aeLock = cur.optBoolean("cam_ae_lock", false)
                        val awbLock = cur.optBoolean("cam_awb_lock", false)
                        val afMode = cur.optString("cam_af_mode", "auto")
                        val focusDist = cur.optDouble("cam_focus_dist", 0.0).toFloat().coerceIn(0f, 1f)
                        val stab = cur.optBoolean("cam_stab", true)
                        runOnUiThread {
                            camera?.let { applyProControls(it, iso, shutter, wb, aeLock, awbLock, afMode, focusDist, stab) }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyProControls(
        cam: Camera,
        iso: Int,
        shutterDenom: Int,
        wb: String,
        aeLock: Boolean,
        awbLock: Boolean,
        afMode: String,
        focusDist: Float,
        stab: Boolean
    ) {
        try {
            val c2Info = Camera2CameraInfo.from(cam.cameraInfo)
            val c2Ctrl = Camera2CameraControl.from(cam.cameraControl)
            val builder = CaptureRequestOptions.Builder()

            if (iso > 0 || shutterDenom > 0) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val isoRange = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val expRange = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val targetIso = if (iso > 0) iso else 400
                val targetExp = if (shutterDenom > 0) 1_000_000_000L / shutterDenom.toLong() else 16_666_666L
                val safeIso = if (isoRange != null) targetIso.coerceIn(isoRange.lower, isoRange.upper) else targetIso
                val safeExp = if (expRange != null) targetExp.coerceIn(expRange.lower, expRange.upper) else targetExp
                builder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
                builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExp)
            } else {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }

            val awbVal = when (wb) {
                "daylight" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                "cloudy" -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                "tungsten" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                "fluorescent" -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                "shade" -> CaptureRequest.CONTROL_AWB_MODE_SHADE
                else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
            }
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awbVal)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLock)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, awbLock)

            if (afMode == "manual") {
                val minDist = c2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, (focusDist * minDist).coerceIn(0f, minDist))
            } else {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }

            builder.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (stab) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            builder.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (stab) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )

            c2Ctrl.captureRequestOptions = builder.build()
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun createAndSendOffer() {
        val f = pcFactory ?: return
        val myToken = offerToken.incrementAndGet()
        isConnected = false
        try { peerConn?.close() } catch (_: Throwable) {}
        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val gatherLatch = java.util.concurrent.CountDownLatch(1)
        var iceCount = 0
        val pc = f.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate?) {
                if (c != null) iceCount++
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                if (offerToken.get() != myToken) return
                val up = (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED)
                isConnected = up
                runOnUiThread {
                    if (up) {
                        scanningQr = false
                        statusTxt.text = "Connected to Mac ✓"
                    } else if (s != null) {
                        statusTxt.text = "ICE: $s"
                    }
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) {
                    gatherLatch.countDown()
                }
            }
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
        }) ?: return
        peerConn = pc
        videoTrack?.let { vt ->
            val sender = pc.addTrack(vt, listOf("studio"))
            val params = sender?.parameters
            if (params != null && params.encodings.isNotEmpty()) {
                for (enc in params.encodings) {
                    enc.minBitrateBps = 500_000
                    enc.maxBitrateBps = 2_500_000
                    enc.maxFramerate = 30
                }
                sender.parameters = params
            }
        }
        audioTrack?.let { pc.addTrack(it, listOf("studio")) }

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                if (offerToken.get() != myToken) return
                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        if (offerToken.get() != myToken) return
                        netExec.execute {
                            if (offerToken.get() != myToken) return@execute
                            runOnUiThread { statusTxt.text = "Gathering ICE…" }
                            gatherLatch.await(3, TimeUnit.SECONDS)
                            if (offerToken.get() != myToken) return@execute
                            val localSdp = pc.localDescription?.description ?: sdp.description
                            runOnUiThread { statusTxt.text = "Sending offer ($iceCount ICE)…" }
                            val res = postJson("/api/offer", JSONObject().put("sdp", localSdp).put("client", "app"))
                            val sess = res?.optInt("session", 0) ?: 0
                            if (sess > 0) {
                                runOnUiThread { statusTxt.text = "Waiting for Mac answer…" }
                                var gotAnswer = false
                                for (i in 0 until 40) {
                                    if (offerToken.get() != myToken) return@execute
                                    Thread.sleep(400)
                                    if (offerToken.get() != myToken) return@execute
                                    val ans = getJson("/api/answer?session=$sess")
                                    val ansSdp = ans?.optString("sdp", "")
                                    if (!ansSdp.isNullOrEmpty()) {
                                        gotAnswer = true
                                        if (offerToken.get() != myToken || pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                                            return@execute
                                        }
                                        runOnUiThread { statusTxt.text = "Applying answer…" }
                                        pc.setRemoteDescription(object : SdpObserver {
                                            override fun onCreateSuccess(p0: SessionDescription?) {}
                                            override fun onSetSuccess() {
                                                if (offerToken.get() != myToken) return
                                                runOnUiThread { statusTxt.text = "Answer applied, connecting…" }
                                            }
                                            override fun onCreateFailure(p0: String?) {}
                                            override fun onSetFailure(err: String?) {
                                                if (offerToken.get() != myToken) return
                                                runOnUiThread { statusTxt.text = "Answer err: $err" }
                                            }
                                        }, SessionDescription(SessionDescription.Type.ANSWER, ansSdp))
                                        break
                                    }
                                }
                                if (!gotAnswer && offerToken.get() == myToken) {
                                    runOnUiThread { statusTxt.text = "Mac answer timeout" }
                                }
                            } else if (offerToken.get() == myToken) {
                                runOnUiThread { statusTxt.text = "Offer failed" }
                            }
                        }
                    }
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(err: String?) {
                        if (offerToken.get() != myToken) return
                        runOnUiThread { statusTxt.text = "Local SDP err: $err" }
                    }
                }, sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {
                if (offerToken.get() != myToken) return
                runOnUiThread { statusTxt.text = "Create offer err: $err" }
            }
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())
    }

    private fun updateMicInfo() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val usb = devs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }
        val label = (usb?.productName ?: devs.firstOrNull()?.productName ?: "Phone Mic").toString()
        runOnUiThread { infoTxt.text = "Mic: $label" }
        netExec.execute { postJson("/api/mic", JSONObject().put("label", label)) }
    }

    private fun sendBattery() {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val lvl = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        postJson("/api/bat", JSONObject().put("bat", lvl).put("chg", bm.isCharging))
    }

    override fun onResume() {
        super.onResume()
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(ev: SensorEvent) {
        if (ev.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val gx = ev.values[0]; val gy = ev.values[1]; val gz = ev.values[2]
        val angle = (((atan2(gy.toDouble(), -gx.toDouble()) * 180.0 / Math.PI) + 360.0) % 360.0).roundToInt()
        val lean = (atan2(hypot(gx.toDouble(), gy.toDouble()), abs(gz.toDouble())) * 180.0 / Math.PI).roundToInt()
        val r = when {
            angle <= 35 || angle >= 325 -> 270
            angle in 145..215 -> 90
            else -> 0
        }
        val now = System.currentTimeMillis()
        if (r == lastRot && angle == lastTilt && lean == lastRoll) return
        if (r == lastRot && now - lastOrientSent < 300) return
        lastRot = r; lastTilt = angle; lastRoll = lean; lastOrientSent = now
        postJson("/api/orient", JSONObject().put("rot", r).put("tilt", angle).put("roll", lean))
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private fun getJson(path: String): JSONObject? {
        val base = serverBase ?: return null
        return try {
            val conn = URL(base + path).openConnection() as HttpsURLConnection
            conn.connectTimeout = 2000; conn.readTimeout = 2000
            val txt = BufferedReader(InputStreamReader(conn.inputStream)).readText()
            JSONObject(txt)
        } catch (_: Exception) { null }
    }

    private fun postJson(path: String, body: JSONObject): JSONObject? {
        val base = serverBase ?: return null
        return try {
            val conn = URL(base + path).openConnection() as HttpsURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
            val txt = BufferedReader(InputStreamReader(conn.inputStream)).readText()
            JSONObject(txt)
        } catch (_: Exception) { null }
    }

    private fun trustLocalHttps() {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, tm, SecureRandom())
        HttpsURLConnection.setDefaultSSLSocketFactory(ctx.socketFactory)
        HttpsURLConnection.setDefaultHostnameVerifier(HostnameVerifier { _, _ -> true })
    }

    private fun fetchBgImage() {
        val base = serverBase ?: return
        try {
            val conn = URL("$base/api/bg_image").openConnection() as HttpsURLConnection
            conn.connectTimeout = 3000; conn.readTimeout = 5000
            conn.inputStream.use { inp ->
                val bmp = BitmapFactory.decodeStream(inp)
                if (bmp != null) bgProcessor.customBg = bmp
            }
        } catch (_: Exception) {}
    }

    private fun startDiscoveryLoop() {
        netExec.execute {
            val sock = try {
                java.net.DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1500
                    bind(java.net.InetSocketAddress(8444))
                }
            } catch (_: Exception) {
                try {
                    java.net.DatagramSocket().apply {
                        broadcast = true
                        soTimeout = 1500
                    }
                } catch (_: Exception) { null }
            } ?: return@execute

            val probe = "STUDIO_DISCOVER".toByteArray()
            val buf = ByteArray(512)
            var lastUrl = ""
            var lastAttemptMs = 0L
            while (running) {
                try {
                    if (!isConnected) {
                        val targets = mutableListOf(java.net.InetAddress.getByName("255.255.255.255"))
                        try {
                            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
                            while (ifaces.hasMoreElements()) {
                                val nif = ifaces.nextElement()
                                if (!nif.isUp || nif.isLoopback) continue
                                for (ia in nif.interfaceAddresses) {
                                    ia.broadcast?.let { targets.add(it) }
                                }
                            }
                        } catch (_: Exception) {}
                        for (addr in targets) {
                            try {
                                sock.send(java.net.DatagramPacket(probe, probe.size, addr, 8444))
                            } catch (_: Exception) {}
                        }
                    }
                    val pkt = java.net.DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length)
                    val obj = JSONObject(msg)
                    val url = obj.optString("url", "").trimEnd('/')
                    val now = System.currentTimeMillis()
                    if (obj.optInt("studio", 0) == 1 && url.startsWith("https://") && !isConnected && (url != lastUrl || now - lastAttemptMs > 10_000L)) {
                        lastUrl = url
                        lastAttemptMs = now
                        serverBase = url
                        scanningQr = false
                        getSharedPreferences("studio", MODE_PRIVATE).edit().putString("server", url).apply()
                        runOnUiThread { statusTxt.text = "Found Mac: $url" }
                        startNetworkLoop(forceReconnect = true)
                    }
                } catch (_: Exception) {
                    if (isConnected) Thread.sleep(2000)
                }
            }
            try { sock.close() } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        running = false
        fxRecorder?.stop()
        bgProcessor.close()
        super.onDestroy()
    }
}
