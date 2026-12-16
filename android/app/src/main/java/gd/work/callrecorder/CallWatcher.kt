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
 * Works for WhatsApp and WhatsApp Business, voice and video calls.
 */
class CallWatcher : NotificationListenerService() {

    private val incoming = mutableSetOf<String>()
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
            return
        }
        val ongoing = n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) ||
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        if (!ongoing || activeKey == sbn.key) return
        val prefs = Prefs(this)
        val isIncoming = sbn.key in incoming
        if (!prefs.enabled || (prefs.incomingOnly && !isIncoming)) return
        activeKey = sbn.key
        val contact = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val app = if (sbn.packageName == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
        Log.i(TAG, "call active: $app incoming=$isIncoming")
        RecorderService.instance?.start(app, contact, isIncoming)
            ?: Notifier.warn(this, "WhatsApp call not recorded", "WhatsApp recording is on but Accessibility is off.")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP) return
        if (sbn.key == activeKey) {
            activeKey = null
            incoming -= sbn.key
            RecorderService.instance?.stop()
        } else if (activeKey == null) {
            incoming -= sbn.key          // missed / declined call
        }
    }

    private fun isCall(n: Notification) =
        n.category == Notification.CATEGORY_CALL || (n.channelId?.contains("call", ignoreCase = true) == true)

    companion object {
        const val TAG = "CallWatcher"
        val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
        // English, Hindi and Marathi labels of WhatsApp's answer button.
        val ANSWER_WORDS = listOf("answer", "accept", "उत्तर", "स्वीकार", "जवाब")
    }
}
