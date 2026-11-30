/*
 * Copyright (C) 2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

import android.media.audiofx.AudioEffect
import android.os.SystemClock
import android.os.SystemProperties
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs

class MiSoundAudioEffect(
    private val priority: Int = 0,
    private val audioSession: Int = 0,
    private val useFloatEqPayload: Boolean = false
) {

    private var audioEffect: AudioEffect? = null
    private val retiredHandles = mutableListOf<AudioEffect>()
    private var lastEnabled: Boolean? = null
    private var lastHeadsetType: Int? = null
    private var lastScenario: Int? = null
    private var lastMovieMode: Boolean? = null
    private var lastMusicMode: Boolean? = null
    private var lastSurround3d: Boolean? = null
    private var lastSurroundLevel: Int? = null
    private var lastVocalLevel: Int? = null
    private var lastEqDb: FloatArray? = null
    private var lastFailedCreateMs: Long = 0L

    private var desiredEnabled: Boolean = false

    private var disabledByUs: Boolean = false
    private var disabledAtMs: Long = 0L
    private var basePriority: Int = priority
    private var currentPriority: Int = priority

    @Volatile
    var onRecoveryNeeded: (() -> Unit)? = null

    val isEnabled: Boolean
        @Synchronized get() = try {
            val fx = audioEffect ?: return false
            if (!fx.hasControl() || !fx.enabled || lastEnabled == false || disabledByUs) {
                false
            } else {
                val p25 = getIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE)
                val p4 = getIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC)
                (p25 == null || p25 == 1) && (p4 == null || p4 == 1)
            }
        } catch (_: Throwable) {
            false
        }

    @Synchronized
    fun hasControl(): Boolean = try {
        audioEffect?.hasControl() == true
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun isHealthy(): Boolean {
        val fx = audioEffect ?: return false
        return try {
            if (!fx.hasControl() || !fx.enabled || lastEnabled == false) return false

            val nativeEnabled = getIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE)
            val nativeMusic = getIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC)
            if (nativeEnabled != null && nativeMusic != null) {
                nativeEnabled == 1 && nativeMusic == 1
            } else {

                setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 1)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun syncProperties(
        enabled: Boolean,
        uiScenario: Int,
        surround3dEnabled: Boolean,
        surroundLevel: Int,
        vocalLevel: Int,
        eqGainsTenths: IntArray? = null
    ) {
        val clampedScenario = uiScenario.coerceIn(0, 2)
        val nativeScenario = DolbyConstants.uiScenarioToNative(clampedScenario)

        val surroundActive = enabled && surround3dEnabled
        val effectiveSurround = if (surroundActive) surroundLevel.coerceIn(0, 100) else 0
        val clampedVocal = vocalLevel.coerceIn(0, 100)

        setPropSafe(DolbyConstants.PROP_MISOUND_DISABLE, if (enabled) "false" else "true")
        setPropSafe(
            DolbyConstants.PROP_MISOUND_AUTO_SCENARIO,
            if (nativeScenario == DolbyConstants.MISOUND_SCENARIO_SMART) "true" else "false"
        )
        setPropSafe(DolbyConstants.PROP_MISOUND_SCENARIO, nativeScenario.toString())

        setPropSafe(DolbyConstants.PROP_MISOUND_MUSIC_STATE, if (enabled) "1" else "0")
        setPropSafe(DolbyConstants.PROP_MISOUND_3D_SURROUND, if (surroundActive) "1" else "0")
        setPropSafe(DolbyConstants.PROP_MISOUND_SURROUND_LEVEL, effectiveSurround.toString())
        setPropSafe(DolbyConstants.PROP_MISOUND_VOCAL_LEVEL, clampedVocal.toString())

        if (eqGainsTenths != null && eqGainsTenths.size == DolbyConstants.MISOUND_EQ_BAND_COUNT) {
            val formattedEq = eqGainsTenths.joinToString(",") { tenths ->
                val db = (tenths / 10f).coerceIn(
                    DolbyConstants.MISOUND_EQ_MIN_DB,
                    DolbyConstants.MISOUND_EQ_MAX_DB
                )
                String.format(Locale.US, "%.2f", db)
            }
            setPropSafe(DolbyConstants.PROP_MISOUND_EQ, formattedEq)
        }
    }

    @Synchronized
    fun setEnabled(enabled: Boolean): Boolean {
        desiredEnabled = enabled
        return try {
            setPropSafe(DolbyConstants.PROP_MISOUND_DISABLE, if (enabled) "false" else "true")
            if (!enabled) {
                setPropSafe(DolbyConstants.PROP_MISOUND_MUSIC_STATE, "0")
                setPropSafe(DolbyConstants.PROP_MISOUND_3D_SURROUND, "0")
                setPropSafe(DolbyConstants.PROP_MISOUND_SURROUND_LEVEL, "0")
                if (disabledByUs && audioEffect?.let { safeEnabled(it) } != true) return true
                var fx = audioEffect
                var disabledOk = true
                if (fx != null) {
                    runCatching {

                        if (!fx!!.hasControl()) {
                            fx = rebindHandle()
                        }
                        val h = fx
                        if (h == null || !h.hasControl()) {
                            disabledOk = false
                        } else {

                            setIntParam(h, DolbyConstants.MISOUND_PARAM_3D_SURROUND_ENABLE, 0)
                            setIntParam(h, DolbyConstants.MISOUND_PARAM_SURROUND_LEVEL, 0)

                            if (h.enabled) {
                                disabledOk = h.setEnabled(false) == AudioEffect.SUCCESS
                            }
                            val p25Off = setIntParam(h, DolbyConstants.MISOUND_PARAM_ENABLE, 0)
                            val p4Off = setIntParam(h, DolbyConstants.MISOUND_PARAM_MUSIC, 0)
                            disabledOk = disabledOk && p25Off && p4Off
                        }
                    }.onFailure {
                        disabledOk = false
                    }
                }
                disabledByUs = disabledOk
                disabledAtMs = SystemClock.elapsedRealtime()
                lastEnabled = if (disabledOk) false else null
                lastHeadsetType = null
                lastScenario = null
                lastMusicMode = null
                lastMovieMode = null
                lastSurround3d = null
                lastSurroundLevel = null
                lastVocalLevel = null
                lastEqDb = null
                return disabledOk
            }

            val staleIdle = disabledAtMs > 0L && (SystemClock.elapsedRealtime() - disabledAtMs) >= STALE_HANDLE_IDLE_MS
            val wasDisabled = disabledByUs || lastEnabled != true
            disabledByUs = false
            disabledAtMs = 0L
            val fx = ensureEffect(ignoreBackoff = true) ?: return false
            if ((wasDisabled || staleIdle) && fx.hasControl()) {
                disableNativeInPlace(fx)
            }
            val ok = enableNative(fx)
            if (!ok || !fx.hasControl()) {
                Log.w(TAG, "setEnabled(true) failed, rebinding")
                val retryFx = rebindHandle() ?: return false
                val retryOk = enableNative(retryFx)
                lastEnabled = if (retryOk) true else null
                return retryOk
            }
            lastEnabled = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to toggle MiSoundAudioEffect enabled=$enabled", t)
            if (!enabled) {
                lastEnabled = false
            }
            false
        }
    }

    private fun disableNativeInPlace(fx: AudioEffect) {
        runCatching {
            if (safeEnabled(fx)) {
                fx.setEnabled(false)
            }
        }
        setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 0)
        setIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC, 0)
        lastMusicMode = false
        lastEnabled = false
    }

    private fun enableNative(fx: AudioEffect): Boolean {
        val musicOk = setIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC, 1)
        val paramOk = setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 1)
        val routeOk = if (!safeEnabled(fx)) fx.setEnabled(true) == AudioEffect.SUCCESS else true
        if (musicOk) lastMusicMode = true
        if (!musicOk || !paramOk || !routeOk) {
            disableNativeInPlace(fx)
            return false
        }
        return verifyNativeEnabled(fx)
    }

    private fun verifyNativeEnabled(fx: AudioEffect): Boolean {
        if (!safeHasControl(fx) || !safeEnabled(fx)) return false
        val p25 = getIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE)
        val p4 = getIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC)
        return (p25 == null || p25 == 1) && (p4 == null || p4 == 1)
    }

    @Synchronized
    fun reassertAfterReset(): Boolean {
        val fx = audioEffect ?: return false
        if (!safeHasControl(fx) || !safeEnabled(fx) || !desiredEnabled) return false
        return try {
            setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 0)
            val musicOk = setIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC, 1)
            val enableOk = setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 1)
            if (musicOk) lastMusicMode = true
            if (musicOk && enableOk) lastEnabled = true
            musicOk && enableOk
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun reapplyAfterTrackChange(
        uiScenario: Int,
        surround3dEnabled: Boolean,
        surroundLevel: Int,
        vocalLevel: Int,
        eqGainsTenths: IntArray
    ): Boolean {
        if (!desiredEnabled) return false
        val fx = audioEffect ?: return false
        if (!safeHasControl(fx)) return false
        invalidateParamCache()
        syncProperties(true, uiScenario, surround3dEnabled, surroundLevel, vocalLevel, eqGainsTenths)
        val nativeScenario = DolbyConstants.uiScenarioToNative(uiScenario.coerceIn(0, 2))
        val effectiveSurround = if (surround3dEnabled) surroundLevel.coerceIn(0, 100) else 0
        val vocal = vocalLevel.coerceIn(0, 100)
        return try {
            var ok = true
            if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_HEADSET_TYPE, DEFAULT_HEADSET_TYPE)) {
                lastHeadsetType = DEFAULT_HEADSET_TYPE
            }
            if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_SCENARIO, nativeScenario)) {
                lastScenario = nativeScenario
            } else ok = false
            ok = applyEqInternal(fx, eqGainsTenths, force = true) && ok
            if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_3D_SURROUND_ENABLE, if (surround3dEnabled) 1 else 0)) {
                lastSurround3d = surround3dEnabled
            }
            if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_SURROUND_LEVEL, effectiveSurround)) {
                lastSurroundLevel = effectiveSurround
            }
            if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_VOCAL_LEVEL, vocal)) {
                lastVocalLevel = vocal
            }
            val musicOk = setIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC, 1)
            val enableOk = setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 1)
            if (!safeEnabled(fx)) fx.setEnabled(true)
            if (musicOk) lastMusicMode = true
            if (musicOk && enableOk) lastEnabled = true
            ok && musicOk && enableOk
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun forceRebind(): Boolean {
        val fx = audioEffect
        if (fx != null && safeHasControl(fx)) {
            invalidateParamCache()
            return true
        }
        return rebindHandle() != null
    }

    @Synchronized
    fun applyAllParams(
        uiScenario: Int,
        surround3dEnabled: Boolean,
        surroundLevel: Int,
        vocalLevel: Int,
        eqGainsTenths: IntArray,
        force: Boolean = false,
        rebindIfStale: Boolean = false
    ): Boolean {
        val clampedScenario = uiScenario.coerceIn(0, 2)
        val wakingFromDisabled = disabledByUs || lastEnabled != true
        val staleIdle = disabledAtMs > 0L && (SystemClock.elapsedRealtime() - disabledAtMs) >= STALE_HANDLE_IDLE_MS
        desiredEnabled = true
        disabledByUs = false
        disabledAtMs = 0L
        syncProperties(
            enabled = true,
            uiScenario = clampedScenario,
            surround3dEnabled = surround3dEnabled,
            surroundLevel = surroundLevel,
            vocalLevel = vocalLevel,
            eqGainsTenths = eqGainsTenths
        )

        val needsInPlaceCycle = rebindIfStale || wakingFromDisabled || staleIdle
        var fx = ensureEffect(ignoreBackoff = force) ?: return false
        var attemptedRetry = false

        while (true) {
            try {
                if (!fx.hasControl()) {
                    throw IllegalStateException("Lost control of MiSoundAudioEffect")
                }

                val nativeScenario = DolbyConstants.uiScenarioToNative(clampedScenario)
                val effectiveSurround = if (surround3dEnabled) surroundLevel.coerceIn(0, 100) else 0
                val clampedVocal = vocalLevel.coerceIn(0, 100)
                val scenarioChanged = lastScenario != nativeScenario
                val effectiveForce = force || scenarioChanged || needsInPlaceCycle

                var coreOk = true

                if (needsInPlaceCycle && !attemptedRetry) {

                    disableNativeInPlace(fx)
                }

                if (effectiveForce || lastHeadsetType != DEFAULT_HEADSET_TYPE) {
                    if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_HEADSET_TYPE, DEFAULT_HEADSET_TYPE)) {
                        lastHeadsetType = DEFAULT_HEADSET_TYPE
                    }
                }

                if (effectiveForce || lastScenario != nativeScenario) {
                    if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_SCENARIO, nativeScenario)) {
                        lastScenario = nativeScenario
                    } else {
                        coreOk = false
                    }
                }

                val eqOk = applyEqInternal(fx, eqGainsTenths, effectiveForce)

                if (effectiveForce || lastSurround3d != surround3dEnabled) {
                    if (setIntParam(
                            fx,
                            DolbyConstants.MISOUND_PARAM_3D_SURROUND_ENABLE,
                            if (surround3dEnabled) 1 else 0
                        )
                    ) {
                        lastSurround3d = surround3dEnabled
                    }
                }
                if (effectiveForce || lastSurroundLevel != effectiveSurround) {
                    if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_SURROUND_LEVEL, effectiveSurround)) {
                        lastSurroundLevel = effectiveSurround
                    }
                }
                if (effectiveForce || lastVocalLevel != clampedVocal) {
                    if (setIntParam(fx, DolbyConstants.MISOUND_PARAM_VOCAL_LEVEL, clampedVocal)) {
                        lastVocalLevel = clampedVocal
                    }
                }

                val enableOk = enableNative(fx)
                if (enableOk) {
                    lastEnabled = true
                }

                if (!coreOk || !eqOk || !enableOk) {
                    throw IllegalStateException(
                        "MiSound param push failed (coreOk=$coreOk eqOk=$eqOk enableOk=$enableOk)"
                    )
                }
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "applyAllParams failed (retry=$attemptedRetry): ${t.message}")
                if (attemptedRetry) return false
                attemptedRetry = true
                if (safeHasControl(fx)) {
                    disableNativeInPlace(fx)
                    invalidateParamCache()
                } else {
                    fx = rebindHandle() ?: return false
                }
            }
        }
    }

    @Synchronized
    fun setEqGains(eqGainsTenths: IntArray, force: Boolean = false): Boolean {
        val formattedEq = eqGainsTenths.take(DolbyConstants.MISOUND_EQ_BAND_COUNT).joinToString(",") { tenths ->
            val db = (tenths / 10f).coerceIn(DolbyConstants.MISOUND_EQ_MIN_DB, DolbyConstants.MISOUND_EQ_MAX_DB)
            String.format(Locale.US, "%.2f", db)
        }
        setPropSafe(DolbyConstants.PROP_MISOUND_EQ, formattedEq)

        val fx = ensureEffect(ignoreBackoff = force) ?: return false
        return try {
            val activeFx = if (fx.hasControl()) fx else (rebindHandle() ?: return false)
            val eqOk = applyEqInternal(activeFx, eqGainsTenths, force = force || activeFx !== fx)
            val enableOk = if (!activeFx.enabled || lastMusicMode != true || lastEnabled != true) {
                enableNative(activeFx).also { if (it) lastEnabled = true }
            } else {
                setIntParam(activeFx, DolbyConstants.MISOUND_PARAM_ENABLE, 1)
            }
            eqOk && enableOk
        } catch (t: Throwable) {
            Log.w(TAG, "setEqGains failed: ${t.message}")
            false
        }
    }

    @Synchronized
    fun onAudioServerDown() {
        audioEffect?.let { fx ->
            runCatching { fx.release() }
        }
        audioEffect = null
        releaseRetiredHandles()
        invalidateParamCache()
    }

    @Synchronized
    fun release() {
        desiredEnabled = false
        setPropSafe(DolbyConstants.PROP_MISOUND_DISABLE, "true")
        audioEffect?.let { fx ->
            runCatching {
                if (fx.hasControl()) {
                    setIntParam(fx, DolbyConstants.MISOUND_PARAM_3D_SURROUND_ENABLE, 0)
                    setIntParam(fx, DolbyConstants.MISOUND_PARAM_SURROUND_LEVEL, 0)
                    if (fx.enabled) {
                        fx.setEnabled(false)
                    }
                    setIntParam(fx, DolbyConstants.MISOUND_PARAM_ENABLE, 0)
                    setIntParam(fx, DolbyConstants.MISOUND_PARAM_MUSIC, 0)
                }
            }
            runCatching { fx.release() }
        }
        audioEffect = null
        releaseRetiredHandles()
        invalidateParamCache()
    }

    private fun parkHandle(fx: AudioEffect?) {
        if (fx != null) {
            retiredHandles.add(fx)
        }
    }

    private fun releaseRetiredHandles() {
        for (h in retiredHandles) {
            runCatching { h.release() }
        }
        retiredHandles.clear()
    }

    private fun applyEqInternal(fx: AudioEffect, eqGainsTenths: IntArray, force: Boolean): Boolean {
        val currentCache = lastEqDb ?: FloatArray(DolbyConstants.MISOUND_EQ_BAND_COUNT) { Float.NaN }
        var ok = true
        for (band in 0 until DolbyConstants.MISOUND_EQ_BAND_COUNT) {
            val tenths = eqGainsTenths.getOrElse(band) { 0 }
            val db = (tenths / 10f).coerceIn(DolbyConstants.MISOUND_EQ_MIN_DB, DolbyConstants.MISOUND_EQ_MAX_DB)
            val prev = currentCache[band]
            if (force || prev.isNaN() || abs(prev - db) > 0.005f) {
                if (setEqBandParam(fx, band, db)) {
                    currentCache[band] = db
                } else {
                    ok = false
                }
            }
        }
        lastEqDb = currentCache
        return ok
    }

    private fun ensureEffect(ignoreBackoff: Boolean = false): AudioEffect? {
        audioEffect?.let { existing ->
            val inControl = try {
                existing.hasControl()
            } catch (_: Throwable) {
                false
            }
            if (inControl) return existing

            return rebindHandle()
        }

        val now = SystemClock.elapsedRealtime()
        if (!ignoreBackoff && now - lastFailedCreateMs < CREATE_RETRY_BACKOFF_MS) {
            return null
        }
        return createHandle()
    }

    private fun createHandle(): AudioEffect? {
        val now = SystemClock.elapsedRealtime()
        var prio = basePriority
        var created: AudioEffect? = instantiate(prio)
        val first = created
        if (first != null && !safeHasControl(first)) {
            Log.w(TAG, "New MiSound handle has no control at priority $prio, escalating")
            parkHandle(first)
            prio = priority + ESCALATED_PRIORITY_DELTA
            basePriority = prio
            created = instantiate(prio)
        }
        val fx = created
        if (fx == null) {
            lastFailedCreateMs = now
            audioEffect = null
            return null
        }
        adopt(fx, prio)
        return fx
    }

    private fun rebindHandle(): AudioEffect? {
        val old = audioEffect
        if (old != null && safeHasControl(old)) {
            invalidateParamCache()
            return old
        }
        val nextPriority = currentPriority + 1
        if (old != null && nextPriority <= basePriority + MAX_PRIORITY_BUMP) {
            val fresh = instantiate(nextPriority)
            if (fresh != null) {
                if (safeHasControl(fresh)) {
                    adopt(fresh, nextPriority)
                    parkHandle(old)
                    Log.i(TAG, "MiSound handle rebound without mid-stream release (priority=$nextPriority)")
                    return fresh
                }
                parkHandle(fresh)
            }
        }
        parkHandle(old)
        audioEffect = null
        invalidateParamCache()
        currentPriority = basePriority
        return createHandle()
    }

    private fun instantiate(prio: Int): AudioEffect? = try {
        AudioEffect(
            AudioEffect.EFFECT_TYPE_NULL,
            DolbyConstants.EFFECT_UUID_MISOUND,
            prio,
            audioSession
        )
    } catch (t: Throwable) {
        Log.e(TAG, "Failed to instantiate MiSoundAudioEffect (priority=$prio)", t)
        null
    }

    private fun safeHasControl(fx: AudioEffect): Boolean = try {
        fx.hasControl()
    } catch (_: Throwable) {
        false
    }

    private fun adopt(fx: AudioEffect, prio: Int) {
        fx.setControlStatusListener { _, controlGranted ->
            var recover = false
            synchronized(this@MiSoundAudioEffect) {

                if (audioEffect === fx) {
                    if (controlGranted) {

                        Log.i(TAG, "MiSoundAudioEffect regained control from AudioFlinger")
                        invalidateParamCache()
                    } else {
                        Log.w(TAG, "MiSoundAudioEffect lost control from AudioFlinger")
                        lastEnabled = null
                    }
                    recover = desiredEnabled
                }
            }
            if (recover) onRecoveryNeeded?.invoke()
        }
        fx.setEnableStatusListener { _, enabled ->
            var recover = false
            synchronized(this@MiSoundAudioEffect) {
                if (audioEffect === fx && !enabled && desiredEnabled) {
                    Log.w(TAG, "MiSoundAudioEffect disabled externally")
                    lastEnabled = false
                    recover = true
                }
            }
            if (recover) onRecoveryNeeded?.invoke()
        }
        audioEffect = fx
        currentPriority = prio
        invalidateParamCache()
    }

    @Synchronized
    fun describeState(): String {
        val fx = audioEffect
        return try {
            val p25 = fx?.let { getIntParam(it, DolbyConstants.MISOUND_PARAM_ENABLE) }
            val p4 = fx?.let { getIntParam(it, DolbyConstants.MISOUND_PARAM_MUSIC) }
            "handle=${fx != null} control=${fx?.hasControl()} enabled=${fx?.enabled} " +
                "p25=$p25 p4=$p4 desired=$desiredEnabled lastEnabled=$lastEnabled prio=$currentPriority"
        } catch (t: Throwable) {
            "handle=${fx != null} (state query failed: ${t.message})"
        }
    }

    private fun safeEnabled(fx: AudioEffect): Boolean = try {
        fx.enabled
    } catch (_: Throwable) {
        false
    }

    private fun invalidateParamCache() {
        disabledByUs = false
        lastEnabled = null
        lastHeadsetType = null
        lastScenario = null
        lastMovieMode = null
        lastMusicMode = null
        lastSurround3d = null
        lastSurroundLevel = null
        lastVocalLevel = null
        lastEqDb = null
        lastFailedCreateMs = 0L
    }

    private fun setIntParam(fx: AudioEffect, paramId: Int, value: Int): Boolean {
        val status = fx.setParameter(int32ToLeBytes(paramId), int32ToLeBytes(value))
        if (status != AudioEffect.SUCCESS) {
            Log.w(TAG, "setIntParam($paramId, $value) failed status=$status")
            return false
        }
        return true
    }

    private fun getIntParam(fx: AudioEffect, paramId: Int): Int? = try {
        val out = IntArray(1)
        val count = fx.getParameter(paramId, out)
        if (count == 1) out[0] else null
    } catch (_: Throwable) {
        null
    }

    private fun setEqBandParam(fx: AudioEffect, band: Int, gainDb: Float): Boolean {
        if (band !in 0 until DolbyConstants.MISOUND_EQ_BAND_COUNT) return false
        val formatted = String.format(Locale.US, "%.2f", gainDb)
        val valueBytes = if (useFloatEqPayload) {
            float32ToLeBytes(gainDb)
        } else {

            "$formatted\u0000".toByteArray(Charsets.US_ASCII)
        }
        val status = fx.setParameter(
            intArrayOf(DolbyConstants.MISOUND_PARAM_EQ_LEVEL, band),
            valueBytes
        )
        if (status != AudioEffect.SUCCESS) {
            Log.w(TAG, "setEqBandParam(band=$band, db=$formatted) failed status=$status")
            return false
        }
        return true
    }

    private fun float32ToLeBytes(value: Float): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()

    private fun int32ToLeBytes(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte()
    )

    private fun setPropSafe(key: String, value: String) {
        try {
            if (SystemProperties.get(key, "") == value) return
            SystemProperties.set(key, value)
        } catch (t: Throwable) {
            Log.w(TAG, "setprop $key failed: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "MiSoundAudioEffect"
        private const val DEFAULT_HEADSET_TYPE = 0
        private const val CREATE_RETRY_BACKOFF_MS = 2_000L
        private const val STALE_HANDLE_IDLE_MS = 30_000L
        private const val ESCALATED_PRIORITY_DELTA = 1_000
        private const val MAX_PRIORITY_BUMP = 50
    }
}
