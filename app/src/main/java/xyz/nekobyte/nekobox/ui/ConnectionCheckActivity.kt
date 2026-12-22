package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.bg.through
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.net.AddressReputation
import xyz.nekobyte.nekobox.net.ConnectionProbes
import xyz.nekobyte.nekobox.net.DnsLeakTest
import xyz.nekobyte.nekobox.ui.compose.DETAILS_IN
import xyz.nekobyte.nekobox.ui.compose.DETAILS_OUT
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.widget.CheckCat
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * What this connection shows to the internet: the bash.ws DNS leak test, the IPv4 and IPv6 exits, the UDP
 * exit, public VPN, datacenter and Tor lists, DNSSEC validation on the way and the app's own TLS.
 */
class ConnectionCheckActivity : ThemedActivity() {
    private var check: Job? = null
    private var lookup: Job? = null

    // The address of the last check, for the proxycheck.io lookup on request.
    private var lookupAddress: String? = null

    // The path the label and any results on screen belong to.
    private var shown by mutableStateOf<Path?>(null)

    // Whether anything on screen calls for attention, which the cat shows when the check ends.
    private var alarming = false

    /** A finding, or the heading of the findings after it. */
    private sealed interface Item {
        class Section(@StringRes val title: Int) : Item
        class Result(@StringRes val title: Int, val status: String, val tone: CheckTone, val detail: String? = null) : Item
    }

    /** What bash.ws saw. */
    private class Dns(val verdict: String, val tone: CheckTone, val addresses: List<DnsLeakTest.Address>, val servers: List<DnsLeakTest.Address>)

    // What the page shows; null where nothing shows.
    private var running by mutableStateOf(false)
    private var buttonLabel by mutableIntStateOf(R.string.connection_check_start)
    private var pose by mutableStateOf(CheckCat.Pose.WAITING)
    private var dns by mutableStateOf<Dns?>(null)
    private var failure by mutableStateOf<String?>(null)
    private var rows by mutableStateOf<List<Item>?>(null)
    private var canLookUp by mutableStateOf(false)
    private var lookingUp by mutableStateOf(false)
    private var lookupRow by mutableStateOf<Item.Result?>(null)

    // Counts the checks, so the results of each come in anew.
    private var batch by mutableIntStateOf(0)

    private enum class Path(val label: Int, val icon: Int) {
        VPN(R.string.connection_check_path_vpn, R.drawable.ic_vpn_key),
        PROXY(R.string.connection_check_path_proxy, R.drawable.ic_router),
        DIRECT(R.string.connection_check_path_direct, R.drawable.ic_public),
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NekoTheme {
                Box(Modifier.fillMaxSize().swipeBack(::finish)) {
                    NekoScaffold(stringResource(R.string.connection_check), {}, 0.dp, onUp = ::finish, liveGlass = false) { padding ->
                        // The page grows smoothly around what comes in.
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(16.dp).animateContentSize().testTag(CONNECTION_CHECK)) {
                            Page()
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Page() {
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        // Waits by its ramen, runs while the check runs. The button says the same in words.
        CheckCatView(pose, Modifier.padding(bottom = 8.dp))
        shown?.let { PathLabel(it.label, it.icon) }
        Text(stringResource(R.string.connection_check_note), Modifier.padding(top = 8.dp), secondary, style = MaterialTheme.typography.bodyMedium)
        CheckButton(running, stringResource(buttonLabel), R.drawable.ic_security, ::start, Modifier.padding(top = 20.dp))
        key(batch) {
            // What bash.ws saw, shown as soon as it answers.
            dns?.let { dns ->
                Reveal(0) { CheckVerdict(dns.verdict, dns.tone, Modifier.padding(top = 24.dp)) }
                CheckSection(stringResource(R.string.connection_check_address))
                AddressList(dns.addresses)
                CheckSection(stringResource(R.string.connection_check_dns))
                AddressList(dns.servers)
            }
            // A failed check, in place of the results.
            failure?.let { Reveal(0) { Failure(it) } }
            // The other findings, in groups under their headings.
            rows?.forEachIndexed { order, item ->
                Reveal(order) {
                    when (item) {
                        is Item.Section -> CheckSection(stringResource(item.title))
                        is Item.Result -> CheckResult(stringResource(item.title), item.status, item.tone, item.detail)
                    }
                }
            }
        }
        // A lookup on request comes in alone, under the lists it adds to.
        lookupRow?.let { row -> key(row) { Reveal(0) { CheckResult(stringResource(row.title), row.status, row.tone, row.detail) } } }
        if (rows != null && canLookUp) {
            Column(Modifier.padding(top = 8.dp)) {
                OutlinedButton(::lookUp, enabled = !lookingUp) { Text(stringResource(R.string.connection_check_proxycheck)) }
                Text(stringResource(R.string.connection_check_proxycheck_note), Modifier.padding(top = 4.dp), secondary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    @Composable
    private fun PathLabel(@StringRes label: Int, icon: Int) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
        }
    }

    @Composable
    private fun Failure(text: String) {
        val error = MaterialTheme.colorScheme.error
        Row(Modifier.fillMaxWidth().padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_warning), null, tint = error)
            Spacer(Modifier.width(12.dp))
            Text(text, color = error, style = MaterialTheme.typography.bodyLarge)
        }
    }

    // Public resolvers answer from a dozen addresses or more; a few show until asked for the rest.
    @Composable
    private fun AddressList(addresses: List<DnsLeakTest.Address>) {
        var open by remember { mutableStateOf(false) }
        if (addresses.isEmpty()) Address(stringResource(R.string.connection_check_none), "")
        // Folding away a single address would save nothing.
        val folded = if (addresses.size > FOLDED + 1) addresses.drop(FOLDED) else emptyList()
        for (address in addresses.dropLast(folded.size)) Address(address)
        if (folded.isEmpty()) return
        AnimatedVisibility(open, enter = DETAILS_IN, exit = DETAILS_OUT) { Column { for (address in folded) Address(address) } }
        AnimatedVisibility(!open, enter = DETAILS_IN, exit = DETAILS_OUT) {
            TextButton({ open = true }) { Text(stringResource(R.string.connection_check_show_more, folded.size)) }
        }
    }

    @Composable
    private fun Address(address: DnsLeakTest.Address) = Address(address.ip, listOf(address.place, address.asn).filter { it.isNotEmpty() }.joinToString(" · "))

    @Composable
    private fun Address(ip: String, detail: String) {
        Column(Modifier.padding(vertical = 6.dp)) {
            SelectionContainer { Text(ip, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace)) }
            if (detail.isNotEmpty()) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
    }

    override fun onResume() {
        super.onResume()
        // A check that started on another path no longer describes this connection.
        if (check?.isActive == true && path() != shown) check?.cancel()
        if (check?.isActive != true) followPath()
    }

    // Results from another path no longer describe this connection. Returns whether the path held.
    private fun followPath(): Boolean {
        val path = path()
        val held = path == shown
        if (!held) hideResults()
        shown = path
        return held
    }

    private fun path() = when {
        !DataStore.serviceState.started -> Path.DIRECT
        DataStore.serviceMode == Key.MODE_PROXY -> Path.PROXY
        else -> Path.VPN
    }

    // This app stays inside the VPN, so its requests and lookups take the path other apps take. In
    // proxy mode only apps set to use the local proxy go through NekoBox, so the check does too:
    // through the port the service says it listens on. A config that names none may still listen
    // on the port in the settings, as a full custom config can; that gets no login. The client
    // serves one check or one lookup: its login is that of the start it was set up in.
    private suspend fun client(path: Path): OkHttpClient {
        val local = if (path == Path.PROXY) NekoBoxConnection.ask(applicationContext) { it.localProxy } else null
        return OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .apply {
                if (path != Path.PROXY) return@apply
                if (local != null) through(local) else proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", DataStore.mixedPort)))
            }
            .build()
    }

    private fun hideResults() {
        // A lookup asked for on the results going away describes them alone.
        lookup?.cancel()
        dns = null
        failure = null
        rows = null
        lookupRow = null
        canLookUp = false
        pose = CheckCat.Pose.WAITING
        // A running check keeps its spinner; the button resets when it ends.
        if (check?.isActive != true) buttonLabel = R.string.connection_check_start
        alarming = false
    }

    private fun start() {
        val path = path()
        shown = path
        hideResults()
        batch++
        running = true
        buttonLabel = R.string.check_running
        pose = CheckCat.Pose.RUNNING
        check?.cancel()
        lookup?.cancel()
        check = lifecycleScope.launch {
            val mine = coroutineContext.job
            try {
                val client = client(path)

                // Results are shown only while the path they were measured on holds.
                fun held() = path() == path
                coroutineScope {
                    // The DNS result shows as soon as it is in; the other rows wait for one another.
                    launch {
                        try {
                            DnsLeakTest.run(client).let { if (held()) show(it) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (held()) failed(e)
                        }
                    }
                    val ipv4 = async { ConnectionProbes.exit(client, ConnectionProbes.IPV4) }
                    val ipv6 = async { ConnectionProbes.exit(client, ConnectionProbes.IPV6) }
                    // An HTTP proxy carries no UDP, so in proxy mode there is nothing to compare.
                    val udp = async { if (path == Path.PROXY) null else ConnectionProbes.udpAddress() }
                    val trace = async { ConnectionProbes.trace(client) }
                    val dnssec = async { ConnectionProbes.dnssec(client) }
                    val public = listOf(ipv4.await(), ipv6.await()).mapNotNull { (it as? ConnectionProbes.Exit.Seen)?.address }
                    val lists = async { AddressReputation.match(client, cacheDir, public.map { it.ip }) }
                    // Another UDP address is looked up, so that only another network counts as another exit.
                    val udpNetwork = udp.await()?.address?.takeIf { address -> public.none { AddressReputation.numeric(it.ip)?.contentEquals(address.address) == true } }
                        ?.let { ConnectionProbes.publicAddress(client, ConnectionProbes.lookupUrl(it.hostAddress.orEmpty())) }
                    val matches = lists.await()
                    val validation = dnssec.await()
                    val tls = trace.await()
                    if (!held()) {
                        followPath()
                        return@coroutineScope
                    }
                    lookupAddress = public.firstOrNull()?.ip
                    rows(path, ipv4.await(), ipv6.await(), udp.await(), udpNetwork, matches, validation, tls)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (path() == path) failed(e)
            } finally {
                // A check started since owns the button. One cut short by a change of path leaves nothing to judge.
                if (check === mine) {
                    val held = path() == path
                    running = false
                    buttonLabel = if (held) R.string.check_again else R.string.connection_check_start
                    if (held) pose = if (alarming) CheckCat.Pose.ALERT else CheckCat.Pose.CONTENT
                }
            }
        }
    }

    private fun failed(e: Throwable) {
        failure = if (e is DnsLeakTest.ServiceException) {
            getString(R.string.connection_check_service_error, e.message)
        } else {
            getString(R.string.connection_check_failed, e.readableMessage)
        }
        alarming = true
    }

    private fun rows(
        path: Path,
        ipv4: ConnectionProbes.Exit,
        ipv6: ConnectionProbes.Exit,
        udp: InetSocketAddress?,
        udpNetwork: ConnectionProbes.PublicAddress?,
        lists: Map<String, AddressReputation.Match>,
        dnssec: ConnectionProbes.Dnssec,
        trace: ConnectionProbes.Trace?,
    ) {
        val items = mutableListOf<Item>()
        fun section(@StringRes title: Int) = items.add(Item.Section(title))
        fun row(@StringRes title: Int, status: String, tone: CheckTone, detail: String? = null) {
            items.add(Item.Result(title, status, tone, detail))
            if (tone == CheckTone.WARNING) alarming = true
        }
        section(R.string.connection_check_section_exits)
        val v4 = (ipv4 as? ConnectionProbes.Exit.Seen)?.address
        val v6 = (ipv6 as? ConnectionProbes.Exit.Seen)?.address
        when (ipv4) {
            is ConnectionProbes.Exit.Seen -> row(R.string.connection_check_ipv4, describe(ipv4.address), CheckTone.INFO)
            ConnectionProbes.Exit.Unreachable -> row(R.string.connection_check_ipv4, getString(R.string.connection_check_ipv4_none), CheckTone.INFO)
            ConnectionProbes.Exit.Unchecked -> row(R.string.connection_check_ipv4, getString(R.string.connection_check_unchecked), CheckTone.INFO)
        }
        val ipv6Detail = v6?.let(::describe)
        // A failed answer says nothing about whether IPv6 gets through.
        if (ipv6 == ConnectionProbes.Exit.Unchecked) {
            row(R.string.connection_check_ipv6, getString(R.string.connection_check_unchecked), CheckTone.INFO)
        } else {
            when (ConnectionProbes.ipv6(path == Path.DIRECT, v4, v6)) {
                ConnectionProbes.Ipv6.NONE -> row(R.string.connection_check_ipv6, getString(R.string.connection_check_ipv6_none), if (path == Path.DIRECT) CheckTone.INFO else CheckTone.OK)
                ConnectionProbes.Ipv6.CONNECTED -> row(R.string.connection_check_ipv6, getString(R.string.connection_check_ipv6_connected), CheckTone.INFO, ipv6Detail)
                ConnectionProbes.Ipv6.SAME_NETWORK -> row(R.string.connection_check_ipv6, getString(R.string.connection_check_ipv6_same), CheckTone.OK, ipv6Detail)
                ConnectionProbes.Ipv6.OTHER_NETWORK -> row(R.string.connection_check_ipv6, getString(R.string.connection_check_ipv6_other), CheckTone.WARNING, ipv6Detail)
                ConnectionProbes.Ipv6.UNCOMPARED -> row(R.string.connection_check_ipv6, getString(R.string.connection_check_ipv6_uncompared), CheckTone.INFO, ipv6Detail)
            }
        }
        val udpDetail = udp?.let { listOfNotNull(it.address.hostAddress, udpNetwork?.isp?.ifEmpty { null }).joinToString(" · ") }
        // WebRTC protection drops STUN in the VPN, unless the profile brings a config of its own.
        val webrtc = getString(R.string.webrtc_may_drop_stun).takeIf { path == Path.VPN && DataStore.webrtcLeakProtection }
        when (ConnectionProbes.udp(path != Path.PROXY, listOfNotNull(v4, v6), udp, udpNetwork)) {
            ConnectionProbes.Udp.NOT_CHECKED -> row(R.string.connection_check_udp, getString(R.string.connection_check_udp_proxy), CheckTone.INFO)
            ConnectionProbes.Udp.NO_ANSWER -> row(R.string.connection_check_udp, getString(R.string.connection_check_udp_none), CheckTone.INFO, webrtc)
            ConnectionProbes.Udp.SAME_ADDRESS -> row(R.string.connection_check_udp, getString(R.string.connection_check_udp_same_address), CheckTone.OK, udpDetail)
            ConnectionProbes.Udp.SAME_NETWORK -> row(R.string.connection_check_udp, getString(R.string.connection_check_udp_same), CheckTone.INFO, udpDetail)
            ConnectionProbes.Udp.OTHER_NETWORK -> row(R.string.connection_check_udp, getString(R.string.connection_check_udp_other), CheckTone.WARNING, udpDetail)
            ConnectionProbes.Udp.OTHER_ADDRESS -> row(R.string.connection_check_udp, getString(R.string.connection_check_udp_other_address), CheckTone.INFO, udpDetail)
        }
        section(R.string.connection_check_section_dns_tls)
        when (dnssec) {
            ConnectionProbes.Dnssec.VALIDATED -> row(R.string.connection_check_dnssec, getString(R.string.connection_check_dnssec_validated), CheckTone.OK)
            ConnectionProbes.Dnssec.NOT_VALIDATED -> row(R.string.connection_check_dnssec, getString(R.string.connection_check_dnssec_not_validated), CheckTone.WARNING)
            ConnectionProbes.Dnssec.UNKNOWN -> row(R.string.connection_check_dnssec, getString(R.string.connection_check_unchecked), CheckTone.INFO)
        }
        if (trace == null) {
            row(R.string.connection_check_tls, getString(R.string.connection_check_tls_unknown), CheckTone.INFO)
        } else {
            val ech = when (trace.encryptedSni) {
                true -> getString(R.string.connection_check_tls_ech)
                false -> getString(R.string.connection_check_tls_no_ech)
                null -> null
            }
            val status = listOfNotNull(trace.tls?.replace("TLSv", "TLS "), ech).joinToString(" · ").ifEmpty { getString(R.string.connection_check_tls_unknown) }
            row(R.string.connection_check_tls, status, CheckTone.INFO, getString(R.string.connection_check_tls_detail))
        }
        // Last, so a proxycheck.io answer lands under it, next to the button that asks.
        section(R.string.connection_check_section_lists)
        val kinds = lists.values.flatMap { it.kinds }.toSortedSet()
        when {
            lists.isEmpty() -> row(R.string.connection_check_lists, getString(R.string.connection_check_unchecked), CheckTone.INFO)

            kinds.isNotEmpty() -> row(R.string.connection_check_lists, getString(R.string.connection_check_lists_found, kinds.joinToString(", ") { getString(it.label()) }), CheckTone.INFO)

            lists.values.any { !it.complete } -> row(R.string.connection_check_lists, getString(R.string.connection_check_lists_incomplete), CheckTone.INFO)

            else -> row(
                R.string.connection_check_lists,
                getString(R.string.connection_check_lists_none),
                CheckTone.OK,
                getString(R.string.connection_check_lists_tor_ipv4).takeIf { lists.values.any { AddressReputation.Kind.TOR in it.uncovered } },
            )
        }
        rows = items
        canLookUp = lookupAddress != null
    }

    private fun AddressReputation.Kind.label() = when (this) {
        AddressReputation.Kind.VPN -> R.string.connection_check_kind_vpn
        AddressReputation.Kind.DATACENTER -> R.string.connection_check_kind_datacenter
        AddressReputation.Kind.TOR -> R.string.connection_check_kind_tor
    }

    private fun describe(address: ConnectionProbes.PublicAddress) = listOf(address.ip, address.isp, address.country).filter { it.isNotEmpty() }.joinToString(" · ")

    // Sends the address to proxycheck.io through the same path as the check.
    private fun lookUp() {
        if (!followPath()) return
        val path = path()
        val address = lookupAddress ?: return
        lookingUp = true
        lookup?.cancel()
        lookup = lifecycleScope.launch {
            // An answer or a failure shows only while the path it was asked on holds, as the check's own results; else
            // the results it belongs to go.
            fun show(row: Item.Result) {
                if (path() == path) lookupRow = row else followPath()
            }
            try {
                val result = AddressReputation.proxycheck(client(path), address)
                val flags = listOfNotNull(
                    R.string.connection_check_flag_vpn.takeIf { result.vpn },
                    R.string.connection_check_flag_proxy.takeIf { result.proxy },
                    R.string.connection_check_flag_tor.takeIf { result.tor },
                    R.string.connection_check_flag_hosting.takeIf { result.hosting },
                ).map { getString(it) }
                val detail = listOfNotNull(result.operator?.let { getString(R.string.connection_check_proxycheck_operator, it) }, result.network).joinToString("\n")
                show(
                    if (flags.isEmpty()) {
                        Item.Result(R.string.connection_check_proxycheck_title, getString(R.string.connection_check_proxycheck_none), CheckTone.OK, detail)
                    } else {
                        Item.Result(R.string.connection_check_proxycheck_title, getString(R.string.connection_check_proxycheck_found, flags.joinToString(", ")), CheckTone.INFO, detail)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                show(Item.Result(R.string.connection_check_proxycheck_title, getString(R.string.connection_check_proxycheck_failed, e.readableMessage), CheckTone.WARNING))
            } finally {
                lookingUp = false
            }
        }
    }

    private fun show(result: DnsLeakTest.Result) {
        val (verdict, tone) = when (result.verdict) {
            DnsLeakTest.Verdict.CLEAN -> getString(R.string.dns_leak_none) to CheckTone.OK

            DnsLeakTest.Verdict.LEAK -> {
                alarming = true
                getString(R.string.dns_leak_found) to CheckTone.WARNING
            }

            // Text bash.ws did not phrase as a known verdict is shown as it came.
            DnsLeakTest.Verdict.UNKNOWN -> (result.conclusion ?: getString(R.string.connection_check_no_verdict)) to CheckTone.INFO
        }
        dns = Dns(verdict, tone, result.addresses, result.servers)
    }

    companion object {
        /** Test tag of the page. */
        const val CONNECTION_CHECK = "connection_check"

        // Public resolvers answer from a dozen addresses or more; this many show until asked for the rest.
        private const val FOLDED = 3
    }
}
