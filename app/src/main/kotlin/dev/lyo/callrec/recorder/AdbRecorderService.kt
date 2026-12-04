// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import dev.lyo.callrec.aidl.IRecorderService
import dev.lyo.callrec.core.L
import java.io.DataInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64

/**
 * Local [IRecorderService] implementation used by the integrated ADB
 * transport. It forwards commands to the shell daemon over loopback and
 * writes the returned PCM frames into the pipes created by
 * [RecorderController], so the encoder/UI path is identical to Shizuku.
 */
class AdbRecorderService(
    private val tokenProvider: () -> String,
    private val portProvider: () -> Int,
) : IRecorderService.Stub() {

    data class Ping(
        val version: Int,
        val bypassHealth: Int,
        val state: Int,
        val lastError: String?,
    )

    @Volatile private var cachedVersion: Int = -1
    @Volatile private var cachedBypassHealth: Int = 0
    @Volatile private var cachedState: Int = 0
    @Volatile private var lastError: String? = null

    private val activeLock = Any()
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeWriter: OutputStream? = null
    @Volatile private var pumpThread: Thread? = null

    override fun getVersion(): Int = pingSync()?.version ?: cachedVersion

    override fun getBypassHealth(): Int =
        pingSync()?.bypassHealth ?: throw RemoteException("Démon ADB inaccessible")

    override fun getState(): Int = pingSync()?.state ?: cachedState

    override fun getLastError(): String? = lastError ?: pingSync()?.lastError

    override fun startDualRecord(
        uplinkSource: Int,
        downlinkSource: Int,
        sampleRate: Int,
        uplinkFd: ParcelFileDescriptor,
        downlinkFd: ParcelFileDescriptor,
    ): Int {
        val upDup = dupOrNull(uplinkFd)
        val dnDup = dupOrNull(downlinkFd)
        if (upDup == null || dnDup == null) {
            runCatching { upDup?.close() }
            runCatching { dnDup?.close() }
            lastError = "duplication des tubes impossible"
            return 0
        }
        return startInternal(
            command = "START_DUAL $uplinkSource $downlinkSource $sampleRate",
            outputs = mapOf(0 to upDup, 1 to dnDup),
            expectedMask = true,
        )
    }

    override fun startSingleRecord(
        source: Int,
        sampleRate: Int,
        channelMask: Int,
        pcmFd: ParcelFileDescriptor,
    ): Int {
        val dup = dupOrNull(pcmFd)
        if (dup == null) {
            lastError = "duplication du tube impossible"
            return 0
        }
        return startInternal(
            command = "START_SINGLE $source $sampleRate $channelMask",
            outputs = mapOf(2 to dup),
            expectedMask = false,
        )
    }

    override fun stop() {
        val writer = activeWriter
        if (writer != null) {
            runCatching {
                synchronized(writer) {
                    writer.write("STOP\n".toByteArray(Charsets.UTF_8))
                    writer.flush()
                }
            }.onFailure {
                runCatching { activeSocket?.close() }
            }
            return
        }
        // Idle stop: short control connection. Safe if the daemon is absent.
        runCatching {
            openAuthedSocket(timeoutMs = 1_500).use { socket ->
                writeLine(socket.getOutputStream(), "STOP")
                readLine(socket.getInputStream())
            }
        }
    }

    fun pingSync(timeoutMs: Int = 1_500): Ping? = runCatching {
        openAuthedSocket(timeoutMs).use { socket ->
            writeLine(socket.getOutputStream(), "PING")
            val line = readLine(socket.getInputStream()) ?: return@use null
            val parts = line.split(' ')
            if (parts.size < 5 || parts[0] != "OK") return@use null
            val err = parts.getOrNull(4)?.takeIf { it != "-" }?.let {
                runCatching { String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }.getOrNull()
            }
            Ping(
                version = parts[1].toInt(),
                bypassHealth = parts[2].toInt(),
                state = parts[3].toInt(),
                lastError = err,
            ).also {
                cachedVersion = it.version
                cachedBypassHealth = it.bypassHealth
                cachedState = it.state
                if (it.lastError != null) lastError = it.lastError
            }
        }
    }.onFailure { L.d("ADB", "ping failed: ${it.message}") }.getOrNull()

    fun shutdownDaemon() {
        runCatching {
            openAuthedSocket(timeoutMs = 1_500).use { socket ->
                writeLine(socket.getOutputStream(), "SHUTDOWN")
                readLine(socket.getInputStream())
            }
        }
        runCatching { activeSocket?.close() }
    }

    private fun startInternal(
        command: String,
        outputs: Map<Int, ParcelFileDescriptor>,
        expectedMask: Boolean,
    ): Int {
        synchronized(activeLock) {
            if (activeSocket != null) {
                lastError = "enregistrement déjà actif"
                outputs.values.forEach { runCatching { it.close() } }
                return 0
            }
        }

        val socket = try {
            openAuthedSocket(timeoutMs = 5_000)
        } catch (t: Throwable) {
            lastError = "connexion au démon ADB impossible : ${t.message}"
            outputs.values.forEach { runCatching { it.close() } }
            throw RemoteException(lastError)
        }

        try {
            val input = socket.getInputStream()
            val writer = socket.getOutputStream()
            writeLine(writer, command)
            val response = readLine(input) ?: throw IOException("réponse vide du démon")
            if (response.startsWith("ERR")) {
                lastError = response.removePrefix("ERR").trim().ifBlank { "démon ADB en erreur" }
                runCatching { socket.close() }
                outputs.values.forEach { runCatching { it.close() } }
                return 0
            }
            val value = response.removePrefix("OK").trim().toIntOrNull() ?: 0
            if (value == 0) {
                runCatching { socket.close() }
                outputs.values.forEach { runCatching { it.close() } }
                return 0
            }

            socket.soTimeout = 0
            synchronized(activeLock) {
                activeSocket = socket
                activeWriter = writer
            }
            cachedState = if (expectedMask) 2 else 3
            val thread = Thread({ pumpFrames(socket, input, outputs) }, "callrec-adb-pump").apply {
                isDaemon = true
                start()
            }
            pumpThread = thread
            return value
        } catch (t: Throwable) {
            lastError = "démarrage ADB impossible : ${t.message}"
            runCatching { socket.close() }
            outputs.values.forEach { runCatching { it.close() } }
            synchronized(activeLock) {
                if (activeSocket === socket) {
                    activeSocket = null
                    activeWriter = null
                }
            }
            throw RemoteException(lastError)
        }
    }

    private fun pumpFrames(
        socket: Socket,
        input: InputStream,
        outputs: Map<Int, ParcelFileDescriptor>,
    ) {
        val streams = outputs.mapValues { (_, fd) -> FileOutputStream(fd.fileDescriptor) }
        val data = DataInputStream(input)
        try {
            while (true) {
                val track = data.readUnsignedByte()
                val len = data.readInt()
                if (track == 255) break
                if (len < 0 || len > MAX_FRAME_BYTES) throw IOException("trame PCM invalide : $len")
                val buf = ByteArray(len)
                data.readFully(buf)
                val out = streams[track] ?: continue
                out.write(buf)
            }
        } catch (t: Throwable) {
            if (activeSocket === socket) {
                lastError = "flux ADB interrompu : ${t.message}"
                L.w("ADB", "pump ended: ${t.message}")
            }
        } finally {
            streams.values.forEach { runCatching { it.flush() }; runCatching { it.close() } }
            outputs.values.forEach { runCatching { it.close() } }
            runCatching { socket.close() }
            synchronized(activeLock) {
                if (activeSocket === socket) {
                    activeSocket = null
                    activeWriter = null
                    pumpThread = null
                }
            }
            cachedState = 0
        }
    }

    private fun openAuthedSocket(timeoutMs: Int): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress("127.0.0.1", portProvider()), timeoutMs)
        socket.soTimeout = timeoutMs
        socket.tcpNoDelay = true
        val writer = socket.getOutputStream()
        writeLine(writer, "AUTH ${tokenProvider()}")
        val response = readLine(socket.getInputStream()) ?: throw IOException("authentification vide")
        if (response != "OK") {
            runCatching { socket.close() }
            throw IOException(response.removePrefix("ERR").trim().ifBlank { "authentification refusée" })
        }
        return socket
    }

    private fun dupOrNull(fd: ParcelFileDescriptor): ParcelFileDescriptor? =
        runCatching { ParcelFileDescriptor.dup(fd.fileDescriptor) }.getOrNull()

    companion object {
        private const val MAX_FRAME_BYTES = 1_000_000

        fun writeLine(out: OutputStream, line: String) {
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun readLine(input: InputStream): String? {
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
