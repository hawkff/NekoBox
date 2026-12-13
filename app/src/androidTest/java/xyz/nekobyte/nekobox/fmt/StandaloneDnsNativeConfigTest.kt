package xyz.nekobyte.nekobox.fmt

import androidx.test.ext.junit.runners.AndroidJUnit4
import libcore.Libcore
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.dns.DnsEchRole
import xyz.nekobyte.nekobox.dns.DnsEndpoint
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsResolverEch
import xyz.nekobyte.nekobox.net.LocalResolverImpl

@RunWith(AndroidJUnit4::class)
class StandaloneDnsNativeConfigTest {
    @Test
    fun filteredCoreAcceptsBothStandaloneTransportsWithoutOpeningATunnel() {
        for ((mode, url) in listOf(DnsMode.DNS_ONLY to "https://dns.quad9.net/dns-query", DnsMode.FULL_LOCAL to "tls://dns.quad9.net")) {
            val endpoint = DnsEndpoint(url, "9.9.9.9")
            val role = DnsEchRole.PRIMARY
            val ech = DnsResolverEch.encode(role, url, endpoint.bootstrap, "AEb+DQBCAAAgACAHo3y8FCCTyLdV3BsQ6Gy0JjdK0WqoU+0L38CyuG0cfAAMAAEAAQABAAIAAQADAAtleGFtcGxlLmNvbQAA")
            val protected = StandaloneDnsConfig.build(mode, endpoint, ech = mapOf(role.key to ech))
            Libcore.newFilteredSingBoxInstance(protected, LocalResolverImpl, """{"standalone":true}""").close()
            val config = StandaloneDnsConfig.build(mode, endpoint)
            Libcore.newFilteredSingBoxInstance(config, LocalResolverImpl, """{"deny":["blocked.example"]}""").close()
        }
    }
}
