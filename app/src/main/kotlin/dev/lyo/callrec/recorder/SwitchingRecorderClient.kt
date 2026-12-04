// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import dev.lyo.callrec.aidl.IRecorderService
import dev.lyo.callrec.settings.TransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Delegates to Shizuku by default, or to integrated ADB when the user selects
 * it in Settings. The rest of the app only sees the selected transport.
 */
class SwitchingRecorderClient(
    private val mode: StateFlow<TransportMode>,
    private val shizuku: ShizukuClient,
    private val adb: AdbClient,
    private val scope: CoroutineScope,
) : RecorderClient {

    override val health: StateFlow<DaemonHealth> =
        combine(mode, shizuku.health, adb.health) { selected, shizukuHealth, adbHealth ->
            if (selected == TransportMode.ADB) adbHealth else shizukuHealth
        }.stateIn(scope, SharingStarted.Eagerly, DaemonHealth.NotRunning)

    override val service: StateFlow<IRecorderService?> =
        health.map { (it as? DaemonHealth.Bound)?.service }
            .stateIn(scope, SharingStarted.Eagerly, null)

    @Volatile private var attachedMode: TransportMode? = null

    init {
        scope.launch {
            mode.collect { selected ->
                if (attachedMode != selected) {
                    attachedMode?.let { clientFor(it).detach() }
                    attachedMode = selected
                    clientFor(selected).attach()
                    clientFor(selected).refresh()
                }
            }
        }
    }

    private fun clientFor(selected: TransportMode): RecorderClient =
        if (selected == TransportMode.ADB) adb else shizuku

    private fun selected(): RecorderClient = clientFor(mode.value)

    override fun attach() {
        val selectedMode = mode.value
        if (attachedMode != selectedMode) {
            attachedMode?.let { clientFor(it).detach() }
            attachedMode = selectedMode
        }
        selected().attach()
    }

    override fun detach() {
        selected().detach()
        attachedMode = null
    }

    override fun recompute() = selected().recompute()

    override suspend fun verifyHealth() = selected().verifyHealth()

    override suspend fun requestPermission(): Boolean = selected().requestPermission()

    override fun bind() = selected().bind()

    override fun unbind(remove: Boolean) = selected().unbind(remove)

    override fun refresh() = selected().refresh()
}
