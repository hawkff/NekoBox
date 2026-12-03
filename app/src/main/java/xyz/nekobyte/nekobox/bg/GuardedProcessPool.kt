package xyz.nekobyte.nekobox.bg

import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.utils.Commandline
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

internal fun shouldFailAfterProcessExit(processUptimeMillis: Long) = processUptimeMillis < 1_000L

/** Restart.Backoff's schedule: the delay before the next start, or null when supervision ends. */
internal class RestartBackoff {
    private var delayMillis = 0L
    private var quickExits = 0

    fun next(uptimeMillis: Long, exitCode: Int): Long? {
        // The child's own verdict that a restart cannot help (I1: cannot listen, config unreadable).
        if (exitCode == 2) return null
        if (uptimeMillis >= 60_000L) delayMillis = 0
        quickExits = if (uptimeMillis < 10_000L) quickExits + 1 else 0
        if (quickExits >= 5) return null
        delayMillis = (delayMillis * 2).coerceIn(1_000L, 60_000L)
        return delayMillis
    }
}

class GuardedProcessPool(
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onFatal: suspend (IOException) -> Unit,
) : CoroutineScope {
    companion object {
        private val pid by lazy {
            Class.forName("java.lang.ProcessManager\$ProcessImpl").getDeclaredField("pid")
                .apply { isAccessible = true }
        }
    }

    /**
     * What an exit does. Fatal: an exit within a second calls onFatal. Backoff: see [RestartBackoff]; never onFatal.
     * Once: no restart, onGiveUp at the first exit.
     */
    enum class Restart { Fatal, Backoff, Once }

    inner class Guard(
        private val cmd: List<String>,
        private val env: Map<String, String>,
        private val restart: Restart,
        private val clearEnvironment: Boolean,
        private val stdin: (() -> String)?,
        private val onExit: (Int) -> Unit,
        private val onStdout: (line: String, live: Boolean) -> Unit,
        private val onGiveUp: (IOException) -> Unit,
    ) {
        private val stdinLock = Any()
        private var startedAt = 0L

        // Stdout and exit arrive on separate threads: under this lock, a generation's events stop once its exit is seen.
        private val eventLock = Any()
        private var generation = 0

        /** How many generations started. */
        val generations get() = synchronized(stdinLock) { generation }
        private var exitedGeneration = 0
        private lateinit var process: Process
        private var commands: OutputStream? = null

        // Completed by the generation's waitFor thread: the only proof that it exited.
        @Volatile
        private var exited = CompletableDeferred<Int>()

        private fun streamLogger(input: InputStream, logger: (String) -> Unit) = try {
            input.bufferedReader().forEachLine(logger)
        } catch (_: IOException) {
        }

        fun start() {
            val proc = ProcessBuilder(cmd).directory(NekoBox.application.noBackupFilesDir).apply {
                if (clearEnvironment) environment().clear()
                environment().putAll(env)
            }.start()
            startedAt = SystemClock.elapsedRealtime()
            // A generation is published only after its config line: a command written first would be read as the config.
            synchronized(stdinLock) {
                // The pipe stays open: the child reads commands from it and exits when it closes.
                commands = proc.outputStream
                if (stdin != null) {
                    try {
                        beforeConfigWrite?.invoke()
                        proc.outputStream.apply {
                            write("${stdin()}\n".toByteArray())
                            flush()
                        }
                    } catch (_: IOException) {
                        // Watched and reaped like any generation, but never a command target: its config may be partial.
                        commands = null
                    }
                }
                exited = CompletableDeferred()
                process = proc
                generation += 1
            }
        }

        /** Writes one line to the running child's stdin; false when it is not running. */
        fun writeLine(line: String) = writeLine { line }

        /**
         * Writes the line [line] makes to the running child's stdin, made under the lock a start writes its config under;
         * a null line writes nothing.
         */
        fun writeLine(line: () -> String?) = synchronized(stdinLock) {
            val target = commands ?: return@synchronized false
            val text = line() ?: return@synchronized true
            try {
                target.apply {
                    write("$text\n".toByteArray())
                    flush()
                }
                true
            } catch (_: IOException) {
                false
            }
        }

        private fun watchProcess(cmdName: String, exitChannel: Channel<Int>) {
            val proc = process
            val exit = exited
            val current = generation
            thread(name = "stderr-$cmdName") {
                streamLogger(proc.errorStream) {
                    Logs.sink("[$cmdName] ${Commandline.redactProcessOutput(it)}")
                }
            }
            thread(name = "stdout-$cmdName") {
                streamLogger(proc.inputStream) {
                    Logs.sink("[$cmdName] ${Commandline.redactProcessOutput(it)}")
                    val line = it
                    val deliver = { synchronized(eventLock) { onStdout(line, exitedGeneration < current) } }
                    stdoutEventHook?.invoke(deliver) ?: deliver()
                }
            }
            // Each process owns a buffered channel so teardown cannot wait on a later generation.
            thread(name = "waitFor-$cmdName") {
                val code = proc.waitFor()
                // The fence comes first: once the exit is confirmed to anyone, no event of this generation counts.
                synchronized(eventLock) {
                    exitedGeneration = maxOf(exitedGeneration, current)
                    onExit(code)
                }
                exit.complete(code)
                afterExitConfirmed?.invoke()
                try {
                    proc.outputStream.close()
                } catch (_: IOException) {
                }
                if (exitChannel.trySendBlocking(code).isFailure) {
                    Logs.w("$cmdName: could not deliver exit code $code (channel closed)")
                }
            }
        }

        private fun signalProcess(signal: Int) {
            try {
                Os.kill(pid.get(process) as Int, signal)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ESRCH) Logs.w(e)
            } catch (e: ReflectiveOperationException) {
                Logs.w(e)
            }
        }

        private suspend fun terminateProcess(exitChannel: Channel<Int>): Int? = withContext(NonCancellable) {
            exitChannel.tryReceive().getOrNull()?.let { return@withContext it }
            process.destroy()
            withTimeoutOrNull(1000) { exitChannel.receive() }?.let { return@withContext it }
            when {
                forceKill != null -> forceKill!!(process)
                Build.VERSION.SDK_INT >= 26 -> process.destroyForcibly()
                else -> signalProcess(OsConstants.SIGKILL)
            }
            withTimeoutOrNull(1000) { exitChannel.receive() }
        }

        /** Waits for the current generation's exit as waitFor reports it; false when it is not confirmed in time. */
        suspend fun awaitExit(timeoutMillis: Long) = withTimeoutOrNull(timeoutMillis) { exited.await() } != null

        /** Runs [action] once the current generation's exit is confirmed, at once when it already is. */
        fun whenExited(action: () -> Unit) {
            exited.invokeOnCompletion { action() }
        }

        suspend fun looper() {
            var running = true
            var currentExitChannel: Channel<Int>? = null
            val cmdName = File(cmd.first()).nameWithoutExtension
            val backoff = if (restart == Restart.Backoff) RestartBackoff() else null
            try {
                while (true) {
                    val exitChannel = Channel<Int>(capacity = 1)
                    currentExitChannel = exitChannel
                    watchProcess(cmdName, exitChannel)
                    val exitCode = exitChannel.receive()
                    running = false
                    currentExitChannel = null
                    exitChannel.close()
                    beforeExitHandled?.invoke()
                    if (restart == Restart.Once) throw IOException("$cmdName exited (exit code: $exitCode)")
                    val uptime = SystemClock.elapsedRealtime() - startedAt
                    if (backoff == null && shouldFailAfterProcessExit(uptime)) {
                        throw IOException("$cmdName exited (exit code: $exitCode)")
                    }
                    when (exitCode) {
                        128 + OsConstants.SIGKILL -> Logs.w("$cmdName was killed")
                        else -> Logs.w(IOException("$cmdName unexpectedly exits with code $exitCode"))
                    }
                    if (backoff != null) {
                        val wait = backoff.next(uptime, exitCode) ?: throw IOException("$cmdName exited (exit code: $exitCode)")
                        delay(wait)
                    }
                    Logs.i("restart process: ${Commandline.toRedactedString(cmd)} (last exit code: $exitCode)")
                    start()
                    running = true
                }
            } catch (e: IOException) {
                Logs.w("error occurred. stop guard: ${Commandline.toRedactedString(cmd)}")
                if (restart == Restart.Fatal) this@GuardedProcessPool.launch(Dispatchers.Main.immediate) { onFatal(e) } else onGiveUp(e)
            } finally {
                // A stop ends this generation's events now, before its exit is confirmed.
                synchronized(eventLock) { exitedGeneration = generation }
                val exitChannel = currentExitChannel
                if (running && exitChannel != null) {
                    terminateProcess(exitChannel)
                } else if (running) {
                    process.destroy()
                }
            }
        }
    }

    override val coroutineContext = dispatcher + Job()
    var processCount = 0

    // Replaces the SIGKILL of a stop, to simulate a kernel that confirms the exit late.
    @VisibleForTesting
    internal var forceKill: ((Process) -> Unit)? = null

    // Runs before each config write, to make one fail.
    @VisibleForTesting
    internal var beforeConfigWrite: (() -> Unit)? = null

    // Runs on the stdout thread with each event's delivery, to deliver one late.
    @VisibleForTesting
    internal var stdoutEventHook: ((deliver: () -> Unit) -> Unit)? = null

    // Runs on the waiter thread once an exit is fenced and confirmed.
    @VisibleForTesting
    internal var afterExitConfirmed: (() -> Unit)? = null

    // Runs on the looper once it has the exit, before the restart policy: holding it holds the next generation.
    @VisibleForTesting
    internal var beforeExitHandled: (() -> Unit)? = null

    /**
     * Starts and supervises one child. [stdin] gives the line written at every start, as that start makes it. [clearEnvironment] gives the
     * child only [env] instead of this process's environment. [onExit] runs when a generation's exit is confirmed;
     * [onStdout] gets each line with live false once that is so, for diagnostics only. [onGiveUp] replaces onFatal for [Restart.Backoff] and [Restart.Once] when
     * supervision ends.
     */
    @MainThread
    fun start(
        cmd: List<String>,
        env: Map<String, String> = emptyMap(),
        restart: Restart = Restart.Fatal,
        clearEnvironment: Boolean = false,
        stdin: (() -> String)? = null,
        onExit: (Int) -> Unit = {},
        onStdout: (line: String, live: Boolean) -> Unit = { _, _ -> },
        onGiveUp: (IOException) -> Unit = {},
    ): Guard {
        Logs.i("start process: ${Commandline.toRedactedString(cmd)}")
        val guard = Guard(cmd, env, restart, clearEnvironment, stdin, onExit, onStdout, onGiveUp).apply {
            start()
            // Atomic: a close that comes before a dispatched looper runs must still reach its finally and stop the child.
            launch(start = CoroutineStart.ATOMIC) { looper() }
        }
        processCount += 1
        return guard
    }

    @MainThread
    fun close(scope: CoroutineScope) {
        cancel()
        coroutineContext[Job]!!.also { job -> scope.launch { job.cancelAndJoin() } }
    }
}
