// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import android.content.Context
import dev.lyo.callrec.adb.AdbDiscovery
import dev.lyo.callrec.adb.AdbManager
import dev.lyo.callrec.aidl.IRecorderService
import dev.lyo.callrec.core.L
import dev.lyo.callrec.settings.AppSettings
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Integrated ADB transport. It starts the same shell recorder code as the
 * Shizuku UserService, but as an `app_process` daemon reached over loopback.
 * Once the daemon is running, calls work in 4G/offline; after a phone reboot
 * the daemon must be started again once through wireless debugging or USB.
 */
class AdbClient(
    private val ctx: Context,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
) : RecorderClient {

    data class AdbStatus(
        val paired: Boolean = false,
        val connected: Boolean = false,
        val daemonAlive: Boolean = false,
        val message: String = "ADB non configuré",
    )

    private val _health = MutableStateFlow<DaemonHealth>(DaemonHealth.NotRunning)
    override val health: StateFlow<DaemonHealth> = _health

    override val service: StateFlow<IRecorderService?> =
        _health.map { (it as? DaemonHealth.Bound)?.service }
            .stateIn(scope, SharingStarted.Eagerly, null)

    private val _status = MutableStateFlow(AdbStatus())
    val status: StateFlow<AdbStatus> = _status

    @Volatile private var token: String = ""
    @Volatile private var daemonPort: Int = AppSettings.DEFAULT_ADB_DAEMON_PORT
    private val refreshing = AtomicBoolean(false)

    private val recorderService = AdbRecorderService(
        tokenProvider = { token },
        portProvider = { daemonPort },
    )

    private val adb: AdbManager get() = AdbManager.getInstance(ctx)

    override fun attach() = refresh()

    override fun detach() {
        // The daemon intentionally stays alive between calls and while the UI
        // is closed; that is what makes 4G/offline recording possible.
    }

    override fun recompute() = refresh()

    override fun refresh() {
        if (!refreshing.compareAndSet(false, true)) return
        scope.launch {
            try {
                refreshSuspend()
            } finally {
                refreshing.set(false)
            }
        }
    }

    override suspend fun verifyHealth() {
        val bound = _health.value as? DaemonHealth.Bound
        if (bound == null) {
            refreshSuspend()
            return
        }
        val ping = withContext(Dispatchers.IO) { recorderService.pingSync() }
        if (ping == null || ping.version != EXPECTED_VERSION) {
            _health.value = DaemonHealth.Unhealthy("ping ADB échoué")
            refreshSuspend()
        }
    }

    override suspend fun requestPermission(): Boolean = ensureDaemon().isSuccess

    override fun bind() = refresh()

    override fun unbind(remove: Boolean) {
        scope.launch {
            if (remove) {
                withContext(Dispatchers.IO) { recorderService.shutdownDaemon() }
                _health.value = DaemonHealth.NotRunning
                _status.value = _status.value.copy(daemonAlive = false, message = "Démon ADB arrêté")
                return@launch
            }
            val ping = withContext(Dispatchers.IO) { recorderService.pingSync() }
            _health.value = when {
                ping != null && ping.version == EXPECTED_VERSION -> DaemonHealth.Idle
                ping != null -> DaemonHealth.Stale
                else -> _health.value
            }
            if (ping == null) refreshSuspend()
        }
    }

    suspend fun pair(host: String, port: Int, code: String): Result<String> = withContext(Dispatchers.IO) {
        val result = adb.pairLocal(host.ifBlank { "127.0.0.1" }, port, code)
        if (result.getOrDefault(false)) {
            settings.setAdbHost(host.ifBlank { "127.0.0.1" })
            settings.setAdbPairPort(port)
            settings.setAdbPaired(true)
            _status.value = _status.value.copy(paired = true, message = "Appairage ADB réussi")
            Result.success("Appairage ADB réussi. Connectez maintenant le débogage sans fil.")
        } else {
            val msg = result.exceptionOrNull()?.message ?: "code ou port incorrect"
            _status.value = _status.value.copy(message = "Appairage échoué : $msg")
            Result.failure(IllegalStateException("Appairage échoué : $msg"))
        }
    }

    suspend fun connect(host: String, port: Int): Result<String> = withContext(Dispatchers.IO) {
        val result = adb.connectLocal(host.ifBlank { "127.0.0.1" }, port)
        if (result.getOrDefault(false)) {
            settings.setAdbHost(host.ifBlank { "127.0.0.1" })
            settings.setAdbConnectPort(port)
            _status.value = _status.value.copy(connected = true, message = "ADB connecté")
            Result.success("ADB connecté.")
        } else {
            val msg = result.exceptionOrNull()?.message ?: "connexion refusée"
            _status.value = _status.value.copy(connected = false, message = "Connexion ADB échouée : $msg")
            Result.failure(IllegalStateException("Connexion ADB échouée : $msg"))
        }
    }

    suspend fun discoverPorts(): Result<String> = withContext(Dispatchers.IO) {
        val pairing = AdbDiscovery.discoverPairing(ctx)
        val connect = AdbDiscovery.discoverConnect(ctx)
        if (pairing != null) {
            settings.setAdbHost(pairing.host)
            settings.setAdbPairPort(pairing.port)
        }
        if (connect != null) {
            settings.setAdbHost(connect.host)
            settings.setAdbConnectPort(connect.port)
        }
        val msg = when {
            pairing != null && connect != null -> "Ports ADB trouvés par mDNS. Entrez le code d’appairage."
            connect != null -> "Port de connexion trouvé. Ouvrez le dialogue d’appairage pour trouver l’autre port."
            pairing != null -> "Port d’appairage trouvé. Entrez le code, puis connectez-vous."
            else -> "Aucun port ADB trouvé. Vérifiez le débogage sans fil."
        }
        _status.value = _status.value.copy(message = msg)
        if (pairing == null && connect == null) Result.failure(IllegalStateException(msg)) else Result.success(msg)
    }

    suspend fun testShell(): Result<String> = withContext(Dispatchers.IO) {
        val connected = ensureConnected()
        if (!connected.getOrDefault(false)) {
            return@withContext Result.failure(
                connected.exceptionOrNull() ?: IllegalStateException("ADB intégré non connecté"),
            )
        }
        adb.shell("id; getprop ro.product.model; getprop ro.build.fingerprint; pm path ${ctx.packageName}")
            .map { it.trim().ifBlank { "Shell ADB OK" } }
    }

    suspend fun ensureDaemon(): Result<String> = withContext(Dispatchers.IO) {
        loadSettings()
        pingDaemon()?.let { ping ->
            if (ping.version == EXPECTED_VERSION) {
                markBound(ping)
                return@withContext Result.success("Démon ADB déjà actif.")
            }
            _health.value = DaemonHealth.Stale
            return@withContext Result.failure(IllegalStateException("Démon ADB obsolète : redémarrez-le."))
        }

        val paired = settings.adbPaired.first()
        if (!paired) {
            _health.value = DaemonHealth.NoPermission
            _status.value = _status.value.copy(paired = false, daemonAlive = false, message = "Appairage ADB requis")
            return@withContext Result.failure(IllegalStateException("Appairage ADB requis."))
        }

        val direct = startDaemonAttempt(useCopy = false)
        if (direct.isSuccess) return@withContext direct
        val copied = startDaemonAttempt(useCopy = true)
        if (copied.isSuccess) copied else Result.failure(
            copied.exceptionOrNull() ?: direct.exceptionOrNull()
                ?: IllegalStateException("Démon ADB non démarré"),
        )
    }

    private suspend fun refreshSuspend() {
        loadSettings()
        val ping = pingDaemon()
        if (ping != null) {
            if (ping.version == EXPECTED_VERSION) markBound(ping) else _health.value = DaemonHealth.Stale
            return
        }
        val paired = settings.adbPaired.first()
        if (!paired) {
            _health.value = DaemonHealth.NoPermission
            _status.value = _status.value.copy(paired = false, daemonAlive = false, message = "Appairage ADB requis")
            return
        }
        val ensured = ensureDaemon()
        if (!ensured.isSuccess) {
            val msg = ensured.exceptionOrNull()?.message ?: "démon ADB inaccessible"
            _health.value = if (msg.contains("introuvable", ignoreCase = true) || msg.contains("non connecté", ignoreCase = true)) {
                DaemonHealth.NotRunning
            } else {
                DaemonHealth.Unhealthy(msg)
            }
            _status.value = _status.value.copy(paired = true, daemonAlive = false, message = msg)
        }
    }

    private fun markBound(ping: AdbRecorderService.Ping) {
        _health.value = DaemonHealth.Bound(recorderService)
        _status.value = _status.value.copy(
            paired = true,
            daemonAlive = true,
            message = "Démon ADB actif (4G/hors ligne OK)",
        )
        L.i("ADB", "daemon bound v=${ping.version} bypass=${ping.bypassHealth} state=${ping.state}")
    }

    private suspend fun pingDaemon(): AdbRecorderService.Ping? = withContext(Dispatchers.IO) {
        recorderService.pingSync()
    }

    private suspend fun loadSettings() {
        daemonPort = settings.adbDaemonPort.first()
        val savedToken = settings.adbToken.first()
        token = if (savedToken.isNotBlank()) {
            savedToken
        } else {
            generateToken().also { settings.setAdbToken(it) }
        }
        _status.value = _status.value.copy(paired = settings.adbPaired.first())
    }

    private suspend fun ensureConnected(): Result<Boolean> = withContext(Dispatchers.IO) {
        if (runCatching { adb.isConnected }.getOrDefault(false)) {
            _status.value = _status.value.copy(connected = true)
            return@withContext Result.success(true)
        }
        val savedHost = settings.adbHost.first()
        val savedPort = settings.adbConnectPort.first()
        if (savedPort > 0) {
            val saved = adb.connectLocal(savedHost, savedPort)
            if (saved.getOrDefault(false)) {
                _status.value = _status.value.copy(connected = true, message = "ADB connecté")
                return@withContext saved
            }
        }
        val endpoint = AdbDiscovery.discoverConnect(ctx)
            ?: return@withContext Result.failure(
                IllegalStateException("Port de connexion ADB introuvable. Activez le débogage sans fil."),
            )
        val result = adb.connectLocal(endpoint.host, endpoint.port)
        if (result.getOrDefault(false)) {
            settings.setAdbHost(endpoint.host)
            settings.setAdbConnectPort(endpoint.port)
            _status.value = _status.value.copy(connected = true, message = "ADB connecté")
        }
        result
    }

    private suspend fun startDaemonAttempt(useCopy: Boolean): Result<String> {
        val connected = ensureConnected()
        if (!connected.getOrDefault(false)) {
            return Result.failure(
                connected.exceptionOrNull() ?: IllegalStateException("ADB intégré non connecté"),
            )
        }
        val command = buildString {
            append("APK=$(pm path ").append(ctx.packageName).append(" | head -1 | cut -d: -f2); ")
            if (useCopy) {
                append("cp \"${'$'}APK\" /data/local/tmp/androcord.apk; chmod 644 /data/local/tmp/androcord.apk; ")
                append("nohup env CLASSPATH=/data/local/tmp/androcord.apk app_process /system/bin ")
            } else {
                append("nohup env CLASSPATH=\"${'$'}APK\" app_process /system/bin ")
            }
            append("dev.lyo.callrec.userservice.AdbRecorderDaemonMain ")
            append("--port ").append(daemonPort).append(' ')
            append("--token ").append(shellQuote(token)).append(' ')
            append(">/data/local/tmp/androcord-daemon.log 2>&1 & echo ${'$'}!")
        }
        val result = adb.shell(command)
        if (!result.isSuccess) {
            return Result.failure(result.exceptionOrNull() ?: IllegalStateException("ADB indisponible"))
        }
        repeat(24) {
            val ping = pingDaemon()
            if (ping != null && ping.version == EXPECTED_VERSION) {
                markBound(ping)
                return Result.success("Démon ADB démarré. Les appels fonctionneront ensuite en 4G et hors ligne jusqu’au prochain redémarrage.")
            }
            delay(300L)
        }
        return Result.failure(IllegalStateException("Démon ADB sans réponse. Voir /data/local/tmp/androcord-daemon.log"))
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {
        private const val EXPECTED_VERSION = 12
    }
}
