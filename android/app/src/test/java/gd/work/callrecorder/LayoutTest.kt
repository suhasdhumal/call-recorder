package gd.work.callrecorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LayoutTest {
    @Test fun foldersHaveNoDates() {
        assertEquals("Voice Calls", Layout.dirFor("Phone", video = false))
        assertEquals("WhatsApp Calls/Voice calls", Layout.dirFor("WhatsApp", video = false))
        assertEquals("WhatsApp Calls/Video calls", Layout.dirFor("WhatsApp", video = true))
        assertEquals("WhatsApp Calls/Video calls", Layout.dirFor("WhatsApp Business", video = true))
        assertEquals("Test", Layout.dirFor("Test", video = false))
        for (d in listOf(Layout.VOICE, Layout.WA_VOICE, Layout.WA_VIDEO)) assertFalse(Regex("\\d{4}").containsMatchIn(d))
    }

    @Test fun vaultFolderNotation() {
        assertEquals("WhatsApp Calls / Video calls", Layout.vaultFolder(Layout.WA_VIDEO))
        assertEquals("Voice Calls", Layout.vaultFolder(Layout.VOICE))
    }

    @Test fun namesAreSafeAndTranscriptSitsBeside() {
        val n = Layout.fileName(0L, incoming = true, contact = "Ravi/Broker: \"NSE\"", app = "WhatsApp Business", ext = "mp4")
        assertEquals("In RaviBroker NSE (Business).mp4", n.substringAfter(' ').substringAfter(' '))
        assertEquals(n.removeSuffix(".mp4") + ".txt", Layout.noteName(n))
        assertEquals("Unknown", Layout.safe("  "))
    }
}
