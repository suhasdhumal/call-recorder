package gd.work.callrecorder

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.AdapterView
import android.view.View
import androidx.core.app.NotificationManagerCompat

/** One setup screen: permissions checklist, vault settings, recording options. No layout XML needed. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Notifier.channels(this)
        Workers.schedule(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40) }
        fun text(s: String, size: Float = 14f) = TextView(this).apply { this.text = s; textSize = size; setPadding(0, 16, 0, 8) }
        fun button(s: String, f: () -> Unit) = Button(this).apply { this.text = s; setOnClickListener { f() } }

        status = text("", 15f)
        col.addView(text("Call Recorder", 22f))
        col.addView(status)

        col.addView(text("1 · Microphone and notifications"))
        col.addView(button("Allow microphone + notifications") {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(perms.toTypedArray(), 1)
        })
        col.addView(text("2 · Call detection: Notification access › Call Recorder › On.\n" +
            "If Android says \"Restricted setting\" (normal for apps not from the Play Store), do step 3 first, then retry."))
        col.addView(button("Open notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
        col.addView(text("3 · Allow restricted settings: App info › ⋮ (top right) › Allow restricted settings › confirm " +
            "with your fingerprint/PIN. The ⋮ option only appears after Android has blocked step 2 or 4 once."))
        col.addView(button("Open App info") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        col.addView(text("4 · Recorder: Accessibility › Installed apps › Call Recorder › On. It reads no screen content; " +
            "it is how Android lets this app share the microphone with WhatsApp."))
        col.addView(button("Open Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        col.addView(text("5 · Battery: allow Call Recorder to run unrestricted so Samsung doesn't put it to sleep. " +
            "Also add it to Settings › Battery › Background usage limits › Never auto sleeping apps."))
        col.addView(button("Allow background running") {
            val pm = getSystemService(android.os.PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName))
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            else startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
        col.addView(text("6 · Test: records 10 s from the mic now and saves it under Test/. Speak, then play it in Files."))
        col.addView(button("Record a 10-second test") {
            val svc = RecorderService.instance
            if (svc == null) Notifier.warn(this, "Recorder is off", "Turn on Call Recorder in Accessibility (step 4).")
            else { svc.testTake(); status.text = "Recording 10 s test… speak now" }
        })

        col.addView(text("Vault (optional): ${prefs.server}"))
        val server = EditText(this).apply { setText(prefs.server); inputType = InputType.TYPE_TEXT_VARIATION_URI }
        val token = EditText(this).apply {
            hint = "Device token from the server"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (prefs.token.isNotBlank()) hint = "Token saved (enter a new one to replace)"
        }
        col.addView(server); col.addView(token)
        col.addView(button("Save vault settings") {
            prefs.server = server.text.toString()
            if (token.text.isNotBlank()) prefs.token = token.text.toString()
            token.setText(""); Workers.uploadNow(this); refresh()
        })

        col.addView(text("Recording"))
        col.addView(CheckBox(this).apply {
            text = "Record WhatsApp calls automatically"; isChecked = prefs.enabled
            setOnCheckedChangeListener { _, v -> prefs.enabled = v; refresh() }
        })
        col.addView(CheckBox(this).apply {
            text = "Only incoming calls"; isChecked = prefs.incomingOnly
            setOnCheckedChangeListener { _, v -> prefs.incomingOnly = v }
        })
        col.addView(text("Microphone source (if the other person is faint, try the next one):"))
        col.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Voice recognition (default)", "Microphone", "Voice communication", "Camcorder"))
            setSelection(prefs.audioSource)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { prefs.audioSource = pos }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        })
        col.addView(text("Recordings are saved in ${Storage.rootLabel}/<App>/<month>/ and deleted from this phone " +
            "after ${prefs.keepDays} days. The vault deletes its copy after its own retention (7 days).\n\n" +
            "Tell the other person when a call is recorded: their voice is their personal data (DPDP Act 2023)."))

        setContentView(ScrollView(this).apply { addView(col, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) })
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        val a11y = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .contains(ComponentName(this, RecorderService::class.java).flattenToString())
        fun mark(ok: Boolean) = if (ok) "✅" else "❌"
        status.text = "${mark(mic)} Microphone\n${mark(notif)} Call detection (notification access)\n" +
            "${mark(a11y)} Recorder (accessibility)\n${mark(prefs.token.isNotBlank())} Vault upload\n" +
            "${mark(prefs.enabled)} Auto-record WhatsApp\n\n${Storage.countLocal(this)} recording(s) on this phone"
    }
}
