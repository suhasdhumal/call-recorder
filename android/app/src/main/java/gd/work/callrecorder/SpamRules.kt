package gd.work.callrecorder

/**
 * Pure decision logic for incoming calls (unit-testable, no Android types). Android only passes numbers that are
 * NOT in your contacts to a screening app that isn't the default dialer, so contacts are never touched.
 */
object SpamRules {
    enum class Action { ALLOW, SILENCE, REJECT }
    data class Decision(val action: Action, val reason: String, val sendSms: Boolean = false)

    data class Rules(
        val blockList: Set<String>, val allowList: Set<String>,
        val blockListOn: Boolean, val telemarketingOn: Boolean, val internationalOn: Boolean,
        val unknownAction: Int, val smsReply: Boolean,
    )

    /** Last 10 digits for Indian numbers, else all digits: "+91 98765-43210" == "09876543210" == "9876543210". */
    fun key(number: String): String {
        val d = number.filter { it.isDigit() }
        return if (d.length >= 10 && (d.startsWith("91") || d.startsWith("0") || d.length == 10)) d.takeLast(10) else d
    }

    private fun isTelemarketing(number: String): Boolean {
        val d = number.filter { it.isDigit() }
        // TRAI: promotional calls come from the 140 series (e.g. 140xxxxxxx, +91 140xxxxxxx).
        return d.startsWith("140") || d.startsWith("91140") || d.startsWith("0140")
    }

    private fun isInternational(number: String): Boolean {
        val n = number.trim()
        return n.startsWith("+") && !n.startsWith("+91") || n.startsWith("00") && !n.startsWith("0091")
    }

    fun decide(number: String, r: Rules): Decision {
        if (number.isBlank()) return Decision(Action.SILENCE, "hidden number")
        val k = key(number)
        if (r.allowList.any { key(it) == k }) return Decision(Action.ALLOW, "in your allow list")
        if (r.blockListOn && r.blockList.any { key(it) == k }) return Decision(Action.REJECT, "marked spam in your vault")
        if (r.telemarketingOn && isTelemarketing(number)) return Decision(Action.REJECT, "140-series telemarketer")
        if (r.internationalOn && isInternational(number)) return Decision(Action.SILENCE, "unknown international number")
        return when (r.unknownAction) {
            1 -> Decision(Action.SILENCE, "unknown number")
            // An SMS only to plain unknown mobiles: never to spam/telemarketers (it would confirm the number is live).
            2 -> Decision(Action.REJECT, "unknown number", sendSms = r.smsReply && isIndianMobile(number))
            else -> Decision(Action.ALLOW, "unknown number")
        }
    }

    fun isIndianMobile(number: String): Boolean {
        val k = key(number)
        return k.length == 10 && k[0] in "6789"
    }
}
