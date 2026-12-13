package xyz.nekobyte.nekobox.fmt

import androidx.test.ext.junit.runners.AndroidJUnit4
import libcore.Libcore
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.net.LocalResolverImpl

@RunWith(AndroidJUnit4::class)
class StandaloneDnsNativeConfigTest {
    @Test
    fun filteredCoreAcceptsBothStandaloneTransportsWithoutOpeningATunnel() {
        for ((mode, url) in listOf(DnsMode.DNS_ONLY to "https://dns.quad9.net/dns-query", DnsMode.FULL_LOCAL to "tls://dns.quad9.net")) {
            val config = StandaloneDnsConfig.build(mode, DnsEndpoint(url, "9.9.9.9"))
            Libcore.newFilteredSingBoxInstance(config, LocalResolverImpl, """{"deny":["blocked.example"]}""").close()
        }
    }
}
