/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.SoundEngineMode
import org.lunaris.dolby.data.DeviceStateManager
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.tile.DolbyTileService
import java.lang.reflect.Method
import java.util.concurrent.Executor

class DolbyEffectService : Service() {

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val dolbyPrefs: SharedPreferences by lazy {
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    }
    private val isDeviceStateMemoryEnabled: Boolean
        get() = dolbyPrefs.getBoolean(DolbyConstants.PREF_DEVICE_STATE_MEMORY, false)

    private lateinit var workerThread: HandlerThread
    private lateinit var handler: Handler
    private var repositoryOrNull: DolbyRepository? = null

    private val repository: DolbyRepository
        get() = repositoryOrNull ?: DolbyRepository.get(this).also { repositoryOrNull = it }
    private lateinit var deviceStateManager: DeviceStateManager
    private var previousActiveDevice: AudioDeviceInfo? = null
    private var retryAttempt = 0
    private val retryRunnable = Runnable { applyStateWithRetry() }

    private fun applyStateWithRetry() {
        handler.removeCallbacks(retryRunnable)
        val ok = try {
            repository.applySavedState()
        } catch (e: Exception) {
            Log.w(TAG, "applySavedState threw", e)
            false
        }
        DolbyConstants.dlog(TAG, "applySavedState ok=$ok attempt=$retryAttempt")
        if (ok) {
            retryAttempt = 0
            try {
                TileService.requestListeningState(
                    this,
                    ComponentName(this, DolbyTileService::class.java)
                )
            } catch (_: Exception) {
            }
        } else if (retryAttempt < RETRY_DELAYS_MS.size) {
            handler.postDelayed(retryRunnable, RETRY_DELAYS_MS[retryAttempt++])
        }
    }

    private var activeDeviceKey: String? = null
    private var isRestoringDeviceSnapshot = false
    private var pendingRouteReconcile = false
    private var activeDeviceWasRemoved = false
    private var lastDeviceChangeAtMs = 0L

    private val snapshotSaveRunnable = Runnable {
        if (!isDeviceStateMemoryEnabled || isRestoringDeviceSnapshot) return@Runnable
        val key = activeDeviceKey ?: getCurrentOutputDevice()?.let { deviceStateManager.deviceKey(it) } ?: return@Runnable
        try {
            deviceStateManager.saveSnapshot(key, repository)
        } catch (e: Exception) {
            Log.w(TAG, "Failed auto-saving device snapshot for $key", e)
        }
    }

    private fun scheduleSnapshotSave() {
        if (!isDeviceStateMemoryEnabled || isRestoringDeviceSnapshot) return
        handler.removeCallbacks(snapshotSaveRunnable)
        handler.postDelayed(snapshotSaveRunnable, 250L)
    }

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == DolbyConstants.PREF_DEVICE_STATE_MEMORY) {
            if (isDeviceStateMemoryEnabled) {
                handler.post {
                    val dev = getCurrentOutputDevice()
                    if (dev != null) {
                        previousActiveDevice = dev
                        val devKey = deviceStateManager.deviceKey(dev)
                        activeDeviceKey = devKey
                        deviceStateManager.saveSnapshot(devKey, repository)
                    }
                }
            }
        } else if (isDeviceStateMemoryEnabled && !isRestoringDeviceSnapshot && key != "device_snapshot_restored") {
            scheduleSnapshotSave()
        }
    }

    private val deviceChangeRunnable = Runnable { handleDeviceChange(isSettleVerify = false) }
    private val deviceSettleVerifyRunnable = Runnable { handleDeviceChange(isSettleVerify = true) }

    private fun scheduleDeviceChange(activeRemoved: Boolean = false) {
        pendingRouteReconcile = true
        if (activeRemoved) activeDeviceWasRemoved = true
        lastDeviceChangeAtMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(deviceChangeRunnable)
        handler.removeCallbacks(deviceSettleVerifyRunnable)
        handler.postDelayed(deviceChangeRunnable, DEVICE_CHANGE_DEBOUNCE_MS)
        handler.postDelayed(deviceSettleVerifyRunnable, DEVICE_SETTLE_VERIFY_DELAY_MS)
    }

    private val audioModeListener = AudioManager.OnModeChangedListener { mode ->
        if (mode == AudioManager.MODE_NORMAL) {
            schedulePlaybackRefresh(forceRestore = true, trackChanged = false)
        }
    }

    private val audioServerStateCallback = object : AudioManager.AudioServerStateCallback() {
        override fun onAudioServerDown() {
            handler.removeCallbacks(retryRunnable)
            handler.removeCallbacks(deviceChangeRunnable)
            handler.removeCallbacks(deviceSettleVerifyRunnable)
            handler.removeCallbacks(playbackRefreshRunnable)
            handler.removeCallbacks(playbackRetryRunnable)
            handler.removeCallbacks(recordingSettleRefreshRunnable)
            repositoryOrNull?.onAudioServerDown()
        }

        override fun onAudioServerUp() {
            retryAttempt = 0
            val ok = try {
                repository.onAudioServerUp()
            } catch (e: Exception) {
                Log.w(TAG, "onAudioServerUp restore failed", e)
                false
            }
            if (!ok) {
                handler.removeCallbacks(retryRunnable)
                handler.postDelayed(retryRunnable, RETRY_DELAYS_MS[0])
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            if (addedDevices.any { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }) {
                scheduleRecordingRestore()
            }
            val mediaSinks = addedDevices.filter { isMediaOutputSink(it) }
            if (mediaSinks.isEmpty()) return
            DolbyConstants.dlog(TAG, "Media output devices added: ${mediaSinks.size}")
            scheduleDeviceChange(activeRemoved = false)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            if (removedDevices.any { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }) {
                scheduleRecordingRestore()
            }
            val mediaSinks = removedDevices.filter { isMediaOutputSink(it) }
            if (mediaSinks.isEmpty()) return
            val prevId = previousActiveDevice?.id
            val activeRemoved = prevId != null && mediaSinks.any { it.id == prevId }
            DolbyConstants.dlog(TAG, "Media output devices removed: ${mediaSinks.size} activeRemoved=$activeRemoved")
            scheduleDeviceChange(activeRemoved = activeRemoved)
        }
    }

    private var wasPlaybackActive = false
    private var wasRestricted = false
    private var pendingForceRestore = false
    private var lastPlaybackStoppedAtMs = 0L

    private var pendingTrackChanged = false
    private var refreshFailures = 0
    private var lastActivePlayers: Set<Int> = emptySet()

    private val playbackRefreshRunnable: Runnable = Runnable {
        try {
            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                return@Runnable
            }
            val configs = audioManager.activePlaybackConfigurations
            val restricted = hasRestrictedPlayback(configs)
            val forceRestore = pendingForceRestore
            val trackChanged = pendingTrackChanged
            pendingForceRestore = false
            pendingTrackChanged = false
            val ok = repository.refreshOnPlayback(emptySet(), restricted, forceRestore, trackChanged)
            if (ok) {
                refreshFailures = 0
            } else if (refreshFailures < MAX_REFRESH_RETRIES) {
                refreshFailures++

                pendingForceRestore = pendingForceRestore || forceRestore
                pendingTrackChanged = pendingTrackChanged || trackChanged
                handler.postDelayed(playbackRetryRunnable, REFRESH_RETRY_DELAY_MS * refreshFailures)
            }
        } catch (e: Exception) {
            Log.w(TAG, "refreshOnPlayback failed", e)
        }
    }

    private val playbackRetryRunnable: Runnable = Runnable { playbackRefreshRunnable.run() }

    private var lastRecordingCount = 0

    private val recordingSettleRefreshRunnable: Runnable = Runnable {
        if (audioManager.mode != AudioManager.MODE_NORMAL) return@Runnable
        pendingForceRestore = true
        handler.removeCallbacks(playbackRefreshRunnable)
        playbackRefreshRunnable.run()
    }

    private fun scheduleRecordingRestore() {
        if (audioManager.mode != AudioManager.MODE_NORMAL) return
        pendingForceRestore = true
        handler.removeCallbacks(playbackRefreshRunnable)
        handler.post(playbackRefreshRunnable)
        handler.removeCallbacks(recordingSettleRefreshRunnable)
        handler.postDelayed(recordingSettleRefreshRunnable, RECORDING_SETTLE_REFRESH_DELAY_MS)
    }

    private val audioRecordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val activeCount = configs?.size ?: 0
            val changed = activeCount < lastRecordingCount || (activeCount > 0 && lastRecordingCount == 0)
            lastRecordingCount = activeCount
            if (changed) {
                DolbyConstants.dlog(TAG, "Audio recording config changed: activeCount=$activeCount")
                scheduleRecordingRestore()
            }
        }
    }

    private val idleHandleDrainRunnable: Runnable = Runnable {
        try {
            if (wasPlaybackActive || audioManager.isMusicActive) return@Runnable
            val configs = audioManager.activePlaybackConfigurations
            if (configs.any { isMediaPlaybackActive(it) }) return@Runnable
            repositoryOrNull?.drainRetiredHandlesIfIdle()
        } catch (e: Exception) {
            Log.w(TAG, "drainRetiredHandlesIfIdle failed", e)
        }
    }

    private fun schedulePlaybackRefresh(forceRestore: Boolean = false, trackChanged: Boolean = false) {
        if (forceRestore) {
            pendingForceRestore = true
        }
        if (trackChanged) {
            pendingTrackChanged = true
        }
        handler.removeCallbacks(playbackRefreshRunnable)
        val delayMs = if (trackChanged && !forceRestore) 350L else PLAYBACK_REFRESH_DELAY_MS
        handler.postDelayed(playbackRefreshRunnable, delayMs)
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val isActive = configs?.any { isMediaPlaybackActive(it) } == true
            val restricted = hasRestrictedPlayback(configs)
            val now = SystemClock.elapsedRealtime()
            val players = activeMediaPlayerIds(configs)
            val newTrack = isActive && (!wasPlaybackActive || !lastActivePlayers.containsAll(players))
            lastActivePlayers = players

            val deviceChangeInFlight = (now - lastDeviceChangeAtMs) < DEVICE_PLAYBACK_COOLDOWN_MS

            if (isActive) {
                handler.removeCallbacks(idleHandleDrainRunnable)
            }

            if (restricted != wasRestricted) {
                schedulePlaybackRefresh(forceRestore = restricted, trackChanged = false)
            } else if (isActive && !wasPlaybackActive) {
                val idleDurationMs = if (lastPlaybackStoppedAtMs == 0L) Long.MAX_VALUE else (now - lastPlaybackStoppedAtMs)
                val shouldForce = idleDurationMs >= STANDBY_IDLE_THRESHOLD_MS
                if (shouldForce && !deviceChangeInFlight) {
                    schedulePlaybackRefresh(forceRestore = true, trackChanged = false)
                } else if (!deviceChangeInFlight) {
                    schedulePlaybackRefresh(forceRestore = false, trackChanged = true)
                }
            } else if (newTrack && !deviceChangeInFlight) {
                schedulePlaybackRefresh(forceRestore = false, trackChanged = true)
            } else if (!isActive && wasPlaybackActive) {
                lastPlaybackStoppedAtMs = now
                handler.removeCallbacks(idleHandleDrainRunnable)
                handler.postDelayed(idleHandleDrainRunnable, IDLE_HANDLE_DRAIN_DELAY_MS)
            }

            wasPlaybackActive = isActive
            wasRestricted = restricted
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("DolbyEffectWorker", Process.THREAD_PRIORITY_AUDIO).apply { start() }
        handler = Handler(workerThread.looper)
        deviceStateManager = DeviceStateManager(this)
        dolbyPrefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
        val userStart = consumePendingUserStart()

        handler.post {
            try {
                val currentDevice = getCurrentOutputDevice()
                if (currentDevice != null) {
                    previousActiveDevice = currentDevice
                    val key = deviceStateManager.deviceKey(currentDevice)
                    activeDeviceKey = key
                    if (isDeviceStateMemoryEnabled) {
                        isRestoringDeviceSnapshot = true
                        val restored = try {
                            deviceStateManager.restoreSnapshot(
                                key,
                                repository,
                                restoreEnabled = !userStart
                            )
                        } finally {
                            isRestoringDeviceSnapshot = false
                        }
                        if (!restored) {
                            applyStateWithRetry()
                            deviceStateManager.saveSnapshot(key, repository)
                        } else {
                            if (userStart) {
                                deviceStateManager.saveSnapshot(key, repository)
                            }
                            handler.postDelayed(retryRunnable, 2_000L)
                        }
                    } else {
                        applyStateWithRetry()
                    }
                } else {
                    applyStateWithRetry()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Initial Dolby setup failed, will retry", e)
                retryAttempt = 0
                handler.postDelayed(retryRunnable, RETRY_DELAYS_MS[0])
            }
        }

        runCatching {
            audioManager.setAudioServerStateCallback(Executor { handler.post(it) }, audioServerStateCallback)
        }.onFailure {
            Log.w(TAG, "Unable to register AudioServerStateCallback", it)
        }
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler)
        audioManager.registerAudioPlaybackCallback(playbackCallback, handler)
        runCatching {
            audioManager.registerAudioRecordingCallback(audioRecordingCallback, handler)
        }
        runCatching {
            audioManager.addOnModeChangedListener(Executor { handler.post(it) }, audioModeListener)
        }
        DolbyConstants.dlog(TAG, "Dolby effect service created")
    }

    private fun handleDeviceChange(isSettleVerify: Boolean) {
        try {
            handleDeviceChangeInner(isSettleVerify)
        } catch (e: Exception) {
            Log.w(TAG, "Device change handling failed, will retry", e)
            retryAttempt = 0
            handler.postDelayed(retryRunnable, RETRY_DELAYS_MS[0])
        }
    }

    private fun handleDeviceChangeInner(isSettleVerify: Boolean) {
        val newDevice = getCurrentOutputDevice()
        val oldDevice = previousActiveDevice
        val newKey = newDevice?.let { deviceStateManager.deviceKey(it) }
        val oldKey = activeDeviceKey ?: oldDevice?.let { deviceStateManager.deviceKey(it) }

        val deviceIdChanged = oldDevice == null || newDevice == null ||
            oldDevice.id != newDevice.id || oldDevice.type != newDevice.type
        val snapshotKeyChanged = newKey != null && newKey != oldKey

        val needsRouteReconcile = deviceIdChanged || snapshotKeyChanged || activeDeviceWasRemoved

        repository.updateSpeakerState()

        if (!needsRouteReconcile) {
            pendingRouteReconcile = false
            previousActiveDevice = newDevice ?: oldDevice
            return
        }

        pendingRouteReconcile = false
        activeDeviceWasRemoved = false
        if (!isSettleVerify && (deviceIdChanged || snapshotKeyChanged)) {

            handler.removeCallbacks(deviceSettleVerifyRunnable)
        }

        if (snapshotKeyChanged && oldKey != null && isDeviceStateMemoryEnabled && !isRestoringDeviceSnapshot) {
            handler.removeCallbacks(snapshotSaveRunnable)
            DolbyConstants.dlog(TAG, "Saving snapshot for previous device: $oldKey")
            deviceStateManager.saveSnapshot(oldKey, repository)
        }

        val ok = if (newDevice != null && newKey != null) {
            activeDeviceKey = newKey
            previousActiveDevice = newDevice
            if (snapshotKeyChanged && isDeviceStateMemoryEnabled) {
                DolbyConstants.dlog(TAG, "Restoring snapshot for new device: $newKey")
                isRestoringDeviceSnapshot = true
                val restored = try {
                    deviceStateManager.restoreSnapshot(newKey, repository)
                } finally {
                    isRestoringDeviceSnapshot = false
                }
                if (!restored) {
                    val applied = repository.onOutputDeviceChanged()
                    deviceStateManager.saveSnapshot(newKey, repository)
                    applied
                } else {
                    repository.onOutputDeviceChanged()
                }
            } else {

                repository.onOutputDeviceChanged()
            }
        } else {
            activeDeviceKey = null
            previousActiveDevice = null
            repository.onOutputDeviceChanged()
        }

        if (!ok) {
            Log.w(TAG, "Output device change reconcile incomplete (verify=$isSettleVerify, key=$newKey), scheduling retry")
            retryAttempt = 0
            handler.removeCallbacks(retryRunnable)
            handler.postDelayed(retryRunnable, RETRY_DELAYS_MS[0])
        } else {
            retryAttempt = 0
        }
    }

    private fun getCurrentOutputDevice(): AudioDeviceInfo? {
        val routedDevice = try {
            audioManager
                .getDevicesForAttributes(ATTRIBUTES_MEDIA)
                .firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get active media route", e)
            null
        } ?: return null

        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val routedAddress = routedDevice.address.orEmpty()

        return outputs.firstOrNull { device ->
            device.isSink &&
                device.type == routedDevice.type &&
                (routedAddress.isEmpty() || device.address == routedAddress)
        } ?: outputs.firstOrNull { device ->
            device.isSink && device.type == routedDevice.type
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromUser = intent?.getBooleanExtra(EXTRA_FROM_USER, false) == true || consumeSkipNextStartApply()
        if (!fromUser) {
            handler.post {
                retryAttempt = 0
                applyStateWithRetry()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        dolbyPrefs.unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        runCatching { audioManager.clearAudioServerStateCallback() }
        runCatching { audioManager.removeOnModeChangedListener(audioModeListener) }
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        runCatching {
            audioManager.unregisterAudioRecordingCallback(audioRecordingCallback)
        }
        handler.removeCallbacksAndMessages(null)
        val repo = repositoryOrNull
        if (repo != null && isDeviceStateMemoryEnabled && !isRestoringDeviceSnapshot) {
            val key = activeDeviceKey ?: previousActiveDevice?.let { deviceStateManager.deviceKey(it) }
            if (key != null) {
                try {
                    deviceStateManager.saveSnapshot(key, repo)
                } catch (_: Exception) {
                }
            }
        }
        try {
            repo?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing repository", e)
        }
        repositoryOrNull = null
        workerThread.quitSafely()
        DolbyConstants.dlog(TAG, "Dolby effect service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "DolbyEffectService"
        private const val PLAYBACK_REFRESH_DELAY_MS = 150L
        private const val REFRESH_RETRY_DELAY_MS = 400L
        private const val IDLE_HANDLE_DRAIN_DELAY_MS = 10_000L
        private const val MAX_REFRESH_RETRIES = 4
        private const val STANDBY_IDLE_THRESHOLD_MS = 2_500L
        private const val DEVICE_CHANGE_DEBOUNCE_MS = 600L
        private const val DEVICE_SETTLE_VERIFY_DELAY_MS = 1_500L
        private const val DEVICE_PLAYBACK_COOLDOWN_MS = 800L
        private const val RECORDING_SETTLE_REFRESH_DELAY_MS = 250L
        private val RETRY_DELAYS_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000, 120_000)

        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        private val isActiveMethod: Method? by lazy {
            runCatching { AudioPlaybackConfiguration::class.java.getMethod("isActive") }.getOrNull()
        }
        private val getAudioAttributesMethod: Method? by lazy {
            runCatching { AudioPlaybackConfiguration::class.java.getMethod("getAudioAttributes") }.getOrNull()
        }
        private val getFormatMethod: Method? by lazy {
            runCatching { AudioPlaybackConfiguration::class.java.getMethod("getFormat") }.getOrNull()
        }

        private val getPlayerInterfaceIdMethod: Method? by lazy {
            runCatching { AudioPlaybackConfiguration::class.java.getMethod("getPlayerInterfaceId") }.getOrNull()
        }

        private fun isMediaOutputSink(device: AudioDeviceInfo): Boolean {
            if (!device.isSink) return false
            return when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST,
                AudioDeviceInfo.TYPE_HDMI,
                AudioDeviceInfo.TYPE_HDMI_ARC,
                AudioDeviceInfo.TYPE_HDMI_EARC,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_LINE_DIGITAL -> true
                else -> false
            }
        }

        private fun activeMediaPlayerIds(configs: List<AudioPlaybackConfiguration>?): Set<Int> {
            if (configs == null) return emptySet()
            val method = getPlayerInterfaceIdMethod ?: return emptySet()
            val ids = HashSet<Int>()
            for (cfg in configs) {
                if (!isMediaPlaybackActive(cfg)) continue
                try {
                    (method.invoke(cfg) as? Int)?.let { ids.add(it) }
                } catch (_: Exception) {
                }
            }
            return ids
        }

        private fun isMediaPlaybackActive(cfg: AudioPlaybackConfiguration): Boolean {
            if (!isConfigActive(cfg)) return false
            val attr = try {
                getAudioAttributesMethod?.invoke(cfg) as? AudioAttributes
            } catch (_: Exception) {
                null
            } ?: return true
            return when (attr.usage) {
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_UNKNOWN,
                AudioAttributes.USAGE_ASSISTANT -> true
                else -> false
            }
        }

        private fun isConfigActive(cfg: AudioPlaybackConfiguration): Boolean =
            try {
                isActiveMethod?.invoke(cfg) as? Boolean == true
            } catch (_: Exception) {
                false
            }

        @Volatile
        private var pendingUserStart = false

        @Volatile
        private var skipNextStartApply = false

        private const val EXTRA_FROM_USER = "extra_from_user"

        private fun consumePendingUserStart(): Boolean {
            val v = pendingUserStart
            pendingUserStart = false
            return v
        }

        private fun consumeSkipNextStartApply(): Boolean {
            val v = skipNextStartApply
            skipNextStartApply = false
            return v
        }

        fun start(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.startService(intent)
        }

        fun startFromUser(context: Context) {
            pendingUserStart = true
            skipNextStartApply = true
            val intent = Intent(context, DolbyEffectService::class.java)
                .putExtra(EXTRA_FROM_USER, true)
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.stopService(intent)
        }

        fun hasRestrictedPlayback(configs: List<AudioPlaybackConfiguration>?): Boolean {
            if (configs == null) return false
            try {
                for (cfg in configs) {
                    if (!isConfigActive(cfg)) continue
                    val attr = getAudioAttributesMethod?.invoke(cfg) as? AudioAttributes
                    if (attr != null && attr.contentType == AudioAttributes.CONTENT_TYPE_MOVIE) {
                        return true
                    }
                    val format = getFormatMethod?.invoke(cfg) as? AudioFormat
                    if (format != null && format.channelCount > 2) {
                        return true
                    }
                }
            } catch (_: Exception) {
            }
            return false
        }
    }
}
