package com.sendspindroid.ui.settings

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.preference.PreferenceManager
import com.sendspindroid.SyncOffsetPreference
import com.sendspindroid.UnifiedServerRepository
import com.sendspindroid.UserSettings
import com.sendspindroid.logging.AppLog
import com.sendspindroid.logging.LogLevel
import com.sendspindroid.sendspin.crypto.AndroidPairingConfigStore
import com.sendspindroid.sendspin.pairing.PairedServer
import com.sendspindroid.sendspin.pairing.PairedServers
import com.sendspindroid.sendspin.pairing.PairingOutcome
import com.sendspindroid.sendspin.pairing.PairingToken
import com.sendspindroid.sendspin.decoder.AudioDecoderFactory
import com.sendspindroid.ui.adaptive.isTvDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * ViewModel for Settings screen.
 * Manages preference state and broadcasts changes.
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "SettingsViewModel"
        private const val SYNC_OFFSET_STEP_MS = 10
        private const val SYNC_OFFSET_MIN_MS = -5000
        private const val SYNC_OFFSET_MAX_MS = 5000
        private const val DEBUG_STATS_UPDATE_INTERVAL_MS = 2000L

        // Broadcast actions
        const val ACTION_LOG_LEVEL_CHANGED = "com.sendspindroid.ACTION_LOG_LEVEL_CHANGED"
        const val EXTRA_LOG_LEVEL = "log_level"
        const val ACTION_HIGH_POWER_MODE_CHANGED = "com.sendspindroid.ACTION_HIGH_POWER_MODE_CHANGED"
        const val EXTRA_HIGH_POWER_MODE_ENABLED = "high_power_mode_enabled"
        const val ACTION_PREFERRED_CODEC_CHANGED = "com.sendspindroid.ACTION_PREFERRED_CODEC_CHANGED"
        const val ACTION_PLAYER_NAME_CHANGED = "com.sendspindroid.ACTION_PLAYER_NAME_CHANGED"
        const val EXTRA_PREFERRED_CODEC = "preferred_codec"
    }

    private val prefs = PreferenceManager.getDefaultSharedPreferences(application)

    // Player settings
    private val _playerName = MutableStateFlow(UserSettings.getPlayerName())
    val playerName: StateFlow<String> = _playerName.asStateFlow()

    /**
     * The pairing token.
     *
     * Computed lazily rather than held in state: it contains the Pairing PSK,
     * so the fewer copies alive the better. Reading it also mints the PSK on
     * first use, which is why this is not evaluated at construction - opening
     * Settings should not create a secret the user never asked for.
     */
    fun pairingToken(): String? {
        val config = AndroidPairingConfigStore().load()
        // Never logged. The token embeds the Pairing PSK, so anything that
        // writes it to logcat puts a live credential into a buffer that bug
        // reports and any app with log access can read. It leaves this method
        // only by being rendered on screen for the user to copy.
        return PairingToken.encode(
            clientKey = UserSettings.getOrCreateClientIdentity().publicKey,
            pairingPsk = config.pairingPsk,
        )
    }

    /** Public, unlike the token: it is the `client_id` servers see on the wire. */
    val clientId: String get() = UserSettings.getOrCreateClientIdentity().clientId

    // The records may have changed while Settings was closed.
    val pairedServers: StateFlow<List<PairedServer>> = PairedServers.servers.also { PairedServers.refresh() }
    val lastPairingOutcome: StateFlow<PairingOutcome?> = PairedServers.lastOutcome

    fun forgetPairedServer(pskId: String) = PairedServers.forget(pskId)

    private val _dynamicPairingCodeEnabled = MutableStateFlow(UserSettings.getDynamicPairingCodeEnabled())
    val dynamicPairingCodeEnabled: StateFlow<Boolean> = _dynamicPairingCodeEnabled.asStateFlow()

    fun setDynamicPairingCodeEnabled(enabled: Boolean) {
        UserSettings.setDynamicPairingCodeEnabled(enabled)
        _dynamicPairingCodeEnabled.value = enabled
    }

    private val _unpairedAccessEnabled = MutableStateFlow(UserSettings.getUnpairedAccessEnabled())
    val unpairedAccessEnabled: StateFlow<Boolean> = _unpairedAccessEnabled.asStateFlow()

    fun setUnpairedAccessEnabled(enabled: Boolean) {
        // Not shown as changed unless it was: this one guards who may play here.
        if (PairedServers.setUnpairedAccess(enabled)) _unpairedAccessEnabled.value = enabled
    }

    // Display settings
    private val _fullscreenMode = MutableStateFlow(UserSettings.fullScreenMode)
    val fullscreenMode: StateFlow<Boolean> = _fullscreenMode.asStateFlow()

    private val _keepScreenOn = MutableStateFlow(UserSettings.keepScreenOn)
    val keepScreenOn: StateFlow<Boolean> = _keepScreenOn.asStateFlow()

    private val _layoutMode = MutableStateFlow(UserSettings.layoutMode)
    val layoutMode: StateFlow<UserSettings.LayoutMode> = _layoutMode.asStateFlow()

    private val _themeMode = MutableStateFlow(UserSettings.themeMode)
    val themeMode: StateFlow<UserSettings.ThemeMode> = _themeMode.asStateFlow()

    private val _serverColors = MutableStateFlow(UserSettings.serverColors)
    val serverColors: StateFlow<Boolean> = _serverColors.asStateFlow()

    // Audio settings
    private val _syncOffset = MutableStateFlow(UserSettings.getSyncOffsetMs())
    val syncOffset: StateFlow<Int> = _syncOffset.asStateFlow()

    private val _preferredCodec = MutableStateFlow(UserSettings.getPreferredCodec())
    val preferredCodec: StateFlow<String> = _preferredCodec.asStateFlow()

    private val _supportedCodecs = MutableStateFlow(computeSupportedCodecs())
    val supportedCodecs: StateFlow<Set<String>> = _supportedCodecs.asStateFlow()

    // Performance settings
    private val _lowMemoryMode = MutableStateFlow(UserSettings.lowMemoryMode)
    val lowMemoryMode: StateFlow<Boolean> = _lowMemoryMode.asStateFlow()

    private val _highPowerMode = MutableStateFlow(UserSettings.highPowerMode)
    val highPowerMode: StateFlow<Boolean> = _highPowerMode.asStateFlow()

    private val _autoStartOnBoot = MutableStateFlow(UserSettings.autoStartOnBoot)
    val autoStartOnBoot: StateFlow<Boolean> = _autoStartOnBoot.asStateFlow()

    private val _hasDefaultServer = MutableStateFlow(UnifiedServerRepository.getDefaultServer() != null)
    val hasDefaultServer: StateFlow<Boolean> = _hasDefaultServer.asStateFlow()

    private val _defaultServerName = MutableStateFlow(UnifiedServerRepository.getDefaultServer()?.name ?: "")
    val defaultServerName: StateFlow<String> = _defaultServerName.asStateFlow()

    private val _batteryOptExempt = MutableStateFlow(isBatteryOptimizationExempt())
    val batteryOptExempt: StateFlow<Boolean> = _batteryOptExempt.asStateFlow()

    // Log level (global) and log file stats (KB, file count)
    private val _logLevel = MutableStateFlow(AppLog.level)
    val logLevel: StateFlow<LogLevel> = _logLevel.asStateFlow()

    private val _logFileStats = MutableStateFlow(AppLog.logFileStats())
    val logFileStats: StateFlow<Pair<Long, Int>> = _logFileStats.asStateFlow()

    // App version
    private val _appVersion = MutableStateFlow(getAppVersion())
    val appVersion: StateFlow<String> = _appVersion.asStateFlow()

    init {
        // Start periodic debug stats updates
        startDebugStatsUpdates()
    }

    private fun startDebugStatsUpdates() {
        viewModelScope.launch {
            while (isActive) {
                _logFileStats.value = AppLog.logFileStats()
                _logLevel.value = AppLog.level
                delay(DEBUG_STATS_UPDATE_INTERVAL_MS)
            }
        }
    }

    private fun getAppVersion(): String {
        return try {
            val packageInfo = getApplication<Application>().packageManager
                .getPackageInfo(getApplication<Application>().packageName, 0)
            packageInfo.versionName ?: "Unknown"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get version info", e)
            "Unknown"
        }
    }

    // Player settings
    fun setPlayerName(name: String) {
        UserSettings.setPlayerName(name)
        _playerName.value = UserSettings.getPlayerName()

        // Tell PlaybackService, so the server hears the new name now
        LocalBroadcastManager.getInstance(getApplication())
            .sendBroadcast(Intent(ACTION_PLAYER_NAME_CHANGED))
    }

    // Display settings
    fun setFullscreenMode(enabled: Boolean) {
        prefs.edit().putBoolean(UserSettings.KEY_FULL_SCREEN_MODE, enabled).apply()
        _fullscreenMode.value = enabled
    }

    fun setKeepScreenOn(enabled: Boolean) {
        prefs.edit().putBoolean(UserSettings.KEY_KEEP_SCREEN_ON, enabled).apply()
        _keepScreenOn.value = enabled
    }

    fun setLayoutMode(mode: UserSettings.LayoutMode) {
        UserSettings.layoutMode = mode
        _layoutMode.value = mode
    }

    fun setThemeMode(mode: UserSettings.ThemeMode) {
        UserSettings.themeMode = mode
        _themeMode.value = mode
        // Recreates the running activities in the new theme.
        AppCompatDelegate.setDefaultNightMode(mode.nightMode(getApplication<Application>().isTvDevice()))
    }

    /**
     * Now Playing follows the switch at once (MainActivity listens for it);
     * `client/hello` from the next connection.
     */
    fun setServerColors(enabled: Boolean) {
        UserSettings.serverColors = enabled
        _serverColors.value = enabled
    }

    // Audio settings
    fun setSyncOffset(offset: Int) {
        val clamped = offset.coerceIn(SYNC_OFFSET_MIN_MS, SYNC_OFFSET_MAX_MS)
        UserSettings.setSyncOffsetMs(clamped)
        _syncOffset.value = clamped

        // Broadcast to PlaybackService
        val intent = Intent(SyncOffsetPreference.ACTION_SYNC_OFFSET_CHANGED).apply {
            putExtra(SyncOffsetPreference.EXTRA_OFFSET_MS, clamped)
        }
        LocalBroadcastManager.getInstance(getApplication()).sendBroadcast(intent)
    }

    fun adjustSyncOffset(delta: Int) {
        val newValue = (_syncOffset.value + delta).coerceIn(SYNC_OFFSET_MIN_MS, SYNC_OFFSET_MAX_MS)
        setSyncOffset(newValue)
    }

    fun increaseSyncOffset() = adjustSyncOffset(SYNC_OFFSET_STEP_MS)
    fun decreaseSyncOffset() = adjustSyncOffset(-SYNC_OFFSET_STEP_MS)

    fun setPreferredCodec(codec: String) {
        UserSettings.setPreferredCodec(codec)
        _preferredCodec.value = codec

        // Tell PlaybackService so a live session can report the new format
        // preference instead of waiting for the next connect.
        val intent = Intent(ACTION_PREFERRED_CODEC_CHANGED).apply {
            putExtra(EXTRA_PREFERRED_CODEC, codec)
        }
        LocalBroadcastManager.getInstance(getApplication()).sendBroadcast(intent)
    }

    // Performance settings
    /**
     * Sets low memory mode.
     * @return true if app restart is required
     */
    fun setLowMemoryMode(enabled: Boolean): Boolean {
        prefs.edit().putBoolean(UserSettings.KEY_LOW_MEMORY_MODE, enabled).apply()
        _lowMemoryMode.value = enabled
        return true // Always requires restart
    }

    fun setHighPowerMode(enabled: Boolean) {
        prefs.edit().putBoolean(UserSettings.KEY_HIGH_POWER_MODE, enabled).apply()
        _highPowerMode.value = enabled

        // Broadcast to PlaybackService
        val intent = Intent(ACTION_HIGH_POWER_MODE_CHANGED).apply {
            putExtra(EXTRA_HIGH_POWER_MODE_ENABLED, enabled)
        }
        LocalBroadcastManager.getInstance(getApplication()).sendBroadcast(intent)
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(UserSettings.KEY_AUTO_START_ON_BOOT, enabled).apply()
        _autoStartOnBoot.value = enabled
    }

    /**
     * Check if the app is exempt from battery optimization (Doze mode).
     */
    fun isBatteryOptimizationExempt(): Boolean {
        val pm = getApplication<Application>().getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(getApplication<Application>().packageName)
    }

    /**
     * Refresh the battery optimization exempt status (call after returning from system settings).
     */
    fun refreshBatteryOptExempt() {
        _batteryOptExempt.value = isBatteryOptimizationExempt()
    }

    fun setLogLevel(level: LogLevel) {
        AppLog.setLevel(level)
        _logLevel.value = level
        if (level == LogLevel.OFF) {
            _logFileStats.value = AppLog.logFileStats()
        }
        val intent = Intent(ACTION_LOG_LEVEL_CHANGED).apply {
            putExtra(EXTRA_LOG_LEVEL, level.name)
        }
        LocalBroadcastManager.getInstance(getApplication()).sendBroadcast(intent)
    }

    fun clearLogs() {
        AppLog.clear()
        _logFileStats.value = AppLog.logFileStats()
    }

    private fun computeSupportedCodecs(): Set<String> {
        return listOf("opus", "flac", "pcm")
            .filter { AudioDecoderFactory.isCodecSupported(it) }
            .toSet()
    }
}
