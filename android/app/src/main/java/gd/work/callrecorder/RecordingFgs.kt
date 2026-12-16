package gd.work.callrecorder

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat

/**
 * Foreground service that runs only while a call is being recorded. The microphone itself is opened by
 * [RecorderService] (the accessibility service, which the system binds with its own capabilities); this service
 * keeps the process out of Samsung's app freezer for the length of the call, shows the "Recording call"
 * notification Android requires, and gives the app the foreground-service state Android 17 needs before it lets
 * a background app change the call volume.
 *
 * Type order: microphone first; if Android refuses it from this context, fall back to specialUse so that
 * startForeground() is always called (a started-but-never-foreground service crashes the whole process,
 * which would also kill the recording).
 */
class RecordingFgs : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = Notifier.recording(this, intent?.getStringExtra(EXTRA_LABEL).orEmpty())
        try {
            ServiceCompat.startForeground(this, Notifier.ID_REC, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Log.w(TAG, "microphone FGS refused, using specialUse: $e")
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, Notifier.ID_REC, n, type)
        }
        running = true
        if (stopRequested) stopSelf()   // the call ended before Android got here
        return START_NOT_STICKY        // a recording can't be resumed after a kill; never restart empty
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        @Volatile private var running = false
        @Volatile private var stopRequested = false

        private const val TAG = "RecordingFgs"
        private const val EXTRA_LABEL = "label"

        /** Returns false if Android refused to start it; recording still goes ahead without it. */
        fun start(ctx: Context, label: String): Boolean = try {
            stopRequested = false
            ctx.startForegroundService(Intent(ctx, RecordingFgs::class.java).putExtra(EXTRA_LABEL, label))
            true
        } catch (e: Exception) {                      // ForegroundServiceStartNotAllowedException and friends
            Log.w(TAG, "could not start FGS: $e")
            false
        }

        /** Stopping before onStartCommand ran would crash the process (startForeground never called), so defer. */
        fun stop(ctx: Context) {
            if (running) ctx.stopService(Intent(ctx, RecordingFgs::class.java)) else stopRequested = true
        }
    }
}
