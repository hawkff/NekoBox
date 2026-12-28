package xyz.nekobyte.nekobox.fmt

import androidx.annotation.StringRes
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.fmt.v2ray.XhttpExtraConverter
import xyz.nekobyte.nekobox.fmt.v2ray.normalizedCertificateNames
import xyz.nekobyte.nekobox.fmt.v2ray.normalizedCertificatePins
import xyz.nekobyte.nekobox.group.UnsupportedEntryException
import xyz.nekobyte.nekobox.ktx.app
import java.net.InetAddress
import java.net.URI
import java.util.Base64

/** Validate one outbound without importing Xray routing, DNS, or socket settings. */
internal object NativeXray {
    fun convert(text: String): String = validated {
        val root = parse(text)
        root.takeString("remarks")
        val outbound = if (root.has("outbounds")) root.takeSingle("outbounds").also { root.done() } else root
        convertOutbound(outbound).toString()
    }

    fun problem(text: String): String? = try {
        convert(text)
        null
    } catch (e: IllegalArgumentException) {
        (e as? UnsupportedEntryException)?.message ?: app.getString(R.string.native_xray_invalid)
    }

    // Only mask resource IDs may cross the validation boundary, not messages from other parsers.
    private class MaskFailure(@StringRes val reason: Int) : Exception()

    private inline fun <T> checkMask(@StringRes reason: Int, block: () -> T): T = try {
        block()
    } catch (e: MaskFailure) {
        throw e
    } catch (_: Exception) {
        throw MaskFailure(reason)
    }

    private inline fun <T> validated(block: () -> T): T = try {
        block()
    } catch (e: MaskFailure) {
        throw UnsupportedEntryException(app.getString(e.reason))
    } catch (_: Exception) {
        // Parser exceptions can contain the input, including credentials.
        throw IllegalArgumentException(app.getString(R.string.native_xray_invalid))
    }

    // Android's JSONObject(String) accepts duplicate keys (including security settings) and trailing input.
    private fun parse(text: String, inMask: Boolean = false): JSONObject {
        require(text.length <= 1_048_576)
        return JsonReader(text.reader()).use { reader ->
            reader.strictness = Strictness.STRICT
            val value = reader.value(0, inMask) as JSONObject
            require(reader.peek() == JsonToken.END_DOCUMENT)
            value
        }
    }

    private fun JsonReader.value(depth: Int, inMask: Boolean = false): Any {
        // A TCP header item under outbounds → XHTTP extra → downloadSettings reaches depth 14.
        require(depth <= 14)
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().also { obj ->
                beginObject()
                while (hasNext()) {
                    val name = nextName()
                    if (inMask && name.lowercase() in unsafeMaskOptions) throw MaskFailure(R.string.xray_mask_unsafe)
                    if (name == "finalmask" || name == "finalMask") {
                        checkMask(R.string.xray_mask_settings) {
                            require(!obj.has(name))
                            obj.put(name, value(depth + 1, inMask = true))
                        }
                    } else {
                        require(!obj.has(name))
                        obj.put(name, value(depth + 1, inMask))
                    }
                }
                endObject()
            }

            JsonToken.BEGIN_ARRAY -> JSONArray().also { array ->
                beginArray()
                while (hasNext()) array.put(value(depth + 1, inMask))
                endArray()
            }

            JsonToken.STRING -> nextString().also { require(it.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(it)) }

            JsonToken.NUMBER -> nextString().toInt()

            JsonToken.BOOLEAN -> nextBoolean()

            else -> error("Invalid value")
        }
    }

    // Reject fields left over after consuming an object, or validate every key before forwarding it.
    private fun JSONObject.done() = require(length() == 0)
    private fun JSONObject.takeString(key: String) = (remove(key) as String?).orEmpty()
    private fun JSONObject.required(key: String) = takeString(key).also { require(it.isNotBlank()) }
    private fun JSONObject.takeObject(key: String) = remove(key) as JSONObject? ?: JSONObject()

    private fun JSONArray.singleItem(): Any {
        require(length() == 1)
        return get(0)
    }

    private fun JSONObject.takeSingle(key: String) = (remove(key) as JSONArray).singleItem() as JSONObject
    private fun JSONObject.takePort() = (remove("port") as Int).also { require(it in 1..65535) }
    private fun JSONObject.takeStrings(key: String): List<String> = when (val value = remove(key)) {
        null -> emptyList()
        is JSONArray -> List(value.length()) { value.get(it) as String }
        else -> (value as String).split(',')
    }.also { values -> require(values.none { it.isBlank() }) }

    private fun host(value: String): String {
        require(value.length in 1..255 && value == value.trim())
        val name = value.removeSurrounding("[", "]")
        require('[' !in name && ']' !in name)
        parseHostsAddress(name)?.let { return it }
        require(name == value && !name.all { it.isDigit() || it == '.' })
        return requireNotNull(parseHostsDomain(name))
    }

    private fun JSONObject.takeNetwork() = when (val name = takeString(if (has("method")) "method" else "network").lowercase()) {
        "", "raw" -> "tcp"
        "splithttp" -> "xhttp"
        "websocket" -> "ws"
        "mkcp" -> "kcp"
        else -> name
    }

    private fun convertOutbound(input: JSONObject): JSONObject {
        val protocol = input.required("protocol")
        require(protocol in setOf("vless", "vmess", "trojan"))
        input.takeString("tag")
        val settings = input.takeObject("settings")
        val stream = input.takeObject("streamSettings")
        val network = stream.takeNetwork()
        if (input.has("mux")) {
            val mux = input.takeObject("mux")
            require(network != "xdrive" && mux.remove("enabled") == false)
            mux.done()
        }
        input.done()
        val mux = if (protocol != "trojan" && network != "xdrive" && settings.has("multiplex")) {
            multiplex(settings.takeObject("multiplex"), xdrive = false)
        } else {
            null
        }
        val key = if (protocol == "trojan") "servers" else "vnext"
        val server = if (settings.has(key)) settings.takeSingle(key).also { settings.done() } else settings
        val result = JSONObject().put("type", "xray-$protocol")
            .put("server", host(server.required("address")))
            .put("server_port", server.takePort())
        val user = if (server !== settings && protocol != "trojan") server.takeSingle("users").also { server.done() } else server
        user.takeString("email")
        require((user.remove("level") ?: 0) == 0)
        if (protocol == "trojan") {
            result.put("password", user.required("password"))
        } else {
            val id = user.required("id")
            require(id.toByteArray().size <= 30 || id.matches(Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")))
            result.put("uuid", id)
        }
        if (network == "xdrive") {
            require(protocol == "vless")
            return xdrive(result, user, stream)
        }
        if (protocol == "vmess") {
            require((user.remove("alterId") ?: 0) == 0)
            val cipher = user.takeString("security").ifEmpty { "auto" }
            require(cipher in setOf("auto", "aes-128-gcm", "chacha20-poly1305"))
            result.put("security", cipher)
        }
        if (protocol == "vless") {
            val encryption = user.takeString("encryption")
            if (encryption.isNotEmpty() && encryption != "none") result.put("encryption", vlessEncryption(encryption))
            val flow = user.takeString("flow")
            if (flow.isNotEmpty()) {
                require(flow == "xtls-rprx-vision" || flow == "xtls-rprx-vision-udp443")
                result.put("flow", flow)
            }
        }
        if (mux != null) {
            require(!result.has("flow") || mux.optInt("maxInnerConns") == 0)
            result.put("xray_multiplex", mux)
        }
        user.done()
        val normalized = normalizeStream(stream, network, result.has("flow"), result.getString("server"))
        if (normalized.needsSingBoxTransport()) applySingBoxStream(result, normalized) else result.put("xray_stream", normalized)
        return result
    }

    fun validateEncryption(value: String) = validated {
        require(value.length <= 1_048_576)
        vlessEncryption(value)
    }

    private fun vlessEncryption(encryption: String): String {
        val parts = encryption.split('.')
        require(parts.size >= 4 && parts[0] == "mlkem768x25519plus" && parts[1] in setOf("native", "xorpub", "random") && parts[2] in setOf("0rtt", "1rtt"))
        // Xray sleeps between writes even after cancellation. Bound the total delay per handshake.
        val padding = parts.drop(3).takeWhile { it.length < 20 }
        require(padding.size <= 32)
        var delay = 0
        padding.forEachIndexed { index, field ->
            val triplet = field.split('-').map { it.toInt() }
            require(triplet.size == 3 && triplet[0] in 0..100 && triplet[1] in 0..65553 && triplet[2] in 0..65553)
            if (index % 2 == 1) delay += maxOf(triplet[1], triplet[2])
        }
        require(delay <= 2_000)
        val keys = parts.drop(3 + padding.size)
        require(keys.isNotEmpty() && keys.all { '=' !in it && Base64.getUrlDecoder().decode(it).size in setOf(32, 1184) })
        return encryption
    }

    private fun multiplex(mux: JSONObject, xdrive: Boolean): JSONObject {
        for (key in mux.keys()) {
            val value = mux.get(key)
            when (key) {
                "maxInnerConns", "xudpMaxInnerConns" -> require(value is Int && value in 0..32767)
                "maxReuseTimes", "xudpMaxReuseTimes" -> require(value is Int && value >= 0)
                "xudpProxyUDP443" -> require(value == "allow" || value == "reject" || (!xdrive && value == "skip"))
                else -> error("Unsupported multiplex option")
            }
        }
        require(mux.optInt("maxInnerConns") > 0 || mux.optInt("xudpMaxInnerConns") > 0)
        return mux
    }

    // XDRIVE owns verified HTTPS to its storage. The adapter has no custom TLS or alternate dial path.
    private fun xdrive(result: JSONObject, user: JSONObject, stream: JSONObject): JSONObject {
        require(user.takeString("flow").isEmpty())
        result.put("type", "xray-xdrive").put("encryption", vlessEncryption(user.required("encryption")))
        if (user.has("multiplex")) result.put("multiplex", multiplex(user.takeObject("multiplex"), xdrive = true))
        user.done()
        when (stream.takeString("security")) {
            "", "none" -> Unit

            "tls" -> stream.takeObject("tlsSettings").apply {
                require((remove("allowInsecure") ?: false) == false && takeString("fingerprint") in setOf("", "chrome"))
                done()
            }

            else -> error("Unsupported XDRIVE security")
        }
        if (stream.has("finalMask") || stream.has("finalmask")) throw MaskFailure(R.string.xray_mask_incompatible)
        val drive = stream.takeObject("xdriveSettings")
        stream.done()
        validateStorage(drive)
        return result.put("xdrive", drive)
    }

    private fun validateStorage(drive: JSONObject) {
        val credentials = drive.getJSONArray("secrets")
        require(credentials.length() in 2..3 && (0 until credentials.length()).all { (credentials.get(it) as String).isNotBlank() })
        val folder = drive.get("remoteFolder") as String
        require(folder.isNotBlank() && '\\' !in folder && folder.removeSuffix("/").split('/').none { it in setOf("", ".", "..") })
        when (drive.get("service")) {
            "google-drive", "Google Drive" -> require(credentials.length() == 3 && !drive.has("s3") && folder.matches(Regex("[A-Za-z0-9_-]+")))

            "s3" -> {
                val s3 = drive.getJSONObject("s3")
                require(s3.keys().asSequence().all { it in setOf("endpoint", "bucket", "region", "pathStyle") })
                val endpoint = URI(s3.get("endpoint") as String)
                require(endpoint.scheme == "https" && endpoint.host != null && endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null)
                require(endpoint.port == -1 || endpoint.port in 1..65535)
                val bucket = s3.get("bucket") as String
                require(bucket.isNotBlank() && bucket != "." && bucket != ".." && '/' !in bucket && '\\' !in bucket)
                require(!s3.has("pathStyle") || s3.get("pathStyle") is Boolean)
                if (!s3.optBoolean("pathStyle", true)) require(parseHostsAddress(endpoint.host) == null && parseHostsDomain(bucket) == bucket && '_' !in bucket)
                require((s3.opt("region") as String?).orEmpty().none { it in "/, " } && credentials.getString(0).none { it in "/, " })
            }

            else -> error("Unsupported XDRIVE service")
        }
        for (key in drive.keys()) {
            val value = drive.get(key)
            when (key) {
                "service", "remoteFolder", "secrets", "s3" -> Unit
                "segmentBytes" -> require(value is Int && value in 0..16_777_216)
                "concurrency" -> require(value is Int && value in 0..256)
                "flushIntervalMs", "pollIntervalMs", "maxPollIntervalMs", "sessionTtlSeconds", "eagerWindowMs", "holeTimeoutMs" -> require(value is Int && value >= 0)
                "xmux" -> validateXmux(value as JSONObject, xdrive = true)
                else -> error("Unsupported XDRIVE option")
            }
        }
    }

    private fun validateXmux(mux: JSONObject, xdrive: Boolean) {
        var limits = 0
        for (key in mux.keys()) {
            val value = mux.get(key)
            when (key) {
                "maxConcurrency", "maxConnections" -> {
                    val max = range(value).last
                    if (key == "maxConnections") require(max <= 64)
                    if (max > 0) limits++
                }

                "cMaxReuseTimes" -> require(range(value).last == 0 || xdrive)

                "hMaxRequestTimes", "hMaxReusableSecs" -> range(value)

                "hKeepAlivePeriod" -> require(value is Int && (value >= 0 || (!xdrive && value == -1)))

                else -> error("Unsupported HTTP multiplex option")
            }
        }
        require(limits <= 1)
    }

    private fun range(value: Any): IntRange {
        require(value is Int || (value is String && value.all { it in '0'..'9' || it == '-' }))
        val parts = value.toString().split('-', limit = 3).map { it.toInt() }
        require(parts.size in 1..2 && parts.first() >= 0 && parts.first() <= parts.last())
        return parts.first()..parts.last()
    }

    fun streamSettings(stream: JSONObject, vision: Boolean): JSONObject = validated {
        val copy = parse(stream.toString())
        normalizeStream(copy, copy.takeNetwork(), vision, null).also { require(!it.needsSingBoxTransport()) }
    }

    // The protected sing-box transport still handles KCP, inline ECH, and custom ALPN.
    private fun JSONObject.needsSingBoxTransport(): Boolean {
        val network = getString("network")
        if (network == "kcp") return true
        val tls = optJSONObject("tlsSettings") ?: return false
        if (tls.has("echConfigList")) return true
        val alpn = tls.optJSONArray("alpn") ?: return false
        return when (List(alpn.length(), alpn::getString)) {
            listOf("h2", "http/1.1"), listOf("h2") -> false
            listOf("h3") -> network != "xhttp"
            listOf("http/1.1") -> network != "tcp" && network != "ws" && network != "httpupgrade"
            else -> true
        }
    }

    // Only the sing-box transport can enforce h2-only ALPN. Validate both legs before importing a standard profile.
    fun validateH2Split(stream: JSONObject) = validated {
        val copy = parse(stream.toString())
        normalizeStream(copy, copy.takeNetwork(), false, null, legacyH2 = true)
    }

    private fun normalizeStream(stream: JSONObject, network: String, vision: Boolean, server: String?, download: Boolean = false, legacyH2: Boolean = false): JSONObject {
        val security = stream.takeString("security").ifEmpty { "none" }
        if (vision) require(network == "tcp" && security in setOf("tls", "reality"))
        val result = JSONObject().put("network", network).put("security", security)
        when (security) {
            "none" -> Unit

            "tls" -> result.put("tlsSettings", tls(stream.takeObject("tlsSettings"), vision, network, legacyH2))

            "reality" -> {
                require(network in setOf("tcp", "grpc", "xhttp"))
                result.put("realitySettings", reality(stream.takeObject("realitySettings"), server))
            }

            else -> error("Unsupported security")
        }
        val transportKey = when {
            network == "tcp" && stream.has("rawSettings") -> "rawSettings"
            network == "xhttp" && stream.has("splithttpSettings") -> "splithttpSettings"
            else -> "${network}Settings"
        }
        val options = stream.takeObject(transportKey)
        when (network) {
            "tcp" -> {
                options.takeObject("header").apply {
                    require(takeString("type") in setOf("", "none"))
                    done()
                }
                require((options.remove("acceptProxyProtocol") ?: false) == false)
                options.done()
            }

            "grpc" -> validateGrpc(options)

            "ws", "httpupgrade" -> validateHttp(options, network == "ws")

            "xhttp" -> validateXhttp(options, result, download, legacyH2)

            "kcp" -> Unit

            else -> error("Unsupported transport")
        }
        val maskKey = if (stream.has("finalMask")) "finalMask" else "finalmask"
        if (stream.has(maskKey)) {
            checkMask(R.string.xray_mask_settings) {
                if (legacyH2 || result.needsSingBoxTransport()) throw MaskFailure(R.string.xray_mask_incompatible)
                val http3 = network == "xhttp" && result.optJSONObject("tlsSettings")?.optJSONArray("alpn")?.opt(0) == "h3"
                val mask = stream.takeObject(maskKey)
                require(!stream.has("finalmask"))
                validateFinalMask(mask, http3, vision)
                result.put("finalmask", mask)
            }
        }
        stream.done()
        if (options.length() > 0) result.put("${network}Settings", options)
        return result
    }

    private fun tlsBase(options: JSONObject, modern: Boolean, standardTls: Boolean = false): JSONObject {
        val tls = JSONObject()
        val name = options.takeString("serverName")
        if (name.isNotEmpty()) tls.put("serverName", certificateName(name))
        val requested = options.takeString("fingerprint").lowercase()
        if (standardTls) {
            require(requested.isEmpty())
            return tls
        }
        // Xray's GetFingerprint selects Chrome for both omitted and explicitly empty values.
        val fingerprint = requested.ifEmpty { "chrome" }
        require(
            fingerprint in setOf("chrome", "firefox", "safari", "random", "hellofirefox_148", "hellochrome_131", "hellochrome_133", "hellochrome_155", "hellosafari_26_3") ||
                (!modern && fingerprint in setOf("ios", "android", "edge", "360", "qq", "randomized", "randomizednoalpn")),
        )
        return tls.put("fingerprint", fingerprint)
    }

    private fun certificateName(name: String) = host(name).also { require(it != "frommitm") }

    private fun reality(options: JSONObject, server: String?): JSONObject {
        val tls = tlsBase(options, modern = true)
        val name = tls.optString("serverName").ifEmpty { server.orEmpty() }
        require(validEchName(name))
        tls.put("serverName", name)
        val key = options.required(if (options.has("password")) "password" else "publicKey")
        require(key.length == 43 && Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(key)) == key)
        val shortId = options.takeString("shortId")
        require(shortId.matches(Regex("([0-9a-fA-F]{2}){0,8}")))
        val spider = options.takeString("spiderX")
        if (spider.isNotEmpty()) {
            val uri = URI(spider)
            require(spider.startsWith('/') && !spider.startsWith("//") && uri.rawQuery == null && uri.rawFragment == null)
            tls.put("spiderX", spider)
        }
        val verify = options.takeString("mldsa65Verify")
        if (verify.isNotEmpty()) {
            require('=' !in verify && Base64.getUrlDecoder().decode(verify).size == 1952)
            tls.put("mldsa65Verify", verify)
        }
        require((options.remove("show") ?: false) == false)
        options.done()
        return tls.put("publicKey", key).put("shortId", shortId)
    }

    private fun tls(options: JSONObject, vision: Boolean, network: String, legacyH2: Boolean): JSONObject {
        require((options.remove("allowInsecure") ?: false) == false)
        val alpn = options.takeStrings("alpn")
        val http3 = network == "xhttp" && "h3" in alpn
        if (http3) require(alpn.size == 1)
        // The native XHTTP dialer can negotiate HTTP/1.1 despite an h2-only list.
        require(legacyH2 || network != "xhttp" || alpn != listOf("h2"))
        val standardTls = network == "kcp" || http3
        val tls = tlsBase(options, vision, standardTls)
        if (alpn.isNotEmpty()) {
            require(alpn.all { it.length <= 255 && it.all { c -> c in '!'..'~' && c != ',' } && !it.startsWith("fromMitm", true) })
            if (network == "ws" || network == "httpupgrade") require(alpn == listOf("http/1.1"))
            tls.put("alpn", JSONArray(alpn))
        }
        val pins = normalizedCertificatePins(options.takeStrings("pinnedPeerCertSha256").joinToString(","))
        if (pins.isNotEmpty()) tls.put("pinnedPeerCertSha256", pins)
        val nameKey = if (options.has("verifyPeerCertInNames")) "verifyPeerCertInNames" else "verifyPeerCertByName"
        val names = normalizedCertificateNames(options.takeStrings(nameKey).joinToString(","))
        if (names.isNotEmpty()) tls.put("verifyPeerCertByName", names.split(',').joinToString(",", transform = ::certificateName))
        val ech = options.takeString("echConfigList")
        if (ech.isNotEmpty()) tls.put("echConfigList", canonicalEchConfig(ech))
        if (network == "tcp") {
            for (key in listOf("minVersion", "maxVersion")) {
                val version = options.takeString(key)
                if (version.isEmpty()) continue
                require(version == "1.3" || (!vision && version == "1.2"))
                tls.put(key, version)
            }
            require(tls.optString("minVersion") != "1.3" || tls.optString("maxVersion") != "1.2")
        }
        options.done()
        return tls
    }

    private fun validateGrpc(options: JSONObject) {
        for (key in options.keys()) {
            val value = options.get(key)
            when (key) {
                "serviceName" -> require(value is String && !value.endsWith('/'))
                "authority" -> require(validAuthority(value as String))
                "user_agent" -> require(value is String)
                "multiMode", "permit_without_stream" -> require(value is Boolean)
                "idle_timeout", "health_check_timeout", "initial_windows_size" -> require(value is Int && value >= 0)
                else -> error("Unsupported gRPC option")
            }
        }
    }

    fun validAuthority(value: String): Boolean {
        if (value.isEmpty()) return true
        // URI reports -1 for both an omitted port and an empty port.
        if (value.endsWith(':')) return false
        val uri = runCatching { URI("https://$value") }.getOrNull() ?: return false
        return uri.rawAuthority == value && uri.host != null && uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)
    }

    private fun JSONObject.validHeaders(allowHost: Boolean) {
        val names = mutableSetOf<String>()
        for (key in keys()) {
            require(key.matches(Regex("[A-Za-z0-9-]+")) && names.add(key.lowercase()))
            require((allowHost || !key.equals("Host", true)) && get(key) is String)
        }
    }

    private fun validateHttp(options: JSONObject, websocket: Boolean) {
        require((options.remove("acceptProxyProtocol") ?: false) == false)
        val headers = options.takeObject("headers")
        headers.validHeaders(websocket)
        val hostKey = headers.keys().asSequence().firstOrNull { it.equals("Host", true) }
        if (hostKey != null) {
            require(options.takeString("host").isEmpty())
            options.put("host", headers.required(hostKey))
        }
        for (key in options.keys()) {
            val value = options.get(key)
            when (key) {
                "host" -> require(validAuthority(value as String))

                "path" -> {
                    require(value is String && "&ed=" !in value)
                    val uri = URI(value)
                    require(!uri.isAbsolute && uri.rawAuthority == null && uri.rawFragment == null)
                    if (uri.rawQuery != uri.query) require(uri.query.orEmpty().split('&').none { it.startsWith("ed=") })
                    if ("?ed=" in value) require(value.substringAfter("?ed=").toInt() in 1..65535)
                }

                "heartbeatPeriod" -> require(websocket && value is Int && value >= 0)

                else -> error("Unsupported HTTP option")
            }
        }
        if (headers.length() != 0) options.put("headers", headers)
    }

    private fun validateXhttp(options: JSONObject, stream: JSONObject, download: Boolean, legacyH2: Boolean) {
        val mode = options.takeString("mode").ifEmpty { "auto" }
        require(mode in setOf("auto", "packet-up", "stream-up", "stream-one"))
        val path = options.takeString("path").ifEmpty { "/" }
        require("://" !in path.substringBefore('?'))
        val authority = options.takeString("host")
        require(validAuthority(authority))
        val extra = if (options.has("extra")) options.takeObject("extra").also { options.done() } else options
        val downstream = extra.remove("downloadSettings") as JSONObject?
        if (download || downstream != null) {
            require(mode != "stream-one" && stream.getString("security") in setOf("tls", "reality") && !stream.needsSingBoxTransport())
        }
        for (key in extra.keys()) {
            val value = extra.get(key)
            when (key) {
                "headers" -> (value as JSONObject).validHeaders(false)
                "noGRPCHeader", "noSSEHeader", "xPaddingObfsMode" -> require(value is Boolean)
                "xPaddingPlacement" -> require(value is String && value in setOf("cookie", "header", "query", "queryInHeader"))
                "xPaddingMethod" -> require(value == "repeat-x" || value == "tokenish")
                "sessionIDPlacement", "seqPlacement" -> require(value is String && value in setOf("path", "cookie", "header", "query"))
                "uplinkDataPlacement" -> require(value == "auto" || value == "body" || (mode == "packet-up" && (value == "cookie" || value == "header")))
                "uplinkHTTPMethod" -> require(value is String && value.matches(Regex("[a-zA-Z]+")) && (mode == "packet-up" || !value.equals("GET", true)))
                "xPaddingKey", "xPaddingHeader", "sessionIDKey", "seqKey", "uplinkDataKey" -> require(value is String && value.length <= 128 && value.matches(Regex("[A-Za-z0-9_.-]+")))
                "xPaddingBytes" -> requireRange(value, 1..65536)
                "scMaxEachPostBytes", "uplinkChunkSize" -> requireRange(value, 1..16_777_216)
                "scMinPostsIntervalMs" -> requireRange(value, 1..60000)
                "scStreamUpServerSecs" -> require(range(value).first > 0)
                "scMaxBufferedPosts", "serverMaxHeaderBytes" -> require(value is Int && value >= 0)
                "sessionIDTable" -> require(value is String && value.length in 1..256 && value.all { it in '!'..'~' })
                "sessionIDLength" -> requireRange(value, 1..256)
                "xmux" -> validateXmux(value as JSONObject, xdrive = false)
                else -> error("Unsupported XHTTP option")
            }
        }
        // Header and cookie uploads repeat the key for every encoded chunk.
        if (extra.optString("uplinkDataPlacement") in setOf("header", "cookie")) {
            val maxPost = extra.opt("scMaxEachPostBytes")?.let { range(it).last } ?: 6144
            val minChunk = extra.opt("uplinkChunkSize")?.let { maxOf(64, range(it).first) } ?: 2048
            require(maxPost <= 48 * 1024 && (maxPost * 4 + 2) / 3 <= 128L * minChunk)
            if (!extra.has("scMaxEachPostBytes")) extra.put("scMaxEachPostBytes", maxPost)
        }
        require(extra.has("sessionIDLength") == extra.has("sessionIDTable"))
        if (legacyH2) {
            require(!extra.has("sessionIDLength") && stream.getString("security") == "tls")
            if (download) require(stream.getJSONObject("tlsSettings").keys().asSequence().all { it in setOf("serverName", "alpn", "fingerprint") })
        }
        if (downstream != null) {
            require(!download)
            val address = host(downstream.required("address"))
            parseHostsAddress(address)?.let { require(!InetAddress.getByName(it).isAnyLocalAddress) }
            val port = downstream.takePort()
            require(downstream.takeNetwork() == "xhttp")
            val normalized = normalizeStream(downstream, "xhttp", vision = false, server = address, download = true, legacyH2 = legacyH2)
            extra.put("downloadSettings", normalized.put("address", address).put("port", port))
        }
        if (extra !== options) options.put("extra", extra)
        options.put("mode", mode).put("path", path)
        if (authority.isNotEmpty()) options.put("host", authority)
    }

    private fun requireRange(value: Any, limits: IntRange) {
        val range = range(value)
        require(range.first in limits && range.last in limits)
    }

    private val unsafeMaskOptions = setOf(
        "script", "scripts", "lua", "hook", "hooks", "readhook", "writehook", "file", "filename", "filepath", "scriptfile",
    )

    // Share links and older panel formats must not discard unsafe fields during conversion.
    fun parseMask(text: String) = validated {
        checkMask(R.string.xray_mask_settings) { parse(text, inMask = true) }
    }

    fun validateFragmentLink(text: String) {
        val mask = parseMask(text)
        validated {
            checkMask(R.string.xray_mask_settings) {
                validateFinalMask(mask, http3 = mask.has("udp"), vision = false)
                val entry = mask.optJSONArray("tcp")?.optJSONObject(0)
                if (entry?.optString("type") != "fragment" || !entry.getJSONObject("settings").optString("packets").equals("tlshello", true)) {
                    throw MaskFailure(R.string.xray_mask_link)
                }
            }
        }
    }

    private fun validateFinalMask(mask: JSONObject, http3: Boolean, vision: Boolean) {
        require(mask.length() == 1)
        if (mask.has(if (http3) "tcp" else "udp")) throw MaskFailure(R.string.xray_mask_incompatible)
        val entry = mask.getJSONArray(if (http3) "udp" else "tcp").singleItem() as JSONObject
        val type = entry.get("type") as String
        if (type.lowercase() in unsafeMaskOptions) throw MaskFailure(R.string.xray_mask_unsafe)
        fun requiredSettings(): JSONObject {
            require(entry.length() == 2)
            return entry.getJSONObject("settings")
        }
        when (type) {
            "fragment" -> {
                if (http3) throw MaskFailure(R.string.xray_mask_incompatible)
                validateFragment(requiredSettings())
            }

            "salamander" -> {
                if (!http3) throw MaskFailure(R.string.xray_mask_incompatible)
                val settings = requiredSettings()
                val password = settings.get("password")
                require(password is String && password.length in 4..128 && password.all { it in ' '..'~' })
                if (settings.has("packetSize")) {
                    require(settings.length() == 2)
                    val size = settings.get("packetSize")
                    val bounds = range(size)
                    require(size is Int || size == "${bounds.first}-${bounds.last}")
                    require(bounds.first >= 512 && bounds.last <= 1400)
                } else {
                    require(settings.length() == 1)
                }
            }

            "header-custom" -> {
                if (vision) throw MaskFailure(R.string.xray_mask_incompatible)
                validateFixedHeader(requiredSettings(), http3)
            }

            else -> throw MaskFailure(R.string.xray_mask_unsupported)
        }
    }

    private fun validateFixedHeader(settings: JSONObject, http3: Boolean) = checkMask(R.string.xray_mask_header_structure) {
        if (http3 && settings.has("mode")) {
            require(settings.length() == 3 && settings.get("mode") == "prefix")
        } else {
            require(settings.length() == 2)
        }
        for (direction in listOf("client", "server")) {
            val sequence = if (http3) settings.getJSONArray(direction) else settings.getJSONArray("${direction}s").singleItem() as JSONArray
            val item = sequence.singleItem() as JSONObject
            require(item.length() == 2)
            val type = item.get("type") as String
            if (type.lowercase() in unsafeMaskOptions) throw MaskFailure(R.string.xray_mask_unsafe)
            validatePacket(type, item.get("packet") as String)
        }
    }

    private fun validatePacket(type: String, packet: String) = checkMask(R.string.xray_mask_header_type) {
        if (packet.isEmpty()) throw MaskFailure(R.string.xray_mask_header_size)
        when (type) {
            "str" -> {
                if (packet.length > 64) throw MaskFailure(R.string.xray_mask_header_size)
                require(packet.all { it in ' '..'~' })
            }

            "hex" -> {
                if (packet.length > 128) throw MaskFailure(R.string.xray_mask_header_size)
                require(packet.length % 2 == 0 && packet.matches(Regex("[0-9a-fA-F]+")))
            }

            "base64" -> {
                if (packet.length > 88) throw MaskFailure(R.string.xray_mask_header_size)
                val bytes = Base64.getDecoder().decode(packet)
                if (bytes.size !in 1..64) throw MaskFailure(R.string.xray_mask_header_size)
                require(Base64.getEncoder().encodeToString(bytes) == packet)
            }

            else -> throw MaskFailure(R.string.xray_mask_header_type)
        }
    }

    private fun validateFragment(settings: JSONObject) {
        require(settings.has("length") != settings.has("lengths") && !(settings.has("delay") && settings.has("delays")))
        fun delay(value: Any) = range(value).last.also { require(it <= 1000) }
        var delays = listOf(0)
        var maxSplit = 0
        for (key in settings.keys()) {
            val value = settings.get(key)
            when (key) {
                "packets" -> require(value is String && (value.isEmpty() || value.equals("tlshello", true) || range(value).first > 0))

                "length" -> requireRange(value, 1..65536)

                "delay" -> delays = listOf(delay(value))

                "maxSplit" -> {
                    val splits = range(value)
                    require(splits.first > 0 || splits.last == 0)
                    if (splits.last > 4096) throw MaskFailure(R.string.xray_mask_budget)
                    maxSplit = splits.last
                }

                "lengths", "delays" -> {
                    require(value is JSONArray && value.length() in 1..256)
                    if (key == "delays") {
                        delays = List(value.length()) { delay(value.get(it)) }
                    } else {
                        for (i in 0 until value.length()) requireRange(value.get(i), 1..65536)
                    }
                }

                else -> error("Unsupported fragment option")
            }
        }
        // Xray repeats the last delay. With no explicit split limit the core checks the actual write.
        if ((0 until maxSplit).sumOf { delays[minOf(it, delays.lastIndex)] } > 5000) throw MaskFailure(R.string.xray_mask_budget)
    }

    // Keep protected UDP and existing verification options only where the transport maps losslessly.
    private fun applySingBoxStream(result: JSONObject, stream: JSONObject) {
        require(!result.has("flow") && !stream.has("finalmask"))
        stream.optJSONObject("tlsSettings")?.let { options ->
            val tls = JSONObject().put("enabled", true)
            options.remove("serverName")?.let { tls.put("server_name", it) }
            options.remove("alpn")?.let { tls.put("alpn", it) }
            options.remove("fingerprint")?.let {
                require(it is String && it in setOf("chrome", "firefox", "safari", "random", "ios", "android", "edge", "360", "qq", "randomized"))
                tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
            }
            options.remove("pinnedPeerCertSha256")?.let { tls.put("certificate_sha256", JSONArray((it as String).split(','))) }
            options.remove("verifyPeerCertByName")?.let { tls.put("verify_certificate_by_name", JSONArray((it as String).split(','))) }
            options.remove("echConfigList")?.let { tls.put("ech", JSONObject().put("enabled", true).put("config", JSONArray(echPem(it as String)))) }
            options.done()
            result.put("tls", tls)
        }
        val network = stream.getString("network")
        val options = stream.takeObject("${network}Settings")
        val transport = JSONObject().put("type", network)
        when (network) {
            "tcp" -> return

            "kcp" -> {
                options.remove("mtu")?.let {
                    require(it is Int && it in 576..1460)
                    transport.put("mtu", it)
                }
                options.remove("tti")?.let {
                    require(it is Int && it in 10..100)
                    transport.put("tti", it)
                }
            }

            "grpc" -> {
                require(options.takeString("authority").isEmpty() && (options.remove("multiMode") ?: false) == false)
                val service = options.takeString("serviceName")
                require(!service.startsWith('/'))
                transport.put("service_name", service)
            }

            "ws", "httpupgrade" -> {
                val headers = options.takeObject("headers")
                val host = options.takeString("host")
                if (network == "ws") {
                    val name = host.ifEmpty { result.getJSONObject("tls").optString("server_name") }
                    if (name.isNotEmpty()) headers.put("Host", name)
                } else if (host.isNotEmpty()) {
                    transport.put("host", host)
                }
                if (headers.length() != 0) transport.put("headers", headers)
                val path = options.takeString("path").ifEmpty { "/" }
                if ("?ed=" in path) {
                    require(network == "ws")
                    transport.put("max_early_data", path.substringAfter("?ed=").toInt()).put("early_data_header_name", "Sec-WebSocket-Protocol")
                }
                transport.put("path", path.substringBefore("?ed="))
            }

            "xhttp" -> {
                for (key in listOf("host", "path", "mode")) options.remove(key)?.let { transport.put(key, it) }
                val extra = options.optJSONObject("extra") ?: options
                val converted = XhttpExtraConverter.forCore(extra)
                require(converted.length() == extra.length())
                for (key in converted.keys()) transport.put(key, converted.get(key))
            }

            else -> error("Unsupported transport")
        }
        if (network != "xhttp") options.done()
        result.put("transport", transport)
    }
}
