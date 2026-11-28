package xyz.nekobyte.nekobox.fmt.tailcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TailcatIdentityTest {
    @Test
    fun theLeaseNameIsTheSidecarsLockNameOfThePublicKeysBytes() {
        // SHA-256 of 32 zero bytes begins 66687aadf862bd776c8fc18b8e9f8e20; the hash is of the bytes, not the text.
        assertEquals("id-66687aadf862bd776c8fc18b8e9f8e20", TailcatIdentity.leaseName("nodekey:" + "0".repeat(64)))
        assertEquals("id-4884fdaafea47c29fea7159d0daddd9c", TailcatIdentity.leaseName("nodekey:" + "0123456789abcdef".repeat(4)))
    }

    @Test
    fun anythingButAPublicKeyHasNoLeaseName() {
        for (key in listOf("", "nodekey:", "nodekey:" + "0".repeat(63), "nodekey:" + "A".repeat(64), "privkey:" + "0".repeat(64), "nodekey:" + "0".repeat(64) + "\n")) {
            assertThrows(key, IllegalArgumentException::class.java) { TailcatIdentity.leaseName(key) }
        }
    }
}
