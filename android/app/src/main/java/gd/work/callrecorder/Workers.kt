package gd.work.callrecorder

import android.content.Context
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.TimeUnit

object Workers {
    private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork("cleanup", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CleanupWorker>(6, TimeUnit.HOURS).build())
        wm.enqueueUniquePeriodicWork("upload", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<UploadWorker>(1, TimeUnit.HOURS).setConstraints(net).build())
    }

    fun uploadNow(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("upload-now", ExistingWorkPolicy.APPEND_OR_REPLACE,
        OneTimeWorkRequestBuilder<UploadWorker>().setConstraints(net).build())
}

class CleanupWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        Storage.purgeOlderThan(applicationContext, Prefs(applicationContext).keepDays)
        return Result.success()
    }
}

/** Sends queued recordings to the vault with the device token; the phone copy stays until its 7 days are up. */
class UploadWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.MINUTES).readTimeout(60, TimeUnit.SECONDS).build()

    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (prefs.token.isBlank()) return Result.success()            // vault not set up: keep local only
        var retry = false
        for (f in Storage.queueDir(applicationContext).listFiles().orEmpty().sortedBy { it.name }) {
            val m = runCatching { Storage.fromJson(JSONObject(f.readText())) }.getOrNull() ?: run { f.delete(); null } ?: continue
            val uri = Uri.parse(m.uri)
            if (!Storage.exists(applicationContext, uri)) { f.delete(); continue }
            val audio = object : RequestBody() {
                override fun contentType() = "audio/mp4".toMediaType()
                override fun writeTo(sink: BufferedSink) {
                    applicationContext.contentResolver.openInputStream(uri)!!.source().use { sink.writeAll(it) }
                }
            }
            val title = (if (m.incoming) "Incoming " else "Outgoing ") + m.app + " call" +
                if (m.contact.isNotBlank()) " · ${m.contact}" else ""
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("audio", m.name, audio)
                .addFormDataPart("title", title)
                .addFormDataPart("contact", m.contact)
                .addFormDataPart("source", "mic")
                .addFormDataPart("call_app", "whatsapp")
                .addFormDataPart("duration_s", m.durationS.toString())
                .addFormDataPart("device", android.os.Build.MODEL)
                .addFormDataPart("folder", m.folder)
                .addFormDataPart("started_at", Instant.ofEpochMilli(m.startedAt).toString())
                .build()
            val req = Request.Builder().url("${prefs.server}/api/recordings")
                .header("Authorization", "Bearer ${prefs.token}").post(body).build()
            try {
                http.newCall(req).execute().use { r ->
                    when {
                        r.isSuccessful -> f.delete()
                        r.code == 401 -> { Notifier.warn(applicationContext, "Vault upload refused", "Check the token in Call Recorder."); return Result.failure() }
                        r.code in 400..499 -> f.delete()                       // never acceptable: don't retry forever
                        else -> retry = true
                    }
                }
            } catch (e: java.io.IOException) {
                retry = true
            }
        }
        return if (retry) Result.retry() else Result.success()
    }
}
