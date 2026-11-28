package com.hsissa.zentra.service

import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.hsissa.zentra.R
import kotlin.math.ceil

/**
 * Active-mode Quick Settings tile for 1-tap Focus Session toggling.
 * Displays live remaining minutes in [Tile.subtitle] on Android 10+ (API 29+)
 * and cleanly recovers overdue sessions without locking the tile.
 */
@RequiresApi(Build.VERSION_CODES.N)
class FocusTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        syncTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val store = FocusSessionStore(applicationContext)
        val session = store.active()
        val now = System.currentTimeMillis()

        if (session != null && session.end <= now) {
            // Complete overdue session cleanly via service
            val recoverIntent = Intent(this, FocusSessionService::class.java).apply {
                action = FocusSessionService.ACTION_RECOVER_OVERDUE
            }
            ContextCompat.startForegroundService(this, recoverIntent)
            updateTileAppearance(active = false, subtitle = getString(R.string.qs_tile_subtitle_idle))
            return
        }

        if (session != null) {
            val stopIntent = Intent(this, FocusSessionService::class.java).apply {
                action = FocusSessionService.ACTION_STOP_SESSION
            }
            startService(stopIntent)
            updateTileAppearance(active = false, subtitle = getString(R.string.qs_tile_subtitle_idle))
        } else {
            val startIntent = Intent(this, FocusSessionService::class.java).apply {
                action = FocusSessionService.ACTION_START_SESSION
                putExtra(FocusSessionService.EXTRA_DURATION_MINUTES, FocusSessionService.DEFAULT_DURATION_MINUTES)
            }
            ContextCompat.startForegroundService(this, startIntent)
            updateTileAppearance(
                active = true,
                subtitle = getString(R.string.qs_tile_subtitle_active, FocusSessionService.DEFAULT_DURATION_MINUTES)
            )
        }
    }

    private fun syncTileState() {
        val session = FocusSessionStore(applicationContext).active()
        val now = System.currentTimeMillis()
        if (session != null && session.end > now) {
            val remainingMins = ceil((session.end - now) / 60_000.0).toInt().coerceAtLeast(1)
            val subtitle = if (session.isBreak) {
                getString(R.string.qs_tile_subtitle_break, remainingMins)
            } else {
                getString(R.string.qs_tile_subtitle_active, remainingMins)
            }
            updateTileAppearance(active = true, subtitle = subtitle)
        } else {
            updateTileAppearance(active = false, subtitle = getString(R.string.qs_tile_subtitle_idle))
        }
    }

    private fun updateTileAppearance(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_focus)
        tile.label = getString(if (active) R.string.qs_tile_label_active else R.string.qs_tile_label_idle)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.updateTile()
    }
}
