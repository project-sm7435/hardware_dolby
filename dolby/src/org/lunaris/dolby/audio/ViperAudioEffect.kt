/*
 * Copyright (C) 2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

import android.media.audiofx.AudioEffect
import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

class ViperAudioEffect(
    private val priority: Int = 0,
    private val audioSession: Int = 0
) {
    private data class AppliedState(
        val bassLevel: Int,
        val bassMode: Int,
        val bassCutoffHz: Int,
        val dynamicLevel: Int,
        val clarityLevel: Int,
        val clarityMode: Int
    )

    private var effect: AudioEffect? = null
    private var driverChecked: Boolean = false
    private var driverDescriptor: AudioEffect.Descriptor? = null
    private var lastApplied: AppliedState? = null
    private var bypassed: Boolean = false

    @Synchronized
    fun isDriverAvailable(): Boolean {
        if (!driverChecked) {
            driverDescriptor = findDriverDescriptor()
            driverChecked = true
            Log.i(TAG, "ViPER driver available=${driverDescriptor != null} uuid=${driverDescriptor?.uuid}")
        }
        return driverDescriptor != null
    }

    @Synchronized
    fun applyState(
        onSpeaker: Boolean,
        bassLevel: Int,
        bassMode: Int,
        bassCutoffHz: Int,
        dynamicLevel: Int,
        clarityLevel: Int,
        clarityMode: Int
    ): Boolean {
        if (!isDriverAvailable()) return false

        if (onSpeaker) {
            release()
            return true
        }

        val activeBass = bassLevel.coerceIn(0, 100)
        val activeDynamic = dynamicLevel.coerceIn(0, 100)
        val activeClarity = clarityLevel.coerceIn(0, 100)
        val shouldEnable = activeBass > 0 || activeDynamic > 0 || activeClarity > 0

        if (!shouldEnable) {
            if (effect == null) return true
            return disable()
        }

        val desired = AppliedState(
            bassLevel = activeBass,
            bassMode = bassMode.coerceIn(0, 2),
            bassCutoffHz = bassCutoffHz.coerceIn(15, 150),
            dynamicLevel = activeDynamic,
            clarityLevel = activeClarity,
            clarityMode = clarityMode.coerceIn(0, 2)
        )

        if (!bypassed && desired == lastApplied && isHandleHealthy()) {
            return true
        }

        val fx = ensureEffect() ?: return false
        val isV2 = driverDescriptor?.uuid == VIPER_RE_EFFECT_UUID
        return try {
            val ok = if (isV2) {
                applyV2Params(fx, desired)
            } else {
                applyV1Params(fx, desired)
            }
            if (!fx.enabled) {
                fx.enabled = true
            }
            if (ok) {
                lastApplied = desired
                bypassed = false
            } else {
                lastApplied = null
            }
            Log.i(
                TAG,
                "applyState v2=$isV2 ok=$ok enabled=${fx.enabled} bass=$activeBass dyn=$activeDynamic clarity=$activeClarity"
            )
            ok
        } catch (e: Throwable) {
            Log.w(TAG, "applyState failed: ${e.message}")
            release()
            false
        }
    }

    @Synchronized
    fun disable(): Boolean {
        val fx = effect ?: return true
        if (bypassed && isHandleHealthy()) return true
        val isV2 = driverDescriptor?.uuid == VIPER_RE_EFFECT_UUID
        return try {
            if (isV2) {
                setV2Bool(fx, V2_PARAM_BASS_ENABLE, false)
                setV2Bool(fx, V2_PARAM_DYNAMIC_SYSTEM_ENABLE, false)
                setV2Bool(fx, V2_PARAM_CLARITY_ENABLE, false)
            } else {
                setV1Int(fx, V1_PARAM_BASS_ENABLE, 0)
                setV1Int(fx, V1_PARAM_DYNAMIC_ENABLE, 0)
                setV1Int(fx, V1_PARAM_CLARITY_ENABLE, 0)
            }
            lastApplied = null
            bypassed = true
            Log.i(TAG, "disable bypassed v2=$isV2 enabled=${fx.enabled}")
            true
        } catch (e: Throwable) {
            Log.w(TAG, "disable failed: ${e.message}")
            release()
            false
        }
    }

    @Synchronized
    fun onAudioServerDown() {
        effect = null
        lastApplied = null
        bypassed = false
        driverChecked = false
        driverDescriptor = null
    }

    @Synchronized
    fun release() {
        effect?.let { fx ->
            runCatching { fx.enabled = false }
            runCatching { fx.release() }
        }
        effect = null
        lastApplied = null
        bypassed = false
    }

    private fun isHandleHealthy(): Boolean {
        val existing = effect ?: return false
        return runCatching { existing.hasControl() && existing.enabled }.getOrDefault(false)
    }

    private fun ensureEffect(): AudioEffect? {
        effect?.let { existing ->
            val healthy = runCatching { existing.hasControl() }.getOrDefault(false)
            if (healthy) return existing
            release()
        }
        val descriptor = driverDescriptor ?: return null
        val ctor = audioEffectCtor ?: return null
        return try {
            ctor.newInstance(descriptor.type, descriptor.uuid, priority, audioSession).also {
                effect = it
                lastApplied = null
                bypassed = false
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to create ViPER AudioEffect: ${e.message}")
            null
        }
    }

    private fun applyV2Params(fx: AudioEffect, s: AppliedState): Boolean {
        var ok = true
        ok = setV2Bool(fx, V2_PARAM_BASS_ENABLE, s.bassLevel > 0) && ok
        if (s.bassLevel > 0) {
            ok = setV2Int(fx, V2_PARAM_BASS_MODE, s.bassMode) && ok
            ok = setV2Int(fx, V2_PARAM_BASS_FREQUENCY, s.bassCutoffHz) && ok
            val bassFactor = 0.5f + (s.bassLevel / 100.0f) * 5.5f
            ok = setV2Float(fx, V2_PARAM_BASS_GAIN, bassFactor) && ok
        }

        ok = setV2Bool(fx, V2_PARAM_DYNAMIC_SYSTEM_ENABLE, s.dynamicLevel > 0) && ok
        if (s.dynamicLevel > 0) {
            ok = setV2Int(fx, V2_PARAM_DYNAMIC_SYSTEM_X_LOW, DYNSYS_X_LOW) && ok
            ok = setV2Int(fx, V2_PARAM_DYNAMIC_SYSTEM_X_HIGH, DYNSYS_X_HIGH) && ok
            ok = setV2Int(fx, V2_PARAM_DYNAMIC_SYSTEM_Y_LOW, DYNSYS_Y_LOW) && ok
            ok = setV2Int(fx, V2_PARAM_DYNAMIC_SYSTEM_Y_HIGH, DYNSYS_Y_HIGH) && ok
            ok = setV2Float(fx, V2_PARAM_DYNAMIC_SYSTEM_SIDE_GAIN_X, DYNSYS_SIDE_GAIN_X / 100.0f) && ok
            ok = setV2Float(fx, V2_PARAM_DYNAMIC_SYSTEM_SIDE_GAIN_Y, DYNSYS_SIDE_GAIN_Y / 100.0f) && ok
            val strength = s.dynamicLevel / 100.0f
            ok = setV2Float(fx, V2_PARAM_DYNAMIC_SYSTEM_STRENGTH, strength) && ok
        }

        ok = setV2Bool(fx, V2_PARAM_CLARITY_ENABLE, s.clarityLevel > 0) && ok
        if (s.clarityLevel > 0) {
            ok = setV2Int(fx, V2_PARAM_CLARITY_MODE, s.clarityMode) && ok
            val clarityGain = (s.clarityLevel / 100.0f) * 4.5f
            ok = setV2Float(fx, V2_PARAM_CLARITY_GAIN, clarityGain) && ok
        }
        return ok
    }

    private fun applyV1Params(fx: AudioEffect, s: AppliedState): Boolean {
        var ok = true
        ok = setV1Int(fx, V1_PARAM_FX_TYPE, FX_TYPE_HEADPHONE) && ok
        ok = setV1Int(fx, V1_PARAM_DOPROCESS, 1) && ok

        ok = setV1Int(fx, V1_PARAM_BASS_ENABLE, if (s.bassLevel > 0) 1 else 0) && ok
        if (s.bassLevel > 0) {
            ok = setV1Int(fx, V1_PARAM_BASS_MODE, s.bassMode) && ok
            ok = setV1Int(fx, V1_PARAM_BASS_FREQUENCY, s.bassCutoffHz) && ok
            ok = setV1Int(fx, V1_PARAM_BASS_GAIN, 50 + (s.bassLevel * 550) / 100) && ok
        }

        ok = setV1Int(fx, V1_PARAM_DYNAMIC_ENABLE, if (s.dynamicLevel > 0) 1 else 0) && ok
        if (s.dynamicLevel > 0) {
            ok = setV1IntPair(fx, V1_PARAM_DYNAMIC_X, DYNSYS_X_LOW, DYNSYS_X_HIGH) && ok
            ok = setV1IntPair(fx, V1_PARAM_DYNAMIC_Y, DYNSYS_Y_LOW, DYNSYS_Y_HIGH) && ok
            ok = setV1IntPair(fx, V1_PARAM_DYNAMIC_SIDE_GAIN, DYNSYS_SIDE_GAIN_X, DYNSYS_SIDE_GAIN_Y) && ok
            ok = setV1Int(fx, V1_PARAM_DYNAMIC_STRENGTH, 100 + s.dynamicLevel * 20) && ok
        }

        ok = setV1Int(fx, V1_PARAM_CLARITY_ENABLE, if (s.clarityLevel > 0) 1 else 0) && ok
        if (s.clarityLevel > 0) {
            ok = setV1Int(fx, V1_PARAM_CLARITY_MODE, s.clarityMode) && ok
            ok = setV1Int(fx, V1_PARAM_CLARITY_GAIN, (s.clarityLevel * 450) / 100) && ok
        }
        return ok
    }

    private fun setV2Bool(fx: AudioEffect, paramId: Int, value: Boolean): Boolean {
        val payload = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(V2_TYPE_BOOL).putInt(0).putInt(1)
            .put(if (value) 1.toByte() else 0.toByte()).array()
        return setRawParam(fx, intToLeBytes(paramId), payload)
    }

    private fun setV2Int(fx: AudioEffect, paramId: Int, value: Int): Boolean {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(V2_TYPE_INT).putInt(0).putInt(1).putInt(value).array()
        return setRawParam(fx, intToLeBytes(paramId), payload)
    }

    private fun setV2Float(fx: AudioEffect, paramId: Int, value: Float): Boolean {
        val payload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(V2_TYPE_FLOAT).putInt(0).putInt(1).putFloat(value).array()
        return setRawParam(fx, intToLeBytes(paramId), payload)
    }

    private fun setV1Int(fx: AudioEffect, paramId: Int, value: Int): Boolean {
        return setRawParam(fx, intToLeBytes(paramId), intToLeBytes(value))
    }

    private fun setV1IntPair(fx: AudioEffect, paramId: Int, v1: Int, v2: Int): Boolean {
        val payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(v1).putInt(v2).array()
        return setRawParam(fx, intToLeBytes(paramId), payload)
    }

    private fun setRawParam(fx: AudioEffect, param: ByteArray, value: ByteArray): Boolean {
        val method = setParameterBytesMethod ?: return false
        val status = runCatching { method.invoke(fx, param, value) as Int }.getOrDefault(AudioEffect.ERROR)
        return status == AudioEffect.SUCCESS
    }

    companion object {
        private const val TAG = "ViperAudioEffect"

        private val VIPER_RE_EFFECT_UUID = UUID.fromString("90380da3-8536-4744-a6a3-5731970e640f")
        private val VIPER_LEGACY_EFFECT_UUID = UUID.fromString("41d3c987-e6cf-11e3-a88a-11aba5d5c51b")

        private const val V2_TYPE_BOOL = 1
        private const val V2_TYPE_INT = 2
        private const val V2_TYPE_FLOAT = 3

        private const val V2_PARAM_BASS_ENABLE = 0x10160
        private const val V2_PARAM_BASS_MODE = 0x10161
        private const val V2_PARAM_BASS_FREQUENCY = 0x10162
        private const val V2_PARAM_BASS_GAIN = 0x10163

        private const val V2_PARAM_DYNAMIC_SYSTEM_ENABLE = 0x10220
        private const val V2_PARAM_DYNAMIC_SYSTEM_X_LOW = 0x10221
        private const val V2_PARAM_DYNAMIC_SYSTEM_X_HIGH = 0x10222
        private const val V2_PARAM_DYNAMIC_SYSTEM_Y_LOW = 0x10223
        private const val V2_PARAM_DYNAMIC_SYSTEM_Y_HIGH = 0x10224
        private const val V2_PARAM_DYNAMIC_SYSTEM_SIDE_GAIN_X = 0x10225
        private const val V2_PARAM_DYNAMIC_SYSTEM_SIDE_GAIN_Y = 0x10226
        private const val V2_PARAM_DYNAMIC_SYSTEM_STRENGTH = 0x10227

        private const val V2_PARAM_CLARITY_ENABLE = 0x10230
        private const val V2_PARAM_CLARITY_MODE = 0x10231
        private const val V2_PARAM_CLARITY_GAIN = 0x10232

        private const val V1_PARAM_FX_TYPE = 32775
        private const val V1_PARAM_DOPROCESS = 36868
        private const val V1_PARAM_DYNAMIC_ENABLE = 65569
        private const val V1_PARAM_DYNAMIC_X = 65570
        private const val V1_PARAM_DYNAMIC_Y = 65571
        private const val V1_PARAM_DYNAMIC_SIDE_GAIN = 65572
        private const val V1_PARAM_DYNAMIC_STRENGTH = 65573
        private const val V1_PARAM_BASS_ENABLE = 65574
        private const val V1_PARAM_BASS_MODE = 65575
        private const val V1_PARAM_BASS_FREQUENCY = 65576
        private const val V1_PARAM_BASS_GAIN = 65577
        private const val V1_PARAM_CLARITY_ENABLE = 65578
        private const val V1_PARAM_CLARITY_MODE = 65579
        private const val V1_PARAM_CLARITY_GAIN = 65580

        private const val FX_TYPE_HEADPHONE = 1

        private const val DYNSYS_X_LOW = 100
        private const val DYNSYS_X_HIGH = 5600
        private const val DYNSYS_Y_LOW = 40
        private const val DYNSYS_Y_HIGH = 80
        private const val DYNSYS_SIDE_GAIN_X = 50
        private const val DYNSYS_SIDE_GAIN_Y = 50

        private val audioEffectCtor: Constructor<AudioEffect>? by lazy {
            runCatching {
                AudioEffect::class.java.getConstructor(
                    UUID::class.java,
                    UUID::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
        }

        private val setParameterBytesMethod: Method? by lazy {
            runCatching {
                AudioEffect::class.java.getMethod(
                    "setParameter",
                    ByteArray::class.java,
                    ByteArray::class.java
                )
            }.getOrNull()
        }

        private fun findDriverDescriptor(): AudioEffect.Descriptor? {
            val descriptors = runCatching { AudioEffect.queryEffects() }.getOrNull() ?: return null
            return descriptors.firstOrNull { it.uuid == VIPER_RE_EFFECT_UUID }
                ?: descriptors.firstOrNull { it.uuid == VIPER_LEGACY_EFFECT_UUID }
        }

        private fun intToLeBytes(value: Int): ByteArray =
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    }
}
