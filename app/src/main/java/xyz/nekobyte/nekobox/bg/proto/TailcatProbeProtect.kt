package xyz.nekobyte.nekobox.bg.proto

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import xyz.nekobyte.nekobox.NativeInterface
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private val PROBE_SOCKET = Regex("tailcat-probe-(\\d+)-\\d+\\.protect")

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
 * on a 0600 socket under no_backup, and protects each socket as this process protects its own cores' sockets
 * ([NativeInterface.autoDetectInterfaceControl]), as the request arrives: nothing while the service is known to be
 * stopped, through the service's protect server once it is not, so a VPN that starts during the test also covers the
 * child's later sockets.
 */
internal class TailcatProbeProtect(private val protect: (Int) -> Unit = NativeInterface()::autoDetectInterfaceControl) : Closeable {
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
