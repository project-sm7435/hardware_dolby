/*
 * Copyright (C) 2024-2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

/**
 * Pure-Dolby DAP no-op controller for QCOM proxy effects (libqcbassboost.so / libqcvirt.so).
 *
 * On garnet (sm7435), libqcbassboost.so fails on every 40 ms PCM_FLOAT/deep_buffer frame
 * (qcbassboost.c:716: Assertion fail: BASSBOOST_SUCCESS == status), causing next-song audio
 * dropouts, crackling, and Bluetooth A2DP stuttering. Bypassing the broken QCOM proxies lets
 * ViperEffectModel + Dolby DAP (libhwdap.so GEQ, Bass Enhancer, Virtualizer, Stereo Widening)
 * handle 100% of ViPER bass, clarity, dynamic, and 3D Stereo tuning cleanly, matching upstream.
 */
internal class QcomEffectsController {

    data class ApplyResult(
        val bassActive: Boolean,
        val appliedBassStrength: Int,
        val virtActive: Boolean,
        val appliedVirtStrength: Int,
        val virtStateOk: Boolean = true,
    )

    fun invalidateCache() = Unit

    fun apply(
        @Suppress("UNUSED_PARAMETER") bassStrength: Int,
        @Suppress("UNUSED_PARAMETER") virtStrength: Int,
        @Suppress("UNUSED_PARAMETER") force: Boolean = false,
    ): ApplyResult = ApplyResult(
        bassActive = false,
        appliedBassStrength = 0,
        virtActive = false,
        appliedVirtStrength = 0,
        virtStateOk = true,
    )

    fun disableAll(@Suppress("UNUSED_PARAMETER") releaseHandles: Boolean = false) = Unit
}
