/*
 * Copyright (C) 2024-2026 ZetyaWyn [Flying Squirrel]
 * SPDX-License-Identifier: Apache-2.0
 */

@file:Suppress("DEPRECATION")

package org.lunaris.dolby.audio

import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.Virtualizer
import android.os.SystemClock
import org.lunaris.dolby.DolbyConstants

/**
 * Manages Qualcomm's native audio_effects.xml proxy effects on global session 0:
 * - BassBoost proxy (14804144-a5ee-4d24-aa88-0002a5d5c51b -> libqcbassboost.so + offload_bundle)
 * - Virtualizer proxy (d3467faa-acc7-4d34-acaf-0002a5d5c51b -> libqcvirt.so + offload_bundle)
 *
 * Paired with Dolby DAP (libhwdap.so) in DolbyRepository for real QCOM DSP sub-bass weight and
 * hardware-offload-compatible spatial widening, with automatic deduplication (zero track-skip pop),
 * seamless handle swapping (never tearing down the session-0 offload proxy mid-stream), and
 * graceful fallback to pure Dolby GEQ if the proxy is unavailable.
 */
internal class QcomEffectsController {

    data class ApplyResult(
        val bassActive: Boolean,
        val appliedBassStrength: Int,
        val virtActive: Boolean,
        val appliedVirtStrength: Int,
        val virtStateOk: Boolean = true,
    )

    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null

    private var bassBasePriority = EFFECT_PRIORITY
    private var bassCurrentPriority = EFFECT_PRIORITY
    private var virtBasePriority = EFFECT_PRIORITY
    private var virtCurrentPriority = EFFECT_PRIORITY

    private var lastBassEnabled: Boolean? = null
    private var lastBassStrength: Int? = null
    private var lastVirtEnabled: Boolean? = null
    private var lastVirtStrength: Int? = null

    private var virtOffConfirmed = true

    private var nextBassRetryMs = 0L
    private var nextVirtRetryMs = 0L

    @Synchronized
    fun invalidateCache() {
        lastBassEnabled = null
        lastBassStrength = null
        lastVirtEnabled = null
        lastVirtStrength = null
    }

    @Synchronized
    fun apply(bassStrength: Int, virtStrength: Int, force: Boolean = false): ApplyResult {
        val targetBass = bassStrength.coerceIn(0, 1000)
        val targetVirt = virtStrength.coerceIn(0, 1000)

        val appliedBass = applyBassBoost(targetBass, force)
        val appliedVirt = applyVirtualizer(targetVirt, force)

        return ApplyResult(
            bassActive = appliedBass > 0,
            appliedBassStrength = appliedBass,
            virtActive = appliedVirt > 0,
            appliedVirtStrength = appliedVirt,
            virtStateOk = virtOffConfirmed,
        )
    }

    @Synchronized
    fun disableAll(releaseHandles: Boolean = false) {
        try {
            bassBoost?.let { bb ->
                if (lastBassEnabled != false || releaseHandles) {
                    try {
                        val ctrl = if (safeHasControl(bb)) bb else if (!releaseHandles) rebindBassBoost() else null
                        if (ctrl != null && safeHasControl(ctrl)) {
                            ctrl.setStrength(0)
                            if (ctrl.enabled) ctrl.enabled = false
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (releaseHandles) {
                    runCatching { bassBoost?.release() }
                    bassBoost = null
                }
            }
        } catch (_: Throwable) {
            if (releaseHandles) bassBoost = null
        }

        try {
            virtualizer?.let { virt ->
                if (lastVirtEnabled != false || releaseHandles) {
                    try {
                        val ctrl = if (safeHasControl(virt)) virt else if (!releaseHandles) rebindVirtualizer() else null
                        if (ctrl != null && safeHasControl(ctrl)) {
                            ctrl.setStrength(0)
                            if (ctrl.enabled) ctrl.enabled = false
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (releaseHandles) {
                    runCatching { virtualizer?.release() }
                    virtualizer = null
                }
            }
        } catch (_: Throwable) {
            if (releaseHandles) virtualizer = null
        }

        if (releaseHandles) {
            invalidateCache()
        } else {
            lastBassEnabled = false
            lastBassStrength = 0
            lastVirtEnabled = false
            lastVirtStrength = 0
        }
    }

    private fun applyBassBoost(strength: Int, force: Boolean): Int {
        if (strength <= 0) {
            val bb = bassBoost
            if (bb != null && (force || lastBassEnabled != false)) {
                try {
                    val ctrl = if (safeHasControl(bb)) bb else rebindBassBoost()
                    if (ctrl != null && safeHasControl(ctrl)) {
                        ctrl.setStrength(0)
                        if (ctrl.enabled) ctrl.enabled = false
                    }
                } catch (t: Throwable) {
                    DolbyConstants.dlog(TAG, "QCOM BassBoost disable failed: ${t.message}")
                }
            }
            lastBassEnabled = false
            lastBassStrength = 0
            return 0
        }

        val currentEnabled = try {
            bassBoost?.enabled == true
        } catch (_: Throwable) {
            false
        }

        if (!force && lastBassEnabled == true && lastBassStrength == strength && currentEnabled && isBassReady()) {
            return strength
        }

        val bb = obtainBassBoost() ?: return 0
        return try {
            val active = if (safeHasControl(bb)) bb else (rebindBassBoost() ?: return 0)
            if (!safeHasControl(active)) return 0
            if (force || !active.enabled || lastBassStrength != strength) {
                active.setStrength(strength.toShort())
            }
            if (!active.enabled) {
                active.enabled = true
            }
            lastBassEnabled = true
            lastBassStrength = strength
            strength
        } catch (t: Throwable) {
            DolbyConstants.dlog(TAG, "QCOM BassBoost apply failed, attempting seamless rebind: ${t.message}")
            val rebound = rebindBassBoost() ?: return 0
            try {
                if (!safeHasControl(rebound)) return 0
                rebound.setStrength(strength.toShort())
                if (!rebound.enabled) rebound.enabled = true
                lastBassEnabled = true
                lastBassStrength = strength
                strength
            } catch (t2: Throwable) {
                DolbyConstants.dlog(TAG, "QCOM BassBoost retry failed: ${t2.message}")
                lastBassEnabled = null
                lastBassStrength = null
                0
            }
        }
    }

    private fun applyVirtualizer(strength: Int, force: Boolean): Int {
        if (strength <= 0) {
            var offOk = true
            val virt = virtualizer
            if (virt != null && (force || lastVirtEnabled != false)) {
                offOk = try {
                    val ctrl = if (safeHasControl(virt)) virt else rebindVirtualizer()
                    if (ctrl != null && safeHasControl(ctrl)) {
                        ctrl.setStrength(0)
                        val st = ctrl.setEnabled(false)
                        st == AudioEffect.SUCCESS || !ctrl.enabled
                    } else {
                        false
                    }
                } catch (t: Throwable) {
                    DolbyConstants.dlog(TAG, "QCOM Virtualizer disable failed: ${t.message}")
                    false
                }
            }
            virtOffConfirmed = offOk
            lastVirtEnabled = if (offOk) false else null
            lastVirtStrength = if (offOk) 0 else null
            return 0
        }
        virtOffConfirmed = true

        val currentEnabled = try {
            virtualizer?.enabled == true
        } catch (_: Throwable) {
            false
        }

        if (!force && lastVirtEnabled == true && lastVirtStrength == strength && currentEnabled && isVirtReady()) {
            return strength
        }

        val virt = obtainVirtualizer() ?: return 0
        return try {
            val active = if (safeHasControl(virt)) virt else (rebindVirtualizer() ?: return 0)
            if (!safeHasControl(active)) return 0
            if (force || !active.enabled || lastVirtStrength != strength) {
                active.setStrength(strength.toShort())
            }
            if (!active.enabled) {
                val st = active.setEnabled(true)
                if (st != AudioEffect.SUCCESS) {
                    throw IllegalStateException("Virtualizer setEnabled(true) status=$st")
                }
            }
            lastVirtEnabled = true
            lastVirtStrength = strength
            strength
        } catch (t: Throwable) {
            DolbyConstants.dlog(TAG, "QCOM Virtualizer apply failed, attempting seamless rebind: ${t.message}")
            val rebound = rebindVirtualizer() ?: return 0
            try {
                if (!safeHasControl(rebound)) return 0
                rebound.setStrength(strength.toShort())
                if (!rebound.enabled) {
                    val st = rebound.setEnabled(true)
                    if (st != AudioEffect.SUCCESS) {
                        throw IllegalStateException("Virtualizer retry setEnabled(true) status=$st")
                    }
                }
                lastVirtEnabled = true
                lastVirtStrength = strength
                strength
            } catch (t2: Throwable) {
                DolbyConstants.dlog(TAG, "QCOM Virtualizer retry failed: ${t2.message}")
                lastVirtEnabled = null
                lastVirtStrength = null
                0
            }
        }
    }

    private fun safeHasControl(fx: AudioEffect): Boolean = try {
        fx.hasControl()
    } catch (_: Throwable) {
        false
    }

    private fun isBassReady(): Boolean = bassBoost?.let { safeHasControl(it) } == true

    private fun isVirtReady(): Boolean = virtualizer?.let { safeHasControl(it) } == true

    private fun obtainBassBoost(): BassBoost? {
        bassBoost?.let { existing ->
            if (safeHasControl(existing)) return existing
            return rebindBassBoost()
        }
        val now = SystemClock.elapsedRealtime()
        if (now < nextBassRetryMs) return null
        return createBassBoost(bassBasePriority, now)
    }

    private fun createBassBoost(prio: Int, now: Long): BassBoost? = try {
        var effectivePrio = prio
        var created = BassBoost(effectivePrio, 0)
        if (!safeHasControl(created)) {
            DolbyConstants.dlog(TAG, "QCOM BassBoost has no control at prio=$effectivePrio, escalating")
            runCatching { created.release() }
            effectivePrio = EFFECT_PRIORITY + ESCALATED_PRIORITY_DELTA
            bassBasePriority = effectivePrio
            created = BassBoost(effectivePrio, 0)
        }
        if (!created.strengthSupported) {
            runCatching { created.release() }
            nextBassRetryMs = now + RETRY_BACKOFF_MS
            null
        } else {
            bassBoost = created
            bassCurrentPriority = effectivePrio
            lastBassEnabled = null
            lastBassStrength = null
            created
        }
    } catch (t: Throwable) {
        DolbyConstants.dlog(TAG, "Failed to create QCOM BassBoost: ${t.message}")
        nextBassRetryMs = now + RETRY_BACKOFF_MS
        null
    }

    /**
     * Replaces the BassBoost handle without dropping the last session-0 reference mid-stream:
     * creates the replacement at a higher priority first, then releases the old handle.
     */
    private fun rebindBassBoost(): BassBoost? {
        val old = bassBoost
        val now = SystemClock.elapsedRealtime()
        if (old != null) {
            val nextPriority = bassCurrentPriority + 1
            if (nextPriority <= bassBasePriority + MAX_PRIORITY_BUMP) {
                val fresh = try {
                    BassBoost(nextPriority, 0)
                } catch (t: Throwable) {
                    DolbyConstants.dlog(TAG, "Seamless BassBoost rebind failed (prio=$nextPriority): ${t.message}")
                    null
                }
                if (fresh != null) {
                    if (safeHasControl(fresh) && fresh.strengthSupported) {
                        bassBoost = fresh
                        bassCurrentPriority = nextPriority
                        lastBassEnabled = null
                        lastBassStrength = null
                        runCatching { old.release() }
                        DolbyConstants.dlog(TAG, "QCOM BassBoost rebound seamlessly (prio=$nextPriority)")
                        return fresh
                    }
                    runCatching { fresh.release() }
                }
            }
            if (safeHasControl(old)) return old
        }
        dropBassBoost()
        bassCurrentPriority = bassBasePriority
        return createBassBoost(bassBasePriority, now)
    }

    private fun obtainVirtualizer(): Virtualizer? {
        virtualizer?.let { existing ->
            if (safeHasControl(existing)) return existing
            return rebindVirtualizer()
        }
        val now = SystemClock.elapsedRealtime()
        if (now < nextVirtRetryMs) return null
        return createVirtualizer(virtBasePriority, now)
    }

    private fun createVirtualizer(prio: Int, now: Long): Virtualizer? = try {
        var effectivePrio = prio
        var created = Virtualizer(effectivePrio, 0)
        if (!safeHasControl(created)) {
            DolbyConstants.dlog(TAG, "QCOM Virtualizer has no control at prio=$effectivePrio, escalating")
            runCatching { created.release() }
            effectivePrio = EFFECT_PRIORITY + ESCALATED_PRIORITY_DELTA
            virtBasePriority = effectivePrio
            created = Virtualizer(effectivePrio, 0)
        }
        if (!created.strengthSupported) {
            runCatching { created.release() }
            nextVirtRetryMs = now + RETRY_BACKOFF_MS
            null
        } else {
            virtualizer = created
            virtCurrentPriority = effectivePrio
            lastVirtEnabled = null
            lastVirtStrength = null
            created
        }
    } catch (t: Throwable) {
        DolbyConstants.dlog(TAG, "Failed to create QCOM Virtualizer: ${t.message}")
        nextVirtRetryMs = now + RETRY_BACKOFF_MS
        null
    }

    /**
     * Replaces the Virtualizer handle without dropping the last session-0 reference mid-stream:
     * creates the replacement at a higher priority first, then releases the old handle.
     */
    private fun rebindVirtualizer(): Virtualizer? {
        val old = virtualizer
        val now = SystemClock.elapsedRealtime()
        if (old != null) {
            val nextPriority = virtCurrentPriority + 1
            if (nextPriority <= virtBasePriority + MAX_PRIORITY_BUMP) {
                val fresh = try {
                    Virtualizer(nextPriority, 0)
                } catch (t: Throwable) {
                    DolbyConstants.dlog(TAG, "Seamless Virtualizer rebind failed (prio=$nextPriority): ${t.message}")
                    null
                }
                if (fresh != null) {
                    if (safeHasControl(fresh) && fresh.strengthSupported) {
                        virtualizer = fresh
                        virtCurrentPriority = nextPriority
                        lastVirtEnabled = null
                        lastVirtStrength = null
                        runCatching { old.release() }
                        DolbyConstants.dlog(TAG, "QCOM Virtualizer rebound seamlessly (prio=$nextPriority)")
                        return fresh
                    }
                    runCatching { fresh.release() }
                }
            }
            if (safeHasControl(old)) return old
        }
        dropVirtualizer()
        virtCurrentPriority = virtBasePriority
        return createVirtualizer(virtBasePriority, now)
    }

    private fun dropBassBoost() {
        runCatching { bassBoost?.release() }
        bassBoost = null
        lastBassEnabled = null
        lastBassStrength = null
    }

    private fun dropVirtualizer() {
        runCatching { virtualizer?.release() }
        virtualizer = null
        lastVirtEnabled = null
        lastVirtStrength = null
    }

    companion object {
        private const val TAG = "QcomEffects"
        private const val EFFECT_PRIORITY = 100
        private const val RETRY_BACKOFF_MS = 2_000L
        private const val ESCALATED_PRIORITY_DELTA = 1_000
        private const val MAX_PRIORITY_BUMP = 50
    }
}