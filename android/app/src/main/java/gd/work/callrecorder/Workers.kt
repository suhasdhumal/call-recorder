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
import okhttp3.RequestBody.Companion.toRequestBody
import android.provider.MediaStore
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
        wm.enqueueUniqueWork("cleanup-now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<CleanupWorker>().build())
        Updater.schedule(ctx)
    }

    fun scheduleAssistant(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork("screening", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ScreeningSyncWorker>(6, TimeUnit.HOURS).setConstraints(net).build())
        wm.enqueueUniquePeriodicWork("sim-import", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ImportWorker>(1, TimeUnit.HOURS).build())
        watchSimRecordings(ctx)
    }

    /** Runs the importer as soon as MediaStore audio changes (a call recording was saved), then re-arms itself. */
    fun watchSimRecordings(ctx: Context) {
        val c = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(5, TimeUnit.SECONDS).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("sim-watch", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ImportWorker>().setConstraints(c).addTag("watch").build())
    }

    fun syncScreening(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("screening-now",
        ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<ScreeningSyncWorker>().setConstraints(net).build())

    fun uploadNow(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("upload-now", ExistingWorkPolicy.APPEND_OR_REPLACE,
        OneTimeWorkRequestBuilder<UploadWorker>().setConstraints(net).build())
}

class CleanupWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val days = Prefs(applicationContext).keepDays
        Storage.ensureFolders()
        if (!Prefs(applicationContext).migratedFolders) {
            runCatching { Storage.migrateLegacy(applicationContext) }
            Prefs(applicationContext).migratedFolders = true
        }
        Storage.purgeOlderThan(applicationContext, days)
        // Samsung's own call recordings belong to the Phone app: Android asks before another app deletes them
        // (silently once "Media management" is allowed). Offer it from a notification.
        val prefs = Prefs(applicationContext)
        val old = SimCalls.expired(applicationContext, days)
        if (old.isNotEmpty() && prefs.importSimCalls && System.currentTimeMillis() - prefs.lastPurgeOffer > 86_400_000L) {
            Notifier.purgeOffer(applicationContext, old.size, days)        // at most once a day, silent
            prefs.lastPurgeOffer = System.currentTimeMillis()
        }
        return Result.success()
    }
}

class ImportWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val n = SimCalls.importNew(applicationContext)
        if (n > 0) Workers.uploadNow(applicationContext)
        if (tags.contains("watch")) Workers.watchSimRecordings(applicationContext)    // content triggers are one-shot
        return Result.success()
    }
}

/** Pulls the vault's spam list (incl. numbers the AI auto-blocked) and pushes the log of screened calls. */
class ScreeningSyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (prefs.token.isBlank()) return Result.success()
        fun req(path: String) = Request.Builder().url("${prefs.server}$path").header("Authorization", "Bearer ${prefs.token}")
        return try {
            http.newCall(req("/api/screening/rules").get().build()).execute().use { r ->
                if (r.code == 401) return Result.failure()
                if (r.isSuccessful) {
                    val j = JSONObject(r.body!!.string())
                    fun set(k: String) = j.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
                    prefs.blockList = set("block"); prefs.allowList = set("allow")
                    prefs.rulesSyncedAt = System.currentTimeMillis()
                }
            }
            val events = ScreeningLog.takePending(applicationContext)
            if (events.length() > 0) {
                val ok = runCatching {
                    http.newCall(req("/api/screening/events").post(events.toString()
                        .toRequestBody("application/json".toMediaType())).build()).execute().use { it.isSuccessful }
                }.getOrDefault(false)
                if (!ok) { ScreeningLog.putBack(applicationContext, events); return Result.retry() }
            }
            Result.success()
        } catch (e: java.io.IOException) {
            Result.retry()
        }
    }
}

/** Sends queued recordings to the vault with the device token; the phone copy stays until its 7 days are up. */
class UploadWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.MINUTES).readTimeout(60, TimeUnit.SECONDS).build()

    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (Pairing.pending(applicationContext)) Pairing.claim(applicationContext)
        if (prefs.token.isBlank()) return Result.success()            // not connected yet: keep local only
        var retry = false
        for (f in Storage.queueDir(applicationContext).listFiles().orEmpty().sortedBy { it.name }) {
            val m = runCatching { Storage.fromJson(JSONObject(f.readText())) }.getOrNull() ?: run { f.delete(); null } ?: continue
            val uri = Uri.parse(m.uri)
            if (!Storage.exists(applicationContext, uri)) { f.delete(); continue }
            // A long video call can be bigger than the vault accepts: then send its audio-only copy (the transcript
            // only needs the audio; the MP4 itself stays on the phone).
            val fb = m.fallback.takeIf { it.isNotBlank() }?.let { java.io.File(it) }?.takeIf { it.exists() }
            val useFallback = fb != null && Storage.size(applicationContext, uri) > MAX_UPLOAD_BYTES
            val mime = if (useFallback) "audio/mp4" else m.mime
            val fileName = if (useFallback) m.name.substringBeforeLast('.') + ".m4a" else m.name
            val audio = object : RequestBody() {
                override fun contentType() = mime.toMediaType()
                override fun writeTo(sink: BufferedSink) {
                    (if (useFallback) fb!!.inputStream() else applicationContext.contentResolver.openInputStream(uri)!!)
                        .source().use { sink.writeAll(it) }
                }
            }
            val title = if (m.source == "import") "Phone call" + (if (m.contact.isNotBlank()) " · ${m.contact}" else "")
                else (if (m.incoming) "Incoming " else "Outgoing ") + m.app + (if (m.dir == Layout.WA_VIDEO) " video" else "") + " call" +
                    if (m.contact.isNotBlank()) " · ${m.contact}" else ""
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("audio", fileName, audio)
                .addFormDataPart("title", title)
                .addFormDataPart("contact", m.contact)
                .addFormDataPart("source", m.source)
                .addFormDataPart("call_app", m.callApp)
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
                        r.isSuccessful -> {
                            val id = runCatching { JSONObject(r.body!!.string()).getString("id") }.getOrDefault("")
                            Notes.expect(applicationContext, id, m)            // transcript .txt beside the recording
                            f.delete(); fb?.delete()
                        }
                        r.code == 401 -> { Notifier.warn(applicationContext, "Vault upload refused", "Check the token in Call Recorder."); return Result.failure() }
                        r.code in 400..499 -> f.delete()                       // never acceptable: don't retry forever
                        else -> retry = true
                    }
                }
            } catch (e: java.io.IOException) {
                retry = true
            }
        }
        if (Notes.pending(applicationContext).isNotEmpty()) Notes.fetchSoon(applicationContext)
        return if (retry) Result.retry() else Result.success()
    }

    companion object {
        const val MAX_UPLOAD_BYTES = 190L * 1024 * 1024     // vault MAX_UPLOAD_MB=200, Caddy 210 MB
    }
}
