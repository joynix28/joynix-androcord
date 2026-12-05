// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import dev.lyo.callrec.BuildConfig
import dev.lyo.callrec.aidl.IRecorderService
import dev.lyo.callrec.core.L
import dev.lyo.callrec.userservice.RecorderService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import rikka.shizuku.Shizuku

class ShizukuClient(private val ctx: Context) : RecorderClient {

    private val _health = MutableStateFlow<DaemonHealth>(DaemonHealth.NotRunning)
    override val health: StateFlow<DaemonHealth> = _health

    /** Backward-compat accessor used by existing callers (CallMonitorService, RecorderController). */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    override val service: StateFlow<IRecorderService?> =
        _health.map { (it as? DaemonHealth.Bound)?.service }
            .stateIn(GlobalScope, SharingStarted.Eagerly, null)

    private val args: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, RecorderService::class.java.name),
        )
            .daemon(true)
            .processNameSuffix("recorder")
            .debuggable(BuildConfig.DEBUG)
            .version(USER_SERVICE_VERSION)
            .tag("callrec-recorder")
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val svc = IRecorderService.Stub.asInterface(binder)
            val daemonVersion = runCatching { svc.version }.getOrDefault(-1)
            L.i("Shizuku", "onServiceConnected daemon v=$daemonVersion (we want $USER_SERVICE_VERSION)")
            if (daemonVersion != USER_SERVICE_VERSION) {
                L.w("Shizuku", "Daemon stale — unbinding with remove=true")
                runCatching { Shizuku.unbindUserService(args, this, /* remove = */ true) }
                _health.value = DaemonHealth.Stale
                return
            }
            _health.value = DaemonHealth.Bound(svc)
        }
        override fun onServiceDisconnected(name: ComponentName) {
            L.w("Shizuku", "onServiceDisconnected")
            recompute()
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        recompute()
        if (result == PackageManager.PERMISSION_GRANTED) {
            permissionContinuation?.resume(true)
        } else {
            permissionContinuation?.resume(false)
        }
        permissionContinuation = null
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { recompute() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { recompute() }

    @Volatile private var permissionContinuation: kotlin.coroutines.Continuation<Boolean>? = null

    override fun attach() {
        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        recompute()
    }

    override fun detach() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
    }

    /** Re-derive [health] from current Shizuku/binding state. Idempotent; safe to call often. */
    override fun recompute() {
        val current = _health.value
        // A Bound state is only trustworthy while the Shizuku binder itself
        // still answers. When the phone kills wireless ADB, the Shizuku
        // server dies without always delivering onServiceDisconnected, and
        // keeping Bound would display "associated" for a dead service.
        if (current is DaemonHealth.Bound) {
            if (Shizuku.pingBinder()) return
            L.w("Shizuku", "Bound but binder dead — dropping stale binding")
            runCatching { Shizuku.unbindUserService(args, conn, false) }
            _health.value = if (isShizukuInstalled()) DaemonHealth.NotRunning else DaemonHealth.NotInstalled
            return
        }

        val s = when {
            // Distinguish "Shizuku app not installed" from "installed but not
            // running" — the notification + onboarding card render different
            // copy and CTA for each. pingBinder() returns false in both
            // cases, so we probe PackageManager to disambiguate.
            !Shizuku.pingBinder() -> if (isShizukuInstalled()) DaemonHealth.NotRunning else DaemonHealth.NotInstalled
            @Suppress("DEPRECATION") Shizuku.isPreV11() -> DaemonHealth.NotRunning
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> DaemonHealth.NoPermission
            else -> {
                runCatching { Shizuku.bindUserService(args, conn) }
                    .onFailure { L.e("Shizuku", "bindUserService threw", it) }
                current  // keep current until onServiceConnected fires
            }
        }
        if (_health.value != s) {
            L.i("Shizuku", "health ${_health.value} → $s")
            _health.value = s
        }
    }

    /** Verify a currently-Bound daemon still answers AIDL. Call from RESUMED lifecycle. */
    override suspend fun verifyHealth() {
        val bound = _health.value as? DaemonHealth.Bound ?: return
        val ok = withContext(Dispatchers.IO) {
            runCatching { bound.service.version == USER_SERVICE_VERSION }.getOrDefault(false)
        }
        if (!ok) {
            L.w("Shizuku", "verifyHealth ping failed — dropping stale daemon")
            runCatching { Shizuku.unbindUserService(args, conn, true) }
            _health.value = DaemonHealth.Unhealthy("ping échoué")
            recompute()
        }
    }

    /**
     * User-triggered live test: re-derives the real state, re-asks the
     * Shizuku permission when it is missing, and rebinds a fresh daemon
     * when the previous binding is a zombie. Returns a French result line
     * for the UI.
     */
    suspend fun testAndRepair(): String {
        if (!Shizuku.pingBinder()) {
            _health.value = if (isShizukuInstalled()) DaemonHealth.NotRunning else DaemonHealth.NotInstalled
            return if (isShizukuInstalled()) {
                "Shizuku n’est pas démarré. Démarrez-le (débogage sans fil), puis retestez."
            } else {
                "Shizuku n’est pas installé sur ce téléphone."
            }
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            val granted = requestPermission()
            recompute()
            return if (granted) {
                "Permission Shizuku accordée. Service en cours de liaison…"
            } else {
                "Permission Shizuku refusée. Réessayez et acceptez la demande."
            }
        }
        val bound = _health.value as? DaemonHealth.Bound
        val alive = bound != null && withContext(Dispatchers.IO) {
            runCatching { bound.service.version == USER_SERVICE_VERSION }.getOrDefault(false)
        }
        if (alive) return "Shizuku OK : permission accordée et service joignable."
        // Permission looks granted but the daemon does not answer: the
        // binding is stale (server restarted since). Drop it and rebind.
        L.w("Shizuku", "testAndRepair: stale binding, rebinding")
        runCatching { Shizuku.unbindUserService(args, conn, true) }
        _health.value = DaemonHealth.Idle
        runCatching { Shizuku.bindUserService(args, conn) }
            .onFailure { L.e("Shizuku", "rebind threw", it) }
        repeat(30) {
            if (_health.value is DaemonHealth.Bound) {
                return "Shizuku réassocié : service joignable."
            }
            kotlinx.coroutines.delay(200)
        }
        recompute()
        return "Shizuku est autorisé mais le service ne répond pas encore. Réessayez dans quelques secondes."
    }

    override suspend fun requestPermission(): Boolean = suspendCancellableCoroutine { cont ->
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            cont.resume(true); return@suspendCancellableCoroutine
        }
        permissionContinuation = cont
        Shizuku.requestPermission(REQUEST_CODE)
        cont.invokeOnCancellation { permissionContinuation = null }
    }

    override fun bind() = recompute()

    /**
     * Drop our own [conn] binding. Called at the end of every call from
     * `CallMonitorService.onDestroy`, so the state left behind here is what
     * the user stares at between calls — it must not describe a fault that
     * isn't there.
     *
     * Voluntarily unbinding says nothing about Shizuku: `daemon(true)` keeps
     * the privileged process running and our permission grant is untouched.
     * So re-derive the real state the same way [recompute] does, and land on
     * [DaemonHealth.Idle] when the answer is "nothing is wrong".
     */
    override fun unbind(remove: Boolean) {
        runCatching { Shizuku.unbindUserService(args, conn, remove) }
        _health.value = when {
            !Shizuku.pingBinder() ->
                if (isShizukuInstalled()) DaemonHealth.NotRunning else DaemonHealth.NotInstalled
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> DaemonHealth.NoPermission
            else -> DaemonHealth.Idle
        }
    }

    override fun refresh() = recompute()

    /**
     * Cheap PackageManager probe used by [recompute] to tell `NotInstalled`
     * apart from `NotRunning`. The manifest declares `<queries>` for the
     * canonical `moe.shizuku.privileged.api` package — without it,
     * Android 11+ would return NameNotFoundException even on installed
     * devices.
     */
    private fun isShizukuInstalled(): Boolean = runCatching {
        ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
    }.isSuccess

    companion object {
        private const val REQUEST_CODE = 0xCA11
        private const val USER_SERVICE_VERSION = 12
    }
}
