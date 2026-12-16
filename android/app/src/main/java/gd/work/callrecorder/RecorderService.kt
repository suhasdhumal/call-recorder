package gd.work.callrecorder

import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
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
 */
class RecorderService : AccessibilityService() {

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var meta: Recording? = null
    private var peak = 0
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
    fun start(app: String, contact: String, incoming: Boolean) {
        if (recorder != null) return
        val prefs = Prefs(this)
        val now = System.currentTimeMillis()
        val out = File(cacheDir, "rec-$now.m4a")
        val label = (if (incoming) "Incoming " else "Outgoing ") + "$app call" + if (contact.isNotBlank()) " · $contact" else ""
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.CAMCORDER)
        val ordered = listOf(sources[prefs.audioSource.coerceIn(0, 3)]) + sources   // chosen first, others as fallback
        for (src in ordered.distinct()) {
            try {
                recorder = newRecorder().apply {
                    setAudioSource(src)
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
        RecordingFgs.stop(this)
        Notifier.cancelRecording(this)
        val f = file; val m = meta
        file = null; meta = null
        if (!ok || f == null || m == null || f.length() < 1024) { f?.delete(); return }
        if (peak == 0 && System.currentTimeMillis() - m.startedAt > 3000) Notifier.warn(this, "Recording was silent",
            "Android gave Call Recorder no microphone audio. Check that its Accessibility switch is still on.")
        m.durationS = (System.currentTimeMillis() - m.startedAt) / 1000.0
        Storage.save(this, f, m)          // -> Recordings/CallRecorder/<App>/<yyyy-MM>/ and the upload queue
        Workers.uploadNow(this)
    }

    /** 10-second test take from the app screen: proves mic source, storage and vault upload without a call. */
    fun testTake() {
        start("Test", "", incoming = true)
        handler.postDelayed({ stop() }, 10_000)
    }

    @Suppress("DEPRECATION")
    private fun newRecorder() = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()

    companion object {
        const val TAG = "RecorderService"
        @Volatile var instance: RecorderService? = null
    }
}
