package gd.work.callrecorder

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Over-the-air updates from this repo's GitHub releases (android-N, CallRecorder-N.apk), like a store app:
 * checks every 6 hours on any network, downloads a newer build, checks it is this app signed with the same key, and
 * installs it with PackageInstaller. Android 12+ lets an app update itself with no prompt once "Install unknown
 * apps" is allowed for it; if Android still wants a confirmation, a silent notification asks for one tap.
 * Never installs during a call recording (the update restarts the app).
 */
object Updater {
    const val REPO = "suhasdhumal/call-recorder"
    private const val TAG = "Updater"
    private const val ACTION_RESULT = "gd.work.callrecorder.INSTALL_RESULT"

    fun schedule(ctx: Context) {
        val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("update", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<UpdateWorker>(6, TimeUnit.HOURS).setConstraints(net).build())
    }

    fun checkNow(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("update-now", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<UpdateWorker>().setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())

    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** "android-16" -> 16 */
    fun tagNumber(tag: String) = tag.removePrefix("android-").toIntOrNull() ?: 0

    @Suppress("DEPRECATION")
    private fun signers(info: android.content.pm.PackageInfo?): Set<String> {
        val s = info?.signingInfo ?: return emptySet()
        val sigs = if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory
        return sigs.orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
    }

    /** The downloaded APK must be this package, a newer version, and signed with the installed app's key. */
    fun verify(ctx: Context, apk: File, expectCode: Int): Boolean {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val arch = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
        val mine = pm.getPackageInfo(ctx.packageName, flags)
        val code = arch.longVersionCode.toInt()
        return arch.packageName == ctx.packageName && code == expectCode && code > BuildConfig.VERSION_CODE &&
            signers(arch).isNotEmpty() && signers(arch).intersect(signers(mine)).isNotEmpty()
    }

    fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 34) setRequestUpdateOwnership(true)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val cb = PendingIntent.getBroadcast(ctx, id, Intent(ACTION_RESULT).setPackage(ctx.packageName)
                .setClass(ctx, InstallResultReceiver::class.java), flags)
            s.commit(cb.intentSender)
        }
    }

    internal fun askToConfirm(ctx: Context, confirm: Intent) {
        val pi = PendingIntent.getActivity(ctx, 7, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        Notifier.channels(ctx)
        ctx.getSystemService(NotificationManager::class.java).notify(5, Notification.Builder(ctx, Notifier.CH_WARN)
            .setSmallIcon(R.drawable.ic_stat_shield).setContentTitle("Call Recorder update ready")
            .setContentText("Tap to install the new version.").setContentIntent(pi).setAutoCancel(true).build())
    }

    internal fun log(ctx: Context, s: String) { Log.i(TAG, s); Prefs(ctx).updateNote = s }
}

class UpdateWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        Prefs(ctx).lastUpdateCheck = System.currentTimeMillis()
        return try {
            val rel = http.newCall(Request.Builder().url("https://api.github.com/repos/${Updater.REPO}/releases/latest")
                .header("Accept", "application/vnd.github+json").header("User-Agent", "CallRecorder-Android").build())
                .execute().use { r -> if (!r.isSuccessful) return Result.retry(); JSONObject(r.body!!.string()) }
            val n = Updater.tagNumber(rel.optString("tag_name"))
            if (n <= BuildConfig.VERSION_CODE) { Updater.log(ctx, "Up to date"); return Result.success() }
            val assets = rel.optJSONArray("assets") ?: return Result.success()
            val url = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") }?.optString("browser_download_url") ?: return Result.success()
            if (RecorderService.instance?.isRecording == true || ScreenCaptureFgs.active) return Result.retry()
            val apk = File(ctx.cacheDir, "update-$n.apk")
            http.newCall(Request.Builder().url(url).header("User-Agent", "CallRecorder-Android").build()).execute().use { r ->
                if (!r.isSuccessful) return Result.retry()
                apk.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
            }
            if (!Updater.verify(ctx, apk, n)) { apk.delete(); Updater.log(ctx, "Version $n failed the signature check: not installed"); return Result.success() }
            Updater.log(ctx, "Installing version $n…")
            Updater.install(ctx, apk)
            Result.success()
        } catch (e: java.io.IOException) {
            Result.retry()
        } catch (e: Exception) {
            Updater.log(ctx, "Update failed: ${e.javaClass.simpleName}")
            Result.success()
        }
    }
}

/** PackageInstaller's answer. Success restarts the app into the new version; MY_PACKAGE_REPLACED re-arms the workers. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Workers.schedule(ctx); Workers.scheduleAssistant(ctx)
                Updater.log(ctx, "Updated to version ${BuildConfig.VERSION_NAME}")
                ctx.cacheDir.listFiles()?.filter { it.name.startsWith("update-") }?.forEach { it.delete() }
            }
            else -> when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) Updater.askToConfirm(ctx, confirm)
                    Updater.log(ctx, "Update downloaded: tap the notification to install")
                }
                PackageInstaller.STATUS_SUCCESS -> Updater.log(ctx, "Updated")
                else -> Updater.log(ctx, "Update not installed: " +
                    (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason"))
            }
        }
    }
}
