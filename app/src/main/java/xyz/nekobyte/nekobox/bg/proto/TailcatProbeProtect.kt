package xyz.nekobyte.nekobox.bg.proto

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import libcore.Libcore
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private val PROBE_SOCKET = Regex("tailcat-probe-(\\d+)-\\d+\\.protect")

/**
 * How a test's protect server protects a socket of its sidecar, as the request arrives: by this process's VPN service,
 * else through the service's protect server (libcore's protect_path), which a VPN that starts during the test also
 * provides. Only when neither protects it, and the service itself says the VPN is stopped with no tunnel held and no
 * restart pending ([stopped]), does the socket go unprotected, since then nothing would route it into a tunnel.
 * Otherwise it is refused and the child's dial fails. Stricter than NativeInterface.autoDetectInterfaceControl, the
 * rule of this process's own cores, which trusts the state this process last heard of.
 */
internal fun tailcatTestProtection(stopped: () -> Boolean, forward: (Int) -> Unit = { Libcore.protectSocket(it) }): (Int) -> Unit = { fd ->
    val vpn = DataStore.vpnService
    if (vpn != null) {
        if (!vpn.protect(fd)) throw IOException("VPN socket protection failed")
    } else {
        try {
            forward(fd)
        } catch (e: Exception) {
            if (!stopped()) throw e
        }
    }
}

/** Removes the test protect sockets in [directory] whose process is gone; a live owner's stay. */
internal fun removeStaleProbeSockets(directory: File) {
    for (file in directory.listFiles().orEmpty()) {
        val pid = PROBE_SOCKET.matchEntire(file.name)?.groupValues?.get(1) ?: continue
        if (!File("/proc/$pid").exists()) file.delete()
    }
}

/**
 * The protect server of a test's sidecars, which may run in a process without the VPN's: the Android sidecar does not
 * start without one. Serves libcore's protect protocol (one descriptor in, byte 1 out on success, nothing on failure)
 * on a 0600 socket under no_backup, protecting each socket by [protect] ([tailcatTestProtection]).
 */
internal class TailcatProbeProtect(private val protect: (Int) -> Unit) : Closeable {
    /** TAILCAT_PROTECT_PATH for the child: relative to no_backup, its working directory. */
    val name = "tailcat-probe-${Os.getpid()}-${serial.incrementAndGet()}.protect"
    private val file = File(NekoBox.application.noBackupFilesDir, name)
    private val socket = LocalSocket()
    private val server: LocalServerSocket

    init {
        // Left by killed processes, also one that had this process id.
        removeStaleProbeSockets(file.parentFile!!)
        file.delete()
        try {
            socket.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.chmod(file.path, "600".toInt(8))
            server = LocalServerSocket(socket.fileDescriptor)
        } catch (e: Exception) {
            socket.close()
            file.delete()
            throw e
        }
        thread(name = "tailcat-probe-protect", isDaemon = true) {
            while (true) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) { serve(client) }
            }
        }
    }

    private fun serve(client: LocalSocket) = client.use {
        try {
            // A client that connects and never sends must not pin this thread.
            it.soTimeout = 5_000
            if (it.inputStream.read() < 0) return@use
            val fds = it.ancillaryFileDescriptors.orEmpty()
            try {
                if (fds.size != 1) return@use
                ParcelFileDescriptor.dup(fds[0]).use { fd -> protect(fd.fd) }
                it.outputStream.write(1)
            } finally {
                fds.forEach(Os::close)
            }
        } catch (_: Exception) {
            // No byte: the child fails the dial. Fixed text, as the launcher's logs.
            Logs.w("Tailcat test sidecar: socket protection failed")
        }
    }

    override fun close() {
        try {
            // Closing alone does not wake a thread blocked in accept.
            Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (_: Exception) {
        }
        server.close()
        socket.close()
        file.delete()
    }

    private companion object {
        val serial = AtomicInteger()
    }
}
