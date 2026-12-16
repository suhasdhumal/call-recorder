package gd.work.callrecorder

import android.app.Activity
import android.content.ContentUris
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast

/**
 * Deletes Samsung Phone app call recordings older than the retention period. Android shows one confirmation for
 * the whole batch, or none once Settings › Apps › Special access › Media management apps › Call Recorder is on.
 */
class PurgeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val old = SimCalls.expired(this, Prefs(this).keepDays)
        if (old.isEmpty() || Build.VERSION.SDK_INT < 30) { finish(); return }
        val col = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val req = MediaStore.createDeleteRequest(contentResolver, old.map { ContentUris.withAppendedId(col, it.id) })
        @Suppress("DEPRECATION")
        startIntentSenderForResult(req.intentSender, 7, null, 0, 0, 0)
    }

    @Deprecated("Activity result API not needed for one request")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        Toast.makeText(this, if (resultCode == RESULT_OK) "Old call recordings deleted" else "Nothing deleted",
            Toast.LENGTH_SHORT).show()
        finish()
    }
}
