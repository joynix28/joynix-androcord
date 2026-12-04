// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import dev.lyo.callrec.aidl.IRecorderService
import kotlinx.coroutines.flow.StateFlow

/**
 * Transport abstraction for the privileged recorder.
 *
 * The recorder itself always runs with shell UID and exposes the same
 * [IRecorderService] contract. Shizuku reaches it through a UserService
 * Binder; integrated ADB reaches the same code through a loopback daemon
 * started with `app_process`.
 */
interface RecorderClient {
    val health: StateFlow<DaemonHealth>
    val service: StateFlow<IRecorderService?>

    fun attach()
    fun detach()
    fun recompute()
    suspend fun verifyHealth()
    suspend fun requestPermission(): Boolean
    fun bind()
    fun unbind(remove: Boolean = false)
    fun refresh()
}
