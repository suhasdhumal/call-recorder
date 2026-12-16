package gd.work.callrecorder

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ServiceCompat
import java.io.File
import java.nio.ByteBuffer

/**
 * WhatsApp video calls: the picture comes from MediaProjection (screen capture). Android asks the user before every
 * capture session (Android 14+ allows no saved consent), so recording video is one tap on the REC pill + "Start".
 *
 * The call's sound is NOT taken from the projection: Android never lets playback capture hear a VoIP call. It keeps
 * coming from the accessibility service's microphone take, which runs for the whole call; when the call ends the
 * two are muxed into one MP4 (H.264 video + AAC audio) by [Mux].
 */
class VideoConsentActivity : ComponentActivity() {
    private val ask = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) ScreenCaptureFgs.start(this, r.resultCode, r.data!!)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (RecorderService.instance?.isRecording != true || ScreenCaptureFgs.active) { finish(); return }
        ask.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }
}

class ScreenCaptureFgs : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var out: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION") val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        // The mediaProjection FGS must be running before getMediaProjection() (Android 14+).
        try {
            ServiceCompat.startForeground(this, Notifier.ID_VIDEO, Notifier.recording(this, "Recording video call"),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        } catch (e: Exception) {
            Log.w(TAG, "FGS refused: $e"); stopSelf(); return START_NOT_STICKY
        }
        if (data == null || !begin(code, data)) {
            Notifier.warn(this, "Video not recorded", "Screen capture could not start; the call audio is still recorded.")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(code: Int, data: Intent): Boolean = try {
        val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)!!
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { finishCapture() }         // user tapped "Stop sharing" in the status bar
        }, Handler(Looper.getMainLooper()))
        val (w, h) = if (Build.VERSION.SDK_INT >= 30)
            getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.let { size(it.width(), it.height()) }
        else resources.displayMetrics.let { size(it.widthPixels, it.heightPixels) }
        val file = File(cacheDir, "vid-${System.currentTimeMillis()}.mp4")
        val rec = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()).apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(w, h)
            setVideoFrameRate(24)
            setVideoEncodingBitRate(1_200_000)          // ~9 MB a minute: a 20-min call stays under the vault limit
            setOutputFile(file.absolutePath)
            prepare()
        }
        display = mp.createVirtualDisplay("CallRecorder", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, rec.surface, null, null)
        rec.start()
        recorder = rec; out = file
        startedAt = System.currentTimeMillis(); current = this; active = true
        RecorderService.instance?.videoStarted()
        true
    } catch (e: Exception) {
        Log.w(TAG, "capture failed: $e")
        release(); false
    }

    /** Stops the capture and hands the finished MP4 (video only) to the recorder. */
    fun finishCapture(): File? {
        if (!active) return null
        active = false
        val ok = runCatching { recorder?.stop() }.isSuccess
        release()
        val f = out; out = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        return if (ok && f != null && f.length() > 1024) f.also { finished = it } else { f?.delete(); null }
    }

    private fun release() {
        runCatching { recorder?.release() }; recorder = null
        runCatching { display?.release() }; display = null
        runCatching { projection?.stop() }; projection = null
        if (current === this) current = null
    }

    override fun onDestroy() {
        finishCapture()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ScreenCapture"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        @Volatile var active = false
            private set
        @Volatile var startedAt = 0L
            private set
        @Volatile private var current: ScreenCaptureFgs? = null
        @Volatile private var finished: File? = null

        fun start(ctx: Context, code: Int, data: Intent) {
            ctx.startForegroundService(Intent(ctx, ScreenCaptureFgs::class.java).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        /** Called when the call ends: the MP4 if video was recorded (also if the user stopped sharing earlier). */
        fun stop(): File? {
            val f = current?.finishCapture() ?: finished
            finished = null
            return f
        }

        /** Portrait-friendly encoder size: short side 540 px, both sides multiples of 16 (H.264 macroblocks). */
        fun size(width: Int, height: Int): Pair<Int, Int> {
            val short = minOf(width, height).coerceAtLeast(1)
            val scale = 540.0 / short
            fun r(v: Int) = ((v * scale / 16).toInt().coerceAtLeast(1)) * 16
            return r(width) to r(height)
        }
    }
}

/** Puts the microphone take under the screen video. [audioLeadUs]: how long the audio was already running. */
object Mux {
    fun run(video: File, audio: File, audioLeadUs: Long, out: File): Boolean {
        val ve = MediaExtractor(); val ae = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            ve.setDataSource(video.absolutePath); ae.setDataSource(audio.absolutePath)
            val vt = track(ve, "video/"); val at = track(ae, "audio/")
            if (vt < 0 || at < 0) return false
            ve.selectTrack(vt); ae.selectTrack(at)
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val vOut = m.addTrack(ve.getTrackFormat(vt)); val aOut = m.addTrack(ae.getTrackFormat(at))
            m.start()
            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            copy(ve, m, vOut, buf, info, 0)
            ae.seekTo(audioLeadUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            copy(ae, m, aOut, buf, info, audioLeadUs)
            m.stop()
            true
        } catch (e: Exception) {
            Log.w("Mux", "mux failed: $e")
            false
        } finally {
            runCatching { muxer?.release() }
            ve.release(); ae.release()
        }
    }

    private fun track(e: MediaExtractor, prefix: String) =
        (0 until e.trackCount).firstOrNull { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true } ?: -1

    private fun copy(e: MediaExtractor, m: MediaMuxer, track: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo, shiftUs: Long) {
        while (true) {
            buf.clear()
            val n = e.readSampleData(buf, 0)
            if (n < 0) break
            val t = e.sampleTime - shiftUs
            if (t >= 0) {
                info.set(0, n, t, if ((e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(track, buf, info)
            }
            e.advance()
        }
    }
}
