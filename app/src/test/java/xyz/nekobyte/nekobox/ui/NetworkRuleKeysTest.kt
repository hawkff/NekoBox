package xyz.nekobyte.nekobox.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Action
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Kind
import xyz.nekobyte.nekobox.bg.NetworkAutomation.Rule

class NetworkRuleKeysTest {
    private val mobile = Rule(Kind.MOBILE, "", Action.CONNECT)
    private val wifi = Rule(Kind.WIFI, "", Action.DISCONNECT)

    @Test
    fun removingARuleLeavesTheOthersTheirKeys() {
        val keys = ruleKeys(listOf(mobile, wifi, mobile))
        assertEquals(3, keys.toSet().size)
        assertEquals(listOf(keys[1], keys[0]), ruleKeys(listOf(wifi, mobile)))
        assertEquals(listOf(keys[0], keys[2]), ruleKeys(listOf(mobile, mobile)))
    }
}
