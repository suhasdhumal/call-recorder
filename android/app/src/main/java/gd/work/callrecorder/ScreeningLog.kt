package gd.work.callrecorder

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/** Local log of screened calls (shown on the Home tab) + an upload queue for the vault's "Screened calls" list. */
object ScreeningLog {
    private const val MAX = 200
    private fun file(ctx: Context) = File(ctx.filesDir, "screened.json")
    private fun pending(ctx: Context) = File(ctx.filesDir, "screened-pending.json")

    @Synchronized
    fun add(ctx: Context, number: String, action: String, reason: String, smsSent: Boolean) {
        val e = JSONObject().put("number", number).put("action", action).put("reason", reason)
            .put("sms_sent", smsSent).put("at", Instant.now().toString())
        for (f in listOf(file(ctx), pending(ctx))) {
            val arr = read(f)
            arr.put(e)
            val trimmed = JSONArray()
            for (i in maxOf(0, arr.length() - MAX) until arr.length()) trimmed.put(arr.get(i))
            f.writeText(trimmed.toString())
        }
    }

    /** Newest first; entries older than [keepDays] are dropped (same 7-day rule as recordings). */
    @Synchronized
    fun recent(ctx: Context, keepDays: Int): List<JSONObject> {
        val cutoff = Instant.now().minusSeconds(keepDays * 86_400L)
        val arr = read(file(ctx))
        val keep = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { runCatching { Instant.parse(it.getString("at")).isAfter(cutoff) }.getOrDefault(false) }
        file(ctx).writeText(JSONArray(keep).toString())
        return keep.reversed()
    }

    @Synchronized
    fun takePending(ctx: Context): JSONArray = read(pending(ctx)).also { pending(ctx).delete() }

    @Synchronized
    fun putBack(ctx: Context, arr: JSONArray) {
        val cur = read(pending(ctx))
        for (i in 0 until cur.length()) arr.put(cur.get(i))
        pending(ctx).writeText(arr.toString())
    }

    private fun read(f: File) = runCatching { JSONArray(f.readText()) }.getOrDefault(JSONArray())
}
