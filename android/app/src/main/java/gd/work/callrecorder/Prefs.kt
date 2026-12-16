package gd.work.callrecorder

import android.content.Context

/** App-private settings. allowBackup=false keeps the token out of cloud backups. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var server: String
        get() = sp.getString("server", BuildConfig.DEFAULT_SERVER)!!.trimEnd('/')
        set(v) = sp.edit().putString("server", v.trim().trimEnd('/')).apply()
    var token: String
        get() = sp.getString("token", "")!!
        set(v) = sp.edit().putString("token", v.trim()).apply()
    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()
    var incomingOnly: Boolean
        get() = sp.getBoolean("incomingOnly", false)
        set(v) = sp.edit().putBoolean("incomingOnly", v).apply()
    /** 0 = VOICE_RECOGNITION (default, clearest on most phones), 1 = MIC, 2 = VOICE_COMMUNICATION, 3 = CAMCORDER */
    var audioSource: Int
        get() = sp.getInt("audioSource", 0)
        set(v) = sp.edit().putInt("audioSource", v).apply()
    var keepDays: Int
        get() = sp.getInt("keepDays", 7)
        set(v) = sp.edit().putInt("keepDays", v).apply()
}
