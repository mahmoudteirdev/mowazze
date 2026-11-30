package com.mowazze3.service

import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.mowazze3.AppLocale
import com.mowazze3.MowazzeApp
import com.mowazze3.R
import com.mowazze3.domain.ShareState
import com.mowazze3.domain.connectedCount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Android Quick Settings tile allowing one-tap toggle of hotspot sharing from the system shade.
 */
class MowazzeTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    private val app get() = application as MowazzeApp
    private val repository get() = app.shareRepository

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile(repository.state.value)
        watcher?.cancel()
        watcher = scope.launch {
            repository.state.collect { updateTile(it) }
        }
    }

    override fun onStopListening() {
        watcher?.cancel()
        watcher = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        when (repository.state.value) {
            is ShareState.On, ShareState.Starting -> repository.stop()
            ShareState.Off, is ShareState.Failed -> {
                scope.launch {
                    val configured = app.settingsStore.settings.first().level != null
                    if (configured) {
                        repository.start()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun updateTile(state: ShareState) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        when (state) {
            is ShareState.On -> {
                tile.state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.subtitle = getString(R.string.tile_active, state.connectedCount)
                }
            }
            ShareState.Starting -> {
                tile.state = Tile.STATE_ACTIVE
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.subtitle = getString(R.string.action_starting)
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.subtitle = getString(R.string.share_off)
                }
            }
        }
        tile.updateTile()
    }
}
