package xyz.nekobyte.nekobox.bg.proto

import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import libcore.BoxPlatformInterface
import libcore.Libcore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.NativeInterface
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.Executable
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.debug.TailcatGateReceiver
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult
import xyz.nekobyte.nekobox.fmt.ConfigBuildResult.TailcatSidecar
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatIdentity
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The bundled sidecar's identity lock against this app's reservations, within this process and against the service
 * process (:bg, through the debug gate receiver). Keys are made here; the address is fictional, so no child dials.
 */
@RunWith(AndroidJUnit4::class)
class TailcatLeaseDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val noBackup = context.noBackupFilesDir
    private val executable = File(context.applicationInfo.nativeLibraryDir, "libtailcat.so").path
    private val children = mutableListOf<TailcatSidecarProcess>()

    @After
    fun tearDown() = runBlocking {
        children.forEach { it.stop() }
        gate("stop")
        Unit
    }

    @Test
    fun theSidecarLocksTheLeaseNameAndASecondChildInThisProcessFindsItBusy() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        val first = child(key.privateKey, identity, "w3-one-a")
        assertTrue(first.awaitListening())
        // The name the app computes is the file the sidecar locks.
        assertTrue(File(noBackup, "tailcat-locks/$identity.lock").isFile)
        // Another socket name does not make it another identity.
        val second = child(key.privateKey, identity, "w3-one-b")
        assertFalse(second.awaitListening(5_000L))
        assertEquals("key_busy", second.lastError)
        assertTrue(second.stop())
        assertTrue(first.stop())
    }

    @Test
    fun aTestStartsItsSidecarUnderTheReservationAndItsOwnProtectServer() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        val probe = Probe(mapOf(31L to sidecar(31, key.privateKey, identity)))
        val protect = probe.runProbe {
            assertEquals(TailcatSidecarProcess.State.Listening, probe.tailcatProcesses.getValue(31L).state.value)
            assertNull(TailcatLease.tryReserve(identity))
            val socket = noBackup.list()!!.single { it.startsWith("tailcat-probe-${Os.getpid()}-") }
            val mode = Os.lstat(File(noBackup, socket).path).st_mode
            assertTrue(OsConstants.S_ISSOCK(mode))
            assertEquals("600".toInt(8), mode and "777".toInt(8))
            socket
        }
        // After the child's confirmed exit: the key is free and the protect server gone.
        TailcatLease.tryReserve(identity)!!.close()
        assertFalse(File(noBackup, protect).exists())
        assertTrue(tailcatChildren(Os.getpid()).isEmpty())
        assertEquals(1, probe.started.single().generations)
    }

    @Test
    fun aKeyTheServiceProcessRunsFailsATestWithOneChildAndIsFreeAtOnceAfterItsStop() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        assertTrue(gate("start", spec(key.privateKey, "w3-bg"))!!.startsWith("state=Listening"))
        val bg = serviceProcess()
        val bgChild = tailcatChildren(bg).single()
        // A test of a profile with that key in this process: its one child finds the key's lock held, exits 3, and the
        // test says the key is in use, without a second try.
        val probe = Probe(mapOf(32L to sidecar(32, key.privateKey, identity)))
        val failure = runCatching { probe.runProbe { 1 } }.exceptionOrNull()
        assertEquals("tailcat_key_in_use", (failure as ConnectionTestFailure).code)
        assertEquals(3, probe.started.single().lastExitCode)
        assertEquals(1, probe.started.single().generations)
        assertTrue(tailcatChildren(Os.getpid()).isEmpty())
        assertTrue(alive(bgChild))
        // Close, then take the key again at once from this process.
        assertEquals("stopped", gate("stop"))
        assertFalse(alive(bgChild))
        val mine = child(key.privateKey, identity, "w3-after-bg")
        assertTrue(mine.awaitListening())
        // Past the key's lock: its next step refuses the fictional address.
        assertEquals("address_invalid", mine.lastError)
    }

    @Test
    fun aKilledServiceProcessLeavesNoSidecarWithTheKey() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        assertTrue(gate("start", spec(key.privateKey, "w3-killed"))!!.startsWith("state=Listening"))
        val bg = serviceProcess()
        val bgChild = tailcatChildren(bg).single()
        Os.kill(bg, OsConstants.SIGKILL)
        // The child's stdin closes with its parent: it exits, and its lock goes with it.
        val deadline = System.nanoTime() + 10_000_000_000L
        while (alive(bgChild) && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse(alive(bgChild))
        // A child of this process takes the lock within two seconds, so without waiting the three a held lock costs.
        val mine = child(key.privateKey, identity, "w3-after-kill")
        assertTrue(mine.awaitListening())
        // Past the key's lock: its next step refuses the fictional address.
        assertEquals("address_invalid", mine.lastError)
    }

    @Test
    fun aTestFailsWhenAVpnStartSweepsItsSidecar() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        val probe = Probe(mapOf(33L to sidecar(33, key.privateKey, identity)))
        val failure = runCatching {
            probe.runProbe {
                Executable.killAll()
                delay(10_000)
                1
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(context.getString(R.string.connection_test_tailcat_stopped), failure!!.message)
        // Not started again: one generation, and no child left.
        assertEquals(1, probe.started.single().generations)
        assertTrue(tailcatChildren(Os.getpid()).isEmpty())
        TailcatLease.tryReserve(identity)!!.close()
    }

    @Test
    fun theServiceWaitsTwoSecondsForAllItsSidecarsAndStartsWithoutOneThatDoesNotListen() = runBlocking {
        val free = TailcatTools.generateKey()
        val busy = TailcatTools.generateKey()
        val busyIdentity = TailcatIdentity.leaseName(busy.publicKey)
        // Another child holds the second key: the service's child waits three seconds for its lock.
        val holder = child(busy.privateKey, busyIdentity, "w3-holder")
        assertTrue(holder.awaitListening())
        val service = Probe(linkedMapOf(34L to sidecar(34, busy.privateKey, busyIdentity), 35L to sidecar(35, free.privateKey, TailcatIdentity.leaseName(free.publicKey))), connectionTest = false)
        service.init()
        val started = System.nanoTime()
        service.startTailcat()
        val waited = System.nanoTime() - started
        assertTrue("waited $waited ns", waited in 1_900_000_000L..2_900_000_000L)
        assertEquals(TailcatSidecarProcess.State.Listening, service.tailcatProcesses.getValue(35L).state.value)
        assertEquals(TailcatSidecarProcess.State.Starting, service.tailcatProcesses.getValue(34L).state.value)
        service.close()
    }

    @Test
    fun theTestsProtectServerLetsASocketGoUnprotectedOnlyWhenTheServiceSaysTheVpnIsStoppedForGood() {
        // Its protocol: one descriptor in, byte 1 out; nothing out on a failure.
        val calls = AtomicInteger()
        TailcatProbeProtect { calls.incrementAndGet() }.use { assertEquals(1, request(it.name)) }
        assertEquals(1, calls.get())
        TailcatProbeProtect { throw IOException("refused") }.use { assertEquals(-1, request(it.name)) }

        val state = DataStore.serviceState
        val protected = AtomicInteger()
        val native = NativeInterface()
        val counting = object : BoxPlatformInterface by native {
            override fun autoDetectInterfaceControl(fd: Int) {
                protected.incrementAndGet()
            }
        }
        var stoppedForGood = true
        initCore(counting)
        try {
            Libcore.serveProtect(false)
            TailcatProbeProtect(tailcatTestProtection(stopped = { stoppedForGood })).use { server ->
                // No protect server and the service says the VPN is stopped for good: nothing to protect from.
                assertEquals(1, request(server.name))
                assertEquals(0, protected.get())
                // A callback that has not arrived yet: this process still thinks Stopped, the service does not (a
                // start on its way, or a kill switch restart holding the tunnel). Refused. Idle is no stop either.
                stoppedForGood = false
                for (cached in listOf(BaseService.State.Stopped, BaseService.State.Idle)) {
                    DataStore.serviceState = cached
                    assertEquals(-1, request(server.name))
                }
                // The service's protect server is up (a VPN that started during the test): protected through it.
                Libcore.serveProtect(true)
                assertEquals(1, request(server.name))
                assertEquals(1, protected.get())
                Libcore.serveProtect(false)
                assertEquals(-1, request(server.name))
            }
        } finally {
            DataStore.serviceState = state
            Libcore.serveProtect(false)
            initCore(native)
        }
    }

    private fun initCore(control: BoxPlatformInterface) = Libcore.initCore(
        context.packageName,
        context.cacheDir.absolutePath + "/",
        context.filesDir.absolutePath + "/",
        NekoBox.application.externalAssets.absolutePath + "/",
        DataStore.logBufSize,
        DataStore.logLevel > 0,
        NativeInterface(),
        control,
        LocalResolverImpl,
    )

    // A client as the sidecar is one: the reply byte, or -1 when the server closed without one.
    private fun request(name: String): Int = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(noBackup, name).path, LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = 10_000
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            socket.setFileDescriptorsForSend(arrayOf(pipe[0].fileDescriptor))
            socket.outputStream.write(1)
            socket.inputStream.read()
        } finally {
            pipe.forEach { it.close() }
        }
    }

    private fun config(privateKey: String, socket: String) = JSONObject()
        .put("v", 1)
        .put("address", "tcEXAMPLEonlyNOTaREALaddress")
        .put("client_key", privateKey)
        .put("socket", "tailcat/$socket.sock")
        .put("dns_socket", "tailcat/$socket.dns.sock")
        .toString()

    private fun sidecar(id: Long, privateKey: String, identity: String) = TailcatSidecar("w3", "tailcat/w3-$id.sock", config(privateKey, "w3-$id"), identity)

    // A core with the sidecars only, as a test's or as the service's: its reservations, children and protect server.
    private class Probe(private val sidecars: Map<Long, TailcatSidecar>, private val connectionTest: Boolean = true) : BoxInstance(ProxyEntity(id = sidecars.keys.first(), groupId = 1)) {
        val started = mutableListOf<TailcatSidecarProcess>()

        override val isConnectionTest get() = connectionTest

        override fun buildConfig() {
            config = ConfigBuildResult("{}", emptyList(), profile.id, emptyMap(), emptyMap(), -1, tailcatSidecars = sidecars)
        }

        // Nothing listens on the service's protect path, which a child that never dials does not need.
        override fun tailcatProtectPath() = if (connectionTest) super.tailcatProtectPath() else "tailcat-w3-no-protect"

        override fun startSidecar(process: TailcatSidecarProcess, protectPath: String?) {
            started += process
            super.startSidecar(process, protectPath)
        }

        override suspend fun loadConfig() = Unit

        override suspend fun launch() = startTailcat()
    }

    // A child of this process, started as a core's would be; nothing listens on its protect path, which a child that
    // never dials does not need.
    private fun child(privateKey: String, identity: String, socket: String) = TailcatSidecarProcess(TailcatSidecar("w3", "tailcat/$socket.sock", config(privateKey, socket), identity)).also {
        children += it
        it.start(executable, "tailcat-w3-no-protect")
    }

    private fun spec(privateKey: String, socket: String): File {
        val config = File(context.filesDir, "$socket.config").apply { writeText(config(privateKey, socket)) }
        return File(context.filesDir, "$socket.spec").apply {
            writeText(JSONObject().put("socket", "tailcat/$socket.sock").put("config_file", config.path).put("protect", "missing").toString())
        }
    }

    // The gate receiver runs in :bg and answers with the sidecar's state.
    private fun gate(command: String, spec: File? = null): String? {
        val answer = CompletableFuture<String?>()
        val thread = HandlerThread("tailcat-w3-gate").apply { start() }
        try {
            val intent = Intent(context, TailcatGateReceiver::class.java).putExtra("command", command)
            spec?.let { intent.putExtra("spec", it.path) }
            val result = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    answer.complete(resultData)
                }
            }
            context.sendOrderedBroadcast(intent, null, result, Handler(thread.looper), Activity.RESULT_OK, null, null)
            return answer.get(30, TimeUnit.SECONDS)
        } finally {
            thread.quitSafely()
        }
    }

    private fun serviceProcess() = context.getSystemService(ActivityManager::class.java).runningAppProcesses.single { it.processName.endsWith(":bg") }.pid

    // Running libtailcat.so processes, of [parent] only when given.
    private fun tailcatChildren(parent: Int?): Set<Int> = File("/proc").listFiles().orEmpty().mapNotNull { it.name.toIntOrNull() }.filter { pid ->
        val command = runCatching { File("/proc/$pid/cmdline").readText().substringBefore('\u0000') }.getOrDefault("")
        command.endsWith("/libtailcat.so") && alive(pid) && (parent == null || stat(pid)?.getOrNull(1) == parent.toString())
    }.toSet()

    // A zombie has ended: its descriptors, the lock with them, are gone.
    private fun alive(pid: Int) = stat(pid)?.let { it[0] != "Z" } == true

    // State and parent process id, from after the command name, which may hold spaces.
    private fun stat(pid: Int) = runCatching { File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ') }.getOrNull()
}
