/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import org.lunaris.dolby.data.DeviceStateManager
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.tile.DolbyTileService
import java.util.concurrent.Executor

class DolbyEffectService : Service() {

    private data class OutputRoute(
        val type: Int,
        val id: Int?,
        val address: String,
        val productName: String
    )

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
    private var previousActiveDevice: OutputRoute? = null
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
            if (activeDeviceKey == null) {
                getCurrentOutputDevice()?.let { dev ->
                    previousActiveDevice = dev
                    val devKey = deviceStateManager.deviceKey(dev.type, dev.address, dev.productName)
                    activeDeviceKey = devKey
                    if (isDeviceStateMemoryEnabled && !deviceStateManager.hasSnapshot(devKey)) {
                        deviceStateManager.saveSnapshot(devKey, repository)
                    }
                }
            }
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

    @Volatile
    private var activeDeviceKey: String? = null
    @Volatile
    private var isRestoringDeviceSnapshot = false
    @Volatile
    private var suppressSnapshotSaveUntilMs = 0L
    @Volatile
    private var lastActiveBtAddress: String = ""
    @Volatile
    private var lastActiveBtName: String = ""
    private var activeDeviceWasRemoved = false
    private var lastDeviceChangeAtMs = 0L
    private var btReceiverRegistered = false

    private fun isSnapshotSaveSuppressed(): Boolean =
        isRestoringDeviceSnapshot || SystemClock.elapsedRealtime() < suppressSnapshotSaveUntilMs

    private val snapshotSaveRunnable = Runnable {
        if (!isDeviceStateMemoryEnabled || isSnapshotSaveSuppressed()) return@Runnable
        val key = activeDeviceKey ?: getCurrentOutputDevice()?.let { dev ->
            previousActiveDevice = dev
            deviceStateManager.deviceKey(dev.type, dev.address, dev.productName).also {
                activeDeviceKey = it
            }
        } ?: return@Runnable
        try {
            deviceStateManager.saveSnapshot(key, repository)
        } catch (e: Exception) {
            Log.w(TAG, "Failed auto-saving device snapshot for $key", e)
        }
    }

    private fun scheduleSnapshotSave() {
        if (!isDeviceStateMemoryEnabled || isSnapshotSaveSuppressed()) return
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
                        val devKey = deviceStateManager.deviceKey(dev.type, dev.address, dev.productName)
                        activeDeviceKey = devKey
                        deviceStateManager.saveSnapshot(devKey, repository)
                    }
                }
            }
        } else if (isDeviceStateMemoryEnabled && !isSnapshotSaveSuppressed() && key != "device_snapshot_restored") {
            scheduleSnapshotSave()
        }
    }

    private val deviceChangeRunnable = Runnable { handleDeviceChange(isSettleVerify = false) }
    private val deviceSettleVerifyRunnable = Runnable { handleDeviceChange(isSettleVerify = true) }

    private fun scheduleDeviceChange(activeRemoved: Boolean = false) {
        if (activeRemoved) activeDeviceWasRemoved = true
        lastDeviceChangeAtMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(deviceChangeRunnable)
        handler.removeCallbacks(deviceSettleVerifyRunnable)
        handler.postDelayed(deviceChangeRunnable, DEVICE_CHANGE_DEBOUNCE_MS)
        handler.postDelayed(deviceSettleVerifyRunnable, DEVICE_SETTLE_VERIFY_DELAY_MS)
    }

    private val mediaRouteListener = AudioManager.OnDevicesForAttributesChangedListener { _, _ ->
        scheduleDeviceChange()
    }

    private val bluetoothRouteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                ACTION_A2DP_ACTIVE_DEVICE_CHANGED,
                ACTION_LE_AUDIO_ACTIVE_DEVICE_CHANGED,
                ACTION_HEARING_AID_ACTIVE_DEVICE_CHANGED -> {
                    val btDevice = intent.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java
                    )
                    if (btDevice != null) {
                        val addr = DeviceStateManager.normalizeBtAddress(btDevice.address).orEmpty()
                        val name = runCatching { btDevice.name.orEmpty().trim() }.getOrDefault("")
                        if (addr.isNotEmpty()) lastActiveBtAddress = addr
                        if (name.isNotEmpty()) lastActiveBtName = name
                        DolbyConstants.dlog(TAG, "BT active device changed: action=$action addr=$addr name=$name")
                        handler.post { scheduleDeviceChange(activeRemoved = false) }
                    } else {
                        lastActiveBtAddress = ""
                        lastActiveBtName = ""
                        DolbyConstants.dlog(TAG, "BT active device cleared: action=$action")
                        handler.post { scheduleDeviceChange(activeRemoved = true) }
                    }
                }
                ACTION_A2DP_CONNECTION_STATE_CHANGED,
                ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    if (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_DISCONNECTED) {
                        val btDevice = intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE,
                            BluetoothDevice::class.java
                        )
                        if (state == BluetoothProfile.STATE_CONNECTED && btDevice != null) {
                            val addr = DeviceStateManager.normalizeBtAddress(btDevice.address).orEmpty()
                            val name = runCatching { btDevice.name.orEmpty().trim() }.getOrDefault("")
                            if (addr.isNotEmpty()) lastActiveBtAddress = addr
                            if (name.isNotEmpty()) lastActiveBtName = name
                        }
                        handler.post {
                            scheduleDeviceChange(activeRemoved = state == BluetoothProfile.STATE_DISCONNECTED)
                        }
                    }
                }
            }
        }
    }

    @Volatile
    private var callSuspendedByService = false
    @Volatile
    private var speechBypassByService = false

    private val callResumeRunnable: Runnable = Runnable {
        if (!isCallOrRingtoneActive()) {
            callSuspendedByService = false
            repository.setCallOrRingtoneSuspended(false)
        } else if (callSuspendedByService) {
            handler.postDelayed(callResumeRunnable, 500L)
        }
    }

    private val speechResumeRunnable: Runnable = Runnable {
        if (!isSpeechPlaybackActive()) {
            speechBypassByService = false
            repository.setSpeechGeqBypass(false)
        } else if (speechBypassByService) {
            handler.postDelayed(speechResumeRunnable, 400L)
        }
    }

    private fun isSpeechPlaybackActive(
        configs: List<AudioPlaybackConfiguration>? = runCatching { audioManager.activePlaybackConfigurations }.getOrNull()
    ): Boolean {
        if (configs == null) return false
        return configs.any { cfg ->
            val active = runCatching { cfg.isActive }.getOrDefault(false)
            if (!active) return@any false
            val attrs = cfg.audioAttributes
            attrs.usage == AudioAttributes.USAGE_ASSISTANT ||
                attrs.contentType == AudioAttributes.CONTENT_TYPE_SPEECH
        }
    }

    private fun isCallOrRingtoneActive(
        configs: List<AudioPlaybackConfiguration>? = runCatching { audioManager.activePlaybackConfigurations }.getOrNull(),
        mode: Int = audioManager.mode
    ): Boolean {
        if (mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
        ) {
            return true
        }
        if (configs == null) return false
        val ringtoneActive = configs.any { cfg ->
            val active = runCatching { cfg.isActive }.getOrDefault(false)
            active && cfg.audioAttributes.usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE
        }
        if (ringtoneActive) return true
        val mediaActive = configs.any { isMediaPlaybackActive(it) }
        return !mediaActive && isSpeechPlaybackActive(configs)
    }

    private fun updateCallSuspension(
        configs: List<AudioPlaybackConfiguration>? = runCatching { audioManager.activePlaybackConfigurations }.getOrNull(),
        mode: Int = audioManager.mode
    ) {
        val shouldSuspendAll = isCallOrRingtoneActive(configs, mode)
        val speechActive = isSpeechPlaybackActive(configs)
        val mediaActive = configs?.any { isMediaPlaybackActive(it) } == true
        val shouldBypassGeq = !shouldSuspendAll && speechActive && mediaActive

        if (shouldSuspendAll) {
            handler.removeCallbacks(callResumeRunnable)
            handler.removeCallbacks(speechResumeRunnable)
            if (speechBypassByService) {
                speechBypassByService = false
                repository.setSpeechGeqBypass(false)
            }
            if (!callSuspendedByService) {
                callSuspendedByService = true
                handler.removeCallbacks(playbackRefreshRunnable)
                handler.removeCallbacks(recordingSettleRefreshRunnable)
                repository.setCallOrRingtoneSuspended(true)
            }
        } else {
            if (callSuspendedByService) {
                handler.removeCallbacks(callResumeRunnable)
                handler.postDelayed(callResumeRunnable, 400L)
            }
            if (shouldBypassGeq) {
                handler.removeCallbacks(speechResumeRunnable)
                if (!speechBypassByService) {
                    speechBypassByService = true
                    handler.removeCallbacks(playbackRefreshRunnable)
                    handler.removeCallbacks(recordingSettleRefreshRunnable)
                    repository.setSpeechGeqBypass(true)
                }
            } else if (speechBypassByService) {
                handler.removeCallbacks(speechResumeRunnable)
                handler.postDelayed(speechResumeRunnable, 400L)
            }
        }
    }

    private val audioModeListener = AudioManager.OnModeChangedListener { mode ->
        updateCallSuspension(mode = mode)
        if (mode == AudioManager.MODE_NORMAL && !callSuspendedByService) {
            schedulePlaybackRefresh(forceRestore = true, trackChanged = false)
        }
    }

    private val audioServerStateCallback = object : AudioManager.AudioServerStateCallback() {
        override fun onAudioServerDown() {
            handler.removeCallbacks(retryRunnable)
            handler.removeCallbacks(deviceChangeRunnable)
            handler.removeCallbacks(deviceSettleVerifyRunnable)
            handler.removeCallbacks(playbackRefreshRunnable)
            handler.removeCallbacks(idleHandleDrainRunnable)
            lastActivePlayers = emptySet()
            wasPlaybackActive = false
            wasRestricted = false
            pendingForceRestore = false
            pendingTrackChanged = false
            refreshFailures = 0
            handler.removeCallbacks(recordingSettleRefreshRunnable)
            repositoryOrNull?.onAudioServerDown()
        }

        override fun onAudioServerUp() {
            retryAttempt = 0
            scheduleDeviceChange()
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
            val prevAddr = previousActiveDevice?.address.orEmpty()
            val activeRemoved = mediaSinks.any { dev ->
                (prevId != null && dev.id == prevId) ||
                    (prevAddr.isNotEmpty() && dev.address.equals(prevAddr, ignoreCase = true))
            }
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

    private val playbackRefreshRunnable = Runnable { refreshPlayback() }

    private fun refreshPlayback() {
        try {
            if (audioManager.mode != AudioManager.MODE_NORMAL ||
                callSuspendedByService || speechBypassByService ||
                isCallOrRingtoneActive() || isSpeechPlaybackActive()
            ) {
                return
            }
            val configs = audioManager.activePlaybackConfigurations
            val restricted = hasRestrictedPlayback(configs)
            val forceRestore = pendingForceRestore
            val trackChanged = pendingTrackChanged
            pendingForceRestore = false
            pendingTrackChanged = false
            val ok = repository.refreshOnPlayback(restricted, forceRestore, trackChanged)
            if (ok) {
                refreshFailures = 0
            } else if (refreshFailures < MAX_REFRESH_RETRIES) {
                refreshFailures++

                pendingForceRestore = pendingForceRestore || forceRestore
                pendingTrackChanged = pendingTrackChanged || trackChanged
                handler.postDelayed(playbackRefreshRunnable, REFRESH_RETRY_DELAY_MS * refreshFailures)
            }
        } catch (e: Exception) {
            Log.w(TAG, "refreshOnPlayback failed", e)
        }
    }

    private var lastRecordingCount = 0

    private val recordingSettleRefreshRunnable: Runnable = Runnable {
        updateCallSuspension()
        if (audioManager.mode != AudioManager.MODE_NORMAL ||
            callSuspendedByService || speechBypassByService ||
            isCallOrRingtoneActive() || isSpeechPlaybackActive()
        ) return@Runnable
        pendingForceRestore = true
        refreshFailures = 0
        handler.removeCallbacks(playbackRefreshRunnable)
        playbackRefreshRunnable.run()
    }

    private fun scheduleRecordingRestore() {
        updateCallSuspension()
        if (audioManager.mode != AudioManager.MODE_NORMAL ||
            callSuspendedByService || speechBypassByService ||
            isCallOrRingtoneActive() || isSpeechPlaybackActive()
        ) return
        pendingForceRestore = true
        refreshFailures = 0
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
        refreshFailures = 0
        handler.removeCallbacks(playbackRefreshRunnable)
        val delayMs = if (trackChanged && !forceRestore) 350L else PLAYBACK_REFRESH_DELAY_MS
        handler.postDelayed(playbackRefreshRunnable, delayMs)
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            updateCallSuspension(configs = configs)
            if (callSuspendedByService) return
            val players = HashSet<Int>()
            configs?.forEach { if (isMediaPlaybackActive(it)) players.add(it.playerInterfaceId) }
            val isActive = players.isNotEmpty()
            val restricted = hasRestrictedPlayback(configs)
            val now = SystemClock.elapsedRealtime()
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
            }
            if (!isActive && wasPlaybackActive) {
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
        runCatching {
            audioManager.setAudioServerStateCallback(Executor { handler.post(it) }, audioServerStateCallback)
        }.onFailure {
            Log.w(TAG, "Unable to register AudioServerStateCallback", it)
        }
        runCatching {
            audioManager.addOnDevicesForAttributesChangedListener(
                ATTRIBUTES_MEDIA, Executor { handler.post(it) }, mediaRouteListener
            )
        }.onFailure {
            Log.w(TAG, "Unable to monitor media routes", it)
        }
        runCatching {
            val btFilter = IntentFilter().apply {
                addAction(ACTION_A2DP_ACTIVE_DEVICE_CHANGED)
                addAction(ACTION_A2DP_CONNECTION_STATE_CHANGED)
                addAction(ACTION_LE_AUDIO_ACTIVE_DEVICE_CHANGED)
                addAction(ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED)
                addAction(ACTION_HEARING_AID_ACTIVE_DEVICE_CHANGED)
            }
            registerReceiver(bluetoothRouteReceiver, btFilter, Context.RECEIVER_EXPORTED)
            btReceiverRegistered = true
        }.onFailure {
            Log.w(TAG, "Unable to register Bluetooth route receiver", it)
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
        val newDevice = getCurrentOutputDevice() ?: return
        val oldDevice = previousActiveDevice
        val newKey = deviceStateManager.deviceKey(newDevice.type, newDevice.address, newDevice.productName)
        val oldKey = activeDeviceKey
        val snapshotKeyChanged = newKey != oldKey

        if (oldDevice?.id == newDevice.id && oldDevice?.type == newDevice.type &&
            !snapshotKeyChanged && !activeDeviceWasRemoved
        ) {
            previousActiveDevice = newDevice
            repository.updateSpeakerState()
            return
        }
        activeDeviceWasRemoved = false

        if (snapshotKeyChanged && oldKey != null && isDeviceStateMemoryEnabled && !isRestoringDeviceSnapshot) {
            handler.removeCallbacks(snapshotSaveRunnable)
            DolbyConstants.dlog(TAG, "Saving snapshot for previous device: $oldKey")
            deviceStateManager.saveSnapshot(oldKey, repository)
        }

        activeDeviceKey = newKey
        previousActiveDevice = newDevice
        repository.updateSpeakerState()

        val restoreSnapshot = snapshotKeyChanged && isDeviceStateMemoryEnabled
        val restored = if (restoreSnapshot) {
            isRestoringDeviceSnapshot = true
            handler.removeCallbacks(snapshotSaveRunnable)
            try {
                deviceStateManager.restoreSnapshot(newKey, repository)
            } finally {
                suppressSnapshotSaveUntilMs = SystemClock.elapsedRealtime() + RESTORE_SAVE_SUPPRESS_MS
                isRestoringDeviceSnapshot = false
                handler.removeCallbacks(snapshotSaveRunnable)
            }
        } else {
            false
        }
        val ok = if (restored) {
            repository.getDolbyEnabled() == repository.getSavedDolbyEnabled()
        } else {
            repository.onOutputDeviceChanged()
        }
        if (restoreSnapshot && !restored) {
            deviceStateManager.saveSnapshot(newKey, repository)
        } else if (restored) {
            runCatching {
                TileService.requestListeningState(
                    this,
                    ComponentName(this, DolbyTileService::class.java)
                )
            }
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

    private fun getCurrentOutputDevice(): OutputRoute? {
        val routedDevice = try {
            audioManager
                .getDevicesForAttributes(ATTRIBUTES_MEDIA)
                .firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get active media route", e)
            null
        } ?: return null

        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val routedAddress = routedDevice.address.orEmpty().trim()
        val isBt = isBluetoothOutputType(routedDevice.type)
        val cachedBtAddr = if (isBt) lastActiveBtAddress else ""

        val matched = outputs.firstOrNull { device ->
            device.isSink &&
                device.type == routedDevice.type &&
                routedAddress.isNotEmpty() &&
                device.address.equals(routedAddress, ignoreCase = true)
        } ?: outputs.firstOrNull { device ->
            device.isSink &&
                device.type == routedDevice.type &&
                cachedBtAddr.isNotEmpty() &&
                device.address.equals(cachedBtAddr, ignoreCase = true)
        } ?: outputs.singleOrNull { device ->
            device.isSink && device.type == routedDevice.type
        } ?: outputs.firstOrNull { device ->
            device.isSink && device.type == routedDevice.type
        }

        val resolvedAddress = if (isBt) {
            DeviceStateManager.normalizeBtAddress(routedAddress)
                ?: DeviceStateManager.normalizeBtAddress(matched?.address)
                ?: DeviceStateManager.normalizeBtAddress(cachedBtAddr)
                ?: routedAddress.ifBlank { matched?.address.orEmpty() }
        } else {
            routedAddress.ifBlank { matched?.address.orEmpty() }
        }

        val resolvedName = matched?.productName?.toString()?.trim().orEmpty().ifBlank {
            if (isBt) lastActiveBtName else ""
        }

        return OutputRoute(
            type = routedDevice.type,
            id = matched?.id,
            address = resolvedAddress,
            productName = resolvedName
        )
    }

    private fun initialize(userStart: Boolean) {
        handler.post {
            try {
                val currentDevice = getCurrentOutputDevice()
                if (currentDevice != null) {
                    previousActiveDevice = currentDevice
                    val key = deviceStateManager.deviceKey(
                        currentDevice.type,
                        currentDevice.address,
                        currentDevice.productName
                    )
                    activeDeviceKey = key
                    repository.updateSpeakerState()
                    if (isDeviceStateMemoryEnabled) {
                        isRestoringDeviceSnapshot = true
                        handler.removeCallbacks(snapshotSaveRunnable)
                        val restored = try {
                            deviceStateManager.restoreSnapshot(
                                key,
                                repository,
                                restoreEnabled = !userStart
                            )
                        } finally {
                            suppressSnapshotSaveUntilMs = SystemClock.elapsedRealtime() + RESTORE_SAVE_SUPPRESS_MS
                            isRestoringDeviceSnapshot = false
                            handler.removeCallbacks(snapshotSaveRunnable)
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
    }

    private var initialized = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromUser = intent?.getBooleanExtra(EXTRA_FROM_USER, false) == true
        val ensureOnly = intent?.getBooleanExtra(EXTRA_ENSURE_ONLY, false) == true
        if (!initialized) {
            initialized = true
            initialize(fromUser)
        } else if (!fromUser && !ensureOnly) {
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
        if (btReceiverRegistered) {
            runCatching { unregisterReceiver(bluetoothRouteReceiver) }
            btReceiverRegistered = false
        }
        runCatching { audioManager.clearAudioServerStateCallback() }
        runCatching { audioManager.removeOnModeChangedListener(audioModeListener) }
        runCatching { audioManager.removeOnDevicesForAttributesChangedListener(mediaRouteListener) }
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        runCatching {
            audioManager.unregisterAudioRecordingCallback(audioRecordingCallback)
        }
        handler.removeCallbacksAndMessages(null)
        val repo = repositoryOrNull
        if (repo != null && isDeviceStateMemoryEnabled && !isRestoringDeviceSnapshot) {
            val key = activeDeviceKey ?: previousActiveDevice?.let {
                deviceStateManager.deviceKey(it.type, it.address, it.productName)
            }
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
        private const val RESTORE_SAVE_SUPPRESS_MS = 500L
        private val RETRY_DELAYS_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000, 120_000)

        private const val ACTION_A2DP_ACTIVE_DEVICE_CHANGED =
            "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"
        private const val ACTION_A2DP_CONNECTION_STATE_CHANGED =
            "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_LE_AUDIO_ACTIVE_DEVICE_CHANGED =
            "android.bluetooth.action.LE_AUDIO_ACTIVE_DEVICE_CHANGED"
        private const val ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED =
            "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED"
        private const val ACTION_HEARING_AID_ACTIVE_DEVICE_CHANGED =
            "android.bluetooth.hearingaid.profile.action.ACTIVE_DEVICE_CHANGED"

        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        private fun isBluetoothOutputType(type: Int): Boolean = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_HEARING_AID -> true
            else -> false
        }

        private fun isMediaOutputSink(device: AudioDeviceInfo): Boolean {
            if (!device.isSink) return false
            return when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_HEARING_AID,
                AudioDeviceInfo.TYPE_AUX_LINE,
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

        private fun isMediaPlaybackActive(cfg: AudioPlaybackConfiguration): Boolean {
            if (!cfg.isActive) return false
            val attrs = cfg.audioAttributes
            if (attrs.contentType == AudioAttributes.CONTENT_TYPE_SPEECH) return false
            return when (attrs.usage) {
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_UNKNOWN -> true
                else -> false
            }
        }

        private const val EXTRA_FROM_USER = "extra_from_user"
        private const val EXTRA_ENSURE_ONLY = "extra_ensure_only"

        fun ensureRunning(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
                .putExtra(EXTRA_ENSURE_ONLY, true)
            context.startService(intent)
        }

        fun start(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.startService(intent)
        }

        fun startFromUser(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
                .putExtra(EXTRA_FROM_USER, true)
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.stopService(intent)
        }

        private fun hasRestrictedPlayback(configs: List<AudioPlaybackConfiguration>?): Boolean =
            configs?.any { cfg ->
                cfg.isActive && (cfg.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_MOVIE ||
                    AudioFormat.channelCountFromOutChannelMask(cfg.channelMask) > 2)
            } == true
    }
}
