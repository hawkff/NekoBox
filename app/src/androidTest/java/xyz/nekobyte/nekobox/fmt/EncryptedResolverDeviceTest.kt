package xyz.nekobyte.nekobox.fmt

import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import libcore.Libcore
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.dnsPresets
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import xyz.nekobyte.nekobox.ui.MainActivity

/** Opt in with -e liveResolver dnscrypt or odoh. Queries the DNS root only, without opening a tunnel. */
@RunWith(AndroidJUnit4::class)
class EncryptedResolverDeviceTest {
    @Test
    fun liveResolverAnswersRootQueries() {
        val args = InstrumentationRegistry.getArguments()
        val kind = args.getString("liveResolver")
        assumeTrue(kind == "dnscrypt" || kind == "odoh")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val endpoints = if (kind == "dnscrypt") {
            dnsPresets(instrumentation.targetContext).map { it.endpoint }.filter { it.dnsCrypt }
        } else {
            listOf(DnsEndpoint(requireNotNull(args.getString("target")), requireNotNull(args.getString("targetIp")), requireNotNull(args.getString("relay")), requireNotNull(args.getString("relayIp"))))
        }
        check(endpoints.isNotEmpty())
        ActivityScenario.launch(MainActivity::class.java).use {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (DataStore.serviceState == BaseService.State.Idle && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            check(DataStore.serviceState == BaseService.State.Stopped)
            val successes = endpoints.mapIndexed { index, endpoint ->
                val config = JSONObject(StandaloneDnsConfig.build(DnsMode.DNS_ONLY, endpoint))
                config.remove("inbounds")
                val box = Libcore.newFilteredSingBoxInstance(config.toString(), LocalResolverImpl, """{"standalone":true}""")
                try {
                    box.start()
                    val cold = SystemClock.elapsedRealtime()
                    val first = box.checkEncryptedResolver(false)
                    val warm = SystemClock.elapsedRealtime()
                    val second = first && box.checkEncryptedResolver(false)
                    val end = SystemClock.elapsedRealtime()
                    instrumentation.sendStatus(
                        1,
                        Bundle().apply {
                            putString("stream", "$kind #$index first=$first ${warm - cold}ms second=$second ${end - warm}ms\n")
                        },
                    )
                    first && second
                } finally {
                    box.close()
                }
            }
            assertTrue("No resolver passed both queries", successes.any { it })
        }
    }
}
