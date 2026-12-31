/*
 * Copyright (C) 2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

import android.media.audiofx.AudioEffect
import android.os.SystemClock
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
    private var audioEffect: AudioEffect? = null
    private var lastFailedCreateMs: Long = 0L
    private var driverChecked: Boolean = false
    private var driverDescriptor: AudioEffect.Descriptor? = null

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

        val activeBass = if (onSpeaker) 0 else bassLevel.coerceIn(0, 100)
        val activeDynamic = if (onSpeaker) 0 else dynamicLevel.coerceIn(0, 100)
        val activeClarity = if (onSpeaker) 0 else clarityLevel.coerceIn(0, 100)
        val shouldEnable = activeBass > 0 || activeDynamic > 0 || activeClarity > 0

        if (!shouldEnable) {
            return disable()
        }

        val fx = ensureEffect() ?: return false
        return try {
            setIntParam(fx, PARAM_FX_TYPE, FX_TYPE_HEADPHONE)
            setIntParam(fx, PARAM_SET_DOPROCESS_STATUS, 1)

            setIntParam(fx, PARAM_FIDELITY_BASS_ENABLE, if (activeBass > 0) 1 else 0)
            if (activeBass > 0) {
                setIntParam(fx, PARAM_FIDELITY_BASS_MODE, bassMode.coerceIn(0, 2))
                setIntParam(fx, PARAM_FIDELITY_BASS_FREQUENCY, bassCutoffHz.coerceIn(15, 150))
                setIntParam(fx, PARAM_FIDELITY_BASS_GAIN, 50 + (activeBass * 550) / 100)
            }

            setIntParam(fx, PARAM_DYNAMIC_SYSTEM_ENABLE, if (activeDynamic > 0) 1 else 0)
            if (activeDynamic > 0) {
                setIntPairParam(fx, PARAM_DYNAMIC_SYSTEM_X_COEFFICIENTS, DYNSYS_X_LOW, DYNSYS_X_HIGH)
                setIntPairParam(fx, PARAM_DYNAMIC_SYSTEM_Y_COEFFICIENTS, DYNSYS_Y_LOW, DYNSYS_Y_HIGH)
                setIntPairParam(fx, PARAM_DYNAMIC_SYSTEM_SIDE_GAIN, DYNSYS_SIDE_GAIN_X, DYNSYS_SIDE_GAIN_Y)
                setIntParam(fx, PARAM_DYNAMIC_SYSTEM_STRENGTH, 100 + activeDynamic * 20)
            }

            setIntParam(fx, PARAM_FIDELITY_CLARITY_ENABLE, if (activeClarity > 0) 1 else 0)
            if (activeClarity > 0) {
                setIntParam(fx, PARAM_FIDELITY_CLARITY_MODE, clarityMode.coerceIn(0, 2))
                setIntParam(fx, PARAM_FIDELITY_CLARITY_GAIN, (activeClarity * 450) / 100)
            }

            if (!fx.enabled) {
                fx.enabled = true
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "applyState failed: ${e.message}")
            false
        }
    }

    @Synchronized
    fun disable(): Boolean {
        val fx = audioEffect ?: return true
        return try {
            setIntParam(fx, PARAM_FIDELITY_BASS_ENABLE, 0)
            setIntParam(fx, PARAM_DYNAMIC_SYSTEM_ENABLE, 0)
            setIntParam(fx, PARAM_FIDELITY_CLARITY_ENABLE, 0)
            setIntParam(fx, PARAM_SET_DOPROCESS_STATUS, 0)
            if (fx.enabled) {
                fx.enabled = false
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "disable failed: ${e.message}")
            false
        }
    }

    @Synchronized
    fun onAudioServerDown() {
        audioEffect = null
        driverChecked = false
        driverDescriptor = null
        lastFailedCreateMs = 0L
    }

    @Synchronized
    fun release() {
        val fx = audioEffect
        audioEffect = null
        if (fx != null) {
            runCatching { fx.enabled = false }
            runCatching { fx.release() }
        }
    }

    private fun ensureEffect(): AudioEffect? {
        audioEffect?.let { existing ->
            val healthy = runCatching { existing.hasControl() }.getOrDefault(false)
            if (healthy) return existing
            runCatching { existing.enabled = false }
            audioEffect = null
        }

        val descriptor = driverDescriptor ?: return null
        val now = SystemClock.elapsedRealtime()
        if (now - lastFailedCreateMs < CREATE_RETRY_MS) return null

        val ctor = audioEffectCtor ?: return null
        return try {
            val fx = ctor.newInstance(descriptor.type, descriptor.uuid, priority, audioSession)
            audioEffect = fx
            fx
        } catch (e: Throwable) {
            lastFailedCreateMs = now
            Log.w(TAG, "Failed to create ViPER AudioEffect: ${e.message}")
            null
        }
    }

    private fun setIntParam(fx: AudioEffect, key: Int, value: Int): Boolean {
        val m = setParamMethod ?: return false
        val pBytes = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(key).array()
        val vBytes = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(value).array()
        val rc = m.invoke(fx, pBytes, vBytes) as? Int ?: AudioEffect.ERROR
        return rc == AudioEffect.SUCCESS
    }

    private fun setIntPairParam(fx: AudioEffect, key: Int, v1: Int, v2: Int): Boolean {
        val m = setParamMethod ?: return false
        val pBytes = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder()).putInt(key).array()
        val vBytes = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putInt(v1).putInt(v2).array()
        val rc = m.invoke(fx, pBytes, vBytes) as? Int ?: AudioEffect.ERROR
        return rc == AudioEffect.SUCCESS
    }

    companion object {
        private const val TAG = "ViperAudioEffect"
        private const val CREATE_RETRY_MS = 1500L

        val VIPER_RE_EFFECT_UUID: UUID = UUID.fromString("90380da3-8536-4744-a6a3-5731970e640f")
        val VIPER_LEGACY_EFFECT_UUID: UUID = UUID.fromString("41d3c987-e6cf-11e3-a88a-11aba5d5c51b")

        private const val FX_TYPE_HEADPHONE = 1

        private const val PARAM_FX_TYPE = 32775
        private const val PARAM_SET_DOPROCESS_STATUS = 36868

        private const val PARAM_DYNAMIC_SYSTEM_ENABLE = 65569
        private const val PARAM_DYNAMIC_SYSTEM_X_COEFFICIENTS = 65570
        private const val PARAM_DYNAMIC_SYSTEM_Y_COEFFICIENTS = 65571
        private const val PARAM_DYNAMIC_SYSTEM_SIDE_GAIN = 65572
        private const val PARAM_DYNAMIC_SYSTEM_STRENGTH = 65573

        private const val PARAM_FIDELITY_BASS_ENABLE = 65574
        private const val PARAM_FIDELITY_BASS_MODE = 65575
        private const val PARAM_FIDELITY_BASS_FREQUENCY = 65576
        private const val PARAM_FIDELITY_BASS_GAIN = 65577

        private const val PARAM_FIDELITY_CLARITY_ENABLE = 65578
        private const val PARAM_FIDELITY_CLARITY_MODE = 65579
        private const val PARAM_FIDELITY_CLARITY_GAIN = 65580

        private const val DYNSYS_X_LOW = 100
        private const val DYNSYS_X_HIGH = 5600
        private const val DYNSYS_Y_LOW = 40
        private const val DYNSYS_Y_HIGH = 80
        private const val DYNSYS_SIDE_GAIN_X = 50
        private const val DYNSYS_SIDE_GAIN_Y = 50

        private val audioEffectCtor: Constructor<AudioEffect>? by lazy {
            runCatching {
                AudioEffect::class.java.getDeclaredConstructor(
                    UUID::class.java,
                    UUID::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
            }.getOrNull()
        }

        private val setParamMethod: Method? by lazy {
            runCatching {
                AudioEffect::class.java.getMethod(
                    "setParameter",
                    ByteArray::class.java,
                    ByteArray::class.java
                )
            }.getOrNull()
        }

        fun findDriverDescriptor(): AudioEffect.Descriptor? = try {
            val effects = AudioEffect.queryEffects()
            effects?.firstOrNull { it.uuid == VIPER_RE_EFFECT_UUID }
                ?: effects?.firstOrNull { it.uuid == VIPER_LEGACY_EFFECT_UUID }
        } catch (_: Throwable) {
            null
        }
    }
}
