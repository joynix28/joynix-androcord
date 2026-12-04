// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.userservice

import android.content.Context
import android.media.AudioFormat
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Entrée `app_process` du transport ADB intégré.
 *
 * Le processus tourne en UID shell (2000), comme le UserService Shizuku, et
 * réutilise exactement [AudioRecorderJob] + [WrappedShellContext]. La seule
 * différence est le transport : commandes et PCM passent par une socket
 * loopback authentifiée par jeton au lieu d’un Binder Shizuku.
 */
object AdbRecorderDaemonMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val opts = parseArgs(args)
        val port = opts["port"]?.toIntOrNull() ?: 49_321
        val token = opts["token"].orEmpty()
        Log.i(TAG, "AdbRecorderDaemonMain start uid=${Process.myUid()} port=$port")

        runCatching { Looper.prepareMainLooper() }
        HiddenApiBootstrap.enable()
        ServiceContext.primeFromMainThread()

        val daemon = Daemon(port, token)
        Thread({ daemon.serve() }, "androcord-adb-server").apply {
            isDaemon = true
            start()
        }
        Looper.loop()
    }

    private fun parseArgs(args: Array<String>): Map<String, String> {
        val out = mutableMapOf<String, String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (arg.startsWith("--") && i + 1 < args.size) {
                out[arg.removePrefix("--")] = args[i + 1]
                i += 2
            } else {
                i++
            }
        }
        return out
    }

    private const val TAG = "Callrec"
}

private class Daemon(
    private val port: Int,
    private val token: String,
) {
    private val captureContext: Context = run {
        val raw = ServiceContext.get()
        if (Process.myUid() == 0) {
            raw
        } else {
            runCatching { WrappedShellContext(raw) }
                .onFailure { Log.e(TAG, "WrappedShellContext failed; falling back to raw context", it) }
                .getOrDefault(raw)
        }
    }.also { Log.i(TAG, "ADB captureContext ready: ${it.javaClass.simpleName} pkg=${it.opPackageName}") }

    private val state = AtomicInteger(STATE_IDLE)
    private val lastError = AtomicReference<String?>(null)
    @Volatile private var uplinkJob: AudioRecorderJob? = null
    @Volatile private var downlinkJob: AudioRecorderJob? = null
    @Volatile private var session: Session? = null

    private class Session(val output: OutputStream) {
        val lock = Any()
        val readers = mutableListOf<Thread>()
        private val ready = CountDownLatch(1)

        fun awaitReady() {
            ready.await()
        }

        fun markReady() {
            ready.countDown()
        }
    }

    fun serve() {
        val server = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
        Log.i(TAG, "ADB daemon listening on 127.0.0.1:$port")
        while (true) {
            val socket = server.accept()
            Thread({ handle(socket) }, "androcord-adb-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(socket: Socket) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        try {
            socket.tcpNoDelay = true
            val auth = readLine(input)
            if (auth != "AUTH $token") {
                writeLine(output, "ERR authentification refusée")
                return
            }
            writeLine(output, "OK")
            while (true) {
                val line = readLine(input) ?: break
                val parts = line.split(' ')
                when (parts.firstOrNull()) {
                    "PING" -> writeLine(output, pingLine())
                    "STOP" -> {
                        val wasSessionSocket = session?.output === output
                        stopRecording()
                        if (!wasSessionSocket) writeLine(output, "OK")
                    }
                    "SHUTDOWN" -> {
                        stopRecording()
                        writeLine(output, "OK")
                        Log.i(TAG, "ADB daemon shutdown requested")
                        exitProcess(0)
                    }
                    "START_DUAL" -> {
                        if (parts.size < 4) {
                            writeLine(output, "ERR paramètres START_DUAL invalides")
                        } else {
                            val mask = startDual(
                                uplinkSource = parts[1].toIntOrNull() ?: -1,
                                downlinkSource = parts[2].toIntOrNull() ?: -1,
                                sampleRate = parts[3].toIntOrNull() ?: 16_000,
                                output = output,
                            )
                            writeStartOk(output, mask)
                        }
                    }
                    "START_SINGLE" -> {
                        if (parts.size < 4) {
                            writeLine(output, "ERR paramètres START_SINGLE invalides")
                        } else {
                            val ok = startSingle(
                                source = parts[1].toIntOrNull() ?: -1,
                                sampleRate = parts[2].toIntOrNull() ?: 16_000,
                                channelMask = parts[3].toIntOrNull() ?: AudioFormat.CHANNEL_IN_MONO,
                                output = output,
                            )
                            writeStartOk(output, ok)
                        }
                    }
                    else -> writeLine(output, "ERR commande inconnue")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ADB client ended: ${t.message}")
        } finally {
            if (session?.output === output) stopRecording()
            runCatching { socket.close() }
        }
    }

    private fun writeStartOk(output: OutputStream, value: Int) {
        val current = session
        if (value > 0 && current != null && current.output === output) {
            synchronized(current.lock) {
                writeLine(output, "OK $value")
            }
            current.markReady()
        } else {
            writeLine(output, "OK $value")
        }
    }

    private fun pingLine(): String {
        val err = lastError.get()?.let {
            Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8))
        } ?: "-"
        return "OK ${BuildConfig.VERSION_CODE_USERSERVICE} ${bypassHealth()} ${state.get()} $err"
    }

    private fun bypassHealth(): Int = when {
        Process.myUid() == 0 -> 2
        captureContext is WrappedShellContext -> captureContext.health.ordinal
        else -> 0
    }

    private fun startDual(
        uplinkSource: Int,
        downlinkSource: Int,
        sampleRate: Int,
        output: OutputStream,
    ): Int {
        if (!state.compareAndSet(STATE_IDLE, STATE_STARTING)) {
            lastError.set("enregistrement déjà actif")
            return 0
        }
        val upPipe = ParcelFileDescriptor.createPipe()
        val dnPipe = ParcelFileDescriptor.createPipe()
        val upRead = upPipe[0]
        val upWrite = upPipe[1]
        val dnRead = dnPipe[0]
        val dnWrite = dnPipe[1]

        val up = AudioRecorderJob("uplink", uplinkSource, sampleRate, AudioFormat.CHANNEL_IN_MONO, upWrite, captureContext)
        val dn = AudioRecorderJob("downlink", downlinkSource, sampleRate, AudioFormat.CHANNEL_IN_MONO, dnWrite, captureContext)
        val upOk = up.init()
        val dnOk = dn.init()
        Log.i(TAG, "ADB startDual init up=$upOk(${up.errorMessage}) dn=$dnOk(${dn.errorMessage})")
        if (!upOk && !dnOk) {
            lastError.set("dual init failed: up=${up.errorMessage}; dn=${dn.errorMessage}")
            closeAll(upRead, upWrite, dnRead, dnWrite)
            state.set(STATE_IDLE)
            return 0
        }

        val newSession = Session(output)
        session = newSession
        var mask = 0
        if (upOk) {
            uplinkJob = up
            mask = mask or 0b01
            startPipeReader(newSession, upRead, track = 0)
            up.start()
        } else {
            closeAll(upRead, upWrite)
        }
        if (dnOk) {
            downlinkJob = dn
            mask = mask or 0b10
            startPipeReader(newSession, dnRead, track = 1)
            dn.start()
        } else {
            closeAll(dnRead, dnWrite)
        }
        state.set(STATE_DUAL)
        return mask
    }

    private fun startSingle(
        source: Int,
        sampleRate: Int,
        channelMask: Int,
        output: OutputStream,
    ): Int {
        if (!state.compareAndSet(STATE_IDLE, STATE_STARTING)) {
            lastError.set("enregistrement déjà actif")
            return 0
        }
        val pipe = ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]
        val job = AudioRecorderJob("single", source, sampleRate, channelMask, write, captureContext)
        val ok = job.init()
        Log.i(TAG, "ADB startSingle init ok=$ok err=${job.errorMessage}")
        if (!ok) {
            lastError.set("single init failed: ${job.errorMessage}")
            closeAll(read, write)
            state.set(STATE_IDLE)
            return 0
        }
        val newSession = Session(output)
        session = newSession
        uplinkJob = job
        startPipeReader(newSession, read, track = 2)
        job.start()
        state.set(STATE_SINGLE)
        return 1
    }

    private fun startPipeReader(session: Session, readFd: ParcelFileDescriptor, track: Int) {
        val thread = Thread({
            val input = FileInputStream(readFd.fileDescriptor)
            val buf = ByteArray(8 * 1024)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    session.awaitReady()
                    synchronized(session.lock) {
                        session.output.write(track)
                        writeInt(session.output, n)
                        session.output.write(buf, 0, n)
                        session.output.flush()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ADB pipe reader track=$track ended: ${t.message}")
            } finally {
                runCatching { input.close() }
                runCatching { readFd.close() }
            }
        }, "androcord-adb-pipe-$track").apply {
            isDaemon = true
            start()
        }
        synchronized(session.readers) { session.readers += thread }
    }

    private fun stopRecording() {
        val current = session
        state.set(STATE_IDLE)
        uplinkJob?.stop()
        downlinkJob?.stop()
        uplinkJob = null
        downlinkJob = null
        if (current != null) {
            current.markReady()
            val readers = synchronized(current.readers) { current.readers.toList() }
            readers.forEach { runCatching { it.join(1_500) } }
            synchronized(current.lock) {
                runCatching {
                    current.output.write(255)
                    writeInt(current.output, 0)
                    current.output.flush()
                }
            }
            if (session === current) session = null
        }
    }

    private fun closeAll(vararg fds: ParcelFileDescriptor) {
        fds.forEach { runCatching { it.close() } }
    }

    companion object {
        private const val TAG = "Callrec"
        private const val STATE_IDLE = 0
        private const val STATE_STARTING = 1
        private const val STATE_DUAL = 2
        private const val STATE_SINGLE = 3

        private fun writeInt(out: OutputStream, value: Int) {
            out.write((value ushr 24) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }

        private fun writeLine(out: OutputStream, line: String) {
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }

        private fun readLine(input: InputStream): String? {
            val bytes = ArrayList<Byte>(128)
            while (bytes.size < 8192) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) {
                    return bytes.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
                }
                bytes.add(b.toByte())
            }
            return if (bytes.isEmpty()) null else bytes.toByteArray().toString(Charsets.UTF_8).trimEnd('\r')
        }
    }
}
