package gd.work.callrecorder

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telephony.SmsManager
import android.util.Log

/**
 * The "AI assistant" front door for regular SIM calls. Needs the Call screening role (Assistant tab). Android binds
 * it for each incoming call from a number that is not in your contacts and gives it ~5 s to decide:
 * ring normally, silence (call still shows, no ring), or reject (caller hears busy; with carrier "forward when
 * busy" set, the call goes there instead, which is how a future cloud voice assistant would pick it up).
 */
class AssistantScreeningService : CallScreeningService() {

    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) {
            respondToCall(details, CallResponse.Builder().build())
            return
        }
        val p = Prefs(this)
        val number = details.handle?.schemeSpecificPart.orEmpty()
        val d = SpamRules.decide(number, SpamRules.Rules(p.blockList, p.allowList, p.screenBlockList,
            p.screenTelemarketing, p.screenInternational, p.unknownAction, p.smsReply))
        val b = CallResponse.Builder()
        when (d.action) {
            SpamRules.Action.REJECT -> b.setDisallowCall(true).setRejectCall(true).setSkipNotification(true)
            SpamRules.Action.SILENCE -> b.setSilenceCall(true)
            SpamRules.Action.ALLOW -> Unit
        }
        respondToCall(details, b.build())           // answer first: Telecom waits on us
        Log.i(TAG, "screened: ${d.action} (${d.reason})")
        if (d.action == SpamRules.Action.ALLOW) return
        val sms = d.sendSms && sendSms(number, p.smsText)
        ScreeningLog.add(this, number, d.action.name.lowercase(), d.reason, sms)
        Workers.syncScreening(this)
    }

    private fun sendSms(number: String, text: String): Boolean {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            val sm = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java)
                     else @Suppress("DEPRECATION") SmsManager.getDefault()
            sm.sendTextMessage(number, null, text, null, null)
            true
        } catch (e: Exception) {
            Log.w(TAG, "auto-reply SMS failed: $e")
            false
        }
    }

    companion object { const val TAG = "Screening" }
}
