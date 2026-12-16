package gd.work.callrecorder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Fixed folder layout, the same on the phone, in the vault and in Google Drive. No date folders: the date is in
 * each file name, and the transcript (.txt) sits next to its recording.
 *
 *   Documents/Call Recorder/Voice Calls/                 SIM calls (copied from the Samsung Phone app's recorder)
 *   Documents/Call Recorder/WhatsApp Calls/Voice calls/  WhatsApp + WhatsApp Business voice calls (.m4a)
 *   Documents/Call Recorder/WhatsApp Calls/Video calls/  WhatsApp video calls (.mp4 with the call audio)
 *   Documents/Call Recorder/Test/                        10-second test takes from the Setup tab
 *
 * Pure Kotlin (no Android types) so it is covered by the JVM unit tests.
 */
object Layout {
    const val VOICE = "Voice Calls"
    const val WA_VOICE = "WhatsApp Calls/Voice calls"
    const val WA_VIDEO = "WhatsApp Calls/Video calls"
    const val TEST = "Test"

    fun dirFor(app: String, video: Boolean): String = when {
        app == "Test" -> TEST
        app == "Phone" -> VOICE
        video -> WA_VIDEO
        else -> WA_VOICE
    }

    /** "WhatsApp Calls/Video calls" -> "WhatsApp Calls / Video calls" (the vault's folder notation). */
    fun vaultFolder(dir: String) = dir.split('/').filter { it.isNotBlank() }.joinToString(" / ")

    private val BAD = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    fun safe(s: String, max: Int = 40) = s.replace(BAD, "").trim().take(max).ifBlank { "Unknown" }

    /** "2026-12-16 21-07-05 In Ravi Broker.m4a" (WhatsApp Business calls are tagged so they stay distinguishable). */
    fun fileName(startedAt: Long, incoming: Boolean, contact: String, app: String, ext: String): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(startedAt))
        val tag = if (app == "WhatsApp Business") " (Business)" else ""
        return "$stamp ${if (incoming) "In" else "Out"} ${safe(contact)}$tag.$ext"
    }

    /** Transcript file for a recording: same folder, same name, .txt. */
    fun noteName(recordingName: String) = recordingName.substringBeforeLast('.') + ".txt"
}
