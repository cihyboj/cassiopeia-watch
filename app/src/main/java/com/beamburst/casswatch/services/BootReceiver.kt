// Modified from CasioGShockSmartSync (https://github.com/izivkov/CasioGShockSmartSync) for Cassiopeia Watch. See NOTICE.
package com.beamburst.casswatch.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.beamburst.casswatch.pairing.DeviceAssociationManager
import com.beamburst.casswatch.pairing.PresenceRearm
import com.beamburst.casswatch.ui.alarms.AlarmSchedulingCoordinator
import com.beamburst.casswatch.utils.AppScopes
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Re-arms watch detection after a reboot: syncs CDM associations and restarts the BLE
 * fallback scan, so reconnection works before the user first opens the app.
 * Alarm storage is credential-protected: recovery starts after first unlock, not during
 * Direct Boot. The Alarms screen discloses this limitation.
 */
class BootReceiver : BroadcastReceiver() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface BootEntryPoint {
        fun deviceAssociationManager(): DeviceAssociationManager
        fun alarmSchedulingCoordinator(): AlarmSchedulingCoordinator
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }
        runCatching {
            handleBootCompleted(context)
        }.onFailure { error ->
            Timber.e(error, "Failed to handle boot")
        }
    }

    private fun handleBootCompleted(context: Context) {
        val pendingResult = goAsync()
        AppScopes.io.launch {
            try {
                val entryPoint = EntryPointAccessors.fromApplication(
                    context.applicationContext, BootEntryPoint::class.java,
                )
                entryPoint.deviceAssociationManager().syncAssociations().join()
                entryPoint.alarmSchedulingCoordinator().reconcileAll()
                // A reboot clears alarms; the stored time of the last one is stale now.
                PresenceRearm.schedule(context.applicationContext)
            } catch (error: Exception) {
                Timber.e(error, "Failed to rebuild watch detection and alarms after boot")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
