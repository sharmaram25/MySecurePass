package com.mysecurepass.tile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.mysecurepass.MainActivity
import com.mysecurepass.R
import com.mysecurepass.container
import com.mysecurepass.data.VaultState

/**
 * Quick Settings tile that mirrors the vault: lit while unlocked (tap to lock instantly, from any
 * app or the lock screen), dim while locked (tap to open the app and unlock).
 */
class LockTileService : TileService() {

    override fun onTileAdded() = render()

    override fun onStartListening() = render()

    override fun onClick() {
        val c = container
        when (c.vault.state.value) {
            is VaultState.Unlocked -> { c.lockAll(); render() }
            VaultState.Locked -> unlockAndRun { openApp() }
            else -> openApp()
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val state = container.vault.state.value
        tile.state = when (state) {
            is VaultState.Unlocked -> Tile.STATE_ACTIVE
            VaultState.Locked -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        tile.label = getString(R.string.tile_lock_label)
        val sub = getString(
            when (state) {
                is VaultState.Unlocked -> R.string.tile_lock_unlocked
                VaultState.Locked -> R.string.tile_lock_locked
                else -> R.string.tile_lock_none
            },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = sub
        tile.contentDescription = "${tile.label}: $sub"
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        /** Asks the system to re-query the tile after a lock or unlock elsewhere in the app. */
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, LockTileService::class.java)) }
        }
    }
}
