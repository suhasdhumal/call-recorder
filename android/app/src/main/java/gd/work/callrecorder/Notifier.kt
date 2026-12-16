package gd.work.callrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notifier {
    const val CH_REC = "recording"          // the one ongoing notice Android requires while the mic records
    const val CH_WARN = "quiet"             // everything else: silent, no heads-up, no badge
    const val ID_REC = 1
    const val ID_VIDEO = 4

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_REC, "Recording in progress", NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) })
        nm.createNotificationChannel(NotificationChannel(CH_WARN, "Notices", NotificationManager.IMPORTANCE_MIN)
            .apply { setShowBadge(false) })
        nm.deleteNotificationChannel("warnings")                 // old, louder channel from earlier builds
    }

    private fun open(ctx: Context) = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    fun recording(ctx: Context, text: String): Notification {
        channels(ctx)
        return Notification.Builder(ctx, CH_REC)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle("● Recording call")
            .setContentText(text)
            .setOngoing(true)
            .setUsesChronometer(true)
            .setContentIntent(open(ctx))
            .build()
    }

    fun warn(ctx: Context, title: String, text: String) {
        channels(ctx)
        ctx.getSystemService(NotificationManager::class.java).notify(
            2, Notification.Builder(ctx, CH_WARN).setSmallIcon(R.drawable.ic_stat_shield)
                .setContentTitle(title).setContentText(text).setContentIntent(open(ctx)).setAutoCancel(true)
                .setOnlyAlertOnce(true).build())
    }

    fun purgeOffer(ctx: Context, count: Int, days: Int) {
        channels(ctx)
        val pi = PendingIntent.getActivity(ctx, 3, Intent(ctx, PurgeActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        ctx.getSystemService(NotificationManager::class.java).notify(3, Notification.Builder(ctx, CH_WARN)
            .setSmallIcon(R.drawable.ic_stat_shield).setContentTitle("$count phone-call recording(s) over $days days old")
            .setContentText("Tap to delete them from this phone (your 7-day rule). Vault/Drive copies are unaffected.")
            .setContentIntent(pi).setAutoCancel(true).setOnlyAlertOnce(true).build())
    }

    fun cancelRecording(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(ID_REC)
}
