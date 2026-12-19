package `in`.asitpurohit.studio

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BitmapVideoRecorder(
    private val resolver: ContentResolver,
    private val width: Int,
    private val height: Int
) {
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    var outUri: Uri? = null
        private set
    var outName: String = ""
        private set
    private var audioRecord: AudioRecord? = null

    private var videoTrackIdx = -1
    private var audioTrackIdx = -1
    private var muxerStarted = false
    @Volatile private var recording = false
    @Volatile var paused = false
    private var startNs = 0L
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private val muxLock = Object()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val w = (width and -2).coerceAtLeast(360)
        val h = (height and -2).coerceAtLeast(360)
        val name = "Studio-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        outName = "$name.mp4"
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/StudioMonitor")
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return false
        val fd = resolver.openFileDescriptor(uri, "rw") ?: return false
        outUri = uri
        pfd = fd

        val vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val vc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vc.configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surf = vc.createInputSurface()
        vc.start()
        videoCodec = vc
        inputSurface = surf

        val sampleRate = 44100
        val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        ac.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        ac.start()
        audioCodec = ac

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val ar = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 2, 8192)
        )
        ar.startRecording()
        audioRecord = ar

        muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        startNs = System.nanoTime()
        recording = true

        videoThread = Thread { drainCodec(vc, isVideo = true) }.apply { start() }
        audioThread = Thread { pumpAudio(ac, ar) }.apply { start() }
        return true
    }

    fun drawFrame(bmp: Bitmap) {
        if (!recording || paused) return
        val surf = inputSurface ?: return
        try {
            val canvas = surf.lockCanvas(null)
            try {
                canvas.drawBitmap(bmp, null, Rect(0, 0, canvas.width, canvas.height), paint)
            } finally {
                surf.unlockCanvasAndPost(canvas)
            }
        } catch (_: Exception) {}
    }

    fun stop() {
        if (!recording) return
        recording = false
        try { videoCodec?.signalEndOfInputStream() } catch (_: Exception) {}
        try { videoThread?.join(2500) } catch (_: Exception) {}
        try { audioThread?.join(2500) } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { videoCodec?.stop(); videoCodec?.release() } catch (_: Exception) {}
        try { audioCodec?.stop(); audioCodec?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        try {
            synchronized(muxLock) {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            }
        } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        videoCodec = null; audioCodec = null; inputSurface = null
        audioRecord = null; muxer = null; pfd = null
    }

    private fun pumpAudio(ac: MediaCodec, ar: AudioRecord) {
        val buf = ByteArray(2048)
        val info = MediaCodec.BufferInfo()
        while (recording) {
            val read = ar.read(buf, 0, buf.size)
            if (read > 0 && !paused) {
                val idx = ac.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val ib = ac.getInputBuffer(idx) ?: continue
                    ib.clear()
                    ib.put(buf, 0, read)
                    val ptsUs = (System.nanoTime() - startNs) / 1000L
                    ac.queueInputBuffer(idx, 0, read, ptsUs, 0)
                }
            }
            drainOutputOnce(ac, info, isVideo = false)
        }
        val idx = ac.dequeueInputBuffer(10_000)
        if (idx >= 0) {
            val ptsUs = (System.nanoTime() - startNs) / 1000L
            ac.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainCodec(ac, isVideo = false)
    }

    private fun drainCodec(codec: MediaCodec, isVideo: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val done = drainOutputOnce(codec, info, isVideo)
            if (done || (!recording && !isVideo)) break
            if (!recording && isVideo && (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
        }
    }

    private fun drainOutputOnce(codec: MediaCodec, info: MediaCodec.BufferInfo, isVideo: Boolean): Boolean {
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 10_000)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxLock) {
                    val m = muxer ?: return true
                    if (isVideo) videoTrackIdx = m.addTrack(codec.outputFormat)
                    else audioTrackIdx = m.addTrack(codec.outputFormat)
                    if (videoTrackIdx >= 0 && audioTrackIdx >= 0 && !muxerStarted) {
                        m.start()
                        muxerStarted = true
                        muxLock.notifyAll()
                    }
                }
                continue
            }
            if (outIdx >= 0) {
                val ob = codec.getOutputBuffer(outIdx)
                if (ob != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    synchronized(muxLock) {
                        if (!muxerStarted) {
                            try { muxLock.wait(500) } catch (_: Exception) {}
                        }
                        if (muxerStarted) {
                            val track = if (isVideo) videoTrackIdx else audioTrackIdx
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            muxer?.writeSampleData(track, ob, info)
                        }
                    }
                }
                codec.releaseOutputBuffer(outIdx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
            }
        }
    }
}
