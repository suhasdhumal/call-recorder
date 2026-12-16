package gd.work.callrecorder

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore

/**
 * Regular SIM calls: the Samsung Phone app (Indian firmware) records both sides of the call straight from the
 * modem, which no third-party app can match. Turn on Phone › ⋮ › Settings › Record calls › Auto record calls,
 * and this copies each new file into Documents/Call Recorder/Voice Calls/ (where its transcript is saved too) and
 * sends it to the vault for transcription + summary. The Samsung original is offered for deletion after 7 days.
 */
object SimCalls {
    /** Samsung saves call recordings here (One UI 4+). Older builds used "Call/" at the storage root. */
    private val PATHS = listOf("Recordings/Call/", "Call/")
    private val STAMP = Regex("""[_ ](\d{6})[_ ](\d{6})$""")

    fun canRead(ctx: Context) = ctx.checkSelfPermission(
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED

    /** "Call recording Ravi Broker_241216_103012" -> "Ravi Broker"; "+919876543210_241216_103012" -> number. */
    fun contactFrom(displayName: String): String = displayName.substringBeforeLast('.')
        .replace(STAMP, "").removePrefix("Call recording ").removePrefix("Call recording_").trim()

    data class Found(val id: Long, val name: String, val addedS: Long, val durationMs: Long, val mime: String = "audio/mp4")

    fun find(ctx: Context, sinceS: Long, untilS: Long = Long.MAX_VALUE): List<Found> {
        if (!canRead(ctx)) return emptyList()
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val where = "(" + PATHS.joinToString(" OR ") { "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" } + ")" +
            " AND ${MediaStore.MediaColumns.DATE_ADDED} > ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ?"
        val args = PATHS.map { "$it%" } + listOf(sinceS.toString(), untilS.toString())
        val out = mutableListOf<Found>()
        ctx.contentResolver.query(col, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.Audio.Media.DURATION, MediaStore.MediaColumns.MIME_TYPE), where, args.toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} ASC")?.use { c ->
            while (c.moveToNext()) out += Found(c.getLong(0), c.getString(1).orEmpty(), c.getLong(2), c.getLong(3),
                c.getString(4) ?: "audio/mp4")
        }
        return out
    }

    /** New Samsung recordings -> upload queue. Returns how many were queued. */
    fun importNew(ctx: Context): Int {
        val p = Prefs(ctx)
        if (!p.importSimCalls) return 0
        // First run: only the last day, so turning the feature on doesn't upload months of old calls.
        val since = if (p.lastImportedAt == 0L) System.currentTimeMillis() / 1000 - 86_400 else p.lastImportedAt
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var n = 0
        for (f in find(ctx, since)) {
            val startedAt = f.addedS * 1000 - f.durationMs              // file is written when the call ends
            val src = ContentUris.withAppendedId(col, f.id)
            val m = Recording(app = "Phone", contact = contactFrom(f.name), incoming = true, startedAt = startedAt,
                durationS = f.durationMs / 1000.0, callApp = "phone", source = "import")
            val ext = f.name.substringAfterLast('.', "m4a").lowercase().take(5)
            try {
                Storage.copyIn(ctx, src, m, ext, f.mime)
            } catch (e: Exception) {                                   // no space etc.: upload the original instead
                m.dir = Layout.VOICE; m.folder = Layout.vaultFolder(Layout.VOICE)
                m.uri = src.toString(); m.name = f.name; m.mime = f.mime
                Storage.enqueueExternal(ctx, m)
            }
            p.lastImportedAt = maxOf(p.lastImportedAt, f.addedS)
            n++
        }
        return n
    }

    /** Samsung recordings past the retention period (this app can't delete another app's files silently). */
    fun expired(ctx: Context, days: Int) = find(ctx, 0, System.currentTimeMillis() / 1000 - days * 86_400L)
}
