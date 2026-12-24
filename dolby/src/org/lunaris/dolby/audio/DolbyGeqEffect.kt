/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

import android.media.audiofx.DynamicsProcessing
import android.util.Log

class DolbyGeqEffect(
    private val priority: Int = 100,
    private val audioSession: Int = 0
) {
    private var effect: DynamicsProcessing? = null
    private var lastGains: IntArray? = null
    private var active: Boolean = false

    @Synchronized
    fun applyGains(gainsTenthsDb: IntArray): Boolean {
        if (gainsTenthsDb.size != BAND_COUNT) return false
        val allFlat = gainsTenthsDb.all { it == 0 }
        if (allFlat) {
            runCatching { effect?.enabled = false }
            active = false
            lastGains = IntArray(BAND_COUNT)
            return true
        }
        return applyInternal(gainsTenthsDb, allowRetry = true)
    }

    private fun applyInternal(gainsTenthsDb: IntArray, allowRetry: Boolean): Boolean {
        return try {
            val dp = ensureEffect() ?: return false
            val prev = lastGains
            for (i in 0 until BAND_COUNT) {
                val g = gainsTenthsDb[i].coerceIn(-150, 150)
                if (prev == null || prev[i] != g) {
                    val band = DynamicsProcessing.EqBand(true, BAND_CUTOFFS[i], g / 10f)
                    dp.setPostEqBandAllChannelsTo(i, band)
                }
            }
            if (!dp.enabled) {
                dp.enabled = true
            }
            active = dp.enabled
            lastGains = gainsTenthsDb.copyOf()
            active
        } catch (t: Throwable) {
            Log.w(TAG, "DynamicsProcessing apply failed: ${t.message}")
            effect = null
            lastGains = null
            active = false
            if (allowRetry) applyInternal(gainsTenthsDb, allowRetry = false) else false
        }
    }

    private fun ensureEffect(): DynamicsProcessing? {
        effect?.let { existing ->
            val ok = runCatching { existing.hasControl() }.getOrDefault(false)
            if (ok) return existing
            effect = null
            lastGains = null
        }
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            CHANNEL_COUNT,
            false,
            0,
            false,
            0,
            true,
            BAND_COUNT,
            true
        ).build()
        val dp = DynamicsProcessing(priority, audioSession, config)
        val postEq = DynamicsProcessing.Eq(true, true, BAND_COUNT)
        for (i in 0 until BAND_COUNT) {
            postEq.setBand(i, DynamicsProcessing.EqBand(true, BAND_CUTOFFS[i], 0f))
        }
        dp.setPostEqAllChannelsTo(postEq)
        val limiter = DynamicsProcessing.Limiter(
            true,
            true,
            0,
            1.0f,
            60.0f,
            10.0f,
            -0.3f,
            0.0f
        )
        dp.setLimiterAllChannelsTo(limiter)
        effect = dp
        lastGains = null
        return dp
    }

    @Synchronized
    fun disable() {
        runCatching { effect?.enabled = false }
        active = false
    }

    @Synchronized
    fun onAudioServerDown() {
        effect = null
        lastGains = null
        active = false
    }

    @Synchronized
    fun isHealthyFor(expected: IntArray): Boolean {
        val allFlat = expected.all { it == 0 }
        if (allFlat) return !active
        val dp = effect ?: return false
        val prev = lastGains ?: return false
        val running = runCatching { dp.hasControl() && dp.enabled }.getOrDefault(false)
        return running && prev.contentEquals(expected)
    }

    companion object {
        private const val TAG = "DolbyGeqEffect"
        private const val CHANNEL_COUNT = 2
        private const val BAND_COUNT = 20

        private val BAND_CUTOFFS = floatArrayOf(
            81f, 182f, 277f, 392f, 555f, 744f, 933f, 1164f, 1489f, 1949f,
            2598f, 3354f, 4193f, 5220f, 6436f, 8008f, 10062f, 12494f, 16528f, 20000f
        )
    }
}
