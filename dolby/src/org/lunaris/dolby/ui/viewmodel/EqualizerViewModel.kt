/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.SoundEngineMode
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.data.autoeq.*
import org.lunaris.dolby.domain.models.*
import org.lunaris.dolby.utils.ToastHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class EqualizerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = DolbyRepository.get(application)
    private val context = application

    private val prefs: SharedPreferences = application.getSharedPreferences("autoeq_prefs", Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow<EqualizerUiState>(EqualizerUiState.Loading)
    val uiState: StateFlow<EqualizerUiState> = _uiState.asStateFlow()

    @Volatile private var currentProfile = 0
    @Volatile private var currentBandMode = BandMode.TEN_BAND
    private var profileChangeJob: Job? = null
    private var miSoundScenarioJob: Job? = null
    @Volatile private var isCleared = false

    private lateinit var autoEqRepository: AutoEqRepository

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _currentAppliedAutoEqId = MutableStateFlow(prefs.getString("last_applied_id", "") ?: "")
    val currentAppliedAutoEqId: StateFlow<String> = _currentAppliedAutoEqId.asStateFlow()

    private val _isSearchLoading = MutableStateFlow(false)
    val isSearchLoading = _isSearchLoading.asStateFlow()

    private val _autoEqReady = MutableStateFlow(false)

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val filteredAutoEqList: StateFlow<List<IndexEntry>> =
        combine(_searchQuery.debounce(250L), _autoEqReady) { query, ready -> query to ready }
            .map { (query, ready) ->
                if (ready && ::autoEqRepository.isInitialized) {
                    try {
                        autoEqRepository.search(query)
                    } catch (e: Exception) {
                        DolbyConstants.dlog(TAG, "AutoEQ search failed: ${e.message}")
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            }
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val statePrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isCleared && (
                key == "device_snapshot_restored" ||
                key == DolbyConstants.PREF_ENABLE ||
                key == DolbyConstants.PREF_DOLBY_MASTER_ENABLE ||
                key == DolbyConstants.PREF_MISOUND_MASTER_ENABLE ||
                key == DolbyConstants.PREF_SOUND_ENGINE_MODE ||
                key == DolbyConstants.PREF_MISOUND_SCENARIO
            )
        ) {
            loadEqualizer()
        }
    }

    private data class GainWrite(val profile: Int, val bandMode: BandMode, val gains: List<BandGain>)
    private val gainWrites = Channel<GainWrite>(Channel.CONFLATED)
    private var reloadJob: Job? = null
    private val loadGen = AtomicInteger(0)

    init {
        DolbyConstants.dlog(TAG, "ViewModel initialized")
        repository.registerEnabledListener(statePrefsListener)
        loadEqualizer()
        observeProfileChanges()
        startGainWriter()
    }

    private var engineModeJob: Job? = null

    private fun startGainWriter() {
        viewModelScope.launch(Dispatchers.IO) {
            for (write in gainWrites) {
                try {
                    repository.setEqualizerGains(write.profile, write.gains, write.bandMode)
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error writing band gains: ${e.message}")
                }
                scheduleReload()
            }
        }
    }

    private fun scheduleReload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            delay(300L)
            loadEqualizer()
        }
    }

    private fun observeProfileChanges() {
        profileChangeJob?.cancel()
        profileChangeJob = viewModelScope.launch {
            repository.currentProfile.drop(1).collect {
                if (!isCleared) {
                    DolbyConstants.dlog(TAG, "Profile changed, reloading equalizer")
                    loadEqualizer()
                }
            }
        }
        engineModeJob?.cancel()
        engineModeJob = viewModelScope.launch {
            repository.soundEngineMode.drop(1).collect {
                if (!isCleared) {
                    DolbyConstants.dlog(TAG, "Sound engine mode changed, reloading equalizer")
                    loadEqualizer()
                }
            }
        }
        miSoundScenarioJob?.cancel()
        miSoundScenarioJob = viewModelScope.launch {
            repository.miSoundScenario.drop(1).collect {
                if (!isCleared) {
                    DolbyConstants.dlog(TAG, "MiSound scenario changed, reloading equalizer")
                    loadEqualizer()
                }
            }
        }
    }

    fun loadEqualizer() {
        if (isCleared) return

        val gen = loadGen.incrementAndGet()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val engineMode = repository.getSoundEngineMode()
                val engineEnabled = repository.getSavedDolbyEnabled()
                val scenario = repository.getMiSoundScenario()
                currentProfile = repository.getSavedProfile()
                currentBandMode = if (engineMode == SoundEngineMode.XIAOMI_SOUND) {
                    BandMode.TEN_BAND
                } else {
                    repository.getBandMode()
                }
                val bandGains = repository.getEqualizerGains(currentProfile, currentBandMode)

                val builtInPresets = getBuiltInPresets(
                    bandMode = currentBandMode,
                    isXiaomiMode = engineMode == SoundEngineMode.XIAOMI_SOUND
                )
                val userPresets = repository.getUserPresets()
                val allPresets = userPresets + builtInPresets

                val currentPresetName = repository.getPresetName(currentProfile)

                val autoEqKey = if (engineMode == SoundEngineMode.XIAOMI_SOUND) {
                    "last_applied_id_xiaomi_$scenario"
                } else {
                    "last_applied_id_dolby_$currentProfile"
                }
                if (currentPresetName.contains("AutoEQ", ignoreCase = true)) {
                    _currentAppliedAutoEqId.value =
                        prefs.getString(autoEqKey, null) ?: prefs.getString("last_applied_id", "") ?: ""
                } else {
                    _currentAppliedAutoEqId.value = ""
                    prefs.edit().remove(autoEqKey).apply()
                }

                val currentPreset = allPresets.find { it.name == currentPresetName }
                    ?: EqualizerPreset(
                        name = context.getString(R.string.dolby_preset_custom),
                        bandGains = bandGains,
                        isCustom = true,
                        bandMode = currentBandMode
                    )

                if (!isCleared && gen == loadGen.get()) {
                    _uiState.value = EqualizerUiState.Success(
                        presets = allPresets,
                        currentPreset = currentPreset,
                        bandGains = bandGains,
                        bandMode = currentBandMode,
                        soundEngineMode = engineMode,
                        isEngineEnabled = engineEnabled,
                        miSoundScenario = scenario
                    )
                }
            } catch (e: Exception) {
                if (!isCleared) _uiState.value = EqualizerUiState.Error(e.message ?: "Unknown error")
            }
        }
    }

    fun initAutoEq(ctx: Context) {
        if (!::autoEqRepository.isInitialized) {
            autoEqRepository = AutoEqRepository(ctx.applicationContext)
        }
        viewModelScope.launch(Dispatchers.IO) {
            _isSearchLoading.value = true
            try {
                autoEqRepository.initialize()
                _autoEqReady.value = true
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error initializing AutoEQ: ${e.message}")
                ToastHelper.showToast(ctx, "Failed to load AutoEQ profiles")
            } finally {
                _isSearchLoading.value = false
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun applyAutoEqProfileNetwork(ctx: Context, entry: IndexEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            _isSearchLoading.value = true
            try {
                val profile = autoEqRepository.getProfile(entry.id)

                if (profile != null) {
                    val engineMode = repository.getSoundEngineMode()
                    val autoEqKey = if (engineMode == SoundEngineMode.XIAOMI_SOUND) {
                        "last_applied_id_xiaomi_${repository.getMiSoundScenario()}"
                    } else {
                        "last_applied_id_dolby_$currentProfile"
                    }
                    prefs.edit()
                        .putString(autoEqKey, entry.id)
                        .putString("last_applied_id", entry.id)
                        .apply()
                    _currentAppliedAutoEqId.value = entry.id

                    applyAutoEqProfile(profile.name, profile.graphicEq)
                } else {
                    ToastHelper.showToast(ctx, "Failed to download profile for ${entry.name}")
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error downloading AutoEQ profile: ${e.message}")
                ToastHelper.showToast(ctx, "Failed to download profile for ${entry.name}")
            } finally {
                _isSearchLoading.value = false
            }
        }
    }

    fun applyAutoEqProfile(headphoneName: String, autoEqString: String) {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val parsedAutoEq = parseAutoEqString(autoEqString)
                if (parsedAutoEq.isEmpty()) {
                    DolbyConstants.dlog(TAG, "Failed to parse AutoEQ string")
                    return@launch
                }

                val isXiaomi = repository.getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND
                val targetFreqs = if (isXiaomi) {
                    DolbyRepository.MISOUND_BAND_FREQUENCIES_10
                } else {
                    when (currentBandMode) {
                        BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
                        BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
                        BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
                    }
                }
                val minG = if (isXiaomi) DolbyConstants.MISOUND_EQ_MIN_TENTHS else -150
                val maxG = if (isXiaomi) DolbyConstants.MISOUND_EQ_MAX_TENTHS else 150

                val newBandGains = targetFreqs.map { targetHz ->
                    val calculatedGain = interpolateGainForFrequency(targetHz, parsedAutoEq)
                    BandGain(frequency = targetHz, gain = calculatedGain.coerceIn(minG, maxG))
                }

                val presetName = context.getString(R.string.dolby_autoeq_preset_name, headphoneName)

                if (state.presets.any { it.name.equals(presetName, ignoreCase = true) }) {
                    repository.deleteUserPreset(presetName)
                }

                repository.addUserPreset(presetName, newBandGains, currentBandMode)
                repository.setEqualizerGains(currentProfile, newBandGains, currentBandMode)

                ToastHelper.showToast(context, context.getString(R.string.dolby_autoeq_applied, headphoneName))
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error applying AutoEQ profile: ${e.message}")
            }
        }
    }

    private fun parseAutoEqString(eqString: String): Map<Int, Int> {
        val map = mutableMapOf<Int, Int>()
        val cleanString = eqString.removePrefix("GraphicEQ:").trim()
        val pairs = cleanString.split(";")

        for (pair in pairs) {
            val parts = pair.trim().split(Regex("\\s+"))
            if (parts.size == 2) {
                val hz = parts[0].toFloatOrNull()?.roundToInt()
                val db = parts[1].toFloatOrNull()
                if (hz != null && db != null) {
                    map[hz] = (db * 10f).roundToInt()
                }
            }
        }
        return map
    }

    private fun interpolateGainForFrequency(targetHz: Int, autoEqData: Map<Int, Int>): Int {
        if (autoEqData.containsKey(targetHz)) {
            return autoEqData[targetHz]!!
        }

        val sortedFreqs = autoEqData.keys.sorted()
        val lowerHz = sortedFreqs.lastOrNull { it < targetHz }
        val upperHz = sortedFreqs.firstOrNull { it > targetHz }

        if (lowerHz == null) return autoEqData[upperHz] ?: 0
        if (upperHz == null) return autoEqData[lowerHz] ?: 0

        val lowerGain = autoEqData[lowerHz]!!
        val upperGain = autoEqData[upperHz]!!

        val ratio = (targetHz - lowerHz).toFloat() / (upperHz - lowerHz)
        return (lowerGain + ratio * (upperGain - lowerGain)).toInt()
    }

    private fun getBuiltInPresets(
        bandMode: BandMode,
        isXiaomiMode: Boolean = false
    ): List<EqualizerPreset> {
        val names = context.resources.getStringArray(
            if (isXiaomiMode) R.array.xiaomi_sound_preset_entries else R.array.dolby_preset_entries
        )
        val values = context.resources.getStringArray(
            if (isXiaomiMode) R.array.xiaomi_sound_preset_values else R.array.dolby_preset_values
        )

        return names.mapIndexed { index, name ->
            val gains = values[index].split(",").map { it.trim().toInt() }

            val frequencies = if (isXiaomiMode) {
                DolbyRepository.MISOUND_BAND_FREQUENCIES_10
            } else {
                when (bandMode) {
                    BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
                    BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
                    BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
                }
            }

            val tenBandGains = if (isXiaomiMode) {
                gains.map {
                    it.coerceIn(DolbyConstants.MISOUND_EQ_MIN_TENTHS, DolbyConstants.MISOUND_EQ_MAX_TENTHS)
                }
            } else {
                gains.filterIndexed { i, _ -> i % 2 == 0 }
            }

            val targetGains = when (bandMode) {
                BandMode.TEN_BAND -> tenBandGains
                BandMode.FIFTEEN_BAND -> {
                    val result = mutableListOf<Int>()
                    result.add(tenBandGains[0])
                    result.add(tenBandGains[0])
                    result.add(tenBandGains[0])
                    result.add(tenBandGains[1])
                    result.add(tenBandGains[2])
                    result.add(tenBandGains[3])
                    result.add(tenBandGains[4])
                    result.add((tenBandGains[4] + tenBandGains[5]) / 2)
                    result.add(tenBandGains[5])
                    result.add((tenBandGains[5] + tenBandGains[6]) / 2)
                    result.add(tenBandGains[6])
                    result.add((tenBandGains[6] + tenBandGains[7]) / 2)
                    result.add(tenBandGains[7])
                    result.add((tenBandGains[7] + tenBandGains[8]) / 2)
                    result.add(tenBandGains[9])
                    result
                }
                BandMode.TWENTY_BAND -> gains
            }

            EqualizerPreset(
                name = name,
                bandGains = frequencies.mapIndexed { i, freq ->
                    BandGain(frequency = freq, gain = targetGains.getOrElse(i) { 0 })
                },
                bandMode = bandMode
            )
        }
    }

    fun setBandMode(mode: BandMode) {
        if (repository.getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.setBandMode(mode)
                currentBandMode = mode
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting band mode: ${e.message}")
            }
        }
    }

    fun setMiSoundScenario(scenario: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.setMiSoundScenario(scenario)
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting MiSound scenario: ${e.message}")
            }
        }
    }

    fun setPreset(preset: EqualizerPreset) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val isXiaomi = repository.getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND
                val targetFreqs = if (isXiaomi) {
                    DolbyRepository.MISOUND_BAND_FREQUENCIES_10
                } else {
                    when (currentBandMode) {
                        BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
                        BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
                        BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
                    }
                }
                val needsConvert = preset.bandGains.size != targetFreqs.size ||
                    preset.bandGains.map { it.frequency } != targetFreqs
                val targetGains = if (needsConvert) {
                    convertPresetToBandMode(preset, currentBandMode)
                } else {
                    preset.bandGains
                }

                repository.setEqualizerGains(currentProfile, targetGains, currentBandMode)
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting preset: ${e.message}")
            }
        }
    }

    private fun convertPresetToBandMode(preset: EqualizerPreset, targetMode: BandMode): List<BandGain> {
        val isXiaomi = repository.getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND
        val targetFreqs = if (isXiaomi) {
            DolbyRepository.MISOUND_BAND_FREQUENCIES_10
        } else {
            when (targetMode) {
                BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
                BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
                BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
            }
        }
        val minG = if (isXiaomi) DolbyConstants.MISOUND_EQ_MIN_TENTHS else -150
        val maxG = if (isXiaomi) DolbyConstants.MISOUND_EQ_MAX_TENTHS else 150

        if (preset.bandGains.isEmpty()) {
            return targetFreqs.map { BandGain(frequency = it, gain = 0) }
        }

        val sorted = preset.bandGains.sortedBy { it.frequency }
        return targetFreqs.map { targetFreq ->
            val closestIdx = sorted.indexOfFirst { it.frequency >= targetFreq }
            val gain = when {
                closestIdx == -1 -> sorted.last().gain
                closestIdx == 0 -> sorted.first().gain
                else -> {
                    val prev = sorted[closestIdx - 1]
                    val next = sorted[closestIdx]
                    val denom = (next.frequency - prev.frequency).coerceAtLeast(1)
                    val ratio = (targetFreq - prev.frequency).toFloat() / denom
                    (prev.gain + ratio * (next.gain - prev.gain)).toInt()
                }
            }
            BandGain(frequency = targetFreq, gain = gain.coerceIn(minG, maxG))
        }
    }

    fun canEditCurrentPreset(): Boolean {
        val state = _uiState.value
        if (state is EqualizerUiState.Success) {
            return state.currentPreset.bandMode == currentBandMode
        }
        return false
    }

    fun getCurrentPresetBandMode(): BandMode? {
        val state = _uiState.value
        if (state is EqualizerUiState.Success) {
            return state.currentPreset.bandMode
        }
        return null
    }

    fun setBandGain(index: Int, gain: Int) {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success || index !in state.bandGains.indices) return

        val isFlatPreset = state.currentPreset.name == context.getString(R.string.dolby_preset_default)
        if (!isFlatPreset && state.currentPreset.bandMode != currentBandMode) {
            ToastHelper.showToast(
                context,
                "Cannot edit ${state.currentPreset.bandMode.displayName} preset in ${currentBandMode.displayName} mode. " +
                "Switch to ${state.currentPreset.bandMode.displayName} or select a different preset."
            )
            return
        }
        val isXiaomi = state.soundEngineMode == SoundEngineMode.XIAOMI_SOUND
        val clampedGain = if (isXiaomi) {
            gain.coerceIn(DolbyConstants.MISOUND_EQ_MIN_TENTHS, DolbyConstants.MISOUND_EQ_MAX_TENTHS)
        } else {
            gain.coerceIn(-150, 150)
        }
        val newBandGains = state.bandGains.toMutableList()
        newBandGains[index] = newBandGains[index].copy(gain = clampedGain)

        loadGen.incrementAndGet()
        _uiState.value = state.copy(bandGains = newBandGains)
        gainWrites.trySend(GainWrite(currentProfile, currentBandMode, newBandGains))
    }

    fun savePreset(name: String): String? {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success) return "Invalid state"

        if (state.presets.any { it.name.equals(name.trim(), ignoreCase = true) }) {
            return context.getString(R.string.dolby_geq_preset_name_exists)
        }

        if (name.length > 50) {
            return context.getString(R.string.dolby_geq_preset_name_too_long)
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.addUserPreset(name.trim(), state.bandGains, currentBandMode)
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error saving preset: ${e.message}")
            }
        }

        return null
    }

    fun deletePreset(preset: EqualizerPreset) {
        if (!preset.isUserDefined) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.deleteUserPreset(preset.name)
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error deleting preset: ${e.message}")
            }
        }
    }

    fun saveImportedPreset(preset: EqualizerPreset): String? {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success) return "Invalid state"

        if (state.presets.any { it.name.equals(preset.name.trim(), ignoreCase = true) }) {
            return context.getString(R.string.dolby_geq_preset_name_exists)
        }

        if (preset.name.length > 50) {
            return context.getString(R.string.dolby_geq_preset_name_too_long)
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.addUserPreset(
                    preset.name.trim(),
                    preset.bandGains,
                    preset.bandMode
                )
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error saving imported preset: ${e.message}")
            }
        }

        return null
    }

    fun resetGains() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (repository.getSoundEngineMode() == SoundEngineMode.XIAOMI_SOUND) {
                    repository.resetMiSoundEqGains()
                } else {
                    val flatPreset = getBuiltInPresets(currentBandMode).first()
                    repository.setEqualizerGains(currentProfile, flatPreset.bandGains, currentBandMode)
                }
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting gains: ${e.message}")
            }
        }
    }

    override fun onCleared() {
        isCleared = true
        gainWrites.close()
        reloadJob?.cancel()
        repository.unregisterEnabledListener(statePrefsListener)
        viewModelScope.coroutineContext.cancelChildren()
        profileChangeJob?.cancel()
        profileChangeJob = null
        engineModeJob?.cancel()
        engineModeJob = null
        miSoundScenarioJob?.cancel()
        miSoundScenarioJob = null
        repository.close()
        super.onCleared()
    }

    companion object {
        private const val TAG = "EqualizerViewModel"
    }
}
