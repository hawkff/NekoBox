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
import kotlinx.coroutines.runBlocking
import libcore.BoxPlatformInterface
import libcore.Libcore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.NativeInterface
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.bg.BaseService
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
        assertNull(TailcatLease.tryReserve(identity, precheck = true))
        // Another socket name does not make it another identity.
        val second = child(key.privateKey, identity, "w3-one-b")
        assertFalse(second.awaitListening(5_000L))
        assertEquals("key_busy", second.lastError)
        assertTrue(second.stop())
        assertTrue(first.stop())
        TailcatLease.tryReserve(identity, precheck = true)!!.close()
    }

    @Test
    fun aTestStartsItsSidecarUnderTheReservationAndItsOwnProtectServer() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        val sidecar = TailcatSidecar("w3", "tailcat/w3-probe.sock", config(key.privateKey, "w3-probe"), identity)
        val probe = object : BoxInstance(ProxyEntity(id = 31, groupId = 1)) {
            override fun buildConfig() {
                config = ConfigBuildResult("{}", emptyList(), 31, emptyMap(), emptyMap(), -1, tailcatSidecars = mapOf(31L to sidecar))
            }

            // The lease and the sidecar only: no core.
            override suspend fun loadConfig() = Unit

            override fun launch() = startTailcat()
        }
        val protect = probe.runProbe {
            assertEquals(TailcatSidecarProcess.State.Listening, probe.tailcatProcesses.getValue(31L).state.value)
            assertNull(TailcatLease.tryReserve(identity, precheck = false))
            val socket = noBackup.list()!!.single { it.startsWith("tailcat-probe-${Os.getpid()}-") }
            val mode = Os.lstat(File(noBackup, socket).path).st_mode
            assertTrue(OsConstants.S_ISSOCK(mode))
            assertEquals("600".toInt(8), mode and "777".toInt(8))
            socket
        }
        // After the child's confirmed exit: the key is free and the protect server gone.
        TailcatLease.tryReserve(identity, precheck = true)!!.close()
        assertFalse(File(noBackup, protect).exists())
        assertTrue(tailcatChildren(Os.getpid()).isEmpty())
    }

    @Test
    fun aKeyTheServiceProcessRunsFailsATestAtOnceAndIsFreeAtOnceAfterItsStop() = runBlocking {
        val key = TailcatTools.generateKey()
        val identity = TailcatIdentity.leaseName(key.publicKey)
        assertTrue(gate("start", spec(key.privateKey, "w3-bg"))!!.startsWith("state=Listening"))
        val bg = serviceProcess()
        val bgChild = tailcatChildren(bg).single()
        assertNull(TailcatLease.tryReserve(identity, precheck = true))
        // A test of a profile with that key in this process starts no second child.
        val before = tailcatChildren(null)
        val failure = runCatching { TestInstance(ProxyEntity(id = 32, groupId = 1), TailcatAccess.STATUS_URL, 3_000, prepared(32, key.privateKey, identity)).doTest() }.exceptionOrNull()
        assertEquals("tailcat_key_in_use", (failure as ConnectionTestFailure).code)
        assertEquals(before, tailcatChildren(null))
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
        assertNull(TailcatLease.tryReserve(identity, precheck = true))
        Os.kill(bg, OsConstants.SIGKILL)
        // The child's stdin closes with its parent: it exits, and its lock goes with it.
        val deadline = System.nanoTime() + 10_000_000_000L
        var reservation: TailcatLease.Reservation? = null
        while (reservation == null && System.nanoTime() < deadline) {
            reservation = TailcatLease.tryReserve(identity, precheck = true)
            Thread.sleep(20)
        }
        assertNotNull(reservation)
        reservation!!.close()
        while (alive(bgChild) && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse(alive(bgChild))
        // The key is this process's now: its own child takes the lock without waiting for anyone.
        val mine = child(key.privateKey, identity, "w3-after-kill")
        assertTrue(mine.awaitListening())
        // Past the key's lock: its next step refuses the fictional address.
        assertEquals("address_invalid", mine.lastError)
    }

    @Test
    fun theTestsProtectServerProtectsAsThisProcessDoesWhenTheRequestArrives() {
        // Its protocol: one descriptor in, byte 1 out; nothing out on a failure.
        val calls = AtomicInteger()
        TailcatProbeProtect { calls.incrementAndGet() }.use { assertEquals(1, request(it.name)) }
        assertEquals(1, calls.get())
        TailcatProbeProtect { throw IOException("refused") }.use { assertEquals(-1, request(it.name)) }

        // As this process's own cores: a known stopped service needs no protection. A VPN that starts during the test
        // covers the child's later sockets through the service's protect server, and its absence fails them.
        val state = DataStore.serviceState
        val protected = AtomicInteger()
        val native = NativeInterface()
        val counting = object : BoxPlatformInterface by native {
            override fun autoDetectInterfaceControl(fd: Int) {
                protected.incrementAndGet()
            }
        }
        initCore(counting)
        try {
            TailcatProbeProtect().use { server ->
                DataStore.serviceState = BaseService.State.Stopped
                assertEquals(1, request(server.name))
                assertEquals(0, protected.get())
                DataStore.serviceState = BaseService.State.Connecting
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

    private fun prepared(id: Long, privateKey: String, identity: String) = ConfigBuildResult(
        "{}",
        emptyList(),
        id,
        emptyMap(),
        emptyMap(),
        -1,
        tailcatSidecars = mapOf(id to TailcatSidecar("w3", "tailcat/w3-$id.sock", config(privateKey, "w3-$id"), identity)),
    )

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
