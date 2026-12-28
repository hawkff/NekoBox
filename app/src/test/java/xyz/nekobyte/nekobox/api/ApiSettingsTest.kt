package xyz.nekobyte.nekobox.api

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv

/** The settings the local API offers, read from the Settings files and its own list, keep their keys and types. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ApiSettingsTest {
    @Test
    fun theSettingsTheApiOffersKeepTheirKeysAndTypes() {
        ConfigBuilderTestEnv.reset()
        val described = ApiSettings(RuntimeEnvironment.getApplication()) { BaseService.State.Stopped }.describe()
        assertEquals(EXPECTED, described.keys().asSequence().associateWith { described.getJSONObject(it).getString("type") })
    }

    private companion object {
        val EXPECTED = mapOf(
            "appTheme" to "integer", "materialYou" to "boolean", "nightTheme" to "string", "liquidGlass" to "boolean",
            "glassOpacity" to "string", "glassBlur" to "string", "launcherIcon" to "string", "widgetMaterialYou" to "boolean",
            "appLanguage" to "string", "showBottomBar" to "boolean", "alwaysShowAddress" to "boolean",
            "confirmProfileDelete" to "boolean", "hideFromRecentApps" to "boolean",
            "isAutoConnect" to "boolean", "serviceMode" to "string", "proxyEngine" to "string", "tunImplementation" to "string", "mtu" to "string",
            "meteredNetwork" to "boolean", "acquireWakeLock" to "boolean", "networkChangeResetConnections" to "boolean",
            "wakeResetConnections" to "boolean", "networkAutomation" to "boolean",
            "killSwitch" to "boolean", "webrtcLeakProtection" to "boolean", "gpsSpoofing" to "boolean",
            "gpsCoordinates" to "string", "gpsLookupUrl" to "string",
            "proxyApps" to "boolean", "bypassLan" to "boolean", "bypassLanInCore" to "boolean", "trafficSniffing" to "string",
            "resolveDestination" to "boolean", "ipv6Mode" to "string", "rulesProvider" to "string",
            "rulesGeositeUrl" to "string", "rulesGeoipUrl" to "string", "rulesUpdateInterval" to "string",
            "remoteDns" to "string", "domain_strategy_for_remote" to "string", "directDns" to "string",
            "domain_strategy_for_direct" to "string", "domain_strategy_for_server" to "string", "enableDnsRouting" to "boolean",
            "enableFakeDns" to "boolean", "dnsHosts" to "string",
            "mixedPort" to "string", "appendHttpProxy" to "boolean", "httpProxyBypass" to "string", "allowAccess" to "boolean",
            "requireProxyInVPN" to "boolean", "proxyModeInboundAuth" to "boolean",
            "globalAllowInsecure" to "boolean", "allowInsecureOnRequest" to "boolean", "appTLSVersion" to "string",
            "trustUserCertificates" to "boolean", "enableTLSFragment" to "boolean",
            "speedInterval" to "string", "profileTrafficStatistics" to "boolean", "showDirectSpeed" to "boolean",
            "showGroupInNotification" to "boolean",
            "helpToImprove" to "boolean", "checkUpdates" to "boolean", "logLevel" to "string", "globalCustomConfig" to "string",
            "connectionTestURL" to "string",
            // The API's own, outside the Settings files.
            "bypassMode" to "boolean", "individual" to "string", "globalMode" to "boolean", "groupLayoutMode" to "string",
            "connectionTestTimeout" to "integer", "connectionTestConcurrent" to "integer", "logBufSize" to "integer",
            "nebulaEnabled" to "boolean", "nebulaConfig" to "string",
            "webdavServer" to "string", "webdavUsername" to "string", "webdavPassword" to "string", "webdavPath" to "string",
        )
    }
}
