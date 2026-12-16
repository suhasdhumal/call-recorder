package gd.work.callrecorder

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Follows WhatsApp's call notification:
 *   ringing (has Answer/Accept action)  -> remember as incoming
 *   ongoing (chronometer / Hang up only) -> start recording
 *   removed                              -> stop recording
 * Works for WhatsApp and WhatsApp Business. Video calls are told apart by the notification's wording
 * ("Ongoing video call" / "वीडियो कॉल" / "व्हिडिओ कॉल") and go to WhatsApp Calls/Video calls.
 */
class CallWatcher : NotificationListenerService() {

    private val incoming = mutableSetOf<String>()
    private val videoCalls = mutableSetOf<String>()
    private var activeKey: String? = null

    override fun onListenerConnected() {
        activeNotifications?.forEach { onNotificationPosted(it) }   // a call already in progress
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP) return
        val n = sbn.notification
        if (!isCall(n)) return
        val actions = n.actions?.mapNotNull { it.title?.toString()?.lowercase() }.orEmpty()
        val ringing = actions.any { a -> ANSWER_WORDS.any { a.contains(it) } }
        if (ringing) {
            incoming += sbn.key
            if (isVideo(n)) videoCalls += sbn.key
            return
        }
        val ongoing = n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) ||
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val video = isVideo(n) || sbn.key in videoCalls
        if (!ongoing) return
        if (activeKey == sbn.key) {                     // same call, notification updated (e.g. switched to video)
            if (video) RecorderService.instance?.markVideo()
            return
        }
        val prefs = Prefs(this)
        val isIncoming = sbn.key in incoming
        if (!prefs.enabled || (prefs.incomingOnly && !isIncoming)) return
        activeKey = sbn.key
        val contact = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val app = if (sbn.packageName == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
        Log.i(TAG, "call active: $app incoming=$isIncoming video=$video")
        RecorderService.instance?.start(app, contact, isIncoming, video)
            ?: Notifier.warn(this, "WhatsApp call not recorded", "WhatsApp recording is on but Accessibility is off.")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP) return
        if (sbn.key == activeKey) {
            activeKey = null
            incoming -= sbn.key; videoCalls -= sbn.key
            RecorderService.instance?.stop()
        } else if (activeKey == null) {
            incoming -= sbn.key; videoCalls -= sbn.key          // missed / declined call
        }
    }

    private fun isCall(n: Notification) =
        n.category == Notification.CATEGORY_CALL || (n.channelId?.contains("call", ignoreCase = true) == true)

    private fun isVideo(n: Notification): Boolean {
        val e = n.extras
        val text = listOf(Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_BIG_TEXT)
            .joinToString(" ") { e.getCharSequence(it)?.toString().orEmpty() } + " " + n.channelId.orEmpty()
        return isVideoText(text)
    }

    companion object {
        fun isVideoText(s: String) = VIDEO_WORDS.any { s.contains(it, ignoreCase = true) }
        val VIDEO_WORDS = listOf("video", "वीडियो", "विडियो", "व्हिडिओ", "व्हिडीओ")
        const val TAG = "CallWatcher"
        val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
        // English, Hindi and Marathi labels of WhatsApp's answer button.
        val ANSWER_WORDS = listOf("answer", "accept", "उत्तर", "स्वीकार", "जवाब")
    }
}
