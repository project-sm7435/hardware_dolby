/*
 * Copyright (C) 2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.audio

internal class QcomEffectsController {

    data class ApplyResult(
        val bassActive: Boolean,
        val appliedBassStrength: Int,
        val virtActive: Boolean,
        val appliedVirtStrength: Int,
        val virtStateOk: Boolean,
    )

    fun isVirtHealthy(expectedStrength: Int): Boolean = true

    fun apply(bassStrength: Int, virtStrength: Int, force: Boolean = false): ApplyResult =
        ApplyResult(
            bassActive = false,
            appliedBassStrength = 0,
            virtActive = false,
            appliedVirtStrength = 0,
            virtStateOk = true,
        )

    fun disableAll(releaseHandles: Boolean = false) {
    }

    fun invalidateCache() {
    }

    fun release() {
    }
}
