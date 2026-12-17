package gd.work.callrecorder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Base64
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Connects the phone to the vault without a token to type or paste. The APK is public, so it can't carry a secret:
 *   1. the app keeps a random verifier and opens <server>/pair?c=SHA-256(verifier) in the browser,
 *   2. the owner signs in to the vault (once) and taps "Connect this phone",
 *   3. the app redeems the verifier at /api/pair/claim for its own device token (the server keeps only its hash).
 */
object Pairing {
    fun start(ctx: Context) {
        val p = Prefs(ctx)
        val bytes = ByteArray(36).also { SecureRandom().nextBytes(it) }
        val v = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        p.pairVerifier = v
        val url = Uri.parse("${p.server}/pair").buildUpon().appendQueryParameter("c", challenge(v))
            .appendQueryParameter("name", Build.MODEL).build()
        ctx.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun challenge(v: String) = MessageDigest.getInstance("SHA-256").digest(v.toByteArray())
        .joinToString("") { "%02x".format(it) }

    fun pending(ctx: Context) = Prefs(ctx).let { it.token.isBlank() && it.pairVerifier.isNotBlank() }

    /** Blocking; call off the main thread. True once the phone has its device token. */
    fun claim(ctx: Context): Boolean {
        val p = Prefs(ctx)
        if (p.token.isNotBlank()) return true
        val v = p.pairVerifier.ifBlank { return false }
        return try {
            val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
            http.newCall(Request.Builder().url("${p.server}/api/pair/claim")
                .post(FormBody.Builder().add("v", v).build()).build()).execute().use { r ->
                if (!r.isSuccessful) return false
                p.token = JSONObject(r.body!!.string()).getString("token")
                p.pairVerifier = ""
            }
            Workers.uploadNow(ctx); Workers.syncScreening(ctx); Notes.fetchSoon(ctx, 0)
            true
        } catch (e: Exception) {
            false
        }
    }
}
