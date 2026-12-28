package xyz.nekobyte.nekobox.ui

import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.database.ProtocolRegistry
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.RuleEntity
import xyz.nekobyte.nekobox.database.preference.KeyValuePair
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.firewall.FIREWALL_POLICY
import xyz.nekobyte.nekobox.firewall.FirewallHistory
import xyz.nekobyte.nekobox.fmt.ArchivedBean
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.SelectionPolicy
import xyz.nekobyte.nekobox.fmt.nativeGrpc
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.v2ray.StandardV2RayBean
import xyz.nekobyte.nekobox.proxy.config.ConfigBean
import xyz.nekobyte.nekobox.utils.Theme
import java.util.Base64

internal object BackupFormatV2 {
    const val VERSION = 2

    /**
     * A backup that holds an active Tailcat profile: VERSION's format under a version that apps without Tailcat refuse
     * before they restore anything. They would keep the profile, its device key and apps included, as an archive
     * whose link a later version shares whole.
     */
    const val TAILCAT_VERSION = 3

    // Version 4 is the encrypted envelope. Version 5 knows group policies but not v14 profile fields.
    const val POLICY_VERSION = 5
    const val ENGINE_VERSION = 6

    fun versionFor(profiles: List<ProxyEntity>, groups: JSONArray = JSONArray(), settings: List<KeyValuePair> = emptyList()): Int {
        if (settings.any { it.key == Key.PROXY_ENGINE && it.string == Key.ENGINE_XRAY_ONLY }) return ENGINE_VERSION
        var version = VERSION
        for (profile in profiles) {
            when (val bean = profile.requireBean()) {
                is StandardV2RayBean -> if (!bean.proxyEngine.isNullOrEmpty() || bean.nativeGrpc) return ENGINE_VERSION
                is ConfigBean -> if (bean.type == 2) return ENGINE_VERSION
                is TailcatBean -> version = TAILCAT_VERSION
            }
        }
        if ((0 until groups.length()).any { groups.getJSONObject(it).has("selectionPolicy") }) return POLICY_VERSION
        return version
    }

    fun readable(version: Int) = version == VERSION || version == TAILCAT_VERSION || version == POLICY_VERSION || version == ENGINE_VERSION

    // What this device approved, measured or did: plugin signers, the addresses server names resolved to, where proxies left
    // from, what was picked lately and the reminders for the available release.
    private val DEVICE_ONLY = setOf(
        FIREWALL_POLICY,
        FirewallHistory.KEY,
        WidgetStyles.KEY,
        Key.PLUGIN_SIGNER_APPROVALS,
        Key.SERVER_ADDRESSES,
        Key.PROXY_EXITS,
        Key.RECENT_PICKS,
        Key.UPDATE_AVAILABLE,
        Key.UPDATE_FIRST_SEEN_AT,
        Key.UPDATE_PROMPTED_AT,
        Key.UPDATE_DISMISSED,
        Key.UPDATE_NOTIFIED,
    ) + DnsSettings.deviceOnly

    fun isDeviceOnly(key: String) = key in DEVICE_ONLY

    fun encodeProfiles(profiles: List<ProxyEntity>): JSONArray = JSONArray().apply {
        profiles.forEach { put(encodeProfile(it)) }
    }

    fun decodeProfiles(array: JSONArray): List<ProxyEntity> = array.mapObjects(::decodeProfile)

    fun encodeGroups(groups: List<ProxyGroup>): JSONArray = JSONArray().apply {
        val ids = groups.mapTo(hashSetOf()) { it.id }
        groups.forEach { put(encodeGroup(it, ids)) }
    }

    fun decodeGroups(array: JSONArray): List<ProxyGroup> {
        val ids = (0 until array.length()).mapTo(hashSetOf()) { array.getJSONObject(it).getLong("id") }
        return array.mapObjects { decodeGroup(it, ids) }
    }

    fun encodeRules(rules: List<RuleEntity>): JSONArray = JSONArray().apply {
        rules.forEach { put(encodeRule(it)) }
    }

    fun decodeRules(array: JSONArray): List<RuleEntity> = array.mapObjects(::decodeRule)

    fun encodeSettings(settings: List<KeyValuePair>): JSONArray = JSONArray().apply {
        settings.filterNot { it.key in DEVICE_ONLY }.map(::currentTheme).forEach { put(encodeSetting(it)) }
    }

    fun decodeSettings(array: JSONArray): List<KeyValuePair> = sanitizeSettings(array.mapObjects(::decodeSetting))

    fun sanitizeSettings(settings: List<KeyValuePair>) = settings.filterNot { it.key in DEVICE_ONLY }
        .onEach { it.validateValue() }
        .map(::currentTheme)

    // A retired theme goes out and comes in as the theme it applies now; every other row, and one that does not read, as it is.
    private fun currentTheme(row: KeyValuePair): KeyValuePair {
        if (row.key != Key.APP_THEME) return row
        val stored = runCatching { row.long }.getOrNull() ?: return row
        return KeyValuePair(Key.APP_THEME).put(Theme.current(stored).toLong())
    }

    fun encodeProfile(profile: ProxyEntity): JSONObject = JSONObject().apply {
        put("id", profile.id)
        put("groupId", profile.groupId)
        put("type", profile.type)
        put("userOrder", profile.userOrder)
        put("tx", profile.tx)
        put("rx", profile.rx)
        put("lifetimeTx", profile.lifetimeTx)
        put("lifetimeRx", profile.lifetimeRx)
        put("status", profile.status)
        put("ping", profile.ping)
        put("uuid", profile.uuid)
        putNullable("error", profile.error)
        put("dirty", profile.dirty)
        val bean = profile.requireBean()
        put("archived", bean is ArchivedBean)
        // An older app restores an archive as it is and shares it whole: one that is a Tailcat profile goes without its
        // device key and apps, as its share link does. The stored row keeps them.
        put("bean", encodeBytes(KryoConverters.serialize(if (bean is ArchivedBean) bean.forSharing() else bean)))
    }

    fun decodeProfile(json: JSONObject): ProxyEntity = ProxyEntity(
        id = json.getLong("id"),
        groupId = json.getLong("groupId"),
        type = json.getInt("type"),
        userOrder = json.getLong("userOrder"),
        tx = json.getLong("tx"),
        rx = json.getLong("rx"),
        lifetimeTx = json.optLong("lifetimeTx", 0L),
        lifetimeRx = json.optLong("lifetimeRx", 0L),
        status = json.getInt("status"),
        ping = json.getInt("ping"),
        uuid = json.getString("uuid"),
        error = json.optNullableString("error"),
    ).apply {
        dirty = json.optBoolean("dirty", false)
        // Records written before Tailcat existed do not say; for them its type id named only an archive.
        val archived = if (json.has("archived")) json.getBoolean("archived") else ProtocolRegistry.forLegacyRecord(type) == null
        putByteArray(decodeBytes(json.getString("bean")), archived)
    }

    fun encodeGroup(group: ProxyGroup, ids: Set<Long>? = null): JSONObject = JSONObject().apply {
        put("id", group.id)
        put("userOrder", group.userOrder)
        put("ungrouped", group.ungrouped)
        putNullable("name", group.name)
        put("type", group.type)
        put("order", group.order)
        put("isSelector", group.isSelector)
        put("autoSelect", group.autoSelect)
        // Never export the local restore stamp or a deleted backup ID another device might allocate.
        SelectionPolicy.stored(group)?.let { policy ->
            val kept = if (ids == null) policy else policy.copy(backups = policy.backups.filter { it in ids })
            if (kept != SelectionPolicy()) put("selectionPolicy", kept.json())
        }
        put("frontProxy", group.frontProxy)
        put("landingProxy", group.landingProxy)
        putNullable("subscription", group.subscription?.let { encodeBytes(KryoConverters.serialize(it)) })
    }

    fun decodeGroup(json: JSONObject, ids: Set<Long>? = null): ProxyGroup = ProxyGroup(
        id = json.getLong("id"),
        userOrder = json.getLong("userOrder"),
        ungrouped = json.getBoolean("ungrouped"),
        name = json.optNullableString("name"),
        type = json.getInt("type"),
        subscription = json.optNullableString("subscription")?.let {
            KryoConverters.subscriptionDeserialize(decodeBytes(it))
        },
        order = json.getInt("order"),
        isSelector = json.optBoolean("isSelector", false),
        autoSelect = json.optBoolean("autoSelect", false),
        selectionPolicy = if (json.has("selectionPolicy")) {
            val policy = SelectionPolicy.decode(json.getJSONObject("selectionPolicy"))
            require(policy.backups.all { it != json.getLong("id") && (ids == null || it in ids) })
            policy.encoded()
        } else {
            null
        },
        frontProxy = json.optLong("frontProxy", -1L),
        landingProxy = json.optLong("landingProxy", -1L),
    )

    fun encodeRule(rule: RuleEntity): JSONObject = JSONObject().apply {
        put("id", rule.id)
        put("name", rule.name)
        put("config", rule.config)
        put("userOrder", rule.userOrder)
        put("enabled", rule.enabled)
        put("domains", rule.domains)
        put("ip", rule.ip)
        put("port", rule.port)
        put("sourcePort", rule.sourcePort)
        put("network", rule.network)
        put("source", rule.source)
        put("protocol", rule.protocol)
        put("ruleset", rule.ruleset)
        put("outbound", rule.outbound)
        put("dnsThroughOutbound", rule.dnsThroughOutbound)
        put("dnsServer", rule.dnsServer)
        put("packages", JSONArray().apply { rule.packages.sorted().forEach { put(it) } })
    }

    fun decodeRule(json: JSONObject): RuleEntity = RuleEntity(
        id = json.getLong("id"),
        name = json.getString("name"),
        config = json.getString("config"),
        userOrder = json.getLong("userOrder"),
        enabled = json.getBoolean("enabled"),
        domains = json.getString("domains"),
        ip = json.getString("ip"),
        port = json.getString("port"),
        sourcePort = json.getString("sourcePort"),
        network = json.getString("network"),
        source = json.getString("source"),
        protocol = json.getString("protocol"),
        ruleset = json.getString("ruleset"),
        outbound = json.getLong("outbound"),
        dnsThroughOutbound = if (json.has("dnsThroughOutbound")) json.getBoolean("dnsThroughOutbound") else false,
        dnsServer = if (json.has("dnsServer")) json.getString("dnsServer") else "",
        packages = json.getJSONArray("packages").mapStrings().toSet(),
    )

    fun encodeSetting(setting: KeyValuePair): JSONObject = JSONObject().apply {
        put("key", setting.key)
        put("valueType", setting.valueType)
        put("value", encodeBytes(setting.value))
    }

    fun decodeSetting(json: JSONObject): KeyValuePair = KeyValuePair().apply {
        key = json.getString("key")
        valueType = json.getInt("valueType")
        value = decodeBytes(json.getString("value"))
    }

    private fun encodeBytes(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun decodeBytes(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    private fun JSONObject.putNullable(name: String, value: Any?) {
        put(name, value ?: JSONObject.NULL)
    }

    private fun JSONObject.optNullableString(name: String): String? = if (!has(name) || isNull(name)) null else getString(name)

    private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T): List<T> = (0 until length()).map { index -> transform(getJSONObject(index)) }

    private fun JSONArray.mapStrings(): List<String> = (0 until length()).map { index -> getString(index) }
}
