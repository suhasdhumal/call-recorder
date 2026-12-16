package gd.work.callrecorder

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Transcript files next to the recordings. After an upload the vault transcribes and summarises the call (a few
 * minutes on the VM's CPU); this polls GET /api/recordings/{id}/note with the device token and saves the text as
 * "<recording name>.txt" in the same folder (Voice Calls, WhatsApp Calls/Voice calls, WhatsApp Calls/Video calls).
 */
object Notes {
    private const val GIVE_UP_MS = 2 * 86_400_000L

    private fun dir(ctx: Context) = File(ctx.filesDir, "notes").apply { mkdirs() }

    fun expect(ctx: Context, vaultId: String, m: Recording) {
        if (!Regex("^[0-9a-f]{32}$").matches(vaultId) || m.dir.isBlank()) return
        File(dir(ctx), "$vaultId.json").writeText(JSONObject().put("dir", m.dir).put("name", m.name)
            .put("since", System.currentTimeMillis()).toString())
        fetchSoon(ctx)
    }

    fun pending(ctx: Context) = dir(ctx).listFiles().orEmpty().filter { it.name.endsWith(".json") }

    fun fetchSoon(ctx: Context, delayMin: Long = 3) = WorkManager.getInstance(ctx).enqueueUniqueWork("notes",
        ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<NoteWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delayMin, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES).build())

    internal fun expired(f: File) = runCatching { System.currentTimeMillis() - JSONObject(f.readText()).getLong("since") > GIVE_UP_MS }
        .getOrDefault(true)
}

class NoteWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (prefs.token.isBlank()) return Result.success()
        var waiting = false
        for (f in Notes.pending(applicationContext)) {
            if (Notes.expired(f)) { f.delete(); continue }
            val j = JSONObject(f.readText())
            val id = f.name.removeSuffix(".json")
            val req = Request.Builder().url("${prefs.server}/api/recordings/$id/note")
                .header("Authorization", "Bearer ${prefs.token}").get().build()
            try {
                http.newCall(req).execute().use { r ->
                    when (r.code) {
                        200 -> {
                            val saved = Storage.saveNote(applicationContext, j.getString("dir"), j.getString("name"), r.body!!.string())
                            if (saved) f.delete() else waiting = true
                        }
                        409 -> waiting = true                      // still being transcribed
                        401 -> return Result.failure()
                        in 400..499 -> f.delete()                  // 404 purged, 410 transcription failed
                        else -> waiting = true
                    }
                }
            } catch (e: java.io.IOException) {
                waiting = true
            }
        }
        return if (waiting) Result.retry() else Result.success()
    }
}
