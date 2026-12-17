package gd.work.callrecorder

import android.content.Context

/** App-private settings. allowBackup=false keeps the token out of cloud backups. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun str(k: String, d: String) = sp.getString(k, d) ?: d
    private fun put(k: String, v: String) = sp.edit().putString(k, v).apply()
    private fun bool(k: String, d: Boolean) = sp.getBoolean(k, d)
    private fun put(k: String, v: Boolean) = sp.edit().putBoolean(k, v).apply()

    var server: String
        get() = str("server", BuildConfig.DEFAULT_SERVER).trimEnd('/')
        set(v) = put("server", v.trim().trimEnd('/'))
    var token: String
        get() = str("token", "")
        set(v) = put("token", v.trim())
    /** WhatsApp mic capture through the accessibility service. Off by default: SIM calls use Samsung's recorder. */
    var enabled: Boolean
        get() = bool("enabled", false)
        set(v) = put("enabled", v)
    var incomingOnly: Boolean
        get() = bool("incomingOnly", false)
        set(v) = put("incomingOnly", v)
    /** 0 = VOICE_RECOGNITION (default, clearest on most phones), 1 = MIC, 2 = VOICE_COMMUNICATION, 3 = CAMCORDER */
    var audioSource: Int
        get() = sp.getInt("audioSource", 0)
        set(v) = sp.edit().putInt("audioSource", v).apply()
    var keepDays: Int
        get() = sp.getInt("keepDays", 7)
        set(v) = sp.edit().putInt("keepDays", v).apply()

    // ---- AI assistant: call screening (CallScreeningService) ----
    var screenBlockList: Boolean            // numbers in your vault's caller book marked spam (incl. auto-blocked)
        get() = bool("screenBlockList", true)
        set(v) = put("screenBlockList", v)
    var screenTelemarketing: Boolean        // TRAI 140-series promotional numbers
        get() = bool("screenTelemarketing", true)
        set(v) = put("screenTelemarketing", v)
    /** What to do with other unknown numbers: 0 = ring normally, 1 = silence (still shows), 2 = reject + SMS. */
    var unknownAction: Int
        get() = sp.getInt("unknownAction", 0)
        set(v) = sp.edit().putInt("unknownAction", v).apply()
    var screenInternational: Boolean        // silence non-+91 numbers (international scam calls)
        get() = bool("screenInternational", true)
        set(v) = put("screenInternational", v)
    var smsReply: Boolean
        get() = bool("smsReply", false)
        set(v) = put("smsReply", v)
    var smsText: String
        get() = str("smsText", DEFAULT_SMS)
        set(v) = put("smsText", v.take(300))
    var blockList: Set<String>
        get() = sp.getStringSet("blockList", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("blockList", v).apply()
    var allowList: Set<String>
        get() = sp.getStringSet("allowList", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("allowList", v).apply()
    var rulesSyncedAt: Long
        get() = sp.getLong("rulesSyncedAt", 0)
        set(v) = sp.edit().putLong("rulesSyncedAt", v).apply()

    // ---- SIM calls: import the Samsung Phone app's own recordings (both sides, clean audio) ----
    var importSimCalls: Boolean
        get() = bool("importSimCalls", true)
        set(v) = put("importSimCalls", v)
    var lastPurgeOffer: Long
        get() = sp.getLong("lastPurgeOffer", 0)
        set(v) = sp.edit().putLong("lastPurgeOffer", v).apply()
    var lastImportedAt: Long                // MediaStore DATE_ADDED (seconds) of the newest imported file
        get() = sp.getLong("lastImportedAt", 0)
        set(v) = sp.edit().putLong("lastImportedAt", v).apply()

    // ---- pairing with the vault (no token typing: see Pairing.kt) and in-app updates (Updater.kt) ----
    var pairVerifier: String
        get() = str("pairVerifier", "")
        set(v) = put("pairVerifier", v)
    var updateNote: String                  // last updater result, shown in Setup
        get() = str("updateNote", "")
        set(v) = put("updateNote", v)
    var lastUpdateCheck: Long
        get() = sp.getLong("lastUpdateCheck", 0)
        set(v) = sp.edit().putLong("lastUpdateCheck", v).apply()
    var migratedFolders: Boolean            // old Recordings/CallRecorder/<App>/<yyyy-MM> files moved to the fixed folders
        get() = bool("migratedFolders", false)
        set(v) = put("migratedFolders", v)

    companion object {
        const val DEFAULT_SMS = "Hi, I don't take calls from unknown numbers. Please text me your name and what " +
            "it's about, and I'll call back. (Auto-reply)"
    }
}
