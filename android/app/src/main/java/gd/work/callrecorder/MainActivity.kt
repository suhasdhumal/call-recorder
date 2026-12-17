package gd.work.callrecorder

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Four tabs, built in code (no layout XML): Home, Assistant, Record, Setup. */
class MainActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var content: FrameLayout
    private lateinit var pill: TextView
    private lateinit var nav: BottomNavigationView
    private var tab = TAB_HOME

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { render() }
    private val role = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        Workers.syncScreening(this); render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Notifier.channels(this)
        Workers.schedule(this)
        Workers.scheduleAssistant(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(color(R.color.bg)) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(color(R.color.brand_dark), color(R.color.brand), color(R.color.accent))).apply {
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat(), dp(28).toFloat())
            }
        }
        header.addView(TextView(this).apply {
            text = "Call Recorder"; textSize = 26f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFFFFFFFF.toInt())
        })
        header.addView(TextView(this).apply {
            text = "Screens spam · records · transcribes · summarises"; textSize = 13f; setTextColor(0xCCFFFFFF.toInt())
        })
        pill = TextView(this).apply {
            textSize = 13f; setTextColor(0xFFFFFFFF.toInt()); setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(0x33FFFFFF) }
        }
        header.addView(pill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        nav = BottomNavigationView(this).apply {
            menu.add(0, TAB_HOME, 0, "Home").setIcon(R.drawable.ic_tab_home)
            menu.add(0, TAB_ASSIST, 1, "Assistant").setIcon(R.drawable.ic_tab_shield)
            menu.add(0, TAB_RECORD, 2, "Record").setIcon(R.drawable.ic_tab_record)
            menu.add(0, TAB_SETUP, 3, "Setup").setIcon(R.drawable.ic_tab_setup)
            setOnItemSelectedListener { tab = it.itemId; render(); true }
        }
        root.addView(nav, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            header.setPadding(dp(22), bars.top + dp(18), dp(22), dp(22))
            insets
        }
        setContentView(root)
        tab = savedInstanceState?.getInt("tab") ?: if (missingSteps().isEmpty()) TAB_HOME else TAB_SETUP
        nav.selectedItemId = tab
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt("tab", tab) }
    override fun onResume() {
        super.onResume(); render()
        if (Pairing.pending(this)) Thread { if (Pairing.claim(this)) runOnUiThread { toast("Phone connected"); render() } }.start()
        if (System.currentTimeMillis() - prefs.lastUpdateCheck > 3_600_000L) Updater.checkNow(this)
    }

    // ---------------- state ----------------
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun micOk() = granted(Manifest.permission.RECORD_AUDIO)
    private fun notifAccessOk() = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    private fun a11yOk() = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        .contains(ComponentName(this, RecorderService::class.java).flattenToString())
    private fun batteryOk() = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    private fun roleManager() = getSystemService(RoleManager::class.java)
    private fun shieldOk() = roleManager()?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
    private fun smsOk() = granted(Manifest.permission.SEND_SMS)
    private fun mediaOk() = SimCalls.canRead(this)
    private fun manageMediaOk() = Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(this)

    private fun missingSteps(): List<String> = buildList {
        if (prefs.enabled && !micOk()) add("microphone")
        if (prefs.enabled && !notifAccessOk()) add("call detection")
        if (prefs.enabled && !a11yOk()) add("recorder")
        if (!shieldOk()) add("spam shield")
        if (prefs.importSimCalls && !mediaOk()) add("SIM-call import")
        if (prefs.token.isBlank()) add("backup sign-in")
        if (!Updater.canInstall(this@MainActivity)) add("auto-updates")
    }

    private fun render() {
        val missing = missingSteps()
        pill.text = if (missing.isEmpty()) "●  Protected and recording" else "●  ${missing.size} step(s) left: ${missing.joinToString()}"
        content.removeAllViews()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(24)) }
        when (tab) {
            TAB_ASSIST -> assistant(col)
            TAB_RECORD -> record(col)
            TAB_SETUP -> setup(col)
            else -> home(col)
        }
        content.addView(ScrollView(this).apply { isFillViewport = true; addView(col) })
    }

    // ---------------- tabs ----------------
    private fun home(col: LinearLayout) {
        val screened = ScreeningLog.recent(this, prefs.keepDays)
        val queued = Storage.queueDir(this).listFiles()?.size ?: 0
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(stat("${Storage.countLocal(this@MainActivity)}", "calls recorded\n(7 d)"))
            addView(stat("${screened.count { it.optString("action") != "allow" }}", "spam calls\nstopped (7 d)"))
            addView(stat("$queued", "waiting to\nupload"))
        })
        col.addView(card(
            heading("Recent screened calls"),
            *(if (screened.isEmpty()) arrayOf(body(if (shieldOk()) "Nothing screened yet. Calls from unknown numbers you allow ring as usual."
                    else "Spam shield is off. Turn it on in the Assistant tab."))
              else screened.take(8).map { screenedRow(it) }.toTypedArray())))
        col.addView(card(
            heading("Your calls, understood"),
            body("Each recorded call is transcribed on your own server in English, Hindi, Marathi or Hinglish, then " +
                "summarised in English with a second summary in the call's language, plus action items. With Google " +
                "Drive connected, recordings and notes land in Drive › Call Recorder › Voice Calls / WhatsApp Calls. " +
                "On this phone: My Files › Documents › Call Recorder, with each transcript (.txt) next to its recording."),
            button("Open my vault", filled = true) { openUri(Uri.parse(prefs.server)) }))
        col.addView(note("Recordings are deleted from this phone and the vault after ${prefs.keepDays} days. Tell people when a " +
            "call is recorded: their voice is their personal data (DPDP Act 2023)."))
    }

    private fun assistant(col: LinearLayout) {
        col.addView(card(
            heading("Spam shield"),
            statusLine(shieldOk(), if (shieldOk()) "On: Call Recorder screens incoming calls" else "Off"),
            body("Android lets Call Recorder look at every incoming call from a number that is NOT in your contacts, " +
                "and decide in a split second: ring, ring silently, or reject. Your contacts always ring."),
            if (shieldOk()) button("Change spam app") { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
            else button("Turn on spam shield", filled = true) { requestShield() }))

        val chips = ChipGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        listOf("Ring", "Ring silently", "Reject").forEachIndexed { i, label ->
            chips.addView(Chip(this).apply {
                id = View.generateViewId(); text = label; isCheckable = true; isChecked = prefs.unknownAction == i
                setOnCheckedChangeListener { _, on -> if (on) { prefs.unknownAction = i; render() } }
            })
        }
        val synced = if (prefs.rulesSyncedAt == 0L) "never synced" else "synced ${ago(prefs.rulesSyncedAt)}"
        col.addView(card(
            heading("Rules"),
            switch("Block my spam list", "${prefs.blockList.size} numbers from your vault, including ones the AI " +
                "flagged after a call ($synced)", prefs.screenBlockList) { prefs.screenBlockList = it },
            switch("Reject telemarketers", "TRAI 140-series promotional numbers", prefs.screenTelemarketing) { prefs.screenTelemarketing = it },
            switch("Silence international numbers", "Calls from outside +91 still show, without ringing", prefs.screenInternational) { prefs.screenInternational = it },
            body("Other unknown numbers:"), chips,
            button("Sync spam list now") { Workers.syncScreening(this); toast("Syncing…") }))

        val sms = TextInputEditText(this).apply { setText(prefs.smsText); minLines = 2 }
        col.addView(card(
            heading("Reply on my behalf"),
            body("When an unknown mobile number is rejected (\"Reject\" above), text it this message so a real person " +
                "can tell you who they are. Spam and telemarketers never get a reply: that would confirm your number is live."),
            switch("Auto-reply by SMS", if (smsOk()) "Uses your SIM; normal SMS charges apply" else "Needs SMS permission",
                prefs.smsReply && smsOk()) { on ->
                prefs.smsReply = on
                if (on && !smsOk()) perms.launch(arrayOf(Manifest.permission.SEND_SMS))
            },
            input("Message", sms),
            button("Save message") { prefs.smsText = sms.text.toString().ifBlank { Prefs.DEFAULT_SMS }; toast("Saved") }))

        col.addView(card(
            heading("AI voice answering"),
            body("No Android app can speak into a SIM call, including Samsung's or Google's own screeners on other " +
                "phones, which are built into the system. A real AI voice needs your operator to forward rejected " +
                "(busy) calls to a cloud number that the assistant on your server answers. Set up \"Forward when busy\" " +
                "in Phone › Settings › Supplementary services once that number exists.")))
    }

    private fun record(col: LinearLayout) {
        col.addView(card(
            heading("Regular SIM calls"),
            statusLine(prefs.importSimCalls && mediaOk(), if (!prefs.importSimCalls) "Import off"
                else if (mediaOk()) "Importing Samsung call recordings" else "Needs access to audio files"),
            body("Samsung's Phone app records both sides of a SIM call clearly. Turn on Phone › ⋮ › Settings › " +
                "Record calls › Auto record calls, and Call Recorder sends each new recording to your vault for the " +
                "transcript and summary."),
            switch("Import Samsung call recordings", "From Recordings/Call", prefs.importSimCalls) { prefs.importSimCalls = it },
            if (!mediaOk()) button("Allow access to recordings", filled = true) {
                perms.launch(arrayOf(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                                     else Manifest.permission.READ_EXTERNAL_STORAGE))
            } else button("Open Phone call settings") {
                runCatching { startActivity(Intent(TelecomManager.ACTION_SHOW_CALL_SETTINGS)) }
            },
            if (Build.VERSION.SDK_INT >= 31 && !manageMediaOk()) button("Let it delete old ones without asking") {
                if (Build.VERSION.SDK_INT >= 31)
                    startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:$packageName")))
            } else body("Samsung recordings older than ${prefs.keepDays} days are deleted from the phone after one tap " +
                "on the reminder.")))

        val source = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Voice recognition (default)", "Microphone", "Voice communication", "Camcorder"))
            setSelection(prefs.audioSource)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { prefs.audioSource = pos }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        }
        col.addView(card(
            heading("WhatsApp calls (optional)"),
            statusLine(!prefs.enabled || (a11yOk() && notifAccessOk()), if (!prefs.enabled) "Off"
                else if (a11yOk() && notifAccessOk()) "On" else "On, but finish the 3 extra steps in Setup"),
            body("Samsung's recorder handles SIM calls with no setup. WhatsApp calls are separate: One UI 9.5 adds " +
                "Phone › Settings › Record calls in other apps; when your phone has it, turn that on and leave this " +
                "off (the recordings are imported like SIM calls). Until then, this records WhatsApp through the " +
                "microphone: it needs Accessibility access, shows a small red REC pill during the call (Android only " +
                "shares the mic while it is visible), and hears the other person best on speaker. On a video call, tap " +
                "the pill and choose Start to also record the screen: the call is saved as an MP4 with its audio."),
            switch("Record WhatsApp calls with the microphone", "Needs Accessibility + notification access", prefs.enabled) {
                prefs.enabled = it; render()
            },
            *(if (!prefs.enabled) emptyArray<View>() else arrayOf<View>(
                switch("Only incoming calls", null, prefs.incomingOnly) { prefs.incomingOnly = it },
                body("Microphone source (if the other person is faint, try the next one):"), source,
                button("Record a 10-second test") {
                    val svc = RecorderService.instance
                    if (svc == null) toast("Turn on Call Recorder in Accessibility first (Setup tab)")
                    else { svc.testTake(); toast("Recording 10 s… speak now") }
                }))))
    }

    private fun setup(col: LinearLayout) {
        val readAudio = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        col.addView(card(
            heading("One-time setup"),
            step(shieldOk(), "Spam shield (call screening)", "Turn on") { requestShield() },
            step(mediaOk(), "Read Samsung call recordings", "Allow") {
                val p = mutableListOf(readAudio)
                if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
                perms.launch(p.toTypedArray())
            },
            step(batteryOk(), "Run in background (never auto sleeping)", "Allow") {
                if (batteryOk()) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                else startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            },
            step(Build.VERSION.SDK_INT < 31 || manageMediaOk(), "Delete 7-day-old recordings without asking", "Allow") {
                if (Build.VERSION.SDK_INT >= 31)
                    startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:$packageName")))
            }))
        if (prefs.enabled) col.addView(card(
            heading("WhatsApp microphone recording"),
            step(micOk(), "Microphone", "Allow") { perms.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) },
            step(notifAccessOk(), "Call detection (notification access)", "Open") {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
            body("\"Restricted setting\"? App info › ⋮ › Allow restricted settings, then try again."),
            step(true, "Restricted settings", "App info") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            },
            step(a11yOk(), "Recorder (Accessibility › Installed apps)", "Open") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }))

        val driveStatus = statusLine(false, "Checking…")
        val connected = prefs.token.isNotBlank()
        col.addView(card(
            heading("Google Drive backup"),
            driveStatus,
            body("Every call's recording, English summary, summary in the call's language and transcript are copied to " +
                "your Google Drive › Call Recorder › Voice Calls / WhatsApp Calls (no date folders). Drive copies stay after the 7-day cleanup."),
            if (!connected) button("Connect (sign in once)", filled = true) { Pairing.start(this) }
            else button("Connect Google Drive", filled = true) { openUri(Uri.parse("${prefs.server}/drive/connect")) },
            button("Open Google Drive") { openUri(Uri.parse("https://drive.google.com/drive/my-drive")) }))
        if (connected) loadDriveStatus(driveStatus)
        else { driveStatus.text = "●  Not connected: tap Connect and sign in once"; }

        col.addView(card(
            heading("Recordings on this phone"),
            body("My Files › Documents › Call Recorder › Voice Calls, WhatsApp Calls › Voice calls, WhatsApp Calls › " +
                "Video calls. Each transcript (.txt) is saved next to its recording."),
            button("Open folder") { openFolder() }))

        val auto = Updater.canInstall(this)
        col.addView(card(
            heading("Updates"),
            statusLine(auto, "Version ${BuildConfig.VERSION_CODE} · " + prefs.updateNote.ifBlank { "checks every 6 hours" }),
            step(auto, "Install updates automatically", "Allow") {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            },
            body("New versions download and install on their own, like store apps. If Android asks to confirm, " +
                "a notification needs one tap. Never during a call."),
            button("Check for updates now") { Updater.checkNow(this); toast("Checking…") }))
    }

    private fun openFolder() {
        val uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments%2FCall%20Recorder")
        Storage.ensureFolders()
        runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.document/directory")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            .onFailure { toast("Open My Files › Documents › Call Recorder") }
    }

    /** Reads /api/drive with the device token off the main thread and fills in the status line. */
    private fun loadDriveStatus(line: TextView) {
        if (prefs.token.isBlank()) return
        val server = prefs.server; val token = prefs.token
        Thread {
            val (ok, text) = try {
                val http = okhttp3.OkHttpClient.Builder().callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build()
                http.newCall(okhttp3.Request.Builder().url("$server/api/drive").header("Authorization", "Bearer $token")
                    .build()).execute().use { r ->
                    if (!r.isSuccessful) false to "Vault said ${r.code}"
                    else {
                        val j = org.json.JSONObject(r.body!!.string()); val q = j.optJSONObject("queue")
                        val done = q?.optInt("done") ?: 0; val waiting = q?.optInt("pending") ?: 0
                        val last = q?.optString("last_sync").orEmpty().take(16).replace('T', ' ')
                        when {
                            !j.optBoolean("configured") -> false to "Not set up: one-time Google setup on the vault web page"
                            j.optBoolean("needs_reconnect") -> false to "Google sign-in expired: tap Connect again"
                            !j.optBoolean("connected") -> false to "Not connected: tap Connect Google Drive"
                            else -> true to "Connected · $done copied, $waiting waiting" + if (last.isNotBlank()) " · last $last UTC" else ""
                        }
                    }
                }
            } catch (e: Exception) { false to "Can't reach the vault (${e.javaClass.simpleName})" }
            runOnUiThread {
                line.text = "●  $text"; line.setTextColor(color(if (ok) R.color.ok else R.color.warn))
            }
        }.start()
    }

    // ---------------- actions ----------------
    private fun requestShield() {
        val rm = roleManager()
        if (rm == null || !rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) { toast("Call screening isn't available"); return }
        role.launch(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
    }

    private fun openUri(uri: Uri) = runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    // ---------------- small UI kit ----------------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    private fun card(vararg views: View) = MaterialCardView(this).apply {
        radius = dp(22).toFloat(); cardElevation = 0f; strokeWidth = dp(1); strokeColor = color(R.color.outline)
        setCardBackgroundColor(color(R.color.surface))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(16), dp(18), dp(16))
            views.forEach { addView(it) }
        })
    }

    private fun stat(value: String, label: String) = MaterialCardView(this).apply {
        radius = dp(18).toFloat(); cardElevation = 0f; strokeWidth = dp(1); strokeColor = color(R.color.outline)
        setCardBackgroundColor(color(R.color.surface))
        layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(3), 0, dp(3), dp(12)) }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(TextView(this@MainActivity).apply {
                text = value; textSize = 26f; setTypeface(typeface, Typeface.BOLD); setTextColor(color(R.color.brand))
            })
            addView(TextView(this@MainActivity).apply { text = label; textSize = 12f; setTextColor(color(R.color.muted)) })
        })
    }

    private fun heading(s: String) = TextView(this).apply {
        text = s; textSize = 17f; setTypeface(typeface, Typeface.BOLD); setTextColor(color(R.color.on_surface))
        setPadding(0, 0, 0, dp(6))
    }

    private fun body(s: String) = TextView(this).apply {
        text = s; textSize = 14f; setTextColor(color(R.color.muted)); setPadding(0, dp(4), 0, dp(6)); setLineSpacing(0f, 1.15f)
    }

    private fun note(s: String) = body(s).apply { textSize = 12f; setPadding(dp(6), dp(4), dp(6), dp(4)) }

    private fun statusLine(ok: Boolean, s: String) = TextView(this).apply {
        text = "●  $s"; textSize = 13f; setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(if (ok) R.color.ok else R.color.warn)); setPadding(0, 0, 0, dp(4))
    }

    private fun button(s: String, filled: Boolean = false, f: () -> Unit): MaterialButton {
        val b = if (filled) MaterialButton(this)
                else MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        return b.apply {
            text = s; isAllCaps = false; setOnClickListener { f() }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        }
    }

    private fun switch(t: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6))
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply { text = t; textSize = 15f; setTextColor(color(R.color.on_surface)) })
            if (sub != null) addView(TextView(this@MainActivity).apply { text = sub; textSize = 12f; setTextColor(color(R.color.muted)) })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(MaterialSwitch(this@MainActivity).apply { isChecked = checked; setOnCheckedChangeListener { _, v -> onChange(v) } })
    }

    private fun step(ok: Boolean, t: String, action: String, f: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4))
        addView(TextView(this@MainActivity).apply {
            text = if (ok) "✓" else "!"; textSize = 15f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color(if (ok) R.color.ok else R.color.warn)) }
        }, LinearLayout.LayoutParams(dp(26), dp(26)))
        addView(TextView(this@MainActivity).apply {
            text = t; textSize = 14f; setTextColor(color(R.color.on_surface)); setPadding(dp(12), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(MaterialButton(this@MainActivity, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = action; isAllCaps = false; setOnClickListener { f() }
        })
    }

    private fun input(hint: String, edit: TextInputEditText) = TextInputLayout(this).apply {
        this.hint = hint
        addView(edit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    private fun screenedRow(e: org.json.JSONObject): View {
        val action = e.optString("action")
        val at = runCatching { Instant.parse(e.optString("at")) }.getOrNull()
        val whenText = at?.let { DateTimeFormatter.ofPattern("d MMM, HH:mm").withZone(ZoneId.systemDefault()).format(it) }.orEmpty()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply { text = e.optString("number"); textSize = 15f; setTextColor(color(R.color.on_surface)) })
                addView(TextView(this@MainActivity).apply {
                    text = "$whenText · ${e.optString("reason")}" + if (e.optBoolean("sms_sent")) " · SMS sent" else ""
                    textSize = 12f; setTextColor(color(R.color.muted))
                })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {
                text = if (action == "reject") "Rejected" else "Silenced"; textSize = 12f; setTextColor(0xFFFFFFFF.toInt())
                setPadding(dp(10), dp(3), dp(10), dp(3))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat(); setColor(color(if (action == "reject") R.color.danger else R.color.warn))
                }
            })
        }
    }

    private fun ago(ms: Long): String {
        val m = (System.currentTimeMillis() - ms) / 60_000
        return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} d ago" }
    }

    companion object {
        const val TAB_HOME = 1
        const val TAB_ASSIST = 2
        const val TAB_RECORD = 3
        const val TAB_SETUP = 4
    }
}
