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
import java.io.InputStream

data class Recording(
    val app: String,
    val contact: String,
    val incoming: Boolean,
    val startedAt: Long,
    var durationS: Double = 0.0,
    var uri: String = "",
    var folder: String = "",                // vault folder, e.g. "WhatsApp Calls / Video calls"
    var name: String = "",
    val callApp: String = "whatsapp",       // whatsapp | phone
    val source: String = "mic",             // mic (this app) | import (Samsung Phone app's recorder)
    var dir: String = "",                   // folder under Documents/Call Recorder/, e.g. "WhatsApp Calls/Video calls"
    var mime: String = "audio/mp4",         // audio/mp4 | video/mp4
    var fallback: String = "",              // private audio-only copy of a video call, sent if the MP4 is too big
)

/**
 * Recordings, videos and transcripts live together in shared storage, visible in My Files under
 * Documents/Call Recorder/ (layout in [Layout]). Documents/ is used rather than Recordings/ because Android only
 * accepts audio in Recordings/, and the .mp4 videos and .txt transcripts must sit in the same folders.
 * Files this app created can be deleted by it without prompts, which is what the 7-day cleanup relies on.
 */
object Storage {
    val ROOT = Environment.DIRECTORY_DOCUMENTS + "/Call Recorder/"
    /** Where builds up to android-12 saved (Recordings/CallRecorder/<App>/<yyyy-MM>/); still purged after 7 days. */
    private val LEGACY_ROOT = (if (Build.VERSION.SDK_INT >= 31) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC) +
        "/CallRecorder/"
    private val files get() = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val audio get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun queueDir(ctx: Context) = File(ctx.filesDir, "queue").apply { mkdirs() }
    fun fallbackDir(ctx: Context) = File(ctx.filesDir, "fallback").apply { mkdirs() }

    /** Writes [input] to Documents/Call Recorder/<dir>/<name>; returns its content URI. */
    fun write(ctx: Context, dir: String, name: String, mime: String, input: InputStream): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$ROOT$dir/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(files, values) ?: error("MediaStore insert failed")
        try {
            resolver.openOutputStream(uri)!!.use { out -> input.use { it.copyTo(out) } }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    /** Saves a finished take ([tmp] is deleted) into its fixed folder and queues it for the vault. */
    fun save(ctx: Context, tmp: File, m: Recording, video: Boolean = false) {
        m.dir = Layout.dirFor(m.app, video)
        m.folder = Layout.vaultFolder(m.dir)
        m.mime = if (tmp.name.endsWith(".mp4")) "video/mp4" else "audio/mp4"
        m.name = Layout.fileName(m.startedAt, m.incoming, m.contact, m.app, if (m.mime == "video/mp4") "mp4" else "m4a")
        m.uri = write(ctx, m.dir, m.name, m.mime, tmp.inputStream()).toString()
        tmp.delete()
        queue(ctx, m)
    }

    /** Copies another app's recording (Samsung Phone app) into Voice Calls, so all calls sit in one place. */
    fun copyIn(ctx: Context, src: Uri, m: Recording, ext: String, mime: String) {
        m.dir = Layout.VOICE
        m.folder = Layout.vaultFolder(m.dir)
        m.mime = if (mime.startsWith("audio/")) mime else "audio/mp4"
        m.name = Layout.fileName(m.startedAt, m.incoming, m.contact, m.app, ext)
        m.uri = write(ctx, m.dir, m.name, m.mime, ctx.contentResolver.openInputStream(src) ?: error("unreadable")).toString()
        queue(ctx, m)
    }

    /** Transcript + summary next to the recording. Returns false if it could not be written. */
    fun saveNote(ctx: Context, dir: String, recordingName: String, text: String): Boolean = runCatching {
        write(ctx, dir, Layout.noteName(recordingName), "text/plain", text.byteInputStream()); true
    }.getOrDefault(false)

    /** Queue a file this app doesn't own (fallback when copying a Samsung recording failed). */
    fun enqueueExternal(ctx: Context, m: Recording) = queue(ctx, m)

    private fun queue(ctx: Context, m: Recording) =
        File(queueDir(ctx), "${m.startedAt}-${m.uri.hashCode()}.json").writeText(toJson(m).toString())

    fun toJson(m: Recording) = JSONObject().apply {
        put("app", m.app); put("contact", m.contact); put("incoming", m.incoming); put("startedAt", m.startedAt)
        put("durationS", m.durationS); put("uri", m.uri); put("folder", m.folder); put("name", m.name)
        put("callApp", m.callApp); put("source", m.source); put("dir", m.dir); put("mime", m.mime); put("fallback", m.fallback)
    }

    fun fromJson(j: JSONObject) = Recording(j.getString("app"), j.getString("contact"), j.getBoolean("incoming"),
        j.getLong("startedAt"), j.getDouble("durationS"), j.getString("uri"), j.getString("folder"), j.getString("name"),
        j.optString("callApp", "whatsapp"), j.optString("source", "mic"), j.optString("dir", ""),
        j.optString("mime", "audio/mp4"), j.optString("fallback", ""))

    /** Deletes this app's recordings, videos and transcripts older than [days], and queue entries pointing at them. */
    fun purgeOlderThan(ctx: Context, days: Int): Int {
        val cutoffSec = (System.currentTimeMillis() - days * 86_400_000L) / 1000
        var n = 0
        for ((col, root) in listOf(files to ROOT, audio to LEGACY_ROOT)) {
            ctx.contentResolver.query(col, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ?",
                arrayOf("$root%", cutoffSec.toString()), null)?.use { c ->
                while (c.moveToNext()) {
                    n += runCatching { ctx.contentResolver.delete(ContentUris.withAppendedId(col, c.getLong(0)), null, null) }.getOrDefault(0)
                }
            }
        }
        queueDir(ctx).listFiles()?.forEach { f ->
            val m = runCatching { fromJson(JSONObject(f.readText())) }.getOrNull()
            if (m == null || m.startedAt < cutoffSec * 1000 || !exists(ctx, Uri.parse(m.uri))) f.delete()
        }
        fallbackDir(ctx).listFiles()?.forEach { if (it.lastModified() < cutoffSec * 1000) it.delete() }
        return n
    }

    fun exists(ctx: Context, uri: Uri) =
        runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false }.getOrDefault(false)

    fun size(ctx: Context, uri: Uri) =
        runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L }.getOrDefault(0L)

    /** Recordings (audio + video, not transcripts or test takes) on the phone. */
    fun countLocal(ctx: Context): Int {
        val where = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} NOT LIKE ? AND " +
            "(${MediaStore.MediaColumns.MIME_TYPE} LIKE 'audio/%' OR ${MediaStore.MediaColumns.MIME_TYPE} LIKE 'video/%')"
        val now = ctx.contentResolver.query(files, arrayOf(MediaStore.MediaColumns._ID), where,
            arrayOf("$ROOT%", "$ROOT${Layout.TEST}/%"), null)?.use { it.count } ?: 0
        val old = ctx.contentResolver.query(audio, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$LEGACY_ROOT%"), null)?.use { it.count } ?: 0
        return now + old
    }

    val rootLabel get() = ROOT.trimEnd('/')

    /** Makes the three call folders visible in My Files straight away, before the first call is recorded. */
    @Suppress("DEPRECATION")
    fun ensureFolders() {
        val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        for (d in listOf(Layout.VOICE, Layout.WA_VOICE, Layout.WA_VIDEO)) runCatching { File(docs, "Call Recorder/$d").mkdirs() }
    }

    /**
     * One-time move of recordings made by builds up to android-14 (Recordings/CallRecorder/<App>/<yyyy-MM>/) into the
     * fixed folders, and of queue entries pointing at them. Returns how many files moved.
     */
    fun migrateLegacy(ctx: Context): Int {
        val moved = mutableMapOf<String, Pair<String, String>>()     // old uri -> (new uri, dir)
        ctx.contentResolver.query(audio, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.MIME_TYPE),
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$LEGACY_ROOT%"), null)?.use { c ->
            while (c.moveToNext()) {
                val old = ContentUris.withAppendedId(audio, c.getLong(0))
                val app = c.getString(2).orEmpty().removePrefix(LEGACY_ROOT).substringBefore('/')
                val dir = when (app) { "Test" -> Layout.TEST; "Phone" -> Layout.VOICE; else -> Layout.WA_VOICE }
                try {
                    val input = ctx.contentResolver.openInputStream(old)
                    if (input != null) {
                        val nu = write(ctx, dir, c.getString(1) ?: "recording.m4a", c.getString(3) ?: "audio/mp4", input)
                        val gone = runCatching { ctx.contentResolver.delete(old, null, null) }.getOrDefault(0) > 0
                        if (gone) moved[old.toString()] = nu.toString() to dir
                        else ctx.contentResolver.delete(nu, null, null)      // not ours to remove: leave it where it is
                    }
                } catch (e: Exception) {
                    android.util.Log.w("Storage", "migrate failed: $e")
                }
            }
        }
        queueDir(ctx).listFiles()?.forEach { f ->
            val m = runCatching { fromJson(JSONObject(f.readText())) }.getOrNull() ?: return@forEach
            val (nu, dir) = moved[m.uri] ?: return@forEach
            m.uri = nu; m.dir = dir; m.folder = Layout.vaultFolder(dir)
            f.writeText(toJson(m).toString())
        }
        return moved.size
    }
}
