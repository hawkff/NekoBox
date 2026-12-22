package xyz.nekobyte.nekobox.database

import android.app.Activity
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.amneziawg.AmneziaWGBean
import xyz.nekobyte.nekobox.fmt.http.HttpBean
import xyz.nekobyte.nekobox.fmt.http.toUri
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.hysteria.toUri
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.juicity.JuicityBean
import xyz.nekobyte.nekobox.fmt.juicity.toUri
import xyz.nekobyte.nekobox.fmt.mieru.MieruBean
import xyz.nekobyte.nekobox.fmt.naive.NaiveBean
import xyz.nekobyte.nekobox.fmt.naive.toUri
import xyz.nekobyte.nekobox.fmt.shadowsocks.ShadowsocksBean
import xyz.nekobyte.nekobox.fmt.shadowsocks.toUri
import xyz.nekobyte.nekobox.fmt.shadowsocksr.ShadowsocksRBean
import xyz.nekobyte.nekobox.fmt.shadowsocksr.toUri
import xyz.nekobyte.nekobox.fmt.snell.SnellBean
import xyz.nekobyte.nekobox.fmt.snell.toUri
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.socks.toUri
import xyz.nekobyte.nekobox.fmt.ssh.SSHBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailscale.TailscaleBean
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean
import xyz.nekobyte.nekobox.fmt.tuic.TuicBean
import xyz.nekobyte.nekobox.fmt.tuic.toUri
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.fmt.v2ray.isTLS
import xyz.nekobyte.nekobox.fmt.v2ray.toUriVMessVLESSTrojan
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardBean
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSBean
import xyz.nekobyte.nekobox.proxy.anytls.AnyTLSSettingsActivity
import xyz.nekobyte.nekobox.proxy.anytls.toUri
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.proxy.config.ConfigSettingActivity
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSBean
import xyz.nekobyte.nekobox.proxy.shadowtls.ShadowTLSSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.*
import kotlin.reflect.KMutableProperty1

/**
 * Single source of truth for per-protocol type dispatch on [ProxyEntity].
 *
 * Adding or maintaining a protocol used to mean editing a dozen parallel `when(type)` /
 * `when(bean)` ladders in lockstep; miss one and you get a silent runtime gap. This registry
 * declares each protocol ONCE as a [ProtocolDescriptor] and the ladders route through it, so a
 * missing entry is a fast startup failure rather than a silent omission.
 *
 * WIRE-FORMAT INVARIANT (device-data critical): the registry only changes *how* dispatch is
 * expressed. It MUST NOT change the on-disk Kryo wire format or the persisted [ProxyEntity.type]
 * ids - existing device profiles deserialize by exactly those bytes + ids. The
 * [ProtocolRegistryDispatchTest] golden net (all bean types) guards this.
 *
 * TO ADD A PROTOCOL: add its `TYPE_*` id, its typed field on [ProxyEntity], and ONE descriptor
 * entry below. The `init` sanity check fails fast if a descriptor references a duplicate id.
 */
class ProtocolDescriptor(
    /** Persisted type id. NEVER change an existing value - it is stored in every profile row. */
    val type: Int,
    /** The typed bean field on the entity. */
    bean: KMutableProperty1<ProxyEntity, out AbstractBean?>,
    private val newBean: () -> AbstractBean,
    /** Human-readable protocol label (may branch on bean state, e.g. VMess vs VLESS). */
    val displayType: (ProxyEntity) -> String,
    /** Whether this protocol needs an external process (may branch on bean state). */
    val needExternal: (ProxyEntity) -> Boolean = { false },
    /** Settings screen, or null for data-only entries. */
    val settingsActivityClass: Class<out Activity>?,
    val canBuild: Boolean = true,
    /** Whether the protocol exposes a conventional share link. */
    val hasStandardLink: Boolean = true,
    /** Conventional share-link encoder; null preserves the universal-link fallback. */
    val toStandardLink: ((AbstractBean) -> String)? = null,
    /** Whether the profile may be the selected one, the server the service connects to. */
    val selectable: Boolean = true,
) {
    @Suppress("UNCHECKED_CAST")
    private val field = bean as KMutableProperty1<ProxyEntity, AbstractBean?>

    /** The bean subtype this protocol stores (for putBean dispatch by instance). */
    val beanClass: Class<out AbstractBean> = newBean().javaClass

    fun getBean(entity: ProxyEntity): AbstractBean? = field.get(entity)
    fun setBean(entity: ProxyEntity, bean: AbstractBean?) = field.set(entity, bean)

    /** The Kryo blob as this protocol's bean; an empty blob is no bean. */
    fun deserialize(bytes: ByteArray): AbstractBean? = if (bytes.isEmpty()) null else KryoConverters.deserialize(newBean(), bytes)
}

object ProtocolRegistry {

    // Order mirrors the historical putByteArray / requireBean / putBean / displayType ladders.
    private val descriptors: List<ProtocolDescriptor> = listOf(
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_SOCKS,
            bean = ProxyEntity::socksBean,
            newBean = ::SOCKSBean,
            displayType = { it.socksBean!!.protocolName() },
            settingsActivityClass = SocksSettingsActivity::class.java,
            toStandardLink = { (it as SOCKSBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_HTTP,
            bean = ProxyEntity::httpBean,
            newBean = ::HttpBean,
            displayType = { if (it.httpBean!!.isTLS()) "HTTPS" else "HTTP" },
            settingsActivityClass = HttpSettingsActivity::class.java,
            toStandardLink = { (it as HttpBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_SS,
            bean = ProxyEntity::ssBean,
            newBean = ::ShadowsocksBean,
            displayType = { "Shadowsocks" },
            settingsActivityClass = ShadowsocksSettingsActivity::class.java,
            toStandardLink = { (it as ShadowsocksBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_SSR,
            bean = ProxyEntity::ssrBean,
            newBean = ::ShadowsocksRBean,
            displayType = { "ShadowsocksR" },
            settingsActivityClass = ShadowsocksRSettingsActivity::class.java,
            toStandardLink = { (it as ShadowsocksRBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_VMESS,
            bean = ProxyEntity::vmessBean,
            newBean = ::VMessBean,
            displayType = { if (it.vmessBean!!.isVLESS) "VLESS" else "VMess" },
            settingsActivityClass = VMessSettingsActivity::class.java,
            toStandardLink = { (it as VMessBean).toUriVMessVLESSTrojan(false) },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_TROJAN,
            bean = ProxyEntity::trojanBean,
            newBean = ::TrojanBean,
            displayType = { "Trojan" },
            settingsActivityClass = TrojanSettingsActivity::class.java,
            toStandardLink = { (it as TrojanBean).toUriVMessVLESSTrojan(true) },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_MIERU,
            bean = ProxyEntity::mieruBean,
            newBean = ::MieruBean,
            displayType = { "Mieru" },
            needExternal = { true },
            settingsActivityClass = MieruSettingsActivity::class.java,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_NAIVE,
            bean = ProxyEntity::naiveBean,
            newBean = ::NaiveBean,
            displayType = { "Naïve" },
            needExternal = { true },
            settingsActivityClass = NaiveSettingsActivity::class.java,
            toStandardLink = { (it as NaiveBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_HYSTERIA,
            bean = ProxyEntity::hysteriaBean,
            newBean = ::HysteriaBean,
            displayType = { "Hysteria" + it.hysteriaBean!!.protocolVersion },
            settingsActivityClass = HysteriaSettingsActivity::class.java,
            toStandardLink = { (it as HysteriaBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_SSH,
            bean = ProxyEntity::sshBean,
            newBean = ::SSHBean,
            displayType = { "SSH" },
            settingsActivityClass = SSHSettingsActivity::class.java,
            hasStandardLink = false,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_WG,
            bean = ProxyEntity::wgBean,
            newBean = ::WireGuardBean,
            displayType = { "WireGuard" },
            settingsActivityClass = WireGuardSettingsActivity::class.java,
            hasStandardLink = false,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_TUIC,
            bean = ProxyEntity::tuicBean,
            newBean = ::TuicBean,
            displayType = { "TUIC" },
            settingsActivityClass = TuicSettingsActivity::class.java,
            toStandardLink = { (it as TuicBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_JUICITY,
            bean = ProxyEntity::juicityBean,
            newBean = ::JuicityBean,
            displayType = { "Juicity" },
            settingsActivityClass = JuicitySettingsActivity::class.java,
            toStandardLink = { (it as JuicityBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_SHADOWTLS,
            bean = ProxyEntity::shadowTLSBean,
            newBean = ::ShadowTLSBean,
            displayType = { "ShadowTLS" },
            settingsActivityClass = ShadowTLSSettingsActivity::class.java,
            hasStandardLink = false,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_ANYTLS,
            bean = ProxyEntity::anyTLSBean,
            newBean = ::AnyTLSBean,
            displayType = { "AnyTLS" },
            settingsActivityClass = AnyTLSSettingsActivity::class.java,
            toStandardLink = { (it as AnyTLSBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_CHAIN,
            bean = ProxyEntity::chainBean,
            newBean = ::ChainBean,
            displayType = { ProxyEntity.chainName },
            settingsActivityClass = ChainSettingsActivity::class.java,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_CONFIG,
            bean = ProxyEntity::configBean,
            newBean = ::ConfigBean,
            displayType = { it.configBean!!.displayType() },
            settingsActivityClass = ConfigSettingActivity::class.java,
            hasStandardLink = false,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_SNELL,
            bean = ProxyEntity::snellBean,
            newBean = ::SnellBean,
            displayType = { "Snell" },
            settingsActivityClass = SnellSettingsActivity::class.java,
            toStandardLink = { (it as SnellBean).toUri() },
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_AWG,
            bean = ProxyEntity::awgBean,
            newBean = ::AmneziaWGBean,
            displayType = { "AmneziaWG" },
            settingsActivityClass = AmneziaWGSettingsActivity::class.java,
            hasStandardLink = false,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_TAILSCALE,
            bean = ProxyEntity::tailscaleBean,
            newBean = ::TailscaleBean,
            displayType = { "Tailscale" },
            settingsActivityClass = TailscaleSettingsActivity::class.java,
            hasStandardLink = false,
        ),
        ProtocolDescriptor(
            type = ProxyEntity.TYPE_TAILCAT,
            bean = ProxyEntity::tailcatBean,
            newBean = ::TailcatBean,
            displayType = { "Tailcat" },
            settingsActivityClass = TailcatSettingsActivity::class.java,
            // The address itself is the link tailcat prints; never the device key or the app list.
            toStandardLink = { (it as TailcatBean).address!! },
            // It runs beside the selected profile for its own apps only.
            selectable = false,
        ),
    )

    private val byType: Map<Int, ProtocolDescriptor> = buildMap {
        for (d in descriptors) {
            require(put(d.type, d) == null) { "duplicate ProtocolDescriptor for type ${d.type}" }
        }
    }

    private val byBeanClass: Map<Class<out AbstractBean>, ProtocolDescriptor> = buildMap {
        for (d in descriptors) {
            require(put(d.beanClass, d) == null) { "duplicate ProtocolDescriptor for bean ${d.beanClass}" }
        }
    }

    val all: List<ProtocolDescriptor> get() = descriptors

    /** Descriptor for a persisted type id, or null for an unknown/dead id (matches old else-branch). */
    fun forType(type: Int): ProtocolDescriptor? = byType[type]

    /**
     * Descriptor for a record that does not say whether it is an archive: a v1 backup, an older v2 backup record, an
     * archive link. Before Tailcat, its type id could only name an archive of a type unknown to the app.
     */
    fun forLegacyRecord(type: Int): ProtocolDescriptor? = forType(type)?.takeIf { type != ProxyEntity.TYPE_TAILCAT }

    /** Descriptor for a bean instance's concrete class, or null if unregistered. */
    fun forBean(bean: AbstractBean): ProtocolDescriptor? = byBeanClass[bean.javaClass]

    /** All typed-field setters, used by putBean to null out every field before assigning one. */
    fun clearAllBeans(entity: ProxyEntity) {
        entity.archivedData = null
        for (d in descriptors) d.setBean(entity, null)
    }
}
