package gd.work.callrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notifier {
    const val CH_REC = "recording"
    const val CH_WARN = "warnings"
    const val ID_REC = 1

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_REC, "Recording in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_WARN, "Problems", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun open(ctx: Context) = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    fun recording(ctx: Context, text: String): Notification {
        channels(ctx)
        return Notification.Builder(ctx, CH_REC)
            .setSmallIcon(android.R.drawable.presence_audio_online)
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
            2, Notification.Builder(ctx, CH_WARN).setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title).setContentText(text).setContentIntent(open(ctx)).setAutoCancel(true).build())
    }

    fun cancelRecording(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(ID_REC)
}
