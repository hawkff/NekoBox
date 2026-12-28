package xyz.nekobyte.nekobox.bg.proto

import android.os.SystemClock
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import libcore.Libcore
import libcore.ProfileCheckResult
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileTestResult
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardServiceState
import xyz.nekobyte.nekobox.fmt.wireguard.parseWireGuardServiceStatus
import xyz.nekobyte.nekobox.fmt.wireguard.wireGuardServiceStatus
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import java.io.IOException

// Login over DERP plus exit node selection; a phone on a slow network needs several seconds.
const val TAILSCALE_READY_TIMEOUT_MS = 20_000

// Short JNI rounds bound cancellation latency without closing a box while it is initializing.
internal suspend fun awaitTailscaleReady(box: libcore.BoxInstance, tag: String, waitForExitNode: Boolean) {
    val deadline = SystemClock.elapsedRealtime() + TAILSCALE_READY_TIMEOUT_MS
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            Libcore.tailscaleWaitReady(box, tag, waitForExitNode, 1_000)
            return
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (SystemClock.elapsedRealtime() >= deadline || e.readableMessage.contains("Tailscale needs login:")) throw e
        }
        delay(50)
    }
}

/** A connection test that failed for a reason the app names, with a code for the local API. */
open class ConnectionTestFailure(val code: String, message: String, cause: Throwable? = null) : IOException(message, cause)

/** A test's core could not take its config's WireGuard sessions: a core holds one of them, or they cannot be read. */
class WireGuardSessionsUnavailable(code: String, message: String) : ConnectionTestFailure(code, message)

/** A test's sidecar cannot run: the VPN or another test runs a sidecar with the profile's device key. */
internal fun tailcatKeyInUse() = ConnectionTestFailure("tailcat_key_in_use", app.getString(R.string.connection_test_tailcat_key_in_use))

/** Why a test cannot tell the WireGuard sessions of [identities]; null when it can. */
internal fun unreadableWireGuard(identities: WireGuardIdentities): WireGuardSessionsUnavailable? = when {
    identities.malformed -> WireGuardSessionsUnavailable("invalid_config", app.getString(R.string.wireguard_config_unreadable))
    identities.unknown -> WireGuardSessionsUnavailable("wireguard_unknown_key", app.getString(R.string.connection_test_wireguard_unknown_key))
    else -> null
}

/**
 * The test's request through a core that started failed: on the network, no setup or config error. [timedOut] when it
 * got no answer in time, as when traffic is held, rather than an answer or an error that says why; [duringVpnChange]
 * when the VPN was starting or stopping as it was sent.
 */
class ProbeFailure(message: String, val timedOut: Boolean, val duringVpnChange: Boolean = false) : IOException(message)

/** A connection test timed out on a WireGuard or AmneziaWG server that completed no handshake. */
class NoHandshakeException(timeoutMs: Int, cause: Throwable) : ConnectionTestFailure("no_handshake", app.getString(R.string.connection_test_no_handshake, timeoutMs), cause)

private val unsupportedCheckTypes = setOf("direct", "block", "selector", "urltest", "auto-selector")

internal fun ProxyEntity.canCheckProfile(): Boolean {
    if (!canBuild() || !isSelectable() || !requireBean().customConfigJson.isNullOrBlank()) return false
    val bean = configBean ?: return true
    if (bean.type != 1) return bean.type == 2
    val type = runCatching { JsonParser.parseString(bean.config).asJsonObject.get("type").asString }.getOrNull()
    return !type.isNullOrBlank() && type !in unsupportedCheckTypes
}

// A full config's tag is only a display name. Require a verified, single entry to the profile's actual path.
internal fun ConfigBuildResult.profileCheckTag(id: Long): String? {
    val path = paths[id] ?: return null
    if (path.defaultRoute || path.fingerprint == null || tailcatSidecars.isNotEmpty()) return null
    val tag = profileTagMap[id]?.takeIf { it.isNotBlank() && it == path.tags.firstOrNull() } ?: return null
    // A custom URL-test hop can issue requests of its own as soon as the core starts.
    for (entry in JsonParser.parseString(config).asJsonObject.getAsJsonArray("outbounds")) {
        val hop = entry.asJsonObject
        if (hop["tag"].asString in path.tags && hop["type"].asString in unsupportedCheckTypes) return null
    }
    return tag
}

internal suspend fun checkProfile(profile: ProxyEntity, speed: Boolean): ProfileCheckResult = withContext(Dispatchers.IO) {
    // Build on a fresh copy: the builder can change a plugin's address to its loopback listener.
    val current = checkNotNull(ProfileDatabase.proxyDao.getById(profile.id))
    check(current.canCheckProfile() && ProfileTestResult(profile).matches(current))
    val prepared = ProfileTestResult(current).prepareUrlTest()
    val tag = checkNotNull(prepared.profileCheckTag(current.id))
    val instance = TestInstance(current, preparedConfig = prepared)
    instance.runProbe {
        instance.awaitEndpoints()
        // Register cancellation before the blocking JNI call. runProbe still joins it before releasing any leases.
        suspendCancellableCoroutine { continuation ->
            val check = Libcore.prepareProfileCheck()
            continuation.invokeOnCancellation { check.cancel() }
            continuation.resumeWith(runCatching { check.run(instance.box, tag, speed) })
        }
    }
}

class TestInstance(
    profile: ProxyEntity,
    val link: String = DataStore.connectionTestURL,
    private val timeout: Int = DataStore.connectionTestTimeout,
    private val preparedConfig: ConfigBuildResult? = null,
    // A page to read through the profile once the test passes, such as one that reports the caller's address.
    private val answerUrl: String? = null,
    // Whether the VPN is starting or stopping, read as the request is sent.
    private val vpnChanging: () -> Boolean = { false },
    // Whether the service says the VPN is stopped with no tunnel held, for the protect server of a Tailcat sidecar.
    private val serviceStopped: () -> Boolean = { false },
) : BoxInstance(profile) {

    override fun vpnStopped() = serviceStopped()

    /** What [answerUrl] said, after [doTest]; null when it was not asked or could not be read. */
    var answer: String? = null
        private set

    internal suspend fun awaitEndpoints() {
        for (endpoint in config.tailscaleEndpoints.values) {
            awaitTailscaleReady(box, endpoint.tag, endpoint.waitForExitNode)
        }
        currentCoroutineContext().ensureActive()
    }

    suspend fun doTest(): Int = runProbe {
        awaitEndpoints()
        val changing = vpnChanging()
        val outcome = Libcore.urlTestOutcome(box, link, timeout)
        if (outcome.error.isNotEmpty()) {
            // A request that timed out says nothing of why; a WireGuard server that never answered does, on the path
            // the test took. The core started for this test, so everything its outbounds sent was sent during it.
            val failure = ProbeFailure(outcome.error, outcome.timedOut, changing)
            val path = config.wireGuardPath(profile.id) ?: throw failure
            val status = wireGuardServiceStatus(true, path) { Libcore.wireGuardStatus(box, it) }
            if (parseWireGuardServiceStatus(status).noCompletedHandshake(WireGuardServiceState.NONE, outcome.timedOut, System.currentTimeMillis())) {
                throw NoHandshakeException(timeout, failure)
            }
            throw failure
        }
        val latency = outcome.latency
        // The test's connection resolved the server name, so the answer comes from the core's cache.
        lookUpServer()
        // A page that cannot be read leaves the answer unknown; the test itself passed.
        answerUrl?.let { url -> answer = runCatching { Libcore.fetchText(box, url, timeout) }.getOrNull() }
        latency
    }

    // A lookup alone starts the core without the sidecar processes a URL test needs.
    private var lookupOnly = false

    /** What the profile's server name stands for, through this core's resolver for the profile. */
    suspend fun resolveServer(): String? {
        lookupOnly = true
        return runProbe { lookUpServer() }
    }

    override suspend fun launch() {
        if (lookupOnly) box.start() else super.launch()
    }

    override fun buildConfig() {
        config = preparedConfig ?: buildConfig(profile, true)
    }

    override suspend fun loadConfig() {
        // don't call destroyAllJsi here
        if (BuildConfig.DEBUG) Logs.d(safeConfigDiagnostics(config, pluginConfigs.size))
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }
}
