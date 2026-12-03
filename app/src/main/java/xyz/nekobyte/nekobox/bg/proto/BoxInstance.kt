package xyz.nekobyte.nekobox.bg.proto

import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import libcore.BoxInstance
import libcore.Libcore
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.GuardedProcessPool
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.LOCALHOST
import xyz.nekobyte.nekobox.fmt.buildConfig
import xyz.nekobyte.nekobox.fmt.mieru.MieruBean
import xyz.nekobyte.nekobox.fmt.mieru.buildMieruConfig
import xyz.nekobyte.nekobox.fmt.naive.NaiveBean
import xyz.nekobyte.nekobox.fmt.naive.buildNaiveConfig
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailscale.acquireTailscaleState
import xyz.nekobyte.nekobox.fmt.tailscale.pruneTailscaleState
import xyz.nekobyte.nekobox.fmt.wireguard.WireGuardIdentities
import xyz.nekobyte.nekobox.ktx.*
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import xyz.nekobyte.nekobox.plugin.PluginManager
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

// Standalone probes have no service socket when the VPN is stopped.
internal fun mieruEnvironment(configFile: File) = mutableMapOf("MIERU_CONFIG_JSON_FILE" to configFile.absolutePath).apply {
    if (DataStore.vpnService != null || DataStore.serviceState != BaseService.State.Stopped) {
        put("MIERU_PROTECT_PATH", "protect_path")
    }
}

// A test's sidecar waits 3 s for a key's lock that another process's sidecar holds, then exits key_busy: a test waits
// long enough to tell that from a child that did not start. The service waits two seconds for all of its sidecars.
private const val TAILCAT_TEST_START_MS = 4_000L
private const val TAILCAT_SERVICE_START_MS = 2_000L

abstract class BoxInstance(val profile: ProxyEntity) : Closeable {
    lateinit var config: ConfigBuildResult
    lateinit var box: BoxInstance
    val pluginPath = hashMapOf<String, PluginManager.InitResult>()
    val pluginConfigs = hashMapOf<Int, String>()
    open lateinit var processes: GuardedProcessPool
    private val cacheFiles = ArrayList<File>()
    private var stateLease: Closeable? = null
    private var wireGuardLease: Closeable? = null

    // Each reservation is kept here as it is taken, so close releases it whatever stopped the core's start.
    private val tailcatReservations = HashMap<String, TailcatLease.Reservation>()
    private var tailcatClosed = false

    /** The Tailcat sidecars this core started, by Tailcat profile id. Changed under its own lock, and not once closing. */
    internal val tailcatProcesses = LinkedHashMap<Long, TailcatSidecarProcess>()

    // Set under tailcatProcesses' lock as the core closes: from then on no sidecar is installed in it.
    @Volatile
    internal var tailcatClosing = false
        private set

    /**
     * Profiles whose sidecar is stopped until their apps' UIDs are known again ([holdTailcat]), and why. A held profile's
     * socket is gone, so connections to it fail closed.
     */
    internal val tailcatHeld = ConcurrentHashMap<Long, TailcatHold>()

    // Counts each profile's holds: a release replaces the child only under the hold it was asked for.
    private val tailcatHoldGenerations = HashMap<Long, Long>()

    /**
     * The tag of each Tailcat outbound the config built, by profile id: with a sidecar, or without one (a device key
     * an earlier profile of the config runs), whose outbound and UID route are there all the same. Holds gate them all;
     * only sidecars have children to stop.
     */
    internal val tailcatTags: Map<Long, String> by lazy {
        config.profileTagMap.filter { (_, tag) -> config.trafficMap[tag]?.singleOrNull()?.requireBean() is TailcatBean } + config.tailcatSidecars.mapValues { it.value.tag }
    }

    /** What a release replaces: the child in place when it was asked for, under that hold. */
    internal class TailcatRelease(val old: TailcatSidecarProcess?, val generation: Long)

    // The holds this core keeps in libcore (TailcatAdmission), as tag and owner: its own, ended as their profile starts
    // again, the debug receiver's, and its retirement's, which nothing but the native core's close ends; all of them end
    // once the native core has closed. Under tailcatProcesses' lock.
    private val tailcatOwner = TailcatAdmission.newOwner()
    private val tailcatDebugOwner = "$tailcatOwner/debug"
    private val tailcatRetireOwner = "$tailcatOwner/retire"
    private val tailcatAdmissionHeld = HashSet<Pair<String, String>>()

    private fun holdAdmission(tag: String, owner: String = tailcatOwner) {
        if (tailcatAdmissionHeld.add(tag to owner)) TailcatAdmission.hold(tag, owner)
    }

    private fun releaseAdmission(tag: String, owner: String = tailcatOwner) {
        if (tailcatAdmissionHeld.remove(tag to owner)) TailcatAdmission.release(tag, owner)
    }

    /** The debug receiver's hold of [tag], an owner of its own that this core's close ends; false once closing. */
    internal fun holdTailcatForDebug(tag: String) = synchronized(tailcatProcesses) {
        if (!tailcatClosing) holdAdmission(tag, tailcatDebugOwner)
        !tailcatClosing
    }

    /** Ends the debug receiver's hold of [tag]; this core's own holds stay. */
    internal fun releaseTailcatForDebug(tag: String) = synchronized(tailcatProcesses) { releaseAdmission(tag, tailcatDebugOwner) }
    private var tailcatProtect: TailcatProbeProtect? = null

    // A test's probe in progress, which a sidecar that ends during it fails.
    private var probeFailure: CompletableDeferred<Nothing>? = null

    // Every sidecar listened: from then on a test's sidecar that exits fails it.
    @Volatile
    private var tailcatReady = false

    // The core stops its sidecars: their exits are its own.
    @Volatile
    private var tailcatStopping = false

    /**
     * A connection test's core: its sidecars run once, it needs its keys at once, and it fails when one ends. The
     * service's ([ProxyInstance]) restart theirs, and it waits a moment for a core of its own that is still stopping.
     */
    internal open val isConnectionTest: Boolean get() = true

    fun isInitialized() = ::config.isInitialized && ::box.isInitialized

    protected fun initPlugin(name: String) = pluginPath.getOrPut(name) { PluginManager.init(name)!! }

    protected open fun buildConfig() {
        config = buildConfig(profile)
    }

    protected open suspend fun loadConfig() {
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }

    /**
     * What the profile's server name stands for, looked up by this core with the resolver its
     * connection uses (Direct DNS, or the subscription's own), and kept for the row's country on
     * Home. An address needs no lookup; null when the lookup fails.
     */
    fun lookUpServer(): String? {
        val name = profile.requireBean().serverAddress?.takeIf { it.isNotBlank() } ?: return null
        if (name.isIpAddress()) return name
        val tag = config.profileTagMap[profile.id] ?: return null
        val address = try {
            Libcore.resolveServer(box, tag, name).lineSequence().firstOrNull { it.isNotBlank() }
        } catch (e: Exception) {
            Logs.w(e)
            null
        } ?: return null
        DataStore.rememberServerAddresses(mapOf(name to address))
        return address
    }

    /**
     * The WireGuard sessions of the config for this core alone, until it has closed: a second core with one of them
     * would take it from the first. A core that cannot tell its sessions, or finds one held, does not start.
     */
    internal open suspend fun leaseWireGuard(identities: WireGuardIdentities): Closeable? {
        if (identities.isEmpty) return null
        unreadableWireGuard(identities)?.let { throw it }
        return WireGuardLease.tryAcquire(identities.all) ?: throw WireGuardSessionsUnavailable("wireguard_in_use", app.getString(R.string.connection_test_wireguard_in_use))
    }

    /**
     * Reserves the Tailcat identities of the config this core may start a sidecar for, in this process; a sidecar of
     * another process is the child's own lock to find. A test's core needs each at once and fails when a core of this
     * process has one. The service waits for each up to three seconds and leaves one still held without a sidecar.
     */
    internal open suspend fun reserveTailcat(identities: Set<String>) {
        for (identity in identities) {
            val reservation = if (isConnectionTest) {
                TailcatLease.tryReserve(identity) ?: throw tailcatKeyInUse()
            } else {
                TailcatLease.reserve(identity, 3_000L) ?: continue
            }
            synchronized(tailcatReservations) {
                if (tailcatClosed) {
                    reservation.close()
                    throw CancellationException("core closed")
                }
                tailcatReservations[identity] = reservation
            }
        }
    }

    /** Whether the service says the VPN is stopped with no tunnel held; a test's protect server asks. */
    internal open fun vpnStopped(): Boolean = false

    /** TAILCAT_PROTECT_PATH of this core's sidecars: a test's own protect server, which [close] closes after them. */
    internal open fun tailcatProtectPath(): String? = (tailcatProtect ?: TailcatProbeProtect(tailcatTestProtection(::vpnStopped)).also { tailcatProtect = it }).name

    internal open fun startSidecar(process: TailcatSidecarProcess, protectPath: String?) {
        // Interfaces that cannot be listed leave the child's list empty, a device without networks, until a change.
        currentTailcatInterfaces()?.let(process::sendInterfaces)
        process.start(protectPath = protectPath, restart = if (isConnectionTest) GuardedProcessPool.Restart.Once else GuardedProcessPool.Restart.Backoff, onExited = onSidecarExit)
    }

    // The newest default interface the network callback reported, and a signal per report: conflated, so the watch
    // lists the interfaces once for any number of reports that came meanwhile.
    @Volatile
    private var tailcatDefaultInterface: String? = null
    private val tailcatNetworkChanges = Channel<Unit>(Channel.CONFLATED)

    @OptIn(DelicateCoroutinesApi::class)
    private val tailcatNetworkWatch by lazy {
        GlobalScope.launch(Dispatchers.IO) {
            for (change in tailcatNetworkChanges) {
                val processes = synchronized(tailcatProcesses) { tailcatProcesses.values.toList() }
                if (processes.isEmpty()) continue
                val snapshot = currentTailcatInterfaces(tailcatDefaultInterface) ?: continue
                for (process in processes) process.sendInterfaces(snapshot)
            }
        }
    }

    /**
     * The network under the VPN changed, now [defaultInterface]'s, or its addresses did: every sidecar gets the device's
     * interfaces again. Returns at once; the list is made and sent on an I/O thread, and the newest report wins.
     */
    internal fun sendTailcatInterfaces(defaultInterface: String?) {
        tailcatDefaultInterface = defaultInterface
        tailcatNetworkWatch.start()
        tailcatNetworkChanges.trySend(Unit)
    }

    /** Runs when a sidecar's [TailcatSidecarProcess.problem] may have changed. */
    internal open fun onTailcatChanged() = Unit

    /** What a sidecar's confirmed exit does: a test's fails the probe; the service's children restart on their own. */
    internal val onSidecarExit: (code: Int) -> Unit get() = if (isConnectionTest) ::onTestSidecarExit else { _ -> }

    // Signalled on the exit's confirmation, before the child shows as gone: during the start a busy key or a child that
    // did not start fails the test at once, whatever its other sidecars are doing; once the test runs, a request that
    // sees the child gone cannot pass it first, whatever the main thread is doing.
    private fun onTestSidecarExit(code: Int) {
        if (tailcatStopping) return
        val reason = when {
            code == 3 -> tailcatKeyInUse()
            tailcatReady -> IOException(app.getString(R.string.connection_test_tailcat_stopped))
            else -> IOException(app.getString(R.string.connection_test_tailcat_not_started))
        }
        probeFailure?.completeExceptionally(reason)
    }

    open suspend fun init() {
        buildConfig()
        val nodes = config.tailscaleEndpoints.keys
        if (nodes.isNotEmpty()) {
            stateLease = acquireTailscaleState(nodes)
            // Config construction may precede queued probe serialization or a restore/reset.
            // Never run its old JSON against a newly assigned identity at the same numeric ID.
            val snapshots = config.trafficMap.values.flatten().associateBy { it.id }
            for (id in nodes) {
                val snapshot = snapshots[id] ?: error("Missing Tailscale profile snapshot")
                val current = ProfileDatabase.proxyDao.getById(id)
                check(current?.type == ProxyEntity.TYPE_TAILSCALE && current.uuid == snapshot.uuid && current.requireBean() == snapshot.requireBean()) {
                    "Tailscale profile changed. Retry with the saved profile."
                }
            }
        }
        currentCoroutineContext().ensureActive()
        wireGuardLease = leaseWireGuard(config.wireGuardIdentities)
        currentCoroutineContext().ensureActive()
        // A profile without a saved key has a new identity in each run: nothing to reserve.
        reserveTailcat(config.tailcatSidecars.values.mapNotNullTo(LinkedHashSet()) { it.identity })
        currentCoroutineContext().ensureActive()
        for ((chain) in config.externalIndex) {
            for ((port, profile) in chain) {
                when (val bean = profile.requireBean()) {
                    is MieruBean -> {
                        initPlugin("mieru-plugin")
                        val creds = checkNotNull(config.localProxyCredentials[port]) { "Missing Mieru SOCKS credentials" }
                        pluginConfigs[port] = bean.buildMieruConfig(port, creds.first, creds.second)
                    }

                    is NaiveBean -> {
                        initPlugin("naive-plugin")
                        val creds = config.localProxyCredentials[port]
                        pluginConfigs[port] = bean.buildNaiveConfig(port, creds?.first, creds?.second)
                    }
                }
            }
        }
        loadConfig()
    }

    internal fun writeSidecarFile(directory: File, prefix: String, suffix: String, content: String): File {
        val file = File.createTempFile(prefix, suffix, directory)
        cacheFiles.add(file)
        file.writeText(content)
        return file
    }

    open suspend fun launch() {
        startTailcat()
        val cacheDir = File(NekoBox.application.cacheDir, "tmpcfg")
        cacheDir.mkdirs()
        for ((chain) in config.externalIndex) {
            for ((port, profile) in chain) {
                val config = pluginConfigs[port].orEmpty()
                when (val bean = profile.requireBean()) {
                    is MieruBean -> {
                        val configFile = writeSidecarFile(cacheDir, "mieru-", ".json", config)
                        processes.start(
                            listOf(initPlugin("mieru-plugin").path, "run"),
                            mieruEnvironment(configFile),
                        )
                    }

                    is NaiveBean -> {
                        val configFile = writeSidecarFile(cacheDir, "naive-", ".json", config)
                        val env = mutableMapOf<String, String>()
                        bean.certificates?.takeIf { it.isNotBlank() }?.let { certificates ->
                            val certFile = writeSidecarFile(cacheDir, "naive-", ".crt", certificates)
                            env["SSL_CERT_FILE"] = certFile.absolutePath
                        }
                        processes.start(listOf(initPlugin("naive-plugin").path, configFile.absolutePath), env)
                    }
                }
            }
        }
        box.start()
    }

    private suspend fun pendingExternalPorts(ports: Collection<Int>, timeoutMillis: Long) = withContext(Dispatchers.IO) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        val pending = ports.toMutableSet()
        while (pending.isNotEmpty() && SystemClock.elapsedRealtime() < deadline && processes.isActive) {
            ensureActive()
            if (!processes.isActive) break
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val port = iterator.next()
                try {
                    Socket().use { it.connect(InetSocketAddress(LOCALHOST, port), 100) }
                    iterator.remove()
                } catch (_: IOException) {
                }
            }
            if (pending.isNotEmpty()) {
                if (!processes.isActive) break
                delay(50)
            }
        }
        pending
    }

    /**
     * Starts the config's sidecars, one per identity, and waits for them to listen against one deadline, before the
     * core starts. The service starts without one that does not listen in time: that profile stays inert. A test
     * needs every one, tells a key a sidecar of another process holds from a child that did not start, and fails when
     * one ends during it (a VPN start sweeps the test's children too).
     */
    internal suspend fun startTailcat() {
        val started = HashSet<String>()
        // Off the caller's thread, the service's main one: a start looks for the executable and spawns the child.
        withContext(Dispatchers.IO) {
            for ((id, sidecar) in config.tailcatSidecars) {
                // One child per identity: a second would only find the key busy.
                val identity = sidecar.identity
                val reserved = identity == null || synchronized(tailcatReservations) { identity in tailcatReservations }
                if (!reserved || (identity != null && !started.add(identity))) {
                    Logs.w("Tailcat sidecar: device key in use, not started")
                    continue
                }
                if (tailcatHeld.containsKey(id)) continue
                // Into an empty place only: a release that ran first may have started this profile's child already.
                installTailcatSidecar(id, TailcatSidecarProcess(sidecar, ::onTailcatChanged), replacing = null)
            }
        }
        // The children started here: a release may put another in the map meanwhile, on another thread.
        val processes = synchronized(tailcatProcesses) { tailcatProcesses.values.toList() }
        if (processes.isEmpty()) return
        withTimeoutOrNull(if (isConnectionTest) TAILCAT_TEST_START_MS else TAILCAT_SERVICE_START_MS) {
            for (process in processes) process.state.first { it != TailcatSidecarProcess.State.Starting }
        }
        // A busy key is the reason, also when another sidecar did not start.
        if (isConnectionTest && processes.any { it.lastExitCode == 3 }) throw tailcatKeyInUse()
        for (process in processes) {
            if (process.state.value == TailcatSidecarProcess.State.Listening) continue
            if (!isConnectionTest) {
                Logs.w("Tailcat sidecar: not listening, the profile stays without it")
                process.notListening()
                continue
            }
            if (process.lastExitCode == 3) throw tailcatKeyInUse()
            throw IOException(app.getString(R.string.connection_test_tailcat_not_started))
        }
        tailcatReady = true
        // One that ended after it listened and before the line above, whose exit handler did not see the test ready:
        // its exit code is set before that handler reads the flag, so one of the two sees the other.
        if (isConnectionTest && processes.any { it.lastExitCode != null }) {
            throw IOException(app.getString(R.string.connection_test_tailcat_stopped))
        }
    }

    /**
     * Puts [process] in [id]'s place in place of [replacing] (null: an empty place) and starts it, all in one step with
     * the core's close, with holds and with other installations; false when it was not installed. Never while closing
     * (whatever is in place by then the close stops), never when another child is in place, never for a key this core
     * did not reserve (its key runs in another child). Without [generation] not while the profile is held; with one
     * only while that hold is still the profile's, which this ends.
     */
    internal fun installTailcatSidecar(
        id: Long,
        process: TailcatSidecarProcess,
        replacing: TailcatSidecarProcess?,
        generation: Long? = null,
        start: (TailcatSidecarProcess) -> Unit = { startSidecar(it, tailcatProtectPath()) },
    ): Boolean = synchronized(tailcatProcesses) {
        if (tailcatClosing || tailcatProcesses[id] !== replacing) return false
        val held = tailcatHeld.containsKey(id)
        if (generation == null && held) return false
        if (generation != null && (!held || tailcatHoldGenerations[id] != generation)) return false
        val identity = config.tailcatSidecars[id]?.identity
        if (identity != null && synchronized(tailcatReservations) { identity !in tailcatReservations }) {
            // Nothing to apply: the profile stays without a child, for its key.
            tailcatHeld.remove(id)
            return false
        }
        tailcatHeld.remove(id)
        tailcatProcesses[id] = process
        tailcatTags[id]?.let { releaseAdmission(it) }
        start(process)
        true
    }

    /**
     * Holds the profiles [ids] for [reason] until [releaseTailcat]. On the caller's thread, before it returns, the core
     * refuses their connections and their sidecars' lookups; stopping the children ([reapTailcat]) is cleanup only.
     */
    internal fun holdTailcat(ids: Collection<Long>, reason: TailcatHold) {
        val stopping = synchronized(tailcatProcesses) {
            if (tailcatClosing) return
            ids.mapNotNull { id ->
                val tag = tailcatTags[id] ?: return@mapNotNull null
                holdAdmission(tag)
                tailcatHeld[id] = reason
                tailcatHoldGenerations[id] = (tailcatHoldGenerations[id] ?: 0L) + 1
                tailcatProcesses[id]
            }
        }
        for (process in stopping) reapTailcat(process)
        onTailcatChanged()
    }

    /** Stops a held profile's child; its socket goes as it exits. */
    @OptIn(DelicateCoroutinesApi::class)
    internal open fun reapTailcat(process: TailcatSidecarProcess) {
        GlobalScope.launch(Dispatchers.IO) { process.stop() }
    }

    /**
     * Starts the held sidecars of [ids] again, each once its stopped child has exited and only if no other hold came
     * since: a later hold's own release replaces it, so one child runs whatever the releases overlap.
     */
    @OptIn(DelicateCoroutinesApi::class)
    internal fun releaseTailcat(ids: Collection<Long>) {
        for (id in ids) {
            val sidecar = config.tailcatSidecars[id]
            if (sidecar == null) {
                // No child to start: the hold of its outbound ends here.
                synchronized(tailcatProcesses) {
                    if (!tailcatClosing && tailcatHeld.remove(id) != null) tailcatTags[id]?.let { releaseAdmission(it) }
                }
                continue
            }
            val release = synchronized(tailcatProcesses) {
                if (tailcatHeld.containsKey(id)) TailcatRelease(tailcatProcesses[id], tailcatHoldGenerations[id] ?: 0L) else null
            } ?: continue
            GlobalScope.launch(Dispatchers.IO) {
                release.old?.state?.first { it == TailcatSidecarProcess.State.Stopped }
                val process = TailcatSidecarProcess(sidecar, ::onTailcatChanged)
                val installed = installTailcatSidecar(id, process, release.old, release.generation)
                onTailcatChanged()
                // The same wait as at the start: one still silent then is down until it listens.
                if (installed && !isConnectionTest) {
                    withTimeoutOrNull(TAILCAT_SERVICE_START_MS) { process.state.first { it != TailcatSidecarProcess.State.Starting } }
                    process.notListening()
                }
            }
        }
    }

    // Stops every sidecar and releases its identity only once its exit is confirmed: the child's own lock lasts until
    // then, and a reservation released earlier would let this process start a second child that finds the key busy.
    // An exit confirmed later releases that sidecar's identity then; the test's protect server is closed after the last.
    @OptIn(DelicateCoroutinesApi::class)
    private fun stopTailcat() {
        tailcatStopping = true
        tailcatNetworkChanges.close()
        val processes = synchronized(tailcatProcesses) {
            tailcatClosing = true
            LinkedHashMap(tailcatProcesses).also { tailcatProcesses.clear() }
        }
        val protect = tailcatProtect
        tailcatProtect = null
        val reservations = synchronized(tailcatReservations) {
            tailcatClosed = true
            HashMap(tailcatReservations).also { tailcatReservations.clear() }
        }
        val pending = ArrayList<Job>()
        for ((id, process) in processes) {
            val reservation = config.tailcatSidecars[id]?.identity?.let { reservations.remove(it) }
            if (process.stopBlocking()) {
                reservation?.close()
            } else {
                pending += GlobalScope.launch(Dispatchers.IO) {
                    process.state.first { it == TailcatSidecarProcess.State.Stopped }
                    reservation?.close()
                }
            }
        }
        // Identities whose sidecar was not started.
        reservations.values.forEach { it.close() }
        if (pending.isEmpty()) {
            protect?.close()
        } else if (protect != null) {
            GlobalScope.launch(Dispatchers.IO) {
                pending.joinAll()
                protect.close()
            }
        }
    }

    suspend fun awaitExternalProcessesReady(strict: Boolean = false) {
        if (!::processes.isInitialized || processes.processCount == 0) return
        val ports = config.externalIndex.flatMap { it.chain.keys }.distinct()
        if (ports.isEmpty()) return
        val timeout = DataStore.connectionTestTimeout.toLong().coerceAtLeast(1_000L)
        val pending = pendingExternalPorts(ports, if (strict) minOf(2_000L, timeout) else timeout)
        if (pending.isEmpty()) return
        if (!processes.isActive) {
            if (strict) throw IOException("sidecar process pool stopped before listener readiness")
            Logs.w("sidecar listener not ready on port(s): ${pending.joinToString()}; process pool already stopped")
            return
        }
        val message = "sidecar listener not ready on port(s): ${pending.joinToString()}"
        if (strict) throw IOException(message)
        Logs.w("$message; continuing (sing-box will retry the connection)")
    }

    // The child owns initialization and JNI calls. Cancellation joins it before close, so a
    // native object published late cannot escape cleanup or outlive its state lease.
    internal suspend fun <T> runProbe(query: suspend () -> T): T = withContext(Dispatchers.IO) {
        supervisorScope {
            val failure = CompletableDeferred<Nothing>()
            probeFailure = failure
            processes = GuardedProcessPool { failure.completeExceptionally(it) }
            val worker = async {
                init()
                ensureActive()
                this@BoxInstance.launch()
                ensureActive()
                awaitExternalProcessesReady(strict = true)
                ensureActive()
                if (failure.isCompleted) failure.await()
                query()
            }
            var ended: Throwable? = null
            try {
                select {
                    failure.onAwait { it }
                    worker.onAwait { it }
                }
            } catch (e: Throwable) {
                ended = e
                throw e
            } finally {
                withContext(NonCancellable) {
                    worker.cancelAndJoin()
                    try {
                        close()
                    } catch (e: Exception) {
                        // A cleanup error is the outcome of a successful query, but it must not
                        // replace the failure that ended the probe.
                        ended?.addSuppressed(e) ?: throw e
                    } finally {
                        processes.coroutineContext[Job]?.join()
                    }
                }
            }
        }
    }

    /**
     * Holds every Tailcat outbound of a service core that retires, before anything of it goes: no connection or lookup
     * of a stale UID route reaches a child from then until the native core has closed ([close] then opens them for a
     * successor). Called again by [close]. The holds are an owner of their own, and the core is closing from the same
     * step on: a release queued before installs nothing and ends no hold. A test's core routes no app to them: nothing
     * to hold.
     */
    internal fun retireTailcat() {
        if (isConnectionTest || !::config.isInitialized) return
        synchronized(tailcatProcesses) {
            tailcatClosing = true
            for (tag in tailcatTags.values) holdAdmission(tag, tailcatRetireOwner)
        }
    }

    // Set once a native close of this core failed: none of its holds is released after that, whatever a later close
    // returns (libcore answers a repeated close without retrying the cleanup).
    @Volatile
    private var nativeCloseFailed = false

    // After the native core closed: this core's holds go, before a successor starts, which may have the same tags. A
    // close that failed may leave an endpoint running: no hold goes, and the failure goes on. No successor follows in
    // this process: every service close runs in BaseService.killProcesses() -> data.proxy?.closeAndPersist() inside
    // runOnMainDispatcher, where the failure is uncaught; CrashHandler (set for every process in NekoBox.kt) ends :bg
    // itself (the crash screen it asks ProcessPhoenix for may be refused in the background), and with it libcore's holds
    // and DNS listeners. The sidecars exit as their stdin closes (libtailcat/README.md).
    private fun closeNativeThenOpenTailcat() {
        try {
            closeNative()
        } catch (e: Throwable) {
            nativeCloseFailed = true
            throw e
        }
        if (nativeCloseFailed) return
        synchronized(tailcatProcesses) {
            tailcatAdmissionHeld.forEach { (tag, owner) -> TailcatAdmission.release(tag, owner) }
            tailcatAdmissionHeld.clear()
        }
    }

    /** Closes the native core. */
    internal open fun closeNative() {
        if (::box.isInitialized) box.close()
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override fun close() {
        retireTailcat()
        try {
            try {
                try {
                    stopTailcat()
                } finally {
                    if (::processes.isInitialized) processes.close(GlobalScope + Dispatchers.IO)
                }
            } finally {
                closeNativeThenOpenTailcat()
            }
        } finally {
            cacheFiles.removeAll {
                it.delete()
                true
            }
            try {
                stateLease?.close()
            } finally {
                stateLease = null
                // Also after box.close() failed: the core reports an error only once every endpoint has closed. A panic
                // in one of its cleanups, which libcore returns as an error, could leave one running; keeping the lease
                // then would hold the keys until the app restarts, so it is released all the same.
                wireGuardLease?.close()
                wireGuardLease = null
            }
        }
        if (::config.isInitialized && config.tailscaleEndpoints.isNotEmpty()) {
            try {
                pruneTailscaleState(profileIds = config.tailscaleEndpoints.keys)
            } catch (_: Exception) {
                // Best-effort housekeeping must not replace the probe result or its failure.
                Logs.w("Tailscale state cleanup deferred")
            }
        }
    }
}
