package xyz.nekobyte.nekobox.ui

import android.app.Application
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.parseUniversal
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import java.util.Base64

/** A backup with a Tailcat profile, restored by an app without Tailcat, never lets a later share carry the grants. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatBackupDowngradeTest {
    // What every app before Tailcat restores (BackupRestoreCoordinator there): versions 1 and 2, nothing else.
    private val readableBeforeTailcat = setOf(1, 2)

    // Fictional.
    private val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
    private val key = "privkey:" + "0123456789abcdef".repeat(4)
    private val publicKey = "nodekey:" + "fedcba9876543210".repeat(4)

    private val socks = ProxyEntity(id = 2, groupId = 1).putBean(
        SOCKSBean().apply {
            initializeDefaultValues()
            serverAddress = "192.0.2.10"
        },
    )
    private val tailcat = ProxyEntity(id = 1, groupId = 1).putBean(
        TailcatBean().apply {
            initializeDefaultValues()
            address = this@TailcatBackupDowngradeTest.address
            clientPrivateKey = key
            clientPublicKey = publicKey
            apps = mutableListOf("com.termux", "dev.example.herdr")
        },
    )

    private class Restored : BackupRestoreOperations {
        var profiles = emptyList<ProxyEntity>()
        override suspend fun replaceProfiles(profiles: List<ProxyEntity>, groups: List<ProxyGroup>) {
            this.profiles = profiles
        }
        override suspend fun replaceRules(rules: List<RuleEntity>) = Unit
        override suspend fun replaceSettings(settings: List<KeyValuePair>) = Unit
    }

    @Test
    fun olderAppsRefuseTheBackupAndAnArchiveOfItIsSharedWithoutTheKeyOrTheApps() = runTest {
        // Without a Tailcat profile a backup keeps the version older apps restore.
        assertEquals(BackupFormatV2.VERSION, BackupFormatV2.versionFor(listOf(socks, ProxyEntity(id = 3, groupId = 1).putBean(ArchivedBean(29, byteArrayOf(1, 2))))))
        val version = BackupFormatV2.versionFor(listOf(socks, tailcat))
        assertFalse(version in readableBeforeTailcat)

        // This app restores it whole.
        val content = JSONObject().put("version", version)
            .put("profiles", BackupFormatV2.encodeProfiles(listOf(socks, tailcat)))
            .put("groups", BackupFormatV2.encodeGroups(listOf(ProxyGroup(id = 1, name = "group"))))
        val restored = Restored()
        restoreBackup(content, true, false, false, restored)
        assertEquals(tailcat.tailcatBean, restored.profiles.single { it.id == 1L }.tailcatBean)

        // Had an older app kept the record anyway, type 29 is unknown there: it stores the bytes, an archive after an
        // upgrade. Its share link carries the address and neither the key nor the apps.
        val bytes = Base64.getUrlDecoder().decode(BackupFormatV2.encodeProfile(tailcat).getString("bean"))
        val kept = ProxyEntity(id = 1, groupId = 1).putBean(ArchivedBean(ProxyEntity.TYPE_TAILCAT, bytes))
        val shared = KryoConverters.serialize(parseUniversal(kept.toStdLink()) as ArchivedBean)
        val sharedTailcat = KryoConverters.deserialize(TailcatBean(), shared)
        assertEquals(address, sharedTailcat.address)
        assertFalse(sharedTailcat.hasGrants())
        assertEquals("", sharedTailcat.clientPublicKey)
        val text = String(shared, Charsets.ISO_8859_1)
        assertFalse(text.contains(key.removePrefix("privkey:")) || text.contains(publicKey.removePrefix("nodekey:")) || text.contains("com.termux"))
        // The kept archive itself is not changed.
        assertArrayEquals(bytes, KryoConverters.serialize(kept.requireBean()))
        assertTrue(kept.requireBean() is ArchivedBean)
    }
}
