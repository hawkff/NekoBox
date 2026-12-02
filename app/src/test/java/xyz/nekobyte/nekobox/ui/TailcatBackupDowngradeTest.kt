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
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.parseUniversal
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.utils.Util
import java.io.Closeable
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
        override suspend fun replace(decoded: DecodedBackup, prepared: Closeable?, copy: (current: JSONObject) -> Unit): suspend () -> Unit {
            profiles = decoded.profiles.orEmpty()
            return {}
        }
    }

    @Test
    fun olderAppsRefuseTheBackupAndAnArchiveOfItIsSharedWithoutTheKeyOrTheApps() = runTest {
        // Without a Tailcat profile a backup keeps the version older apps restore.
        assertEquals(BackupFormatV2.VERSION, BackupFormatV2.versionFor(listOf(socks, ProxyEntity(id = 3, groupId = 1).putBean(ArchivedBean(29, byteArrayOf(1, 2))))))
        val version = BackupFormatV2.versionFor(listOf(socks, tailcat))
        assertFalse(version in readableBeforeTailcat)

        // The copy made before a restore takes the same version.
        val groups = listOf(ProxyGroup(id = 1, name = "group"))
        assertEquals(version, backupDocumentOf(listOf(socks, tailcat), groups, emptyList(), emptyList()).getInt("version"))

        // This app previews and restores it whole.
        val content = JSONObject().put("version", version)
            .put("profiles", BackupFormatV2.encodeProfiles(listOf(socks, tailcat)))
            .put("groups", BackupFormatV2.encodeGroups(groups))
        assertEquals(BackupPreview(profiles = 2, groups = 1, rules = null, settings = null), previewBackup(content))
        val restored = Restored()
        // Restore checks the Tailcat profile as an import does and derives its public key again: the same one here.
        val tools = TailcatTools.runner
        TailcatTools.runner = FakeTailcatTools()
        try {
            restoreBackup(content, true, false, false, restored)
        } finally {
            TailcatTools.runner = tools
        }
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
        // Read without this app's import, which would remove them again: the link and a backup of the archive, a
        // version 2 one that older apps restore, carry neither the key nor the apps.
        val link = kept.toStdLink()
        assertTrue(link, link.startsWith("sn://archive-29?"))
        val linkBytes = Util.zlibDecompress(Util.b64Decode(link.substringAfter("?")))
        assertEquals(BackupFormatV2.VERSION, BackupFormatV2.versionFor(listOf(kept)))
        val backupBytes = Base64.getUrlDecoder().decode(BackupFormatV2.encodeProfile(kept).getString("bean"))
        for (outgoing in listOf(linkBytes, backupBytes)) {
            val decoded = KryoConverters.deserialize(TailcatBean(), outgoing)
            assertEquals(address, decoded.address)
            assertFalse(decoded.hasGrants())
            assertEquals("", decoded.clientPublicKey)
            val raw = String(outgoing, Charsets.ISO_8859_1)
            assertFalse(raw.contains(key.removePrefix("privkey:")) || raw.contains(publicKey.removePrefix("nodekey:")) || raw.contains("com.termux"))
        }
        // The kept archive itself is not changed.
        assertArrayEquals(bytes, KryoConverters.serialize(kept.requireBean()))
        assertTrue(kept.requireBean() is ArchivedBean)
    }
}
