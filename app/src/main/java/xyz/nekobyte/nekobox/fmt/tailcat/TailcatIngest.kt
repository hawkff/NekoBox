package xyz.nekobyte.nekobox.fmt.tailcat

import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.proto.tailcatLabel
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ktx.parseNumericAddress
import xyz.nekobyte.nekobox.utils.PackageCache
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * The only way a Tailcat bean reaches the database (I6): profile creation, updates and subscription refreshes run it
 * first. Nothing derived is trusted: the address goes through upstream's parser and the public key is derived again.
 */
object TailcatIngest {
    /** A refusal with a fixed, readable text: it never repeats the address or the key. */
    class Refused(message: String) : IllegalArgumentException(message)

    private val ADDRESS = Regex("tc[A-Za-z0-9_-]{64,2046}")
    private val PRIVATE_KEY = Regex("privkey:[0-9a-f]{64}")
    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private const val MAX_URL_LENGTH = 2048

    private fun refuse(message: Int): Nothing = throw Refused(app.getString(message))

    /** The checks that need no sidecar; [normalize] runs them too. */
    fun checkSyntax(bean: TailcatBean) {
        bean.initializeDefaultValues()
        bean.address = bean.address!!.trim()
        if (!ADDRESS.matches(bean.address!!)) refuse(R.string.tailcat_address_invalid)
        bean.clientPrivateKey = bean.clientPrivateKey!!.trim()
        if (bean.clientPrivateKey!!.isNotEmpty() && !PRIVATE_KEY.matches(bean.clientPrivateKey!!)) refuse(R.string.tailcat_key_invalid)
        bean.derpMapUrl = bean.derpMapUrl!!.trim()
        if (bean.derpMapUrl!!.isNotEmpty() && !isRelayListUrl(bean.derpMapUrl!!)) refuse(R.string.tailcat_relay_list_invalid)
        bean.exitDns = bean.exitDns!!.trim()
        // What the sidecar's netip.ParseAddr takes: an address inet_pton reads (no name, brackets or port) whose IPv4
        // parts, also in an IPv6 address's tail, have no leading zero, which Android's inet_pton accepts.
        if (bean.exitDns!!.isNotEmpty() && (bean.exitDns.parseNumericAddress() == null || hasLeadingZeroPart(bean.exitDns!!))) refuse(R.string.tailcat_exit_dns_invalid)
        bean.apps = bean.apps!!.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        // Not named in the refusal: a key or an address pasted into the list would be repeated.
        if (!bean.apps!!.all { PACKAGE_NAME.matches(it) }) refuse(R.string.tailcat_app_invalid)
        // Custom JSON could replace what the boundary relies on.
        bean.customOutboundJson = ""
        bean.customConfigJson = ""
    }

    /** Checks [bean] in place and derives its public key with the bundled sidecar; refuses with [Refused]. */
    suspend fun normalize(bean: TailcatBean): TailcatBean {
        checkSyntax(bean)
        try {
            when (TailcatTools.addressRefusal(bean.address!!)) {
                null -> Unit
                "legacy" -> refuse(R.string.tailcat_address_legacy)
                else -> refuse(R.string.tailcat_address_invalid)
            }
            // A public key that came with the bean is never kept.
            bean.clientPublicKey = bean.clientPrivateKey!!.takeIf { it.isNotEmpty() }?.let { TailcatTools.publicKey(it) ?: refuse(R.string.tailcat_key_invalid) }.orEmpty()
        } catch (_: TailcatTools.Unavailable) {
            refuse(R.string.tailcat_unavailable)
        } catch (_: TailcatTools.Failed) {
            refuse(R.string.tailcat_check_failed)
        }
        return bean
    }

    /**
     * Why [apps] cannot be the apps of the Tailcat profile [profileId] (0 for a new one), or null: one of them, or an app
     * of its UID, is already another Tailcat profile's, which leaves open which computer server.tailcat names for it.
     * Reads the database; [apps] as [checkSyntax] leaves them. [unstored]: profiles stored in the same step, checked too.
     */
    fun appConflict(apps: List<String>, profileId: Long, unstored: List<TailcatBean> = emptyList()): String? {
        if (apps.isEmpty()) return null
        PackageCache.awaitLoadSync()
        val packages = PackageCache.packageMap
        val stored = ProfileDatabase.proxyDao.getEntities(ProfileDatabase.proxyDao.getIdsByType(ProxyEntity.TYPE_TAILCAT))
            .filter { it.id != profileId }.mapNotNull { other -> (other.requireBean() as? TailcatBean)?.let { it to tailcatLabel(other) } }
        // The other profile by a name that cannot carry its address or key: the refusal reaches the screens.
        for ((other, name) in stored + unstored.map { it to tailcatLabel(it.displayName(), app.getString(R.string.action_tailcat)) }) {
            val shared = TailcatConfig.sharedApp(apps, other.apps.orEmpty(), packages) ?: continue
            return app.getString(R.string.tailcat_app_conflict, PackageCache.loadLabel(shared), name)
        }
        return null
    }

    /** [text] has the alphabet and length of a Tailcat address; upstream's parser may still refuse it. */
    fun isAddressShaped(text: String) = ADDRESS.matches(text)

    /**
     * A new profile for [text] when it is a bare Tailcat address that upstream's parser accepts, as `tailcat serve`
     * prints it and its --qr code holds it; else null, also when the parser cannot run.
     */
    suspend fun parseAddress(text: String): TailcatBean? {
        if (!isAddressShaped(text)) return null
        val refusal = try {
            TailcatTools.addressRefusal(text)
        } catch (_: IOException) {
            return null
        }
        return if (refusal == null) TailcatBean().apply { address = text }.applyDefaultValues() else null
    }

    /** [normalize] for each Tailcat bean among [beans]; the others are left as they are. */
    suspend fun normalizeAll(beans: Iterable<AbstractBean>) {
        for (bean in beans) if (bean is TailcatBean) normalize(bean)
    }

    private fun hasLeadingZeroPart(address: String) = address.substringAfterLast(':').split('.').let { parts ->
        parts.size > 1 && parts.any { it.length > 1 && it.startsWith('0') }
    }

    private fun isRelayListUrl(url: String): Boolean {
        if (url.length > MAX_URL_LENGTH) return false
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.rawFragment == null
    }
}
