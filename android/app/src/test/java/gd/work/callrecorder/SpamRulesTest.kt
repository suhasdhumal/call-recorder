package gd.work.callrecorder

import gd.work.callrecorder.SpamRules.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpamRulesTest {
    private fun rules(unknown: Int = 0, sms: Boolean = true) = SpamRules.Rules(
        blockList = setOf("+91 98765 43210"), allowList = setOf("09812345678"),
        blockListOn = true, telemarketingOn = true, internationalOn = true, unknownAction = unknown, smsReply = sms)

    @Test fun sameNumberInAnyFormat() {
        assertEquals(SpamRules.key("+91 98765-43210"), SpamRules.key("09876543210"))
        assertEquals(SpamRules.key("9876543210"), SpamRules.key("+919876543210"))
    }

    @Test fun blockListRejectsWithoutSms() {
        val d = SpamRules.decide("+919876543210", rules(unknown = 2))
        assertEquals(Action.REJECT, d.action); assertFalse(d.sendSms)
    }

    @Test fun telemarketerRejected() = assertEquals(Action.REJECT, SpamRules.decide("+911401234567", rules()).action)

    @Test fun allowListWins() = assertEquals(Action.ALLOW, SpamRules.decide("+91 98123 45678", rules(unknown = 2)).action)

    @Test fun internationalSilenced() = assertEquals(Action.SILENCE, SpamRules.decide("+447700900123", rules()).action)

    @Test fun unknownFollowsSetting() {
        assertEquals(Action.ALLOW, SpamRules.decide("+919000000001", rules(0)).action)
        assertEquals(Action.SILENCE, SpamRules.decide("+919000000001", rules(1)).action)
        val d = SpamRules.decide("+919000000001", rules(2))
        assertEquals(Action.REJECT, d.action); assertTrue(d.sendSms)
        assertFalse(SpamRules.decide("+914422334455", rules(2)).sendSms)          // landline: no SMS
    }

    @Test fun samsungFileNames() {
        assertEquals("Ravi Broker", SimCalls.contactFrom("Call recording Ravi Broker_241216_103012.m4a"))
        assertEquals("+919876543210", SimCalls.contactFrom("+919876543210_241216_103012.m4a"))
    }
}
