package xyz.nekobyte.nekobox

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonSerializationContext
import com.google.gson.JsonSerializer
import com.google.gson.ToNumberPolicy
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import xyz.nekobyte.nekobox.utils.Util
import java.lang.reflect.Modifier
import java.lang.reflect.Type

@JvmSuppressWildcards
class SingBoxOptions {
    companion object {
        private val gsonSingbox = GsonBuilder()
            .registerTypeHierarchyAdapter(SingBoxOption::class.java, SingBoxOptionSerializer())
            .setPrettyPrinting()
            .setNumberToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .setLenient()
            .disableHtmlEscaping()
            .create()
        private val gsonSingboxPlain = GsonBuilder()
            .setPrettyPrinting()
            .setNumberToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .setLenient()
            .disableHtmlEscaping()
            .create()
        private val mapType = object : TypeToken<MutableMap<String, Any?>>() {}.type

        @JvmStatic
        fun toJsonTree(option: SingBoxOption): JsonObject = gsonSingbox.toJsonTree(option).asJsonObject

        @JvmStatic
        fun treeToJson(tree: JsonElement): String = gsonSingbox.toJson(tree)
    }

    open class SingBoxOption {
        @JvmField @Transient
        var _hack_config_map: MutableMap<String, Any?> = mutableMapOf()

        @JvmField @Transient
        var _hack_custom_config: String? = null

        fun asMap(): MutableMap<String, Any?> = gsonSingbox.fromJson(gsonSingbox.toJson(this), mapType)
    }

    class CustomSingBoxOption(@JvmField @Transient var config: String?) : SingBoxOption() {
        fun getBasicMap(): MutableMap<String, Any?> = gsonSingbox.fromJson(config, mapType) ?: mutableMapOf()
    }

    class SingBoxOptionSerializer : JsonSerializer<SingBoxOption> {
        override fun serialize(src: SingBoxOption, typeOfSrc: Type, context: JsonSerializationContext): JsonElement {
            val tree = gsonSingboxPlain.toJsonTree(if (src is CustomSingBoxOption) src.getBasicMap() else src)
            applyHackConfig(src, tree)
            return tree
        }

        private fun applyHackConfig(src: Any?, tree: JsonElement?) {
            if (src == null || tree == null) return
            if (src is SingBoxOption && tree.isJsonObject) {
                val obj = tree.asJsonObject
                if (src is CustomSingBoxOption) {
                    obj.entrySet().clear()
                    gsonSingboxPlain.toJsonTree(src.getBasicMap()).asJsonObject.entrySet().forEach { (key, value) -> obj.add(key, value) }
                }
                src._hack_config_map?.takeIf { it.isNotEmpty() }?.let { overrides ->
                    val map: MutableMap<String, Any?> = gsonSingboxPlain.fromJson(obj, mapType)
                    Util.mergeMap(map, overrides)
                    obj.entrySet().clear()
                    gsonSingboxPlain.toJsonTree(map).asJsonObject.entrySet().forEach { (key, value) -> obj.add(key, value) }
                }
                src._hack_custom_config?.takeIf { it.isNotBlank() }?.let { overrides ->
                    val map: MutableMap<String, Any?> = gsonSingboxPlain.fromJson(obj, mapType)
                    Util.mergeJSON(map, overrides)
                    obj.entrySet().clear()
                    gsonSingboxPlain.toJsonTree(map).asJsonObject.entrySet().forEach { (key, value) -> obj.add(key, value) }
                }
            }
            if (!tree.isJsonObject) return
            val obj = tree.asJsonObject
            for (field in src.javaClass.fields) {
                if (Modifier.isStatic(field.modifiers) || Modifier.isTransient(field.modifiers)) continue
                val name = field.getAnnotation(SerializedName::class.java)?.value ?: field.name
                val childTree = obj[name]?.takeUnless { it.isJsonNull } ?: continue
                try {
                    when (val child = field.get(src)) {
                        is SingBoxOption -> applyHackConfig(child, childTree)

                        is Collection<*> -> if (childTree.isJsonArray) {
                            child.zip(childTree.asJsonArray).forEach { (item, value) -> applyHackConfig(item, value) }
                        }

                        is Map<*, *> -> if (childTree.isJsonObject) {
                            child.forEach { (key, value) ->
                                if (value is SingBoxOption) applyHackConfig(value, childTree.asJsonObject[key.toString()])
                            }
                        }
                    }
                } catch (_: IllegalAccessException) {
                }
            }
        }
    }

    class User {
        @JvmField var username: String? = null

        @JvmField var password: String? = null
    }

    class MyOptions : SingBoxOption() {
        @JvmField var log: LogOptions? = null

        @JvmField var dns: DNSOptions? = null

        @JvmField var inbounds: List<Inbound>? = null

        @JvmField var outbounds: List<SingBoxOption>? = null

        @JvmField var endpoints: List<SingBoxOption>? = null

        @JvmField var route: RouteOptions? = null

        @JvmField var experimental: ExperimentalOptions? = null
    }

    class LogOptions : SingBoxOption() {
        @JvmField var level: String? = null
    }

    class DNSOptions : SingBoxOption() {
        @JvmField var servers: List<DNSServerOptions>? = null

        @JvmField var rules: List<SingBoxOption>? = null

        @SerializedName("final")
        @JvmField
        var final_: String? = null

        @JvmField var reverse_mapping: Boolean? = null

        @JvmField var strategy: String? = null
    }

    class DomainResolveOptions : SingBoxOption() {
        @JvmField var server: String? = null

        @JvmField var strategy: String? = null
    }

    class DNSServerOptions : SingBoxOption() {
        @JvmField var tls: OutboundTLSOptions? = null

        @JvmField var type: String? = null

        @JvmField var tag: String? = null

        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var path: String? = null

        @JvmField var domain_resolver: DomainResolveOptions? = null

        @JvmField var detour: String? = null

        @JvmField var inet4_range: String? = null

        @JvmField var inet6_range: String? = null
    }

    class ExperimentalOptions : SingBoxOption() {
        @JvmField var cache_file: CacheFile? = null
    }

    class CacheFile : SingBoxOption() {
        @JvmField var enabled: Boolean? = null

        @JvmField var store_fakeip: Boolean? = null

        @JvmField var path: String? = null
    }

    class Hysteria2Obfs : SingBoxOption() {
        @JvmField var type: String? = null

        @JvmField var password: String? = null

        // Gecko obfs only (flattened into the obfs object by the core's badjson serializer).
        @JvmField var min_packet_size: Int? = null

        @JvmField var max_packet_size: Int? = null
    }

    open class Inbound : SingBoxOption() {
        @JvmField var type: String? = null

        @JvmField var tag: String? = null
    }

    open class Outbound : SingBoxOption() {
        @JvmField var type: String? = null

        @JvmField var tag: String? = null
    }

    class MultiplexOptions : SingBoxOption() {
        @JvmField var enabled: Boolean? = null

        @JvmField var protocol: String? = null

        @JvmField var max_connections: Int? = null

        @JvmField var min_streams: Int? = null

        @JvmField var max_streams: Int? = null

        @JvmField var padding: Boolean? = null

        @JvmField var brutal: BrutalOptions? = null
    }

    class BrutalOptions : SingBoxOption() {
        @JvmField var enabled: Boolean? = null

        @JvmField var up_mbps: Int? = null

        @JvmField var down_mbps: Int? = null
    }

    class RouteOptions : SingBoxOption() {
        @JvmField var rules: List<Rule>? = null

        @JvmField var rule_set: List<RuleSet>? = null

        @SerializedName("final")
        @JvmField
        var final_: String? = null

        @JvmField var find_process: Boolean? = null

        @JvmField var auto_detect_interface: Boolean? = null

        @JvmField var override_android_vpn: Boolean? = null

        @JvmField var default_domain_resolver: DomainResolveOptions? = null
    }

    open class Rule : SingBoxOption() {
        @JvmField var type: String? = null
    }

    class RuleSet : SingBoxOption() {
        @JvmField var type: String? = null

        @JvmField var tag: String? = null

        @JvmField var format: String? = null

        @JvmField var path: String? = null

        @JvmField var url: String? = null

        @JvmField var update_interval: String? = null
    }

    open class DNSRule : SingBoxOption()

    class OutboundTLSOptions : SingBoxOption() {
        @JvmField var enabled: Boolean? = null

        @JvmField var disable_sni: Boolean? = null

        @JvmField var server_name: String? = null

        @JvmField var insecure: Boolean? = null

        @JvmField var alpn: List<String>? = null

        @JvmField var certificate: String? = null

        @JvmField var certificate_sha256: List<String>? = null

        @JvmField var verify_certificate_by_name: List<String>? = null

        @JvmField var ech: OutboundECHOptions? = null

        @JvmField var utls: OutboundUTLSOptions? = null

        @JvmField var reality: OutboundRealityOptions? = null

        @JvmField var fragment: Boolean? = null
    }

    class OutboundECHOptions : SingBoxOption() {
        @JvmField var query_server_name: String? = null

        @JvmField var enabled: Boolean? = null

        @JvmField var config: List<String>? = null
    }

    class OutboundUTLSOptions : SingBoxOption() {
        @JvmField var enabled: Boolean? = null

        @JvmField var fingerprint: String? = null
    }

    class OutboundRealityOptions : SingBoxOption() {
        @JvmField var enabled: Boolean? = null

        @JvmField var public_key: String? = null

        @JvmField var short_id: String? = null
    }

    open class V2RayTransportOptions : SingBoxOption() {
        @JvmField var type: String? = null
    }

    class WireGuardPeer : SingBoxOption() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var public_key: String? = null

        @JvmField var pre_shared_key: String? = null

        @JvmField var allowed_ips: List<String>? = null

        @JvmField var persistent_keepalive_interval: Int? = null

        @JvmField var reserved: String? = null
    }

    class Inbound_TunOptions : Inbound() {
        @JvmField var interface_name: String? = null

        @JvmField var mtu: Int? = null

        @JvmField var address: List<String>? = null

        @JvmField var auto_route: Boolean? = null

        @JvmField var strict_route: Boolean? = null

        @JvmField var endpoint_independent_nat: Boolean? = null

        @JvmField var stack: String? = null
    }

    class Inbound_DirectOptions : Inbound() {
        @JvmField var listen: String? = null

        @JvmField var listen_port: Int? = null

        @JvmField var override_address: String? = null

        @JvmField var override_port: Int? = null
    }

    class Inbound_MixedOptions : Inbound() {
        @JvmField var listen: String? = null

        @JvmField var listen_port: Int? = null

        @JvmField var users: List<User>? = null
    }

    class Outbound_SocksOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var version: String? = null

        @JvmField var username: String? = null

        @JvmField var password: String? = null
    }

    class Outbound_HTTPOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var username: String? = null

        @JvmField var password: String? = null

        @JvmField var tls: OutboundTLSOptions? = null
    }

    class Outbound_ShadowsocksOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var method: String? = null

        @JvmField var password: String? = null

        @JvmField var plugin: String? = null

        @JvmField var plugin_opts: String? = null
    }

    class Outbound_VMessOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var uuid: String? = null

        @JvmField var security: String? = null

        @JvmField var alter_id: Int? = null

        @JvmField var tls: OutboundTLSOptions? = null

        @JvmField var packet_encoding: String? = null

        @JvmField var transport: V2RayTransportOptions? = null
    }

    class Outbound_TrojanOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var password: String? = null

        @JvmField var tls: OutboundTLSOptions? = null

        @JvmField var transport: V2RayTransportOptions? = null
    }

    class Outbound_WireGuardOptions : Outbound() {
        @JvmField var udp_fragment: Boolean? = null

        @JvmField var local_address: List<String>? = null

        @JvmField var private_key: String? = null

        @JvmField var peers: List<WireGuardPeer>? = null

        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var peer_public_key: String? = null

        @JvmField var pre_shared_key: String? = null

        @JvmField var reserved: String? = null

        @JvmField var mtu: Int? = null
    }

    class Outbound_AmneziaWGOptions : Outbound() {
        @JvmField var udp_fragment: Boolean? = null

        @JvmField var local_address: List<String>? = null

        @JvmField var private_key: String? = null

        @JvmField var peers: List<WireGuardPeer>? = null

        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var peer_public_key: String? = null

        @JvmField var pre_shared_key: String? = null

        @JvmField var reserved: String? = null

        @JvmField var mtu: Int? = null

        // AmneziaWG obfuscation parameters.
        @JvmField var jc: Int? = null

        @JvmField var jmin: Int? = null

        @JvmField var jmax: Int? = null

        @JvmField var s1: Int? = null

        @JvmField var s2: Int? = null

        @JvmField var s3: Int? = null

        @JvmField var s4: Int? = null

        @JvmField var h1: String? = null

        @JvmField var h2: String? = null

        @JvmField var h3: String? = null

        @JvmField var h4: String? = null

        @JvmField var i1: String? = null

        @JvmField var i2: String? = null

        @JvmField var i3: String? = null

        @JvmField var i4: String? = null

        @JvmField var i5: String? = null

        @JvmField var header_protection_key: String? = null

        @JvmField var content_padding_addition: String? = null

        @JvmField var rekey_after_time: String? = null

        @JvmField var rekey_timeout: String? = null

        @JvmField var reject_after_time: String? = null

        @JvmField var keepalive_timeout: String? = null

        @JvmField var max_handshake_attempts: String? = null

        @JvmField var random_trailers: Boolean? = null

        @JvmField var disable_cookies: Boolean? = null
    }

    // Endpoints share the outbound tag/type shape but live in the top-level "endpoints" array.
    open class Endpoint : Outbound()

    // NekoBox's own endpoint (libcore/nebula.go): Nebula's YAML config, with the CA, certificate and key inline.
    class Endpoint_NebulaOptions : Endpoint() {
        @JvmField var config: String? = null
    }

    class Endpoint_TailscaleOptions : Endpoint() {
        @JvmField var state_directory: String? = null

        @JvmField var auth_key: String? = null

        @JvmField var control_url: String? = null

        @JvmField var hostname: String? = null

        @JvmField var accept_routes: Boolean? = null

        @JvmField var exit_node: String? = null

        @JvmField var exit_node_allow_lan_access: Boolean? = null

        @JvmField var only_tcp_443: Boolean? = null

        @JvmField var amnezia_wg: AmneziaWGObfuscationOptions? = null
    }

    /** The AmneziaWG settings of a WireGuard device, as in the AmneziaWG outbound. */
    class AmneziaWGObfuscationOptions : SingBoxOption() {
        @JvmField var jc: Int? = null

        @JvmField var jmin: Int? = null

        @JvmField var jmax: Int? = null

        @JvmField var s1: Int? = null

        @JvmField var s2: Int? = null

        @JvmField var s3: Int? = null

        @JvmField var s4: Int? = null

        @JvmField var h1: String? = null

        @JvmField var h2: String? = null

        @JvmField var h3: String? = null

        @JvmField var h4: String? = null

        @JvmField var i1: String? = null

        @JvmField var i2: String? = null

        @JvmField var i3: String? = null

        @JvmField var i4: String? = null

        @JvmField var i5: String? = null

        @JvmField var header_protection_key: String? = null

        @JvmField var content_padding_addition: String? = null

        @JvmField var rekey_after_time: String? = null

        @JvmField var rekey_timeout: String? = null

        @JvmField var reject_after_time: String? = null

        @JvmField var keepalive_timeout: String? = null

        @JvmField var max_handshake_attempts: String? = null

        @JvmField var random_trailers: Boolean? = null

        @JvmField var disable_cookies: Boolean? = null
    }

    class Outbound_SSHOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var user: String? = null

        @JvmField var password: String? = null

        @JvmField var private_key: String? = null

        @JvmField var private_key_passphrase: String? = null

        @JvmField var host_key: List<String>? = null
    }

    class Outbound_ShadowTLSOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var version: Int? = null

        @JvmField var password: String? = null

        @JvmField var tls: OutboundTLSOptions? = null
    }

    class Outbound_ShadowsocksROptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var method: String? = null

        @JvmField var password: String? = null

        @JvmField var obfs: String? = null

        @JvmField var obfs_param: String? = null

        @JvmField var protocol: String? = null

        @JvmField var protocol_param: String? = null
    }

    class Outbound_VLESSOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var uuid: String? = null

        @JvmField var flow: String? = null

        @JvmField var encryption: String? = null

        @JvmField var tls: OutboundTLSOptions? = null

        @JvmField var transport: V2RayTransportOptions? = null

        @JvmField var packet_encoding: String? = null
    }

    class Outbound_TUICOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var uuid: String? = null

        @JvmField var password: String? = null

        @JvmField var congestion_control: String? = null

        @JvmField var udp_relay_mode: String? = null

        @JvmField var zero_rtt_handshake: Boolean? = null

        @JvmField var tls: OutboundTLSOptions? = null
    }

    class Outbound_JuicityOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var uuid: String? = null

        @JvmField var password: String? = null

        @JvmField var pin_cert_sha256: String? = null

        @JvmField var tls: OutboundTLSOptions? = null
    }

    // libcore/protocol/tailcat: dials only its sidecar's socket, so it takes no dial options.
    class Outbound_TailcatOptions : Outbound() {
        @JvmField var socket: String? = null

        @JvmField var dns_socket: String? = null

        @JvmField var dns_server: String? = null
    }

    class Outbound_Hysteria2Options : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var up_mbps: Int? = null

        @JvmField var down_mbps: Int? = null

        @JvmField var obfs: Hysteria2Obfs? = null

        @JvmField var password: String? = null

        @JvmField var tls: OutboundTLSOptions? = null

        @JvmField var server_ports: List<String>? = null

        @JvmField var hop_interval: String? = null
    }

    class Outbound_SelectorOptions : Outbound() {
        @JvmField var outbounds: List<String>? = null

        @SerializedName("default")
        @JvmField
        var default_: String? = null

        @JvmField var interrupt_exist_connections: Boolean? = null
    }

    class Outbound_URLTestOptions : Outbound() {
        @JvmField var outbounds: List<String>? = null

        @JvmField var url: String? = null
    }

    class Rule_DefaultOptions : Rule() {
        @JvmField var inbound: List<String>? = null

        @JvmField var ip_version: Int? = null

        @JvmField var network: List<String>? = null

        @JvmField var auth_user: List<String>? = null

        @JvmField var protocol: List<String>? = null

        @JvmField var domain: List<String>? = null

        @JvmField var domain_suffix: List<String>? = null

        @JvmField var domain_keyword: List<String>? = null

        @JvmField var domain_regex: List<String>? = null

        @JvmField var rule_set: List<String>? = null

        @JvmField var source_ip_is_private: Boolean? = null

        @JvmField var ip_is_private: Boolean? = null

        @JvmField var source_ip_cidr: List<String>? = null

        @JvmField var ip_cidr: List<String>? = null

        @JvmField var source_port: List<Int>? = null

        @JvmField var source_port_range: List<String>? = null

        @JvmField var port: List<Int>? = null

        @JvmField var port_range: List<String>? = null

        @JvmField var process_name: List<String>? = null

        @JvmField var process_path: List<String>? = null

        @JvmField var package_name: List<String>? = null

        @JvmField var user: List<String>? = null

        @JvmField var user_id: List<Int>? = null

        @JvmField var clash_mode: String? = null

        @JvmField var invert: Boolean? = null

        @JvmField var action: String? = null

        @JvmField var outbound: String? = null

        // action = "sniff"
        @JvmField var sniffer: List<String>? = null

        @JvmField var timeout: String? = null

        // Dial the sniffed domain instead of the address the client dialed (nyaakuza/sing-box fork).
        @JvmField var override_destination: Boolean? = null

        // action = "resolve"
        @JvmField var strategy: String? = null

        @JvmField var server: String? = null
    }

    class DNSRule_DefaultOptions : DNSRule() {
        @JvmField var inbound: List<String>? = null

        @JvmField var query_type: List<String>? = null

        @JvmField var domain: List<String>? = null

        @JvmField var domain_suffix: List<String>? = null

        @JvmField var domain_keyword: List<String>? = null

        @JvmField var domain_regex: List<String>? = null

        @JvmField var rule_set: List<String>? = null

        @JvmField var user_id: List<Int>? = null

        @JvmField var action: String? = null

        @JvmField var rcode: String? = null

        @JvmField var server: String? = null

        @JvmField var disable_cache: Boolean? = null
    }

    class V2RayTransportOptions_HTTPOptions : V2RayTransportOptions() {
        @JvmField var host: List<String>? = null

        @JvmField var path: String? = null

        @JvmField var method: String? = null
    }

    class V2RayTransportOptions_WebsocketOptions : V2RayTransportOptions() {
        @JvmField var path: String? = null

        @JvmField var headers: Map<String, String>? = null

        @JvmField var max_early_data: Int? = null

        @JvmField var early_data_header_name: String? = null
    }

    class V2RayTransportOptions_GRPCOptions : V2RayTransportOptions() {
        @JvmField var service_name: String? = null
    }

    class V2RayTransportOptions_HTTPUpgradeOptions : V2RayTransportOptions() {
        @JvmField var host: String? = null

        @JvmField var path: String? = null
    }

    class V2RayTransportOptions_XHTTPOptions : V2RayTransportOptions() {
        @JvmField var mode: String? = null

        @JvmField var host: String? = null

        @JvmField var path: String? = null

        // Advanced field from extra config
        @JvmField var download: JsonElement? = null

        @JvmField var xmux: JsonElement? = null

        @JvmField var headers: Map<String, String>? = null

        @JvmField var x_padding_bytes: JsonElement? = null

        @JvmField var no_grpc_header: JsonElement? = null

        @JvmField var no_sse_header: JsonElement? = null

        @JvmField var sc_max_each_post_bytes: JsonElement? = null

        @JvmField var sc_min_posts_interval_ms: JsonElement? = null

        @JvmField var sc_max_buffered_posts: JsonElement? = null

        @JvmField var sc_stream_up_server_secs: JsonElement? = null

        @JvmField var server_max_header_bytes: JsonElement? = null

        @JvmField var x_padding_obfs_mode: JsonElement? = null

        @JvmField var x_padding_key: JsonElement? = null

        @JvmField var x_padding_header: JsonElement? = null

        @JvmField var x_padding_placement: JsonElement? = null

        @JvmField var x_padding_method: JsonElement? = null

        @JvmField var uplink_http_method: JsonElement? = null

        @JvmField var session_placement: JsonElement? = null

        @JvmField var session_key: JsonElement? = null

        @JvmField var seq_placement: JsonElement? = null

        @JvmField var seq_key: JsonElement? = null

        @JvmField var uplink_data_placement: JsonElement? = null

        @JvmField var uplink_data_key: JsonElement? = null

        @JvmField var uplink_chunk_size: JsonElement? = null
    }

    class V2RayTransportOptions_KCPOptions : V2RayTransportOptions() {
        @JvmField var mtu: Int? = null

        @JvmField var tti: Int? = null

        @JvmField var uplink_capacity: Int? = null

        @JvmField var downlink_capacity: Int? = null

        @JvmField var congestion: Boolean? = null

        @JvmField var read_buffer_size: Int? = null

        @JvmField var write_buffer_size: Int? = null

        @JvmField var cwnd_multiplier: Int? = null

        @JvmField var header_type: String? = null

        @JvmField var seed: String? = null

        @JvmField var legacy: Boolean? = null
    }

    class Outbound_AnyTLSOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        @JvmField var tls: OutboundTLSOptions? = null

        @JvmField var password: String? = null
    }

    class Outbound_SnellOptions : Outbound() {
        @JvmField var server: String? = null

        @JvmField var server_port: Int? = null

        // Snell specific options
        @JvmField var psk: String? = null

        @JvmField var version: Int? = null

        @JvmField var network: String? = null

        @JvmField var obfs_mode: String? = null

        @JvmField var obfs_host: String? = null

        @JvmField var reuse: Boolean? = null
    }
}
