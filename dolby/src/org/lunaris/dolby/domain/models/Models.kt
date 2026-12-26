/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.domain.models

import org.lunaris.dolby.SoundEngineMode

enum class BandMode(val value: String, val displayName: String, val bandCount: Int) {
    TEN_BAND("10", "10 Bands", 10),
    FIFTEEN_BAND("15", "15 Bands", 15),
    TWENTY_BAND("20", "20 Bands", 20);

    companion object {
        fun fromValue(value: String): BandMode {
            return values().find { it.value == value } ?: TEN_BAND
        }
    }
}

data class DolbyProfile(
    val id: Int,
    val nameResId: Int
)

data class MiSoundSettings(
    val scenario: Int = 0,
    val surround3dEnabled: Boolean = true,
    val surroundLevel: Int = 45,
    val vocalLevel: Int = 20,
    val movieModeEnabled: Boolean = false
)

data class DolbySettings(
    val enabled: Boolean = true,
    val soundEngineMode: SoundEngineMode = SoundEngineMode.DOLBY_ATMOS,
    val currentProfile: Int = 0,
    val bassEnhancerEnabled: Boolean = false,
    val volumeLevelerEnabled: Boolean = false,
    val bandMode: BandMode = BandMode.TEN_BAND
)

data class ProfileSettings(
    val profile: Int,
    val ieqPreset: Int = 0,
    val headphoneVirtualizerEnabled: Boolean = false,
    val speakerVirtualizerEnabled: Boolean = false,
    val stereoWideningAmount: Int = 32,
    val dialogueEnhancerEnabled: Boolean = false,
    val dialogueEnhancerAmount: Int = 6,
    val bassLevel: Int = 0,
    val midLevel: Int = 0,
    val trebleLevel: Int = 0,
    val bassCurve: Int = 0,
    val clarityMode: Int = 0,
    val bassCutoff: Int = 60,
    val speakerCorrection: Int = 0,
    val dynamicLevel: Int = 0,
    val viperSurroundEnabled: Boolean = false,
    val viperSurroundWidening: Int = 50,
    val viperSurroundDepth: Int = 35
)

data class EqualizerPreset(
    val name: String,
    val bandGains: List<BandGain>,
    val isUserDefined: Boolean = false,
    val isCustom: Boolean = false,
    val bandMode: BandMode = BandMode.TEN_BAND
)

data class BandGain(
    val frequency: Int,
    val gain: Int = 0
)

enum class AudioOutputType {
    SPEAKER,
    WIRED_HEADPHONES,
    BLUETOOTH,
    USB
}

data class AudioOutputDevice(
    val type: AudioOutputType = AudioOutputType.SPEAKER,
    val name: String = ""
)

sealed class DolbyUiState {
    object Loading : DolbyUiState()
    data class Success(
        val settings: DolbySettings,
        val profileSettings: ProfileSettings,
        val miSoundSettings: MiSoundSettings = MiSoundSettings(),
        val currentPresetName: String,
        val isOnSpeaker: Boolean,
        val outputDevice: AudioOutputDevice = AudioOutputDevice()
    ) : DolbyUiState()
    data class Error(val message: String) : DolbyUiState()
}

sealed class EqualizerUiState {
    object Loading : EqualizerUiState()
    data class Success(
        val presets: List<EqualizerPreset>,
        val currentPreset: EqualizerPreset,
        val bandGains: List<BandGain>,
        val bandMode: BandMode,
        val soundEngineMode: SoundEngineMode = SoundEngineMode.DOLBY_ATMOS,
        val isEngineEnabled: Boolean = true,
        val miSoundScenario: Int = 0
    ) : EqualizerUiState()
    data class Error(val message: String) : EqualizerUiState()
}
