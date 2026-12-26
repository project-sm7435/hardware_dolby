/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.DolbyConstants.DsParam
import org.lunaris.dolby.R
import org.lunaris.dolby.ActiveEngine
import org.lunaris.dolby.SoundEngineMode
import org.lunaris.dolby.audio.DolbyAudioEffect
import org.lunaris.dolby.audio.DolbyGeqEffect
import org.lunaris.dolby.audio.MiSoundAudioEffect
import org.lunaris.dolby.audio.MiSoundXmlParser
import org.lunaris.dolby.domain.models.*
import org.lunaris.dolby.service.DolbyEffectService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DolbyRepository private constructor(appContext: Context) : AutoCloseable {

    private val context: Context = appContext.applicationContext

    private val audioManager = context.getSystemService(AudioManager::class.java)

    private val dolbyEffect: DolbyAudioEffect get() = SharedDolbyEffect.get { prio -> createDolbyEffect(prio) }

    @Synchronized
    private fun recreateDolbyEffect() {
        invalidateDapCache()
        SharedDolbyEffect.rebind { prio -> createDolbyEffect(prio) }
    }

    private val defaultPrefs = context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    private val presetsPrefs = context.getSharedPreferences(DolbyConstants.PREF_FILE_PRESETS, Context.MODE_PRIVATE)

    private val _isOnSpeaker = MutableStateFlow(checkIsOnSpeaker())
    val isOnSpeaker: StateFlow<Boolean> = _isOnSpeaker.asStateFlow()

    private val _outputDevice = MutableStateFlow(detectOutputDevice())
    val outputDevice: StateFlow<AudioOutputDevice> = _outputDevice.asStateFlow()

    private val _currentProfile = MutableStateFlow(defaultPrefs.getString(DolbyConstants.PREF_PROFILE, null)?.toIntOrNull() ?: 0)
    val currentProfile: StateFlow<Int> = _currentProfile.asStateFlow()

    fun notifyStateUpdated() {
        defaultPrefs.edit().putLong("device_state_revision", System.nanoTime()).apply()
    }

    fun notifySnapshotRestored() {
        defaultPrefs.edit().putLong("device_snapshot_restored", System.nanoTime()).apply()
    }

    fun syncMidLevelState(profile: Int, level: Int) {
        val clamped = level.coerceIn(0, 100)
        getProfilePrefs(profile).edit()
            .putInt(DolbyConstants.PREF_MID_LEVEL, clamped)
            .putBoolean(DolbyConstants.PREF_MID, clamped > 0)
            .apply()
    }

    val stereoWideningSupported = context.resources.getBoolean(R.bool.dolby_stereo_widening_supported)
    val volumeLevelerSupported = context.resources.getBoolean(R.bool.dolby_volume_leveler_supported)

    private val geqEffect = DolbyGeqEffect(priority = 100, audioSession = 0)
    private val miSoundEffect = MiSoundAudioEffect(MISOUND_EFFECT_PRIORITY, audioSession = 0)

    private val recoveryHandler: android.os.Handler by lazy {
        val t = android.os.HandlerThread("MiSoundRecovery").apply { start() }
        android.os.Handler(t.looper)
    }
    @Volatile
    private var audioServerDown = false
    @Volatile
    private var callOrRingtoneSuspended = false
    @Volatile
    private var speechGeqBypassed = false

    @Synchronized
    fun setSpeechGeqBypass(bypass: Boolean) {
        if (isReleased || speechGeqBypassed == bypass) return
        speechGeqBypassed = bypass
        if (bypass) {
            runCatching { geqEffect.disable() }
        } else if (!callOrRingtoneSuspended && !audioServerDown &&
            getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS
        ) {
            val cached = lastAppliedGeq
            if (cached != null) {
                runCatching { geqEffect.applyGains(cached) }
            } else {
                runCatching { applyViper(getSavedProfile(), forceRebind = false) }
            }
        }
    }

    @Synchronized
    fun setCallOrRingtoneSuspended(suspended: Boolean) {
        if (isReleased || callOrRingtoneSuspended == suspended) return
        callOrRingtoneSuspended = suspended
        if (suspended) {
            runCatching { geqEffect.disable() }
            runCatching { stopDolby() }
            runCatching { stopMiSound(syncProps = false) }
            android.util.Log.i(TAG, "Suspended audio effects for call/ringtone")
        } else {
            if (!audioServerDown) {
                routeEngine()
                if (speechGeqBypassed) {
                    runCatching { geqEffect.disable() }
                }
            }
            android.util.Log.i(TAG, "Resumed audio effects after call/ringtone")
        }
    }
    @Volatile
    private var lastUserSwitchAtMs = 0L
    private var miSoundRecoveryAttempts = 0
    private val miSoundRecoveryRunnable = Runnable { recoverMiSound() }
    private var dolbyRecoveryAttempts = 0
    private var lastDolbyRecoveryAtMs = 0L
    private val dolbyRecoveryRunnable = Runnable { recoverDolby() }

    init {
        miSoundEffect.onRecoveryNeeded = {
            recoveryHandler.removeCallbacks(miSoundRecoveryRunnable)
            recoveryHandler.postDelayed(miSoundRecoveryRunnable, MISOUND_RECOVERY_DELAY_MS)
        }
        SharedDolbyEffect.onRecoveryNeeded = {
            recoveryHandler.removeCallbacks(dolbyRecoveryRunnable)
            recoveryHandler.postDelayed(dolbyRecoveryRunnable, DOLBY_RECOVERY_DELAY_MS)
        }
    }

    @Synchronized
    fun drainRetiredHandlesIfIdle() {
        if (audioServerDown) return
        val dolbyDrained = SharedDolbyEffect.drainRetiredHandles()
        val miSoundDrained = miSoundEffect.drainRetiredHandles()
        if (dolbyDrained > 0 || miSoundDrained > 0) {
            DolbyConstants.dlog(TAG, "Drained retired handles while idle: dolby=$dolbyDrained misound=$miSoundDrained")
        }
    }

    @Synchronized
    fun onAudioServerDown() {
        audioServerDown = true
        recoveryHandler.removeCallbacks(miSoundRecoveryRunnable)
        recoveryHandler.removeCallbacks(dolbyRecoveryRunnable)
        miSoundRecoveryAttempts = 0
        dolbyRecoveryAttempts = 0
        SharedDolbyEffect.drop()
        geqEffect.onAudioServerDown()
        miSoundEffect.onAudioServerDown()
        invalidateDapCache()
        android.util.Log.w(TAG, "audioserver went down; dropped stale session-0 handles")
    }

    @Synchronized
    fun onAudioServerUp(): Boolean {
        audioServerDown = false
        miSoundRecoveryAttempts = 0
        dolbyRecoveryAttempts = 0
        android.util.Log.i(TAG, "audioserver came back up; restoring saved audio engine")
        return applySavedState()
    }

    @Synchronized
    private fun recoverMiSound() {
        if (isReleased || audioServerDown || getSoundEngineMode() != SoundEngineMode.XIAOMI_SOUND || !getSavedDolbyEnabled()) {
            miSoundRecoveryAttempts = 0
            return
        }
        val ok = applyXiaomiSoundTuning(forceRebind = true, rebindIfStale = true)
        android.util.Log.i(TAG, "MiSound recovery ok=$ok attempt=$miSoundRecoveryAttempts ${miSoundEffect.describeState()}")
        if (ok) {
            miSoundRecoveryAttempts = 0
        } else if (miSoundRecoveryAttempts++ < MISOUND_RECOVERY_MAX_ATTEMPTS) {
            recoveryHandler.postDelayed(miSoundRecoveryRunnable, MISOUND_RECOVERY_DELAY_MS * miSoundRecoveryAttempts)
        }
    }

    @Synchronized
    private fun recoverDolby() {
        if (isReleased || audioServerDown || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS || !getSavedDolbyEnabled()) {
            dolbyRecoveryAttempts = 0
            return
        }
        val savedProfile = readSavedProfile() ?: 0
        val existing = SharedDolbyEffect.peek()

        if (existing != null && existing.isHealthy() && existing.profile == savedProfile) {
            dolbyRecoveryAttempts = 0
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (dolbyRecoveryAttempts == 0 && (now - lastDolbyRecoveryAtMs) < DOLBY_RECOVERY_COOLDOWN_MS) {
            return
        }
        lastDolbyRecoveryAtMs = now
        val ok = startDolby()
        android.util.Log.i(TAG, "Dolby recovery ok=$ok attempt=$dolbyRecoveryAttempts ${SharedDolbyEffect.describeState()}")
        if (ok) {
            dolbyRecoveryAttempts = 0
        } else if (dolbyRecoveryAttempts++ < DOLBY_RECOVERY_MAX_ATTEMPTS) {
            recoveryHandler.postDelayed(dolbyRecoveryRunnable, DOLBY_RECOVERY_DELAY_MS * dolbyRecoveryAttempts)
        }
    }

    private val _soundEngineMode = MutableStateFlow(
        SoundEngineMode.fromId(defaultPrefs.getInt(DolbyConstants.PREF_SOUND_ENGINE_MODE, 0))
    )
    val soundEngineMode: StateFlow<SoundEngineMode> = _soundEngineMode.asStateFlow()

    private val _miSoundScenario = MutableStateFlow(
        defaultPrefs.getInt(DolbyConstants.PREF_MISOUND_SCENARIO, 0).coerceIn(0, 3)
    )
    val miSoundScenario: StateFlow<Int> = _miSoundScenario.asStateFlow()

    fun getSoundEngineMode(): SoundEngineMode =
        SoundEngineMode.fromId(defaultPrefs.getInt(DolbyConstants.PREF_SOUND_ENGINE_MODE, 0))

    fun getMiSoundScenario(): Int =
        defaultPrefs.getInt(DolbyConstants.PREF_MISOUND_SCENARIO, 0).coerceIn(0, 3)

    private fun isDolbyActive(): Boolean =
        getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS

    fun getSavedEngineEnabled(mode: SoundEngineMode): Boolean {
        val key = when (mode) {
            SoundEngineMode.DOLBY_ATMOS -> DolbyConstants.PREF_DOLBY_MASTER_ENABLE
            SoundEngineMode.XIAOMI_SOUND -> DolbyConstants.PREF_MISOUND_MASTER_ENABLE
        }
        if (defaultPrefs.contains(key)) {
            return defaultPrefs.getBoolean(key, false)
        }

        return mode == SoundEngineMode.DOLBY_ATMOS &&
            defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, false)
    }

    fun getActiveEngine(): ActiveEngine {
        val mode = getSoundEngineMode()
        if (!getSavedEngineEnabled(mode)) return ActiveEngine.NONE
        return if (mode == SoundEngineMode.DOLBY_ATMOS) ActiveEngine.DOLBY else ActiveEngine.MISOUND
    }

    private fun writeMasters(active: ActiveEngine) {
        defaultPrefs.edit()
            .putBoolean(DolbyConstants.PREF_DOLBY_MASTER_ENABLE, active == ActiveEngine.DOLBY)
            .putBoolean(DolbyConstants.PREF_MISOUND_MASTER_ENABLE, active == ActiveEngine.MISOUND)
            .putBoolean(DolbyConstants.PREF_ENABLE, active != ActiveEngine.NONE)
            .apply()
    }

    private fun getScenarioPrefs(scenario: Int): SharedPreferences =
        context.getSharedPreferences(
            "${DolbyConstants.PREF_MISOUND_SCENARIO_PREFIX}${scenario.coerceIn(0, 3)}",
            Context.MODE_PRIVATE
        )

    fun getMiSound3dSurround(scenario: Int = getMiSoundScenario()): Boolean {
        val tuning = MiSoundXmlParser.getTuning(context, scenario)
        return getScenarioPrefs(scenario).getBoolean(
            DolbyConstants.PREF_MISOUND_3D_SURROUND,
            tuning.surround3dEnabled
        )
    }

    fun getMiSoundSurroundLevel(scenario: Int = getMiSoundScenario()): Int {
        val tuning = MiSoundXmlParser.getTuning(context, scenario)
        return getScenarioPrefs(scenario).getInt(
            DolbyConstants.PREF_MISOUND_SURROUND_LEVEL,
            tuning.surroundLevel
        ).coerceIn(0, 100)
    }

    fun getMiSoundVocalLevel(scenario: Int = getMiSoundScenario()): Int {
        val tuning = MiSoundXmlParser.getTuning(context, scenario)
        return getScenarioPrefs(scenario).getInt(
            DolbyConstants.PREF_MISOUND_VOCAL_LEVEL,
            tuning.vocalLevel
        ).coerceIn(0, 100)
    }

    fun getMiSoundMovieMode(scenario: Int = getMiSoundScenario()): Boolean {
        val tuning = MiSoundXmlParser.getTuning(context, scenario)
        return getScenarioPrefs(scenario).getBoolean(
            DolbyConstants.PREF_MISOUND_MOVIE_MODE,
            tuning.movieMode
        )
    }

    fun readMiSoundScenarioGeq(scenario: Int = getMiSoundScenario()): IntArray {
        val sp = getScenarioPrefs(scenario)
        val saved = sp.getString(DolbyConstants.PREF_MISOUND_EQ_GAINS, null)
        if (saved != null) {
            val parsed = saved.split(",").mapNotNull { it.toIntOrNull() }
            if (parsed.size == DolbyConstants.MISOUND_EQ_BAND_COUNT) {
                return IntArray(DolbyConstants.MISOUND_EQ_BAND_COUNT) { idx ->
                    parsed[idx].coerceIn(
                        DolbyConstants.MISOUND_EQ_MIN_TENTHS,
                        DolbyConstants.MISOUND_EQ_MAX_TENTHS
                    )
                }
            }
            if (parsed.size == 20) {
                return IntArray(DolbyConstants.MISOUND_EQ_BAND_COUNT) { idx ->
                    parsed[idx * 2].coerceIn(
                        DolbyConstants.MISOUND_EQ_MIN_TENTHS,
                        DolbyConstants.MISOUND_EQ_MAX_TENTHS
                    )
                }
            }
        }
        return IntArray(DolbyConstants.MISOUND_EQ_BAND_COUNT) { 0 }
    }

    @Synchronized
    fun resetMiSoundEqGains(scenario: Int = getMiSoundScenario()) {
        getScenarioPrefs(scenario).edit().remove(DolbyConstants.PREF_MISOUND_EQ_GAINS).apply()
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
            applyXiaomiSoundTuning(forceRebind = true)
        }
        notifyStateUpdated()
    }

    @Synchronized
    fun restoreMiSoundSnapshot(
        scenario: Int,
        surround3d: List<Boolean>,
        surroundLevels: List<Int>,
        vocalLevels: List<Int>,
        eqGainsList: List<String?>
    ) {
        if (isReleased) return
        val clampedScenario = scenario.coerceIn(0, 3)
        defaultPrefs.edit().putInt(DolbyConstants.PREF_MISOUND_SCENARIO, clampedScenario).apply()
        _miSoundScenario.value = clampedScenario
        for (s in 0..3) {
            val editor = getScenarioPrefs(s).edit()
            surround3d.getOrNull(s)?.let { editor.putBoolean(DolbyConstants.PREF_MISOUND_3D_SURROUND, it) }
            surroundLevels.getOrNull(s)?.let {
                editor.putInt(DolbyConstants.PREF_MISOUND_SURROUND_LEVEL, it.coerceIn(0, 100))
            }
            vocalLevels.getOrNull(s)?.let {
                editor.putInt(DolbyConstants.PREF_MISOUND_VOCAL_LEVEL, it.coerceIn(0, 100))
            }
            val eqStr = eqGainsList.getOrNull(s)
            if (!eqStr.isNullOrBlank()) {
                editor.putString(DolbyConstants.PREF_MISOUND_EQ_GAINS, eqStr)
            } else {
                editor.remove(DolbyConstants.PREF_MISOUND_EQ_GAINS)
            }
            editor.apply()
        }

    }

    fun restoreSavedProfile(profile: Int) {
        if (isReleased) return
        defaultPrefs.edit().putString(DolbyConstants.PREF_PROFILE, profile.toString()).apply()
        _currentProfile.value = profile
    }

    fun getDolbyEqualizerGainsForSnapshot(profile: Int): List<BandGain> =
        deserializeGains(readUserBaseGeq(profile), BandMode.TWENTY_BAND)

    @Synchronized
    fun restoreEngineMasterStates(dolbyMaster: Boolean, misoundMaster: Boolean) {
        if (isReleased) return
        defaultPrefs.edit()
            .putBoolean(DolbyConstants.PREF_DOLBY_MASTER_ENABLE, dolbyMaster)
            .putBoolean(DolbyConstants.PREF_MISOUND_MASTER_ENABLE, misoundMaster)
            .apply()
    }

    @Synchronized
    fun restoreDolbyProfilePrefsForSnapshot(
        profile: Int,
        ieqPreset: Int,
        hpVirt: Boolean,
        spkVirt: Boolean,
        dialogueEnabled: Boolean,
        dialogueAmount: Int,
        volumeLeveler: Boolean?,
        stereoWidening: Int?,
        eqGains20: String?,
        bassCurve: Int,
        bassCutoff: Int,
        bassLevel: Int,
        clarityMode: Int,
        trebleLevel: Int,
        dynamicLevel: Int,
        speakerCorrection: Int,
        midLevel: Int,
        viperSurroundWidening: Int,
        viperSurroundDepth: Int,
        viperSurroundEnabled: Boolean
    ) {
        if (isReleased) return
        val editor = getProfilePrefs(profile).edit()
            .putString(DolbyConstants.PREF_IEQ, ieqPreset.toString())
            .putBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, hpVirt)
            .putBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, spkVirt)
            .putBoolean(DolbyConstants.PREF_DIALOGUE, dialogueEnabled)
            .putInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, dialogueAmount)
            .putInt(DolbyConstants.PREF_BASS_CURVE, bassCurve.coerceIn(0, 2))
            .putInt(DolbyConstants.PREF_BASS_CUTOFF, bassCutoff.coerceIn(15, 150))
            .putInt(DolbyConstants.PREF_BASS_LEVEL, bassLevel.coerceIn(0, 100))
            .putBoolean(DolbyConstants.PREF_BASS, bassLevel > 0)
            .putInt(DolbyConstants.PREF_CLARITY_MODE, clarityMode)
            .putInt(DolbyConstants.PREF_TREBLE_LEVEL, trebleLevel.coerceIn(0, 100))
            .putBoolean(DolbyConstants.PREF_TREBLE, trebleLevel > 0)
            .putInt(DolbyConstants.PREF_DYNAMIC_LEVEL, dynamicLevel.coerceIn(0, 100))
            .putInt(DolbyConstants.PREF_SPEAKER_CORRECTION, speakerCorrection.coerceIn(0, 100))
            .putInt(DolbyConstants.PREF_MID_LEVEL, midLevel.coerceIn(0, 100))
            .putBoolean(DolbyConstants.PREF_MID, midLevel > 0)
            .putInt(DolbyConstants.PREF_VIPER_SURROUND_WIDENING, viperSurroundWidening.coerceIn(1, 100))
            .putInt(DolbyConstants.PREF_VIPER_SURROUND_DEPTH, viperSurroundDepth.coerceIn(0, 100))
            .putBoolean(DolbyConstants.PREF_VIPER_SURROUND, viperSurroundEnabled)
        volumeLeveler?.let { editor.putBoolean(DolbyConstants.PREF_VOLUME, it) }
        stereoWidening?.let { editor.putInt(DolbyConstants.PREF_STEREO_WIDENING, it) }
        if (!eqGains20.isNullOrBlank() && eqGains20.split(",").size == 20) {
            editor.putString(DolbyConstants.PREF_PRESET, eqGains20)
        }
        editor.apply()
    }

    private fun effectiveMiSoundEqGains(scenario: Int, userGains10: IntArray): IntArray {
        return IntArray(DolbyConstants.MISOUND_EQ_BAND_COUNT) { idx ->
            userGains10.getOrElse(idx) { 0 }.coerceIn(
                DolbyConstants.MISOUND_EQ_MIN_TENTHS,
                DolbyConstants.MISOUND_EQ_MAX_TENTHS
            )
        }
    }

    private fun pushMiSoundParams(
        enabled: Boolean = getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND,
        scenario: Int = getMiSoundScenario()
    ) {
        miSoundEffect.syncProperties(
            enabled = enabled,
            uiScenario = scenario,
            surround3dEnabled = !_isOnSpeaker.value && getMiSound3dSurround(scenario),
            surroundLevel = getMiSoundSurroundLevel(scenario),
            vocalLevel = getMiSoundVocalLevel(scenario),
            eqGainsTenths = effectiveMiSoundEqGains(scenario, readMiSoundScenarioGeq(scenario)),
            movieModeEnabled = getMiSoundMovieMode(scenario)
        )
    }

    private fun applyXiaomiSoundTuning(
        forceRebind: Boolean = false,
        rebindIfStale: Boolean = false
    ): Boolean {
        val scenario = getMiSoundScenario()
        val surroundOn = !_isOnSpeaker.value && getMiSound3dSurround(scenario)
        val surroundLevel = getMiSoundSurroundLevel(scenario)
        val vocalLevel = getMiSoundVocalLevel(scenario)
        val scenarioEq = effectiveMiSoundEqGains(scenario, readMiSoundScenarioGeq(scenario))

        return miSoundEffect.applyAllParams(
            uiScenario = scenario,
            surround3dEnabled = surroundOn,
            surroundLevel = surroundLevel,
            vocalLevel = vocalLevel,
            eqGainsTenths = scenarioEq,
            force = forceRebind,
            rebindIfStale = rebindIfStale,
            movieModeEnabled = getMiSoundMovieMode(scenario)
        )
    }

    private fun applyXiaomiSoundTuningAndReport(): Boolean {
        val scenario = getMiSoundScenario()
        val surroundOn = !_isOnSpeaker.value && getMiSound3dSurround(scenario)
        val surroundLevel = getMiSoundSurroundLevel(scenario)
        val vocalLevel = getMiSoundVocalLevel(scenario)
        val scenarioEq = effectiveMiSoundEqGains(scenario, readMiSoundScenarioGeq(scenario))
        return miSoundEffect.applyAllParams(
            uiScenario = scenario,
            surround3dEnabled = surroundOn,
            surroundLevel = surroundLevel,
            vocalLevel = vocalLevel,
            eqGainsTenths = scenarioEq,
            force = true,
            rebindIfStale = true,
            movieModeEnabled = getMiSoundMovieMode(scenario)
        )
    }

    @Synchronized
    fun setSoundEngineMode(mode: SoundEngineMode, carryEnabled: Boolean = true) {
        if (isReleased) return
        recoveryHandler.removeCallbacks(miSoundRecoveryRunnable)
        recoveryHandler.removeCallbacks(dolbyRecoveryRunnable)
        miSoundRecoveryAttempts = 0
        dolbyRecoveryAttempts = 0
        val prevMode = getSoundEngineMode()
        val changed = prevMode != mode

        val targetEnabled = if (changed && carryEnabled) {
            getSavedEngineEnabled(prevMode)
        } else {
            getSavedEngineEnabled(mode)
        }
        lastUserSwitchAtMs = android.os.SystemClock.elapsedRealtime()
        defaultPrefs.edit().putInt(DolbyConstants.PREF_SOUND_ENGINE_MODE, mode.id).apply()
        writeMasters(
            when {
                !targetEnabled -> ActiveEngine.NONE
                mode == SoundEngineMode.DOLBY_ATMOS -> ActiveEngine.DOLBY
                else -> ActiveEngine.MISOUND
            }
        )
        _soundEngineMode.value = mode
        if (changed) invalidateDapCache()
        val ok = applySavedState()
        if (targetEnabled && !ok) {
            runCatching { DolbyEffectService.start(context) }
        }
        notifyStateUpdated()
    }

    @Synchronized
    fun setMiSoundScenario(scenario: Int) {
        if (isReleased) return
        val clamped = scenario.coerceIn(0, 3)
        defaultPrefs.edit().putInt(DolbyConstants.PREF_MISOUND_SCENARIO, clamped).apply()
        _miSoundScenario.value = clamped
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
            applyXiaomiSoundTuning(forceRebind = false)
        } else {
            pushMiSoundParams(enabled = false, scenario = clamped)
        }
        notifyStateUpdated()
    }

    @Synchronized
    fun setMiSound3dSurround(enabled: Boolean) {
        if (isReleased) return
        val scenario = getMiSoundScenario()
        getScenarioPrefs(scenario).edit().putBoolean(DolbyConstants.PREF_MISOUND_3D_SURROUND, enabled).apply()
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
            applyXiaomiSoundTuning(forceRebind = false)
        } else {
            pushMiSoundParams(enabled = false, scenario = scenario)
        }
        notifyStateUpdated()
    }

    @Synchronized
    fun setMiSoundSurroundLevel(level: Int) {
        if (isReleased) return
        val clamped = level.coerceIn(0, 100)
        val scenario = getMiSoundScenario()
        getScenarioPrefs(scenario).edit().putInt(DolbyConstants.PREF_MISOUND_SURROUND_LEVEL, clamped).apply()
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
            applyXiaomiSoundTuning(forceRebind = false)
        } else {
            pushMiSoundParams(enabled = false, scenario = scenario)
        }
        notifyStateUpdated()
    }

    @Synchronized
    fun setMiSoundVocalLevel(level: Int) {
        if (isReleased) return
        val clamped = level.coerceIn(0, 100)
        val scenario = getMiSoundScenario()
        getScenarioPrefs(scenario).edit().putInt(DolbyConstants.PREF_MISOUND_VOCAL_LEVEL, clamped).apply()
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
            applyXiaomiSoundTuning(forceRebind = false)
        } else {
            pushMiSoundParams(enabled = false, scenario = scenario)
        }
        notifyStateUpdated()
    }

    @Synchronized
    fun setMiSoundMovieMode(enabled: Boolean) {
        if (isReleased) return
        val scenario = getMiSoundScenario()
        getScenarioPrefs(scenario).edit().putBoolean(DolbyConstants.PREF_MISOUND_MOVIE_MODE, enabled).apply()
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
            applyXiaomiSoundTuning(forceRebind = true)
        } else {
            pushMiSoundParams(enabled = false, scenario = scenario)
        }
        notifyStateUpdated()
    }

    private fun dolbyIsOff(fx: DolbyAudioEffect): Boolean =
        runCatching { !fx.enabled && !fx.dsOn }.getOrDefault(false)

    private fun isDolbyReallyStopped(): Boolean =
        SharedDolbyEffect.peek()?.let { dolbyIsOff(it) } ?: true

    private fun isMiSoundReallyStopped(): Boolean =
        !miSoundEffect.isEnabled

    private fun stopDolby(): Boolean {
        SharedDolbyEffect.setDesiredEnabled(false)
        runCatching { audioManager.setParameters("dolby_mode=false") }
        runCatching { geqEffect.disable() }
        invalidateDapCache()
        val fx = SharedDolbyEffect.peek() ?: return true
        if (dolbyIsOff(fx)) return true
        runCatching { fx.dsOn = false }
        if (dolbyIsOff(fx)) return true
        val fresh = runCatching {
            recreateDolbyEffect()
            SharedDolbyEffect.peek()
        }.getOrNull() ?: return true
        runCatching { fresh.dsOn = false }
        val off = dolbyIsOff(fresh)
        if (!off) android.util.Log.w(TAG, "stopDolby: DAP still enabled after takeover")
        return off
    }

    private fun stopMiSound(syncProps: Boolean = true): Boolean {
        val preserve3d = getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS
        val ok = miSoundEffect.setEnabled(false, preserve3dSurround = preserve3d)
        if (syncProps) pushMiSoundParams(enabled = false, scenario = getMiSoundScenario())
        if (!ok) android.util.Log.w(TAG, "stopMiSound: ${miSoundEffect.describeState()}")
        return ok
    }

    private fun ensureMiSoundReallyStopped(maxAttempts: Int = 3): Boolean {
        repeat(maxAttempts) { attempt ->
            val ok = stopMiSound(syncProps = attempt == 0)
            if (ok && isMiSoundReallyStopped()) return true
            miSoundEffect.forceRebind()
        }
        return isMiSoundReallyStopped()
    }

    private fun ensureDolbyReallyStopped(maxAttempts: Int = 3): Boolean {
        repeat(maxAttempts) {
            val ok = stopDolby()
            if (ok && isDolbyReallyStopped()) return true
            runCatching { recreateDolbyEffect() }
        }
        return isDolbyReallyStopped()
    }

    private fun ensureBothConfirmedOff(maxAttempts: Int = 3): Boolean {
        repeat(maxAttempts) { attempt ->
            val miOff = stopMiSound(syncProps = attempt == 0) && isMiSoundReallyStopped()
            val dolbyOff = stopDolby() && isDolbyReallyStopped()
            if (miOff && dolbyOff) return true
            if (!miOff) miSoundEffect.forceRebind()
            if (!dolbyOff) runCatching { recreateDolbyEffect() }
        }
        return isMiSoundReallyStopped() && isDolbyReallyStopped()
    }

    private fun startDolby(): Boolean {
        SharedDolbyEffect.setDesiredEnabled(true)
        runCatching { audioManager.setParameters("dolby_mode=true") }
        val fx = try {
            checkEffect()
            dolbyEffect
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "Initial DolbyAudioEffect creation failed, retrying", e)
            runCatching {
                recreateDolbyEffect()
                dolbyEffect
            }.getOrNull()
        } ?: return false

        val savedProfile = readSavedProfile() ?: 0
        runCatching { dolbyEffect.dsOn = true }
        try {
            if (fx.profile != savedProfile) {
                fx.profile = savedProfile
            }
        } catch (_: Throwable) {
            runCatching {
                recreateDolbyEffect()
                dolbyEffect.dsOn = true
                dolbyEffect.profile = savedProfile
            }
        }
        applyProfileSettings(savedProfile)
        var viperOk = applyViper(savedProfile, forceRebind = true)
        if (!runCatching { dolbyEffect.dsOn }.getOrDefault(false)) {
            runCatching {
                dolbyEffect.dsOn = true
                dolbyEffect.profile = savedProfile
                applyProfileSettings(savedProfile)
                viperOk = applyViper(savedProfile, forceRebind = true)
            }
        }
        val live = runCatching { dolbyEffect.dsOn }.getOrDefault(false)
        android.util.Log.i(TAG, "startDolby: live=$live viperOk=$viperOk profile=$savedProfile")
        return live && viperOk
    }

    private fun startMiSound(): Boolean {
        miSoundEffect.forceRebind()
        val ok = applyXiaomiSoundTuningAndReport()
        android.util.Log.i(TAG, "startMiSound: ok=$ok scenario=${getMiSoundScenario()} ${miSoundEffect.describeState()}")
        return ok
    }

    @Synchronized
    private fun routeEngine(reconcileDepth: Int = 0): Boolean {
        if (callOrRingtoneSuspended) {
            ensureBothConfirmedOff()
            return true
        }
        val activeOk = when (getActiveEngine()) {
            ActiveEngine.DOLBY -> {
                if (!ensureMiSoundReallyStopped()) {
                    android.util.Log.w(TAG, "routeEngine(DOLBY): MiSound did not stop cleanly")
                    false
                } else {
                    startDolby()
                }
            }
            ActiveEngine.MISOUND -> {
                if (!ensureDolbyReallyStopped()) {
                    android.util.Log.w(TAG, "routeEngine(MISOUND): Dolby DAP did not stop cleanly")
                    false
                } else {
                    startMiSound()
                }
            }
            ActiveEngine.NONE -> {
                ensureBothConfirmedOff()
            }
        }
        if (activeOk && isInactiveEngineLeaking() && reconcileDepth < 1) {
            android.util.Log.w(TAG, "routeEngine: wrong engine still running, re-applying saved state")
            return routeEngine(reconcileDepth + 1)
        }
        return activeOk && !isInactiveEngineLeaking()
    }

    private fun isInactiveEngineLeaking(): Boolean = try {
        when (getActiveEngine()) {
            ActiveEngine.DOLBY -> !isMiSoundReallyStopped()
            ActiveEngine.MISOUND -> !isDolbyReallyStopped()
            ActiveEngine.NONE -> !isMiSoundReallyStopped() || !isDolbyReallyStopped()
        }
    } catch (_: Throwable) {
        false
    }

    private fun teardownDolbyCompletely() {
        stopDolby()
        SharedDolbyEffect.drop()
    }

    private var isReleased = false
    private var lastAppliedRestricted = false
    private var lastAppliedProfile: Int = -1
    private var lastAppliedOnBluetooth: Boolean? = null
    private var lastAppliedOnSpeaker: Boolean? = null
    private var lastAppliedGeq: IntArray? = null
    private var lastAppliedBassEnhancer: Boolean? = null
    private var lastAppliedHpVirt: Boolean? = null
    private var lastAppliedSpkVirt: Boolean? = null
    private var lastAppliedWidening: Int? = null

    private fun invalidateDapCache() {
        lastAppliedProfile = -1
        lastAppliedOnSpeaker = null
        lastAppliedGeq = null
        lastAppliedBassEnhancer = null
        lastAppliedHpVirt = null
        lastAppliedSpkVirt = null
        lastAppliedWidening = null
    }

    private var cachedPresets: List<EqualizerPreset>? = null
    private val presetCacheLock = Any()

    private fun createDolbyEffect(priority: Int = EFFECT_PRIORITY): DolbyAudioEffect {
        return try {
            DolbyAudioEffect(priority, audioSession = 0)
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "Failed to create Dolby effect (prio=$priority): ${e.message}")
            throw e
        }
    }

    @Synchronized
    private fun checkEffect() {
        if (isReleased || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) {
            DolbyConstants.dlog(TAG, "Skipping Dolby checkEffect (released=$isReleased mode=${getSoundEngineMode()})")
            return
        }

        try {
            if (!dolbyEffect.hasControl()) {
                DolbyConstants.dlog(TAG, "Lost audio effect control, recreating")
                recreateDolbyEffect()
                restoreSavedProfileIfNeeded()
            }
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "Error checking effect: ${e.message}")
            try {
                recreateDolbyEffect()
            } catch (e2: Throwable) {
                DolbyConstants.dlog(TAG, "Could not recreate effect: ${e2.message}")
            }
        }
    }

    private fun readSavedProfile(): Int? {
        return defaultPrefs.getString(DolbyConstants.PREF_PROFILE, null)
            ?.toIntOrNull()
    }

    private fun restoreSavedProfileIfNeeded(forceDapPush: Boolean = true) {
        val savedProfile = readSavedProfile() ?: return
        try {
            if (dolbyEffect.profile != savedProfile) {
                dolbyEffect.profile = savedProfile
            }
        } catch (_: Throwable) {
        }
        applyProfileSettings(savedProfile)
        applyViper(savedProfile, forceRebind = forceDapPush)
    }

    private fun applyProfileSettings(profile: Int) {
        try {
            val prefs = getProfilePrefs(profile)

            if (prefs.contains(DolbyConstants.PREF_IEQ)) {
                val ieqPreset = prefs.getString(DolbyConstants.PREF_IEQ, "0")?.toIntOrNull() ?: 0
                runCatching { dolbyEffect.setDapParameter(DsParam.IEQ_PRESET, ieqPreset, profile) }
            }

            if (!_isOnSpeaker.value && prefs.contains(DolbyConstants.PREF_DIALOGUE)) {
                runCatching {
                    dolbyEffect.setDapParameter(
                        DsParam.DIALOGUE_ENHANCER_ENABLE,
                        prefs.getBoolean(DolbyConstants.PREF_DIALOGUE, false), profile
                    )
                }
            }

            if (prefs.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) {
                runCatching {
                    dolbyEffect.setDapParameter(
                        DsParam.DIALOGUE_ENHANCER_AMOUNT,
                        prefs.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6), profile
                    )
                }
            }

            if (volumeLevelerSupported && prefs.contains(DolbyConstants.PREF_VOLUME)) {
                runCatching {
                    dolbyEffect.setDapParameter(
                        DsParam.VOLUME_LEVELER_ENABLE,
                        prefs.getBoolean(DolbyConstants.PREF_VOLUME, false), profile
                    )
                }
            }

            DolbyConstants.dlog(TAG, "Successfully restored saved settings for profile $profile")
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "Failed to restore profile settings: ${e.message}")
        }
    }

    fun getSavedProfile(): Int = readSavedProfile() ?: 0

    fun getSavedDolbyEnabled(): Boolean =
        getSavedEngineEnabled(getSoundEngineMode())

    @Synchronized
    fun applySavedState(): Boolean {
        if (isReleased || audioServerDown) return false
        return try {
            routeEngine().also {
                android.util.Log.i(TAG, "applySavedState: engine=${getActiveEngine()} ok=$it")
            }
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "applySavedState failed: ${e.message}")
            android.util.Log.w(TAG, "applySavedState failed: ${e.message}")
            false
        }
    }

    @Synchronized
    fun onOutputDeviceChanged(): Boolean {
        if (isReleased || audioServerDown) return true
        updateSpeakerState()
        return try {
            if (getActiveEngine() == ActiveEngine.DOLBY) {
                val savedProfile = readSavedProfile() ?: 0
                val fx = SharedDolbyEffect.peek()
                val onBluetooth = checkIsOnBluetooth()

                if (fx != null && fx.isHealthy() && fx.profile == savedProfile && lastAppliedProfile == savedProfile) {
                    val miOff = stopMiSound(syncProps = false)
                    val onSpeaker = _isOnSpeaker.value
                    val viperOk = if (lastAppliedOnBluetooth == onBluetooth && lastAppliedOnSpeaker == onSpeaker) {
                        true
                    } else {
                        applyProfileSettings(savedProfile)
                        applyViper(savedProfile, forceRebind = false)
                    }
                    lastAppliedOnBluetooth = onBluetooth
            lastAppliedOnSpeaker = _isOnSpeaker.value
                    lastAppliedOnSpeaker = onSpeaker
                    val ok = miOff && viperOk
                    android.util.Log.i(
                        TAG,
                        "onOutputDeviceChanged(DOLBY-fast): onSpeaker=${_isOnSpeaker.value} onBt=$onBluetooth ok=$ok"
                    )
                    return ok
                }
                invalidateDapCache()
            }
            routeEngine().also {
                android.util.Log.i(
                    TAG,
                    "onOutputDeviceChanged: engine=${getActiveEngine()} onSpeaker=${_isOnSpeaker.value} ok=$it"
                )
            }
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "onOutputDeviceChanged failed: ${e.message}")
            false
        }
    }

    private fun checkIsOnSpeaker(): Boolean {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA).firstOrNull()
                ?: return false
            device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "Error checking speaker state: ${e.message}")
            false
        }
    }

    private fun checkIsOnBluetooth(): Boolean {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA).firstOrNull() ?: return false
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
        } catch (_: Throwable) {
            false
        }
    }

    private fun detectOutputDevice(): AudioOutputDevice {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA).firstOrNull()
                ?: return AudioOutputDevice(AudioOutputType.SPEAKER)
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val matchedInfo = outputs.firstOrNull { info ->
                info.isSink && info.type == device.type &&
                    device.address.isNotBlank() && info.address.equals(device.address, ignoreCase = true)
            } ?: outputs.firstOrNull { info ->
                info.isSink && info.type == device.type
            }
            val rawName = matchedInfo?.productName?.toString()?.trim().orEmpty()
            val cleanName = if (rawName.equals(android.os.Build.MODEL, ignoreCase = true) ||
                rawName.equals(android.os.Build.DEVICE, ignoreCase = true)
            ) "" else rawName
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST,
                AudioDeviceInfo.TYPE_HEARING_AID -> AudioOutputDevice(AudioOutputType.BLUETOOTH, cleanName)
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> AudioOutputDevice(AudioOutputType.USB, cleanName)
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_LINE_DIGITAL,
                AudioDeviceInfo.TYPE_AUX_LINE -> AudioOutputDevice(AudioOutputType.WIRED_HEADPHONES)
                else -> AudioOutputDevice(AudioOutputType.SPEAKER)
            }
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "Error detecting output device: ${e.message}")
            AudioOutputDevice(AudioOutputType.SPEAKER)
        }
    }

    fun updateSpeakerState() {
        if (!isReleased) {
            val detected = detectOutputDevice()
            _outputDevice.value = detected
            _isOnSpeaker.value = detected.type == AudioOutputType.SPEAKER
        }
    }

    fun getDolbyEnabled(): Boolean {
        return try {
            when (getSoundEngineMode()) {
                SoundEngineMode.DOLBY_ATMOS ->
                    SharedDolbyEffect.peek()?.dsOn == true
                SoundEngineMode.XIAOMI_SOUND -> miSoundEffect.isEnabled
            }
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "Error getting enabled state: ${e.message}")
            false
        }
    }

    @Synchronized
    fun setDolbyEnabled(enabled: Boolean) {
        if (isReleased) return
        recoveryHandler.removeCallbacks(miSoundRecoveryRunnable)
        recoveryHandler.removeCallbacks(dolbyRecoveryRunnable)
        miSoundRecoveryAttempts = 0
        dolbyRecoveryAttempts = 0
        val mode = getSoundEngineMode()
        writeMasters(
            when {
                !enabled -> ActiveEngine.NONE
                mode == SoundEngineMode.DOLBY_ATMOS -> ActiveEngine.DOLBY
                else -> ActiveEngine.MISOUND
            }
        )
        lastUserSwitchAtMs = android.os.SystemClock.elapsedRealtime()
        val ok = applySavedState()
        if (enabled && !ok) {
            runCatching { DolbyEffectService.start(context) }
        }
    }

    @Synchronized
    fun syncPlaybackSessions(
        @Suppress("UNUSED_PARAMETER") activeSessionIds: Set<Int>,
        @Suppress("UNUSED_PARAMETER") restricted: Boolean = false
    ) {

    }

    @Synchronized
    fun refreshOnPlayback(
        restricted: Boolean,
        forceRestore: Boolean = false,
        trackChanged: Boolean = false
    ): Boolean {
        if (callOrRingtoneSuspended) return true
        if (isReleased || audioServerDown) return true
        try {
            val enabled = getSavedDolbyEnabled()
            val mode = getSoundEngineMode()
            if (!enabled) {
                val miOff = stopMiSound(syncProps = false)
                val dolbyOff = stopDolby()
                lastAppliedRestricted = false
                return miOff && dolbyOff
            }

            if (mode == SoundEngineMode.XIAOMI_SOUND) {
                if (!stopDolby()) return false
                val healthy = miSoundEffect.isHealthy()
                if (forceRestore || !healthy) {
                    val ok = applyXiaomiSoundTuning(
                        forceRebind = true,
                        rebindIfStale = true
                    )
                    android.util.Log.i(
                        TAG,
                        "refreshOnPlayback(XIAOMI): force=$forceRestore healthy=$healthy applied=$ok ${miSoundEffect.describeState()}"
                    )
                    return ok
                }
                if (trackChanged) {
                    val ok = miSoundEffect.reassertAfterReset()
                    android.util.Log.i(
                        TAG,
                        "refreshOnPlayback(XIAOMI-track): reassert=$ok ${miSoundEffect.describeState()}"
                    )
                    return ok
                }
                return true
            }

            if (!stopMiSound(syncProps = false)) return false
            checkEffect()
            if (!dolbyEffect.safeHasControl()) {
                return false
            }
            val savedProfile = readSavedProfile() ?: 0

            if (!forceRestore &&
                restricted == lastAppliedRestricted &&
                lastAppliedProfile == savedProfile &&
                dolbyEffect.safeEnabled() &&
                (!trackChanged || (dolbyEffect.dsOn && dolbyEffect.profile == savedProfile))
            ) {
                return true
            }
            val liveDsOn = dolbyEffect.dsOn
            val liveProfile = dolbyEffect.profile
            val geqReadback = if (!forceRestore && lastAppliedGeq != null && liveDsOn && liveProfile == savedProfile) {
                false
            } else {
                try {
                    val expected = lastAppliedGeq
                    if (expected == null) {
                        true
                    } else {
                        !geqEffect.isHealthyFor(expected)
                    }
                } catch (_: Throwable) {
                    if (liveDsOn && dolbyEffect.safeHasControl()) return false
                    true
                }
            }
            val virtDrifted = !restricted && (forceRestore || !liveDsOn) && isVirtualizerDrifted(savedProfile)
            val needsRestore = forceRestore ||
                !liveDsOn ||
                liveProfile != savedProfile ||
                restricted != lastAppliedRestricted ||
                geqReadback ||
                virtDrifted

            if (!needsRestore) return true

            if (forceRestore) {
                invalidateDapCache()
            }
            lastAppliedRestricted = restricted
            if (forceRestore || !liveDsOn) {
                runCatching {
                    dolbyEffect.dsOn = true
                    dolbyEffect.profile = savedProfile
                }.onFailure {
                    runCatching {
                        recreateDolbyEffect()
                        dolbyEffect.dsOn = true
                        dolbyEffect.profile = savedProfile
                    }
                }
            } else {
                runCatching {
                    if (dolbyEffect.profile != savedProfile) {
                        dolbyEffect.profile = savedProfile
                    }
                }
            }
            if (forceRestore || !liveDsOn || liveProfile != savedProfile) {
                applyProfileSettings(savedProfile)
            }
            var ok = true
            if (!restricted) {

                ok = applyViper(
                    savedProfile,
                    forceRebind = forceRestore || geqReadback || virtDrifted,
                )
            } else {
                restoreProfilePreset(savedProfile)
                invalidateDapCache()
            }
            if (!dolbyEffect.dsOn) {
                runCatching { dolbyEffect.dsOn = true }
            }
            return ok && runCatching { dolbyEffect.dsOn }.getOrDefault(false)
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "refreshOnPlayback failed: ${e.message}")
            return false
        }
    }

    private fun gainsApproxEqual(actual: IntArray, expected: IntArray, tolerance: Int = 1): Boolean {
        if (actual.size != expected.size) return false
        for (i in actual.indices) {
            if (kotlin.math.abs(actual[i] - expected[i]) > tolerance) return false
        }
        return true
    }

    private fun isVirtualizerDrifted(profile: Int): Boolean = false

    @Synchronized
    fun ensureLiveState() {
        if (isReleased || audioServerDown) return
        if (android.os.SystemClock.elapsedRealtime() - lastUserSwitchAtMs < 1_000L) return
        try {
            if (getDolbyEnabled() != getSavedDolbyEnabled() || isInactiveEngineLeaking()) {
                DolbyConstants.dlog(TAG, "Live effect state differs from saved switch, re-applying")
                applySavedState()
            }
        } catch (e: Throwable) {
            DolbyConstants.dlog(TAG, "ensureLiveState failed: ${e.message}")
        }
    }

    fun setDolbyEnabledFromUser(enabled: Boolean) {
        setDolbyEnabled(enabled)
        DolbyEffectService.startFromUser(context)
    }

    fun registerEnabledListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        defaultPrefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterEnabledListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        defaultPrefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    fun getCurrentProfile(): Int {
        val saved = readSavedProfile()
        if (!getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) {
            return saved ?: 0
        }
        return try {
            checkEffect()
            if (saved != null) {
                if (dolbyEffect.profile != saved) {
                    runCatching { dolbyEffect.profile = saved }
                }
                saved
            } else {
                dolbyEffect.profile
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting current profile: ${e.message}")
            saved ?: 0
        }
    }

    @Synchronized
    fun setCurrentProfile(profile: Int) {
        if (isReleased) return

        try {
            defaultPrefs.edit().putString(DolbyConstants.PREF_PROFILE, profile.toString()).apply()
            val enabled = getSavedDolbyEnabled()
            _currentProfile.value = profile
            if (!enabled || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) {
                DolbyConstants.dlog(TAG, "Profile saved (Dolby inactive): $profile")
                return
            }
            checkEffect()
            runCatching { dolbyEffect.profile = profile }
            if (dolbyEffect.profile != profile) {
                recreateDolbyEffect()
                runCatching { dolbyEffect.profile = profile }
            }
            invalidateDapCache()
            applyProfileSettings(profile)
            applyViper(profile, forceRebind = true)
            val asserted = runCatching {
                dolbyEffect.dsOn = true
                dolbyEffect.dsOn
            }.getOrDefault(false)
            if (!asserted) {
                recreateDolbyEffect()
                invalidateDapCache()
                runCatching { dolbyEffect.profile = profile }
                applyProfileSettings(profile)
                applyViper(profile, forceRebind = true)
                runCatching { dolbyEffect.dsOn = true }
            }
            notifyStateUpdated()
            DolbyConstants.dlog(TAG, "Profile set to: $profile")
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting current profile: ${e.message}")
        }
    }

    private fun restoreProfilePreset(profile: Int) {
        try {
            val prefs = getProfilePrefs(profile)
            val savedPresetGains = prefs.getString(DolbyConstants.PREF_PRESET, null)

            if (savedPresetGains != null) {
                val gains = savedPresetGains.split(",").mapNotNull { it.toIntOrNull() }.toIntArray()
                if (gains.size == 20) {
                    dolbyEffect.setDapParameter(DsParam.GEQ_BAND_GAINS, gains, profile)
                    DolbyConstants.dlog(TAG, "Restored preset for profile $profile")
                }
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to restore preset for profile $profile: ${e.message}")
        }
    }

    fun verifyProfileSaved(profile: Int): Boolean {
        val prefs = defaultPrefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull()
        val saved = prefs == profile
        DolbyConstants.dlog(TAG, "Profile verification: requested=$profile, saved=$prefs, match=$saved")
        return saved
    }

    private fun getProfilePrefs(profile: Int): SharedPreferences {
        return context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
    }

    fun getBandMode(): BandMode {
        val mode = defaultPrefs.getString(DolbyConstants.PREF_BAND_MODE, "10")
        return when (mode) {
            "10" -> BandMode.TEN_BAND
            "15" -> BandMode.FIFTEEN_BAND
            "20" -> BandMode.TWENTY_BAND
            else -> BandMode.TEN_BAND
        }
    }

    fun setBandMode(mode: BandMode) {
        defaultPrefs.edit().putString(DolbyConstants.PREF_BAND_MODE, mode.value).apply()
    }

    private fun readApplied(prefs: SharedPreferences, key: String): IntArray? {
        val parts = prefs.getString(key, null)
            ?.split(",")?.mapNotNull { it.toIntOrNull() } ?: return null
        return if (parts.size == 20) parts.toIntArray() else null
    }

    private fun replaceEffectDelta(
        prefs: SharedPreferences,
        key: String,
        gains: IntArray,
        legacyOldDelta: IntArray?,
        newDelta: IntArray?,
    ) {
        val applied = readApplied(prefs, key)
        val old = applied ?: legacyOldDelta
        if (old != null) {
            for (i in gains.indices) {
                if (i < old.size) gains[i] = (gains[i] - old[i]).coerceIn(-150, 150)
            }
        }
        if (newDelta != null) {
            val added = IntArray(20)
            for (i in newDelta.indices) {
                if (i >= gains.size || i >= added.size) break
                val updated = (gains[i] + newDelta[i]).coerceIn(-150, 150)
                added[i] = updated - gains[i]
                gains[i] = updated
            }
            prefs.edit().putString(key, added.joinToString(",")).apply()
        } else {
            prefs.edit().remove(key).apply()
        }
    }

    private fun bassDelta(level: Int, curve: Int, cutoff: Int): IntArray? =
        if (level > 0) ViperEffectModel.bassGains(curve, level, DAX_GEQ_FREQUENCIES, cutoff.toDouble()) else null

    private fun clarityDelta(level: Int, mode: Int): IntArray? =
        if (level > 0) ViperEffectModel.clarityGains(mode, level, DAX_GEQ_FREQUENCIES) else null

    private fun readUserBaseGeq(profile: Int): IntArray {
        val prefs = getProfilePrefs(profile)
        val saved = prefs.getString(DolbyConstants.PREF_PRESET, null)
        if (saved != null) {
            val gains = saved.split(",").mapNotNull { it.toIntOrNull() }
            if (gains.size == 20) return gains.toIntArray()
        }
        return IntArray(20) { 0 }
    }

    @Synchronized
    private fun syncViperState(profile: Int, forceRebind: Boolean = false) {
        if (isReleased) return
        if (!applyViper(profile, forceRebind)) {

            runCatching { DolbyEffectService.start(context) }
        }
    }

    @Synchronized
    fun applyViper(
        profile: Int = readSavedProfile() ?: 0,
        forceRebind: Boolean = false,
    ): Boolean = applyViperInternal(profile, forceRebind, canRetry = true)

    private fun toStockDaxQ4Centered(gainsTenths: IntArray): IntArray {
        val q4 = IntArray(20) { idx ->
            val t = gainsTenths.getOrElse(idx) { 0 }.coerceIn(-150, 150)
            (t * 16) / 10
        }
        val avg = q4.sum() / q4.size
        return IntArray(20) { idx -> q4[idx] - avg }
    }

    private fun pushNativeDaxGeq(profile: Int, gainsTenths: IntArray): Boolean {
        runCatching { geqEffect.disable() }
        val allFlat = gainsTenths.all { it == 0 }
        if (allFlat) {
            val okEn = writeDap(DsParam.GEQ_ENABLE, intArrayOf(0), profile)
            val okBg = writeDap(DsParam.GEQ_BAND_GAINS, IntArray(20), profile)
            runCatching { dolbyEffect.commitGeq() }
            return okEn && okBg
        }
        val centeredQ4 = toStockDaxQ4Centered(gainsTenths)
        val okEn = writeDap(DsParam.GEQ_ENABLE, intArrayOf(1), profile)
        val okBg = writeDap(DsParam.GEQ_BAND_GAINS, centeredQ4, profile)
        runCatching { dolbyEffect.commitGeq() }
        return okEn && okBg
    }

    private fun writeDap(param: DsParam, values: IntArray, profile: Int): Boolean = try {
        dolbyEffect.setDapParameter(param, values, profile)
        true
    } catch (t: Throwable) {
        android.util.Log.w(TAG, "DAP write failed param=$param profile=$profile: ${t.message}")
        false
    }

    private fun syncVirtualizer(
        profile: Int,
        hpVirtOn: Boolean?,
        spkVirtOn: Boolean?,
        wideningAmt: Int?,
        force: Boolean
    ): Boolean {
        var wrote = false
        fun writeAll(f: Boolean): Boolean {
            var ok = true
            if (hpVirtOn != null) {
                if (f || lastAppliedHpVirt != hpVirtOn) {
                    wrote = true
                    if (writeDap(DsParam.HEADPHONE_VIRTUALIZER, intArrayOf(if (hpVirtOn) 1 else 0), profile)) lastAppliedHpVirt = hpVirtOn
                    else { lastAppliedHpVirt = null; ok = false }
                }
            } else {
                lastAppliedHpVirt = null
            }
            if (spkVirtOn != null) {
                if (f || lastAppliedSpkVirt != spkVirtOn) {
                    wrote = true
                    if (writeDap(DsParam.SPEAKER_VIRTUALIZER, intArrayOf(if (spkVirtOn) 1 else 0), profile)) lastAppliedSpkVirt = spkVirtOn
                    else { lastAppliedSpkVirt = null; ok = false }
                }
            } else {
                lastAppliedSpkVirt = null
            }
            if (wideningAmt != null) {
                if (stereoWideningSupported && (f || lastAppliedWidening != wideningAmt)) {
                    wrote = true
                    if (writeDap(DsParam.STEREO_WIDENING_AMOUNT, intArrayOf(wideningAmt), profile)) lastAppliedWidening = wideningAmt
                    else { lastAppliedWidening = null; ok = false }
                }
            } else {
                lastAppliedWidening = null
            }
            return ok
        }

        fun verified(): Boolean? = try {
            val expected = if (_isOnSpeaker.value) spkVirtOn else hpVirtOn
            if (expected == null) {
                null
            } else {
                val activeParam = if (_isOnSpeaker.value) DsParam.SPEAKER_VIRTUALIZER else DsParam.HEADPHONE_VIRTUALIZER
                dolbyEffect.getDapParameterBool(activeParam, profile) == expected
            }
        } catch (_: Throwable) {
            null
        }

        val ok = writeAll(force)
        if (ok && wrote && verified() == false) {
            android.util.Log.w(TAG, "DAP virtualizer readback mismatch, rewriting once")
            lastAppliedHpVirt = null; lastAppliedSpkVirt = null; lastAppliedWidening = null
            return writeAll(true)
        }
        return ok
    }

    private fun applyViperInternal(
        profile: Int,
        forceRebind: Boolean,
        canRetry: Boolean
    ): Boolean {
        if (isReleased || callOrRingtoneSuspended) return true
        if (!getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) return true
        return try {
            checkEffect()
            val force = forceRebind || lastAppliedProfile != profile
            if (dolbyEffect.profile != profile) {
                runCatching { dolbyEffect.profile = profile }
            }
            var allOk = true
            val prefs = getProfilePrefs(profile)
            var bassLevel = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
            var curve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
            val dynamicLevel = getDynamicLevel(profile)
            if (curve == ViperEffectModel.BASS_DYNAMIC) {
                val editor = prefs.edit()
                if (!prefs.contains(DolbyConstants.PREF_DYNAMIC_LEVEL) && bassLevel > 0) {
                    editor.putInt(DolbyConstants.PREF_DYNAMIC_LEVEL, bassLevel)
                }
                editor.putInt(DolbyConstants.PREF_BASS_CURVE, 0)
                editor.putInt(DolbyConstants.PREF_BASS_LEVEL, 0)
                editor.remove(DolbyConstants.PREF_BASS)
                editor.apply()
                curve = 0
                bassLevel = 0
            }
            val bassCutoff = prefs.getInt(DolbyConstants.PREF_BASS_CUTOFF, 60)
            val trebleLevel = prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
            val clarityMode = prefs.getInt(DolbyConstants.PREF_CLARITY_MODE, 0)
            val speakerLevel = prefs.getInt(DolbyConstants.PREF_SPEAKER_CORRECTION, 0)
            val surroundOn = !_isOnSpeaker.value && prefs.getBoolean(DolbyConstants.PREF_VIPER_SURROUND, false)
            val surroundWidening = prefs.getInt(DolbyConstants.PREF_VIPER_SURROUND_WIDENING, 50).coerceIn(1, 100)
            val surroundDepth = prefs.getInt(DolbyConstants.PREF_VIPER_SURROUND_DEPTH, 35).coerceIn(0, 100)
            val midLevel = prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)

            val clampedCurve = curve.coerceIn(0, 2)
            val onBluetooth = checkIsOnBluetooth()
            lastAppliedOnBluetooth = onBluetooth
            val baseGeq = readUserBaseGeq(profile)
            val anyViperActive = !_isOnSpeaker.value && (bassLevel > 0 || dynamicLevel > 0 || trebleLevel > 0 ||
                speakerLevel > 0 || midLevel > 0)
            val effectiveGeq = if (anyViperActive) {
                ViperEffectModel.computeEffectiveGeq(
                    baseGeq = baseGeq,
                    freqs = DAX_GEQ_FREQUENCIES,
                    bassLevel = bassLevel,
                    bassCurve = clampedCurve,
                    bassCutoffHz = bassCutoff,
                    dynamicLevel = dynamicLevel,
                    clarityLevel = trebleLevel,
                    clarityMode = clarityMode,
                    speakerLevel = speakerLevel,
                    surroundEnabled = false,
                    surroundWidening = surroundWidening,
                    surroundDepth = surroundDepth,
                    midLevel = midLevel,
                )
            } else {
                baseGeq
            }
            val clampedGeq = IntArray(20) { idx -> effectiveGeq.getOrElse(idx) { 0 }.coerceIn(-150, 150) }
            if (force || lastAppliedGeq == null) {
                writeDap(DsParam.GEQ_ENABLE, intArrayOf(0), profile)
                writeDap(DsParam.GEQ_BAND_GAINS, IntArray(20), profile)
            }
            if (force || lastAppliedGeq == null || !lastAppliedGeq!!.contentEquals(clampedGeq)) {
                if (geqEffect.applyGains(clampedGeq)) {
                    lastAppliedGeq = clampedGeq.copyOf()
                } else {
                    lastAppliedGeq = null
                    allOk = false
                }
            }

            val bassEnhancerOn: Boolean? = when {
                bassLevel > 0 || dynamicLevel > 0 -> true
                prefs.contains(DolbyConstants.PREF_BASS) -> prefs.getBoolean(DolbyConstants.PREF_BASS, false)
                else -> null
            }
            if (bassEnhancerOn != null) {
                if (force || lastAppliedBassEnhancer != bassEnhancerOn) {
                    if (writeDap(DsParam.BASS_ENHANCER_ENABLE, intArrayOf(if (bassEnhancerOn) 1 else 0), profile)) {
                        lastAppliedBassEnhancer = bassEnhancerOn
                    } else {
                        lastAppliedBassEnhancer = null
                        allOk = false
                    }
                }
            } else {
                lastAppliedBassEnhancer = null
            }

            miSoundEffect.set3dSurroundOnly(surroundOn)

            if (allOk) {
                lastAppliedProfile = profile
                true
            } else if (canRetry) {

                android.util.Log.w(TAG, "applyViper had failed writes, recreating DAP effect and retrying")
                invalidateDapCache()
                runCatching {
                    recreateDolbyEffect()
                    dolbyEffect.profile = profile
                    dolbyEffect.dsOn = true
                }
                applyViperInternal(profile, forceRebind = true, canRetry = false)
            } else {
                lastAppliedProfile = -1
                false
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error applying ViPER model to Dolby DAP: ${e.message}")
            false
        }
    }

    @Synchronized
    fun applyEqualizerGains(profile: Int): Boolean {
        if (isReleased || callOrRingtoneSuspended) return true
        if (!getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) return true
        return try {
            checkEffect()
            val prefs = getProfilePrefs(profile)
            val curve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
            if (lastAppliedProfile != profile || lastAppliedGeq == null || curve == ViperEffectModel.BASS_DYNAMIC) {
                return applyViper(profile, forceRebind = false)
            }
            val baseGeq = readUserBaseGeq(profile)
            val bassLevel = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
            val dynamicLevel = getDynamicLevel(profile)
            val trebleLevel = prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
            val speakerLevel = prefs.getInt(DolbyConstants.PREF_SPEAKER_CORRECTION, 0)
            val surroundOn = !_isOnSpeaker.value && prefs.getBoolean(DolbyConstants.PREF_VIPER_SURROUND, false)
            val midLevel = prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)
            val anyViperActive = !_isOnSpeaker.value && (bassLevel > 0 || dynamicLevel > 0 || trebleLevel > 0 ||
                speakerLevel > 0 || midLevel > 0)
            val surroundWidening = prefs.getInt(DolbyConstants.PREF_VIPER_SURROUND_WIDENING, 50).coerceIn(1, 100)
            val surroundDepth = prefs.getInt(DolbyConstants.PREF_VIPER_SURROUND_DEPTH, 35).coerceIn(0, 100)
            val effectiveGeq = if (anyViperActive) {
                ViperEffectModel.computeEffectiveGeq(
                    baseGeq = baseGeq,
                    freqs = DAX_GEQ_FREQUENCIES,
                    bassLevel = bassLevel,
                    bassCurve = curve.coerceIn(0, 2),
                    bassCutoffHz = prefs.getInt(DolbyConstants.PREF_BASS_CUTOFF, 60),
                    dynamicLevel = dynamicLevel,
                    clarityLevel = trebleLevel,
                    clarityMode = prefs.getInt(DolbyConstants.PREF_CLARITY_MODE, 0),
                    speakerLevel = speakerLevel,
                    surroundEnabled = false,
                    surroundWidening = surroundWidening,
                    surroundDepth = surroundDepth,
                    midLevel = midLevel,
                )
            } else {
                baseGeq
            }
            val clampedGeq = IntArray(20) { idx -> effectiveGeq.getOrElse(idx) { 0 }.coerceIn(-150, 150) }
            if (lastAppliedGeq!!.contentEquals(clampedGeq)) return true
            if (geqEffect.applyGains(clampedGeq)) {
                lastAppliedGeq = clampedGeq.copyOf()
                true
            } else {
                lastAppliedGeq = null
                applyViper(profile, forceRebind = false)
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error applying equalizer gains: ${e.message}")
            false
        }
    }

    fun getBassEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_BASS)) {
            return prefs.getBoolean(DolbyConstants.PREF_BASS, false)
        }
        if (!isDolbyActive()) return false
        return try {
            dolbyEffect.getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting bass enhancer: ${e.message}")
            false
        }
    }

    fun setBassEnhancerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return
        try {
            getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_BASS, enabled).apply()
            syncViperState(profile, forceRebind = true)
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting bass enhancer: ${e.message}")
        }
    }

    fun getBassLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        if (prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0) == ViperEffectModel.BASS_DYNAMIC) {
            return 0
        }
        return prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
    }

    fun getBassCurve(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        val curve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
        return if (curve == ViperEffectModel.BASS_DYNAMIC) 0 else curve.coerceIn(0, 2)
    }

    @Synchronized
    fun setBassCurve(profile: Int, curve: Int) {
        if (isReleased) return
        val clamped = curve.coerceIn(0, 2)
        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_BASS_CURVE, clamped).apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    fun getBassCutoff(profile: Int): Int {
        return getProfilePrefs(profile).getInt(DolbyConstants.PREF_BASS_CUTOFF, 60)
    }

    @Synchronized
    fun setBassCutoff(profile: Int, hz: Int) {
        if (isReleased) return
        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_BASS_CUTOFF, hz.coerceIn(15, 150)).apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    private fun restoreNativeProfileTuning(profile: Int) {
        if (isReleased || !getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) return
        try {
            checkEffect()
            dolbyEffect.resetProfileSpecificSettings(profile)
            invalidateDapCache()
            applyProfileSettings(profile)
            syncViperState(profile, forceRebind = true)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error restoring native profile tuning: ${e.message}")
            syncViperState(profile, forceRebind = true)
        }
    }

    @Synchronized
    fun setBassLevel(profile: Int, level: Int) {
        if (isReleased) return
        if (level !in 0..100) {
            throw IllegalArgumentException("Bass level must be between 0 and 100")
        }
        val prefs = getProfilePrefs(profile)
        val wasActive = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0) > 0
        prefs.edit()
            .putInt(DolbyConstants.PREF_BASS_LEVEL, level)
            .remove(DolbyConstants.PREF_BASS)
            .apply()
        if (level == 0 && wasActive && getDynamicLevel(profile) == 0) {
            restoreNativeProfileTuning(profile)
        } else {
            syncViperState(profile, forceRebind = false)
        }
        notifyStateUpdated()
    }

    fun getSpeakerCorrection(profile: Int): Int {
        return getProfilePrefs(profile).getInt(DolbyConstants.PREF_SPEAKER_CORRECTION, 0)
    }

    @Synchronized
    fun setSpeakerCorrection(profile: Int, level: Int) {
        if (isReleased) return
        val newLevel = level.coerceIn(0, 100)
        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_SPEAKER_CORRECTION, newLevel).apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    fun getTrebleEnhancerEnabled(profile: Int): Boolean {
        return getProfilePrefs(profile).getBoolean(DolbyConstants.PREF_TREBLE, false)
    }

    fun setTrebleEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_TREBLE, enabled).apply()
        notifyStateUpdated()
    }

    fun getTrebleLevel(profile: Int): Int {
        return getProfilePrefs(profile).getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
    }

    fun getClarityMode(profile: Int): Int {
        return getProfilePrefs(profile).getInt(DolbyConstants.PREF_CLARITY_MODE, 0)
    }

    @Synchronized
    fun setClarityMode(profile: Int, mode: Int) {
        if (isReleased) return
        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_CLARITY_MODE, mode).apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    @Synchronized
    fun setTrebleLevel(profile: Int, level: Int) {
        if (isReleased) return
        if (level !in 0..100) {
            throw IllegalArgumentException("Treble level must be between 0 and 100")
        }
        getProfilePrefs(profile).edit()
            .putInt(DolbyConstants.PREF_TREBLE_LEVEL, level)
            .putBoolean(DolbyConstants.PREF_TREBLE, level > 0)
            .apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    fun getDynamicLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_DYNAMIC_LEVEL)) {
            return prefs.getInt(DolbyConstants.PREF_DYNAMIC_LEVEL, 0)
        }
        val curve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
        return if (curve == ViperEffectModel.BASS_DYNAMIC) prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0) else 0
    }

    @Synchronized
    fun setDynamicLevel(profile: Int, level: Int) {
        if (isReleased) return
        if (level !in 0..100) throw IllegalArgumentException("Dynamic system level must be between 0 and 100")
        val prefs = getProfilePrefs(profile)
        val wasActive = getDynamicLevel(profile) > 0
        prefs.edit().putInt(DolbyConstants.PREF_DYNAMIC_LEVEL, level).apply()
        if (level == 0 && wasActive && getBassLevel(profile) == 0 && !prefs.contains(DolbyConstants.PREF_BASS)) {
            restoreNativeProfileTuning(profile)
        } else {
            syncViperState(profile, forceRebind = false)
        }
        notifyStateUpdated()
    }

    fun getViperSurroundEnabled(profile: Int): Boolean {
        return getProfilePrefs(profile).getBoolean(DolbyConstants.PREF_VIPER_SURROUND, false)
    }

    @Synchronized
    fun setViperSurroundEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return
        getProfilePrefs(profile).edit()
            .putBoolean(DolbyConstants.PREF_VIPER_SURROUND, enabled)
            .apply()
        if (getSavedDolbyEnabled() &&
            getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS &&
            (readSavedProfile() ?: 0) == profile
        ) {
            miSoundEffect.set3dSurroundOnly(!_isOnSpeaker.value && enabled)
        }
        notifyStateUpdated()
    }

    fun getViperSurroundWidening(profile: Int): Int {
        return getProfilePrefs(profile).getInt(DolbyConstants.PREF_VIPER_SURROUND_WIDENING, 50).coerceIn(1, 100)
    }

    @Synchronized
    fun setViperSurroundWidening(profile: Int, widening: Int) {
        if (isReleased) return
        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_VIPER_SURROUND_WIDENING, widening.coerceIn(1, 100)).apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    fun getViperSurroundDepth(profile: Int): Int {
        return getProfilePrefs(profile).getInt(DolbyConstants.PREF_VIPER_SURROUND_DEPTH, 35).coerceIn(0, 100)
    }

    @Synchronized
    fun setViperSurroundDepth(profile: Int, depth: Int) {
        if (isReleased) return
        getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_VIPER_SURROUND_DEPTH, depth.coerceIn(0, 100)).apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    fun getVolumeLevelerEnabled(profile: Int): Boolean {
        if (!volumeLevelerSupported) return false
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_VOLUME)) {
            return prefs.getBoolean(DolbyConstants.PREF_VOLUME, false)
        }
        if (!isDolbyActive()) return false
        return try {
            dolbyEffect.getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting volume leveler: ${e.message}")
            false
        }
    }

    fun setVolumeLevelerEnabled(profile: Int, enabled: Boolean) {
        if (!volumeLevelerSupported || isReleased) return

        try {
            getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_VOLUME, enabled).apply()
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, enabled, profile)
            }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting volume leveler: ${e.message}")
        }
    }

    fun getIeqPreset(profile: Int): Int {
        val saved = getProfilePrefs(profile).getString(DolbyConstants.PREF_IEQ, null)?.toIntOrNull()
        if (saved != null) return saved
        if (!getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) return 0
        return try {
            dolbyEffect.getDapParameterInt(DsParam.IEQ_PRESET, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting IEQ preset: ${e.message}")
            0
        }
    }

    fun setIeqPreset(profile: Int, preset: Int) {
        if (isReleased) return

        try {
            getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_IEQ, preset.toString()).apply()
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.IEQ_PRESET, preset, profile)
                applyViper(profile, forceRebind = true)
                if (dolbyEffect.profile == profile) {
                    runCatching { dolbyEffect.dsOn = true }
                }
            }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting IEQ preset: ${e.message}")
        }
    }

    fun getHeadphoneVirtualizerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_HP_VIRTUALIZER)) {
            return prefs.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, false)
        }
        if (!isDolbyActive()) return false
        return try {
            dolbyEffect.getDapParameterBool(DsParam.HEADPHONE_VIRTUALIZER, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting headphone virtualizer: ${e.message}")
            false
        }
    }

    fun setHeadphoneVirtualizerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        try {
            getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, enabled).apply()
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
            runCatching {
                checkEffect()
                dolbyEffect.profile = profile
            }
        }
        syncViperState(profile, forceRebind = true)
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
            runCatching {
                applyProfileSettings(profile)
                dolbyEffect.dsOn = true
            }
        }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting headphone virtualizer: ${e.message}")
        }
    }

    fun getSpeakerVirtualizerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_SPK_VIRTUALIZER)) {
            return prefs.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, false)
        }
        if (!isDolbyActive()) return false
        return try {
            dolbyEffect.getDapParameterBool(DsParam.SPEAKER_VIRTUALIZER, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting speaker virtualizer: ${e.message}")
            false
        }
    }

    fun setSpeakerVirtualizerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        try {
            getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, enabled).apply()
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
            runCatching {
                checkEffect()
                dolbyEffect.profile = profile
            }
        }
        syncViperState(profile, forceRebind = true)
        if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
            runCatching {
                applyProfileSettings(profile)
                dolbyEffect.dsOn = true
            }
        }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting speaker virtualizer: ${e.message}")
        }
    }

    fun getStereoWideningAmount(profile: Int): Int {
        if (!stereoWideningSupported) return 0
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_STEREO_WIDENING)) return prefs.getInt(DolbyConstants.PREF_STEREO_WIDENING, 32)
        if (!getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) return 32
        return try {
            dolbyEffect.getDapParameterInt(DsParam.STEREO_WIDENING_AMOUNT, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting stereo widening: ${e.message}")
            32
        }
    }

    fun setStereoWideningAmount(profile: Int, amount: Int) {
        if (!stereoWideningSupported || isReleased) return

        try {
            getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_STEREO_WIDENING, amount).apply()
            syncViperState(profile, forceRebind = false)
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting stereo widening: ${e.message}")
        }
    }

    fun getDialogueEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_DIALOGUE)) {
            return prefs.getBoolean(DolbyConstants.PREF_DIALOGUE, false)
        }
        if (!isDolbyActive()) return false
        return try {
            dolbyEffect.getDapParameterBool(DsParam.DIALOGUE_ENHANCER_ENABLE, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting dialogue enhancer: ${e.message}")
            false
        }
    }

    fun setDialogueEnhancerEnabled(profile: Int, enabled: Boolean) {
        if (isReleased) return

        try {
            getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_DIALOGUE, enabled).apply()
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, enabled, profile)
            }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting dialogue enhancer: ${e.message}")
        }
    }

    fun getDialogueEnhancerAmount(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        if (prefs.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) return prefs.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6)
        if (!getSavedDolbyEnabled() || getSoundEngineMode() != SoundEngineMode.DOLBY_ATMOS) return 6
        return try {
            dolbyEffect.getDapParameterInt(DsParam.DIALOGUE_ENHANCER_AMOUNT, profile)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting dialogue enhancer amount: ${e.message}")
            6
        }
    }

    fun setDialogueEnhancerAmount(profile: Int, amount: Int) {
        if (isReleased) return

        try {
            getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, amount).apply()
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
                checkEffect()
                dolbyEffect.setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, amount, profile)
            }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting dialogue enhancer amount: ${e.message}")
        }
    }

    fun getEqualizerGains(profile: Int, bandMode: BandMode): List<BandGain> {
        return try {
            if (getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
                val gains10 = readMiSoundScenarioGeq(getMiSoundScenario())
                return MISOUND_BAND_FREQUENCIES_10.mapIndexed { idx, freq ->
                    BandGain(frequency = freq, gain = gains10.getOrElse(idx) { 0 })
                }
            }
            deserializeGains(readUserBaseGeq(profile), bandMode)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting equalizer gains: ${e.message}")
            if (getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
                return MISOUND_BAND_FREQUENCIES_10.map { BandGain(frequency = it, gain = 0) }
            }
            val frequencies = when (bandMode) {
                BandMode.TEN_BAND -> BAND_FREQUENCIES_10
                BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
                BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
            }
            frequencies.map { BandGain(frequency = it, gain = 0) }
        }
    }

    fun setEqualizerGains(profile: Int, bandGains: List<BandGain>, bandMode: BandMode) {
        if (isReleased) return

        try {
            if (getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
                val gains10 = extractMiSound10BandGains(bandGains, bandMode)
                val scenario = getMiSoundScenario()
                getScenarioPrefs(scenario).edit()
                    .putString(DolbyConstants.PREF_MISOUND_EQ_GAINS, gains10.joinToString(","))
                    .apply()
                if (getSavedDolbyEnabled()) {
                    if (miSoundEffect.isEnabled) {
                        miSoundEffect.setEqGains(effectiveMiSoundEqGains(scenario, gains10), force = true)
                    } else {
                        applyXiaomiSoundTuning(forceRebind = false)
                    }
                }
            } else {
                val gains = serializeGains(bandGains, bandMode)
                val gainsString = gains.joinToString(",")
                getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
                if (getSavedDolbyEnabled()) {
                    if (!runCatching { dolbyEffect.safeEnabled() }.getOrDefault(false)) {
                        runCatching { dolbyEffect.dsOn = true }
                    }
                    applyEqualizerGains(profile)
                }
            }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error setting equalizer gains: ${e.message}")
        }
    }

    private fun extractMiSound10BandGains(bandGains: List<BandGain>, bandMode: BandMode): IntArray {
        val count = DolbyConstants.MISOUND_EQ_BAND_COUNT
        val gains = when {
            bandGains.size == count ->
                IntArray(count) { idx -> bandGains[idx].gain }
            bandGains.isNotEmpty() -> {
                val sorted = bandGains.sortedBy { it.frequency }
                IntArray(count) { idx ->
                    val targetFreq = MISOUND_BAND_FREQUENCIES_10.getOrElse(idx) { 1000 }
                    val nextIdx = sorted.indexOfFirst { it.frequency >= targetFreq }
                    when {
                        nextIdx == -1 -> sorted.last().gain
                        nextIdx == 0 -> sorted.first().gain
                        else -> {
                            val prev = sorted[nextIdx - 1]
                            val next = sorted[nextIdx]
                            val denom = (next.frequency - prev.frequency).coerceAtLeast(1)
                            val ratio = (targetFreq - prev.frequency).toFloat() / denom
                            (prev.gain + ratio * (next.gain - prev.gain)).toInt()
                        }
                    }
                }
            }
            else -> IntArray(count) { 0 }
        }
        for (i in gains.indices) {
            gains[i] = gains[i].coerceIn(
                DolbyConstants.MISOUND_EQ_MIN_TENTHS,
                DolbyConstants.MISOUND_EQ_MAX_TENTHS
            )
        }
        return gains
    }

    fun getPresetName(profile: Int): String {
        return try {
            val isXiaomi = getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND
            val currentGains = if (isXiaomi) {
                readMiSoundScenarioGeq(getMiSoundScenario())
            } else {
                readUserBaseGeq(profile).filterIndexed { index, _ -> index % 2 == 0 }.toIntArray()
            }
            val currentGainsString = currentGains.joinToString(",")

            val presetValues = context.resources.getStringArray(
                if (isXiaomi) R.array.xiaomi_sound_preset_values else R.array.dolby_preset_values
            )
            val presetNames = context.resources.getStringArray(
                if (isXiaomi) R.array.xiaomi_sound_preset_entries else R.array.dolby_preset_entries
            )

            presetValues.forEachIndexed { index, preset ->
                val comparable = if (isXiaomi) preset.trim() else convertTo10Band(preset)
                if (gainsMatch(comparable, currentGainsString)) {
                    return presetNames[index]
                }
            }

            presetsPrefs.all.forEach { (name, value) ->
                val parsed = parsePreset(name, value.toString())
                val comparable = if (isXiaomi) {
                    if (parsed != null) {
                        extractMiSound10BandGains(parsed.bandGains, parsed.bandMode).joinToString(",")
                    } else {
                        value.toString().substringBefore("|").trim()
                    }
                } else {
                    val raw = value.toString().substringBefore("|")
                    if (parsed != null && parsed.bandGains.size == DolbyConstants.MISOUND_EQ_BAND_COUNT) {
                        val sorted = parsed.bandGains.sortedBy { it.frequency }
                        BAND_FREQUENCIES_10.joinToString(",") { targetFreq ->
                            val nextIdx = sorted.indexOfFirst { it.frequency >= targetFreq }
                            val g = when {
                                nextIdx == -1 -> sorted.last().gain
                                nextIdx == 0 -> sorted.first().gain
                                else -> {
                                    val prev = sorted[nextIdx - 1]
                                    val next = sorted[nextIdx]
                                    val denom = (next.frequency - prev.frequency).coerceAtLeast(1)
                                    val ratio = (targetFreq - prev.frequency).toFloat() / denom
                                    (prev.gain + ratio * (next.gain - prev.gain)).toInt()
                                }
                            }
                            g.toString()
                        }
                    } else {
                        convertTo10Band(raw)
                    }
                }
                if (gainsMatch(comparable, currentGainsString)) {
                    return name
                }
            }

            context.getString(R.string.dolby_preset_custom)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting preset name: ${e.message}")
            context.getString(R.string.dolby_preset_custom)
        }
    }

    private fun convertTo10Band(gainsString: String): String {
        val gains = gainsString.split(",").map { it.trim().toIntOrNull() ?: 0 }

        if (gains.size == 10) {
            return gains.joinToString(",")
        }

        if (gains.size == 20) {
            val tenBand = gains.filterIndexed { index, _ -> index % 2 == 0 }
            return tenBand.joinToString(",")
        }

        return gainsString
    }

    private fun gainsMatch(gains1: String, gains2: String): Boolean {
        val g1 = gains1.split(",").map { it.trim().toIntOrNull() ?: 0 }
        val g2 = gains2.split(",").map { it.trim().toIntOrNull() ?: 0 }

        if (g1.size != g2.size) return false

        return g1.zip(g2).all { (a, b) -> kotlin.math.abs(a - b) <= 1 }
    }

    fun getUserPresets(): List<EqualizerPreset> {
        synchronized(presetCacheLock) {
            cachedPresets?.let { return it }

            val bandMode = getBandMode()
            val presets = presetsPrefs.all.mapNotNull { (name, value) ->
                try {
                    val valueStr = value as? String ?: return@mapNotNull null
                    parsePreset(name, valueStr)
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error parsing preset $name: ${e.message}")
                    null
                }
            }

            cachedPresets = presets
            return presets
        }
    }

    private fun parsePreset(name: String, valueStr: String): EqualizerPreset? {
        return try {
            if (valueStr.contains("|")) {
                val parts = valueStr.split("|")
                val gains = parts[0].split(",").map { it.trim().toInt() }.toIntArray()
                if (parts[1] == "7" || gains.size == DolbyConstants.MISOUND_EQ_BAND_COUNT) {
                    return EqualizerPreset(
                        name = name,
                        bandGains = MISOUND_BAND_FREQUENCIES_10.mapIndexed { idx, freq ->
                            BandGain(frequency = freq, gain = gains.getOrElse(idx) { 0 })
                        },
                        isUserDefined = true,
                        bandMode = BandMode.TEN_BAND
                    )
                }
                val presetBandMode = BandMode.fromValue(parts[1])
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, presetBandMode),
                    isUserDefined = true,
                    bandMode = presetBandMode
                )
            } else {
                val gains = valueStr.split(",").map { it.trim().toInt() }.toIntArray()
                if (gains.size == DolbyConstants.MISOUND_EQ_BAND_COUNT) {
                    return EqualizerPreset(
                        name = name,
                        bandGains = MISOUND_BAND_FREQUENCIES_10.mapIndexed { idx, freq ->
                            BandGain(frequency = freq, gain = gains.getOrElse(idx) { 0 })
                        },
                        isUserDefined = true,
                        bandMode = BandMode.TEN_BAND
                    )
                }
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, BandMode.TEN_BAND),
                    isUserDefined = true,
                    bandMode = BandMode.TEN_BAND
                )
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error parsing preset value: ${e.message}")
            null
        }
    }

    fun addUserPreset(name: String, bandGains: List<BandGain>, bandMode: BandMode) {
        try {
            val value = if (bandGains.size == DolbyConstants.MISOUND_EQ_BAND_COUNT) {
                val gains = bandGains.joinToString(",") {
                    it.gain.coerceIn(
                        DolbyConstants.MISOUND_EQ_MIN_TENTHS,
                        DolbyConstants.MISOUND_EQ_MAX_TENTHS
                    ).toString()
                }
                "$gains|7"
            } else {
                val gains = serializeGains(bandGains, bandMode).joinToString(",")
                "$gains|${bandMode.value}"
            }
            presetsPrefs.edit().putString(name, value).apply()

            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error adding user preset: ${e.message}")
        }
    }

    fun deleteUserPreset(name: String) {
        try {
            presetsPrefs.edit().remove(name).apply()

            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error deleting user preset: ${e.message}")
        }
    }

    fun resetProfile(profile: Int) {
        if (isReleased) return

        try {
            invalidateDapCache()
            context.deleteSharedPreferences("profile_$profile")
            if (getSavedDolbyEnabled() && getSoundEngineMode() == SoundEngineMode.DOLBY_ATMOS) {
                checkEffect()
                dolbyEffect.resetProfileSpecificSettings(profile)
                syncViperState(profile, forceRebind = true)
            }
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error resetting profile: ${e.message}")
        }
    }

    fun resetAllProfiles() {
        if (isReleased) return

        try {
            if (getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
                for (s in 0..4) {
                    context.deleteSharedPreferences("${DolbyConstants.PREF_MISOUND_SCENARIO_PREFIX}$s")
                }
                defaultPrefs.edit()
                    .putInt(DolbyConstants.PREF_MISOUND_SCENARIO, 4)
                    .apply()
                _miSoundScenario.value = 4
                if (getSavedDolbyEnabled()) {
                    applyXiaomiSoundTuning(forceRebind = false)
                } else {
                    pushMiSoundParams(enabled = false, scenario = 4)
                }
                notifyStateUpdated()
                return
            }

            if (getSavedDolbyEnabled()) {
                checkEffect()
            }
            context.resources.getStringArray(R.array.dolby_profile_values)
                .map { it.toInt() }
                .forEach { resetProfile(it) }
            setCurrentProfile(0)
            notifyStateUpdated()
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error resetting all profiles: ${e.message}")
        }
    }

    private fun deserializeGains(gains: IntArray, bandMode: BandMode): List<BandGain> {
        val frequencies = when (bandMode) {
            BandMode.TEN_BAND -> BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
        }

        val indices = when (bandMode) {
            BandMode.TEN_BAND -> TEN_BAND_INDICES
            BandMode.FIFTEEN_BAND -> FIFTEEN_BAND_INDICES
            BandMode.TWENTY_BAND -> (0..19).toList()
        }

        return frequencies.mapIndexed { index, freq ->
            val gainIndex = indices.getOrNull(index) ?: index
            BandGain(frequency = freq, gain = gains.getOrElse(gainIndex) { 0 })
        }
    }

    private fun serializeGains(bandGains: List<BandGain>, bandMode: BandMode): IntArray {
        val result = IntArray(20) { 0 }

        when (bandMode) {
            BandMode.TEN_BAND -> {
                TEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                for (i in 0 until 19 step 2) {
                    if (i + 2 < 20) {
                        result[i + 1] = (result[i] + result[i + 2]) / 2
                    }
                }
                result[19] = result[18]
            }
            BandMode.FIFTEEN_BAND -> {
                FIFTEEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                val missing = (0..19).filter { it !in FIFTEEN_BAND_INDICES }
                missing.forEach { idx ->
                    val prev = FIFTEEN_BAND_INDICES.filter { it < idx }.maxOrNull() ?: 0
                    val next = FIFTEEN_BAND_INDICES.filter { it > idx }.minOrNull() ?: 19

                    if (prev < idx && next > idx && prev < 20 && next < 20) {
                        val prevValue = result[prev]
                        val nextValue = result[next]
                        val ratio = (idx - prev).toFloat() / (next - prev)
                        result[idx] = (prevValue + ratio * (nextValue - prevValue)).toInt()
                    } else if (prev < 20) {
                        result[idx] = result[prev]
                    }
                }
            }
            BandMode.TWENTY_BAND -> {
                bandGains.forEachIndexed { index, bandGain ->
                    if (index < 20) {
                        result[index] = bandGain.gain
                    }
                }
            }
        }

        return result
    }

    fun getMidEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_MID, false)
    }

    fun setMidEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_MID, enabled).apply()
        notifyStateUpdated()
    }

    fun getMidLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)
    }

    @Synchronized
    fun setMidLevel(profile: Int, level: Int) {
        if (isReleased) return
        if (level !in 0..100) {
            throw IllegalArgumentException("Mid level must be between 0 and 100")
        }
        getProfilePrefs(profile).edit()
            .putInt(DolbyConstants.PREF_MID_LEVEL, level)
            .putBoolean(DolbyConstants.PREF_MID, level > 0)
            .apply()
        syncViperState(profile, forceRebind = false)
        notifyStateUpdated()
    }

    override fun close() {
    }

    companion object {
        @Volatile
        private var instance: DolbyRepository? = null

        fun get(context: Context): DolbyRepository =
            instance ?: synchronized(this) {
                instance ?: DolbyRepository(context).also { instance = it }
            }

        private const val TAG = "DolbyRepository"
        private const val EFFECT_PRIORITY = 100
        private const val MISOUND_EFFECT_PRIORITY = 100
        private const val MISOUND_RECOVERY_DELAY_MS = 300L
        private const val MISOUND_RECOVERY_MAX_ATTEMPTS = 5
        private const val DOLBY_RECOVERY_DELAY_MS = 500L
        private const val DOLBY_RECOVERY_COOLDOWN_MS = 2_000L
        private const val DOLBY_RECOVERY_MAX_ATTEMPTS = 4

        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        val BAND_FREQUENCIES_10 = listOf(32, 64, 125, 250, 500, 1000, 2250, 5000, 10000, 19688)

        val MISOUND_BAND_FREQUENCIES_10 = listOf(
            32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000
        )

        val BAND_FREQUENCIES_15 = listOf(
            32, 47, 94, 141, 234, 469, 844, 1313, 2250, 3750, 5813, 9000, 11250, 13875, 19688
        )

        val DAX_GEQ_FREQUENCIES = listOf(
            47, 141, 234, 328, 469, 656, 844, 1031, 1313, 1688,
            2250, 3000, 3750, 4688, 5813, 7125, 9000, 11250, 13875, 19688
        )

        val BAND_FREQUENCIES_20 = DAX_GEQ_FREQUENCIES

        private val TEN_BAND_INDICES = listOf(0, 2, 4, 6, 8, 10, 12, 14, 16, 18)

        private val FIFTEEN_BAND_INDICES = listOf(0, 1, 2, 3, 4, 5, 6, 8, 11, 12, 14, 15, 17, 18, 19)
    }
}

private object SharedDolbyEffect {
    private const val TAG = "SharedDolbyEffect"
    private const val BASE_PRIORITY = 100
    private const val ESCALATED_PRIORITY_DELTA = 1_000
    private const val MAX_PRIORITY_BUMP = 50

    private var effect: DolbyAudioEffect? = null
    private val retiredHandles = mutableListOf<DolbyAudioEffect>()
    private var basePriority: Int = BASE_PRIORITY
    private var currentPriority: Int = BASE_PRIORITY
    private var desiredEnabled: Boolean = false

    @Volatile
    var onRecoveryNeeded: (() -> Unit)? = null

    @Synchronized
    fun setDesiredEnabled(enabled: Boolean) {
        desiredEnabled = enabled
    }

    @Synchronized
    fun get(create: (Int) -> DolbyAudioEffect): DolbyAudioEffect {
        effect?.let { return it }
        return createAndAdopt(create)
    }

    @Synchronized
    fun peek(): DolbyAudioEffect? = effect

    @Synchronized
    fun rebind(create: (Int) -> DolbyAudioEffect): DolbyAudioEffect {
        val old = effect
        if (old != null) {
            if (old.safeHasControl()) {
                return old
            }
            val nextPriority = currentPriority + 1
            if (nextPriority <= basePriority + MAX_PRIORITY_BUMP) {
                val fresh = runCatching { create(nextPriority) }.getOrNull()
                if (fresh != null) {
                    if (fresh.safeHasControl()) {
                        adopt(fresh, nextPriority)
                        retiredHandles.add(old)
                        android.util.Log.i(TAG, "DolbyAudioEffect rebound without mid-stream release (priority=$nextPriority)")
                        return fresh
                    }
                    retiredHandles.add(fresh)
                }
            }

            val escalatedPrio = BASE_PRIORITY + ESCALATED_PRIORITY_DELTA
            if (nextPriority < escalatedPrio) {
                val escalated = runCatching { create(escalatedPrio) }.getOrNull()
                if (escalated != null) {
                    if (escalated.safeHasControl()) {
                        basePriority = escalatedPrio
                        adopt(escalated, escalatedPrio)
                        retiredHandles.add(old)
                        android.util.Log.i(TAG, "DolbyAudioEffect rebound with escalated priority=$escalatedPrio")
                        return escalated
                    }
                    retiredHandles.add(escalated)
                }
            }
            retiredHandles.add(old)
            effect = null
        }
        currentPriority = basePriority
        return createAndAdopt(create)
    }

    @Synchronized
    fun describeState(): String {
        val fx = effect
        return if (fx == null) {
            "handle=false desired=$desiredEnabled prio=$currentPriority"
        } else {
            "handle=true ${fx.describeState()} desired=$desiredEnabled prio=$currentPriority"
        }
    }

    @Synchronized
    fun drainRetiredHandles(): Int {
        if (retiredHandles.isEmpty()) return 0
        val count = retiredHandles.size
        for (h in retiredHandles) {
            runCatching { h.release() }
        }
        retiredHandles.clear()
        return count
    }

    @Synchronized
    fun drop() {
        desiredEnabled = false
        try {
            effect?.release()
        } catch (_: Exception) {
        }
        effect = null
        for (h in retiredHandles) {
            runCatching { h.release() }
        }
        retiredHandles.clear()
    }

    private fun createAndAdopt(create: (Int) -> DolbyAudioEffect): DolbyAudioEffect {
        var prio = basePriority
        var created = create(prio)
        if (!created.safeHasControl()) {
            android.util.Log.w(TAG, "New Dolby handle has no control at priority=$prio, escalating")
            retiredHandles.add(created)
            prio = BASE_PRIORITY + ESCALATED_PRIORITY_DELTA
            basePriority = prio
            created = create(prio)
        }
        adopt(created, prio)
        return created
    }

    private fun adopt(fx: DolbyAudioEffect, prio: Int) {
        fx.setControlStatusListener { _, controlGranted ->
            if (controlGranted) return@setControlStatusListener
            var recover = false
            synchronized(this@SharedDolbyEffect) {
                if (effect === fx) {
                    android.util.Log.w(TAG, "DolbyAudioEffect lost control from AudioFlinger")
                    recover = desiredEnabled
                }
            }
            if (recover) onRecoveryNeeded?.invoke()
        }
        fx.setEnableStatusListener { _, enabled ->
            var recover = false
            synchronized(this@SharedDolbyEffect) {
                if (effect === fx && !enabled && desiredEnabled) {
                    android.util.Log.w(TAG, "DolbyAudioEffect disabled externally")
                    recover = true
                }
            }
            if (recover) onRecoveryNeeded?.invoke()
        }
        effect = fx
        currentPriority = prio
    }
}
