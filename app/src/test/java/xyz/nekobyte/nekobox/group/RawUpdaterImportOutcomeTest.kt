package xyz.nekobyte.nekobox.group

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.SubscriptionBean
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.applyDefaultValues

/** The subscription_import outcome updateFromContent reports, for imports that apply and for ones that fail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RawUpdaterImportOutcomeTest {
    private lateinit var originalLogSink: (String) -> Unit
    private val reported = mutableListOf<Pair<ImportFormat?, ImportPreview>>()

    @Before
    fun setUp() {
        ConfigBuilderTestEnv.reset()
        originalLogSink = Logs.sink
        Logs.sink = {}
    }

    @After
    fun tearDown() {
        Logs.sink = originalLogSink
    }

    private fun update(text: String, httpMeta: Map<String, String> = emptyMap()) = ConfigBuilderTestEnv.io {
        val subscription = SubscriptionBean().applyDefaultValues().apply { link = "content://subscription.example/list" }
        val group = ProxyGroup(type = GroupType.SUBSCRIPTION, subscription = subscription).also { it.id = ProfileDatabase.groupDao.createGroup(it) }
        runBlocking {
            RawUpdater.updateFromContent(group, subscription, text, httpMeta = httpMeta, reconfigureUpdater = {}) { format, preview ->
                reported += format to preview
            }
        }
    }

    @Test
    fun clashRulesThatBecomeARoutingProfileAreNotReportedAsDropped() {
        update(CLASH)
        val (format, preview) = reported.single()
        assertEquals(ImportFormat.CLASH, format)
        assertEquals(1, preview.acceptedCount)
        assertEquals(listOf<String?>("vless"), preview.failed)
        assertEquals(listOf(ImportPreview.Section.DNS), preview.dropped)

        // A provider routing profile that is rejected replaces the configs' rules, so they are dropped.
        reported.clear()
        update(CLASH, httpMeta = mapOf("routing" to "not-a-routing-profile"))
        assertEquals(setOf(ImportPreview.Section.DNS, ImportPreview.Section.RULES), reported.single().second.dropped.toSet())
    }

    @Test
    fun contentWithNothingImportableIsReportedBeforeTheUpdateFails() {
        assertThrows(IllegalStateException::class.java) {
            update("vless://$UUID@192.0.2.2:443?type=quantum&security=none#unknown-transport")
        }
        val (format, preview) = reported.single()
        assertEquals(ImportFormat.LINKS, format)
        assertEquals(0, preview.acceptedCount)
        assertEquals(listOf<String?>("vless"), preview.failed)
    }

    private companion object {
        const val UUID = "00000000-0000-4000-8000-000000000001"
        val CLASH = """
            proxies:
              - name: vm-one
                type: vmess
                server: 192.0.2.1
                port: 443
                uuid: $UUID
                alterId: 0
                cipher: auto
              - name: vl-kcp
                type: vless
                server: 192.0.2.2
                port: 443
                uuid: $UUID
                network: kcp
            dns:
              enable: true
            rules:
              - DOMAIN-SUFFIX,example.org,DIRECT
              - MATCH,DIRECT
        """.trimIndent()
    }
}
