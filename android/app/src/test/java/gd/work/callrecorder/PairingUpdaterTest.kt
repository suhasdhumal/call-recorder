package gd.work.callrecorder

import org.junit.Assert.assertEquals
import org.junit.Test

class PairingUpdaterTest {
    @Test fun challengeIsSha256HexLikeTheServer() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Pairing.challenge("abc"))
    }

    @Test fun releaseTagToVersionCode() {
        assertEquals(17, Updater.tagNumber("android-17"))
        assertEquals(0, Updater.tagNumber("v1.0"))
    }
}
