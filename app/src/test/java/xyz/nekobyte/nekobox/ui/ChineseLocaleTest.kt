package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.blockingTitle
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.utils.AppLocale
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChineseLocaleTest {
    @Test
    fun bothChineseChoicesTranslateLabelsButNotStoredValues() {
        val base = RuntimeEnvironment.getApplication()
        for ((tag, label) in listOf("zh-CN" to "代理内核", "zh-TW" to "代理核心")) {
            val context = base.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val engine = readSettingsSchema(context, R.xml.settings_connection).single { it.key == Key.PROXY_ENGINE }
            assertEquals(label, engine.title)
            assertEquals(listOf("sing-box", "auto", "xray", "xray-only"), engine.values)
            assertEquals("混合", context.resources.getStringArray(R.array.tun_implementation).last())
            assertEquals(if (tag == "zh-CN") "3 个配置" else "3 個設定檔", context.resources.getQuantityString(R.plurals.group_profiles, 3, 3))
        }
    }

    @Test
    @Config(sdk = [32], qualifiers = "en-rUS")
    fun applicationStringsFollowLanguageChangesOnOlderAndroid() {
        ConfigBuilderTestEnv.reset()
        val system = ProxyEntity.chainName
        try {
            app.useLanguage(AppLocale.localeList("zh-CN"))
            assertEquals("代理链", ProxyEntity.chainName)
            assertEquals(app.getString(R.string.kill_switch_blocking), DnsMode.PROFILE.blockingTitle())
            app.useLanguage(AppLocale.localeList("zh-TW"))
            assertEquals("代理鏈", ProxyEntity.chainName)
            assertEquals(app.getString(R.string.dns_service_blocking), DnsMode.DNS_ONLY.blockingTitle())
            app.useLanguage(AppLocale.localeList("zh-CN,zh-CN"))
            assertEquals(system, ProxyEntity.chainName)
        } finally {
            app.useLanguage(AppLocale.localeList(""))
        }
        assertEquals(system, ProxyEntity.chainName)
    }
}
