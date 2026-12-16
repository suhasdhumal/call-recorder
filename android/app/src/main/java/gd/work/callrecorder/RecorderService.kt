package gd.work.callrecorder

import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.io.File

/**
 * Accessibility service that owns the recorder. While it is enabled, Android treats it as a privileged capture
 * client, which is the only no-root way for a third-party app to keep receiving microphone audio during a VoIP
 * call (Android 10+ otherwise hands every non-call app silence). It reads no screen content.
 *
 * WhatsApp records with VOICE_COMMUNICATION, a privacy-sensitive source. Android's concurrent-capture rules then
 * give an accessibility service audio only while "the service's UI is on top"; otherwise it gets silence (the
 * blank recordings). So while recording, the service shows a small REC pill as an accessibility overlay, which
 * stays above WhatsApp's call screen. It needs no extra permission and doubles as the visible recording notice.
 *
 * Tapping the pill starts screen capture (one system "Start" prompt per call, see ScreenCapture.kt): on a WhatsApp
 * video call the result is one MP4 with the call's picture and this microphone audio, in WhatsApp Calls/Video calls.
 */
class RecorderService : AccessibilityService() {

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var meta: Recording? = null
    private var peak = 0
    private var overlay: TextView? = null
    private var video = false
    val isRecording get() = recorder != null
    private val handler by lazy { android.os.Handler(mainLooper) }
    /** Android hands a denied capture client silence instead of an error, so watch the level to catch it. */
    private val sampler = object : Runnable {
        override fun run() {
            val r = recorder ?: return
            peak = maxOf(peak, runCatching { r.maxAmplitude }.getOrDefault(0))
            handler.postDelayed(this, 1000)
        }
    }

    override fun onServiceConnected() {
        instance = this
        Log.i(TAG, "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        stop()
        instance = null
        super.onDestroy()
    }

    @Synchronized
    fun start(app: String, contact: String, incoming: Boolean, video: Boolean = false) {
        if (recorder != null) return
        this.video = video
        val prefs = Prefs(this)
        val now = System.currentTimeMillis()
        val out = File(cacheDir, "rec-$now.m4a")
        val label = (if (incoming) "Incoming " else "Outgoing ") + app + (if (video) " video" else "") + " call" + if (contact.isNotBlank()) " · $contact" else ""
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.CAMCORDER)
        val ordered = listOf(sources[prefs.audioSource.coerceIn(0, 3)]) + sources   // chosen first, others as fallback
        showOverlay()                         // before opening the mic: the policy checks "UI on top" at start
        for (src in ordered.distinct()) {
            try {
                recorder = newRecorder().apply {
                    setAudioSource(src)
                    if (Build.VERSION.SDK_INT >= 30) setPrivacySensitive(false)   // allow sharing, never exclusive
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioChannels(1)
                    setAudioSamplingRate(44100)
                    setAudioEncodingBitRate(64000)
                    setOutputFile(out.absolutePath)
                    prepare()
                    start()
                }
                Log.i(TAG, "recording with source $src")
                break
            } catch (e: Exception) {
                Log.w(TAG, "source $src failed: $e")
                recorder?.release(); recorder = null
            }
        }
        if (recorder == null) {
            hideOverlay()
            Notifier.warn(this, "Call not recorded", "The microphone was not available.")
            return
        }
        file = out
        meta = Recording(app = app, contact = contact, incoming = incoming, startedAt = now)
        // FGS only once the mic is really open: its job is to keep a live recording alive, not to grant the mic.
        if (!RecordingFgs.start(this, label)) getSystemService(NotificationManager::class.java).notify(Notifier.ID_REC, Notifier.recording(this, label))
        // Raise the call volume a little: the far side is picked up from the earpiece/speaker leakage.
        // Android 17 ignores this unless the FGS got while-in-use rights; harmless if it does.
        getSystemService(AudioManager::class.java)?.let { am ->
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            if (am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) < max * 3 / 4)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max * 3 / 4, 0)
        }
        peak = 0
        handler.postDelayed(sampler, 1000)
    }

    @Synchronized
    fun stop() {
        val r = recorder ?: return
        recorder = null
        handler.removeCallbacks(sampler)
        val ok = try { r.stop(); true } catch (e: RuntimeException) { false }   // stop() throws on a 0-length take
        r.release()
        hideOverlay()
        RecordingFgs.stop(this)
        Notifier.cancelRecording(this)
        val f = file; val m = meta
        file = null; meta = null
        val vid = ScreenCaptureFgs.stop()                      // MP4 (picture only) if the pill was tapped
        val leadUs = (ScreenCaptureFgs.startedAt - (m?.startedAt ?: 0L)).coerceAtLeast(0) * 1000
        val isVideo = video || vid != null
        video = false
        if (!ok || f == null || m == null || f.length() < 1024) { f?.delete(); vid?.delete(); return }
        if (peak < 200 && System.currentTimeMillis() - m.startedAt > 3000) Notifier.warn(this, "Recording was silent",
            "Android gave Call Recorder no microphone audio. Keep the red REC pill visible and use speaker; " +
                "check that its Accessibility switch is still on.")
        m.durationS = (System.currentTimeMillis() - m.startedAt) / 1000.0
        val ctx = applicationContext
        Thread {                                               // muxing and copying can take a few seconds
            try {
                if (vid == null) {
                    Storage.save(ctx, f, m, isVideo)           // -> Documents/Call Recorder/<fixed folder>/ + upload queue
                } else {
                    val mp4 = File(cacheDir, "call-${m.startedAt}.mp4")
                    if (Mux.run(vid, f, leadUs, mp4)) {
                        val keep = File(Storage.fallbackDir(ctx), "${m.startedAt}.m4a")   // for an oversized MP4
                        m.fallback = if (f.renameTo(keep)) keep.absolutePath else ""
                        Storage.save(ctx, mp4, m, video = true)
                    } else {                                   // keep both rather than lose the call
                        mp4.delete()
                        Storage.write(ctx, Layout.WA_VIDEO, Layout.fileName(m.startedAt, m.incoming, m.contact, m.app, "mp4"),
                            "video/mp4", vid.inputStream())
                        Storage.save(ctx, f, m, video = true)
                    }
                    vid.delete()
                }
                Workers.uploadNow(ctx)
            } catch (e: Exception) {
                Log.w(TAG, "save failed: $e")
                Notifier.warn(ctx, "Call not saved", "Could not write to Documents/Call Recorder: ${e.message}")
            }
        }.start()
    }

    /** WhatsApp switched the call to video (or the notification said so after recording began). */
    fun markVideo() {
        if (recorder == null || video) return
        video = true
        handler.post { overlay?.text = PILL_VIDEO }
    }

    /** Screen capture is running: show it on the pill. */
    fun videoStarted() {
        video = true
        handler.post { overlay?.text = "● REC video" }
    }

    /** 10-second test take from the app screen: proves mic source, storage and vault upload without a call. */
    fun testTake() {
        start("Test", "", incoming = true)
        handler.postDelayed({ stop() }, 10_000)
    }

    private fun showOverlay() {
        if (overlay != null) return
        val dp = resources.displayMetrics.density
        val pill = TextView(this).apply {
            text = if (video) PILL_VIDEO else "● REC"; textSize = 11f; setTextColor(0xFFFFFFFF.toInt())
            setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(0xCCE11D48.toInt()) }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.END; x = (12 * dp).toInt(); y = (64 * dp).toInt()
        }
        pill.contentDescription = "Recording. Tap to also record the video."
        pill.setOnClickListener {
            if (!ScreenCaptureFgs.active) startActivity(Intent(this, VideoConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
        try {
            getSystemService(WindowManager::class.java).addView(pill, lp)
            overlay = pill
        } catch (e: Exception) {
            Log.w(TAG, "overlay refused: $e")
        }
    }

    private fun hideOverlay() {
        val v = overlay ?: return
        overlay = null
        runCatching { getSystemService(WindowManager::class.java).removeView(v) }
    }

    @Suppress("DEPRECATION")
    private fun newRecorder() = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()

    companion object {
        const val TAG = "RecorderService"
        const val PILL_VIDEO = "● REC  ·  tap for video"
        @Volatile var instance: RecorderService? = null
    }
}
