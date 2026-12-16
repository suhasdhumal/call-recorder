package gd.work.callrecorder

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Recording(
    val app: String,
    val contact: String,
    val incoming: Boolean,
    val startedAt: Long,
    var durationS: Double = 0.0,
    var uri: String = "",
    var folder: String = "",
    var name: String = "",
    val callApp: String = "whatsapp",       // whatsapp | phone
    val source: String = "mic",             // mic (this app) | import (Samsung Phone app's recorder)
)

/**
 * Recordings live in shared storage, visible in Files / any file manager:
 *   Recordings/CallRecorder/<App>/<yyyy-MM>/<yyyy-MM-dd HH-mm-ss> <In|Out> <contact>.m4a   (Android 12+)
 *   Music/CallRecorder/...                                                                (Android 10-11)
 * Folders are created on demand by MediaStore. Files this app created can be deleted by it without prompts,
 * which is what the 7-day cleanup relies on.
 */
object Storage {
    private val ROOT = (if (Build.VERSION.SDK_INT >= 31) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC) +
        "/CallRecorder/"

    fun queueDir(ctx: Context) = File(ctx.filesDir, "queue").apply { mkdirs() }

    fun save(ctx: Context, tmp: File, m: Recording) {
        val month = SimpleDateFormat("yyyy-MM", Locale.US).format(Date(m.startedAt))
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(m.startedAt))
        val who = m.contact.replace(Regex("[\\\\/:*?\"<>|]"), "").take(40).ifBlank { "Unknown" }
        m.folder = "${m.app} / $month"
        m.name = "$stamp ${if (m.incoming) "In" else "Out"} $who.m4a"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, m.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$ROOT${m.app}/$month/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("MediaStore insert failed")
        resolver.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        tmp.delete()
        m.uri = uri.toString()
        File(queueDir(ctx), "${m.startedAt}.json").writeText(toJson(m).toString())
    }

    fun toJson(m: Recording) = JSONObject().apply {
        put("app", m.app); put("contact", m.contact); put("incoming", m.incoming); put("startedAt", m.startedAt)
        put("durationS", m.durationS); put("uri", m.uri); put("folder", m.folder); put("name", m.name)
        put("callApp", m.callApp); put("source", m.source)
    }

    fun fromJson(j: JSONObject) = Recording(j.getString("app"), j.getString("contact"), j.getBoolean("incoming"),
        j.getLong("startedAt"), j.getDouble("durationS"), j.getString("uri"), j.getString("folder"), j.getString("name"),
        j.optString("callApp", "whatsapp"), j.optString("source", "mic"))

    /** Queue a file this app doesn't own (the Samsung Phone app's recording) for upload; nothing is copied. */
    fun enqueueExternal(ctx: Context, m: Recording) {
        File(queueDir(ctx), "${m.startedAt}-${m.uri.hashCode()}.json").writeText(toJson(m).toString())
    }

    /** Deletes this app's recordings older than [days] from the phone, and queue entries pointing at them. */
    fun purgeOlderThan(ctx: Context, days: Int): Int {
        val cutoffSec = (System.currentTimeMillis() - days * 86_400_000L) / 1000
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var n = 0
        ctx.contentResolver.query(col, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ?",
            arrayOf("$ROOT%", cutoffSec.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(col, c.getLong(0))
                n += runCatching { ctx.contentResolver.delete(uri, null, null) }.getOrDefault(0)
            }
        }
        queueDir(ctx).listFiles()?.forEach { f ->
            val m = runCatching { fromJson(JSONObject(f.readText())) }.getOrNull()
            if (m == null || m.startedAt < cutoffSec * 1000 || !exists(ctx, Uri.parse(m.uri))) f.delete()
        }
        return n
    }

    fun exists(ctx: Context, uri: Uri) =
        runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false }.getOrDefault(false)

    fun countLocal(ctx: Context): Int {
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return ctx.contentResolver.query(col, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$ROOT%"), null)?.use { it.count } ?: 0
    }

    val rootLabel get() = ROOT.trimEnd('/')
}
