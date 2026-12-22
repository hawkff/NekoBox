package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import libcore.StunResult
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.net.NatBehavior
import xyz.nekobyte.nekobox.ui.compose.NekoScaffold
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import xyz.nekobyte.nekobox.widget.CheckCat

/** How the NAT on this connection maps and filters UDP, tested against a STUN server (RFC 5780). */
class StunActivity : ThemedActivity() {

    private val model by viewModels<NatTest>()

    // The path the test takes, read again whenever the screen shows.
    private var vpn by mutableStateOf(false)
    private var started by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NekoTheme {
                Box(Modifier.fillMaxSize().swipeBack(::finish)) {
                    NekoScaffold(stringResource(R.string.stun_test), {}, 0.dp, onUp = ::finish, liveGlass = false) { padding ->
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(16.dp).animateContentSize().testTag(NAT_TEST)) {
                            Page(model.state.collectAsState().value)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        started = DataStore.serviceState.started
        vpn = started && DataStore.serviceMode != Key.MODE_PROXY
    }

    @Composable
    private fun Page(state: NatTest.State) {
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        // Waits by its ramen, runs while the test runs. The button says the same in words.
        CheckCatView(
            when (state) {
                NatTest.State.Idle -> CheckCat.Pose.WAITING
                NatTest.State.Running -> CheckCat.Pose.RUNNING
                is NatTest.State.Done -> if (state.result.problem.isEmpty() && type(state.result) != NatBehavior.Type.UNKNOWN) CheckCat.Pose.CONTENT else CheckCat.Pose.ALERT
                is NatTest.State.Failed -> CheckCat.Pose.ALERT
            },
            Modifier.padding(bottom = 8.dp),
        )
        // This app stays inside the VPN, so its UDP takes the path other apps take; the local proxy carries none of it.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(if (vpn) R.drawable.ic_vpn_key else R.drawable.ic_public), null, tint = secondary)
            Spacer(Modifier.width(12.dp))
            val path = when {
                vpn -> R.string.connection_check_path_vpn
                started -> R.string.nat_path_proxy
                else -> R.string.connection_check_path_direct
            }
            Text(stringResource(path), style = MaterialTheme.typography.titleMedium)
        }
        Text(stringResource(R.string.nat_note), Modifier.padding(top = 8.dp), secondary, style = MaterialTheme.typography.bodyMedium)
        var server by rememberSaveable { mutableStateOf(SERVERS.first()) }
        var missing by rememberSaveable { mutableStateOf(false) }
        val start = {
            missing = server.isBlank()
            if (!missing) model.start(server.trim())
        }
        ServerField(server, { server = it }, missing, start)
        val running = state == NatTest.State.Running
        val label = when (state) {
            NatTest.State.Idle -> R.string.connection_check_start
            NatTest.State.Running -> R.string.check_running
            else -> R.string.check_again
        }
        CheckButton(running, stringResource(label), R.drawable.ic_nat, start, Modifier.padding(top = 20.dp))
        when (state) {
            is NatTest.State.Done -> Outcome(state.result)
            is NatTest.State.Failed -> Verdict(R.string.nat_failed, CheckTone.WARNING, state.message)
            else -> Unit
        }
    }

    @Composable
    private fun ServerField(server: String, onChange: (String) -> Unit, missing: Boolean, onGo: () -> Unit) {
        var open by remember { mutableStateOf(false) }
        // Typing offers the known servers that contain what is typed; the arrow offers them all. Any other server can be typed.
        var filtered by remember { mutableStateOf(false) }
        val typed = server.trim()
        val offered = if (filtered) SERVERS.filter { it.contains(typed, ignoreCase = true) && it != typed } else SERVERS
        Box(Modifier.padding(top = 16.dp)) {
            OutlinedTextField(
                server,
                {
                    onChange(it)
                    open = true
                    filtered = true
                },
                Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.nat_stun_server_hint)) },
                trailingIcon = {
                    IconButton({
                        open = true
                        filtered = false
                    }) { Icon(painterResource(R.drawable.ic_arrow_drop_down), stringResource(R.string.nat_stun_server_hint)) }
                },
                supportingText = { Text(stringResource(if (missing) R.string.nat_server_missing else R.string.nat_stun_server_helper)) },
                isError = missing,
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { onGo() }),
            )
            // Offered while typing, it leaves the focus in the field; opened with the arrow, it takes it, so a keyboard or
            // D-pad reaches its servers.
            DropdownMenu(open && offered.isNotEmpty(), { open = false }, properties = PopupProperties(focusable = !filtered)) {
                for (choice in offered) {
                    DropdownMenuItem({ Text(choice) }, {
                        open = false
                        onChange(choice)
                    })
                }
            }
        }
    }

    private fun type(result: StunResult) = NatBehavior.type(result.noNat, result.mapping, result.filtering)

    /** The outcome: the verdict, then the mapping, the filtering and the public address that led to it. */
    @Composable
    private fun Outcome(result: StunResult) {
        val type = type(result)
        // WebRTC protection drops STUN in the VPN, unless the profile brings a config of its own.
        val unreachable = listOfNotNull(stringResource(R.string.nat_unreachable_detail), stringResource(R.string.webrtc_may_drop_stun).takeIf { vpn && DataStore.webrtcLeakProtection })
        // A symmetric NAT limits peer-to-peer connections without being a fault, so it reads as neutral.
        when {
            result.problem == NatBehavior.UNREACHABLE -> Verdict(R.string.nat_unreachable, CheckTone.WARNING, unreachable.joinToString(" "))
            result.problem == NatBehavior.UNSUPPORTED -> Verdict(R.string.nat_unsupported, CheckTone.INFO, stringResource(R.string.nat_unsupported_detail))
            type == NatBehavior.Type.NONE -> Verdict(R.string.nat_type_none, CheckTone.INFO, stringResource(R.string.nat_detail_none))
            type == NatBehavior.Type.FULL_CONE -> Verdict(R.string.nat_type_full_cone, CheckTone.OK, stringResource(R.string.nat_detail_cone))
            type == NatBehavior.Type.RESTRICTED_CONE -> Verdict(R.string.nat_type_restricted_cone, CheckTone.OK, stringResource(R.string.nat_detail_cone))
            type == NatBehavior.Type.PORT_RESTRICTED_CONE -> Verdict(R.string.nat_type_port_restricted_cone, CheckTone.OK, stringResource(R.string.nat_detail_cone))
            type == NatBehavior.Type.CONE -> Verdict(R.string.nat_type_cone, CheckTone.OK, stringResource(R.string.nat_detail_cone))
            type == NatBehavior.Type.SYMMETRIC -> Verdict(R.string.nat_type_symmetric, CheckTone.INFO, stringResource(R.string.nat_detail_symmetric))
            else -> Verdict(R.string.nat_failed, CheckTone.WARNING, result.error)
        }
        Column(Modifier.padding(top = 8.dp)) {
            // After the verdict and its detail.
            var order = 2
            if (result.mapping.isNotEmpty()) {
                val independent = result.mapping == NatBehavior.ENDPOINT_INDEPENDENT
                Reveal(order++) { CheckResult(stringResource(R.string.nat_mapping), behavior(result.mapping), if (independent) CheckTone.OK else CheckTone.INFO, mappingDetail(result.mapping)) }
                // A filtering test that stopped early says why.
                val filtering = result.filtering
                Reveal(order++) { CheckResult(stringResource(R.string.nat_filtering), behavior(filtering), CheckTone.INFO, if (filtering.isEmpty()) result.error else filteringDetail(filtering)) }
            }
            if (result.publicAddress.isNotEmpty()) Reveal(order) { CheckResult(stringResource(R.string.connection_check_address), result.publicAddress, CheckTone.INFO) }
        }
    }

    @Composable
    private fun Verdict(@StringRes title: Int, tone: CheckTone, detail: String?) {
        Reveal(0) { CheckVerdict(stringResource(title), tone, Modifier.padding(top = 24.dp)) }
        if (!detail.isNullOrEmpty()) {
            Reveal(1) { SelectionContainer { Text(detail, Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) } }
        }
    }

    @Composable
    private fun behavior(name: String) = stringResource(
        when (name) {
            NatBehavior.ENDPOINT_INDEPENDENT -> R.string.nat_behavior_endpoint
            NatBehavior.ADDRESS_DEPENDENT -> R.string.nat_behavior_address
            NatBehavior.ADDRESS_AND_PORT_DEPENDENT -> R.string.nat_behavior_address_port
            else -> R.string.nat_behavior_unknown
        },
    )

    @Composable
    private fun mappingDetail(name: String) = stringResource(
        when (name) {
            NatBehavior.ENDPOINT_INDEPENDENT -> R.string.nat_mapping_endpoint
            NatBehavior.ADDRESS_DEPENDENT -> R.string.nat_mapping_address
            else -> R.string.nat_mapping_address_port
        },
    )

    @Composable
    private fun filteringDetail(name: String) = stringResource(
        when (name) {
            NatBehavior.ENDPOINT_INDEPENDENT -> R.string.nat_filtering_endpoint
            NatBehavior.ADDRESS_DEPENDENT -> R.string.nat_filtering_address
            else -> R.string.nat_filtering_address_port
        },
    )

    companion object {
        /** Test tag of the page. */
        const val NAT_TEST = "nat_test"

        // STUN servers that answer from a second address, which the behavior test needs (RFC 5780).
        private val SERVERS = listOf("stun.voipgate.com:3478", "stun.nextcloud.com:3478", "stun.sonetel.com:3478")
    }
}

/**
 * The NAT test and its outcome, kept while the screen is recreated: the core's test cannot be
 * stopped, so a new screen shows the running one instead of starting another.
 */
class NatTest : ViewModel() {
    sealed interface State {
        data object Idle : State
        data object Running : State
        class Done(val result: StunResult) : State
        class Failed(val message: String) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state = mutableState.asStateFlow()

    fun start(server: String) {
        if (mutableState.value == State.Running) return
        mutableState.value = State.Running
        viewModelScope.launch {
            mutableState.value = try {
                State.Done(withContext(Dispatchers.IO) { stun(server) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                State.Failed(e.readableMessage)
            }
        }
    }

    companion object {
        /** The core's test; device tests answer in its place. */
        @VisibleForTesting
        internal var stun: (String) -> StunResult = Libcore::stunTest
    }
}
