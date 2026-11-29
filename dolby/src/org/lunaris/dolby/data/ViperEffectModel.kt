/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Pure-Kotlin ViPER effects kit for single-driver Dolby Atmos (libhwdap.so or libswdap.so).
 *
 * Ports the exact filter topologies from ViPERFX_RE-rewrite-continued:
 * - ViPERBass.cpp (Natural Q=0.53 LPF, Pure Bass+ phase-aligned LPF)
 * - Subwoofer.cpp (44 Hz + 80 Hz dual-peak + 200 Hz LPF)
 * - DynamicBass.cpp + PolesFilter.cpp (4-pole 160 Hz/8000 Hz crossover + 55 Hz resonant LPF)
 * - ViPERClarity.cpp + SpectrumExtend.cpp (7600 Hz HPF / 18 kHz LPF air exciter)
 * - SpeakerCorrection.cpp (80 Hz HPF + 13.5 kHz LPF + 420 Hz BPF)
 * - PassFilter.cpp (10 Hz HPF + 3rd-order 18 kHz Butterworth LPF output conditioning)
 */
internal object ViperEffectModel {

    private const val FS = 48000.0
    const val MAX_GAIN = 150 // Dolby GEQ limit: +-15.0 dB (0.1 dB steps)

    /** Bass slider 100% maps to this ViPER "bass factor". */
    const val MAX_BASS_FACTOR = 3.0

    /** Treble slider 100% maps to this ViPER clarity gain. */
    const val MAX_CLARITY_GAIN = 1.5

    /** ViPERBass default crossover ("speaker") frequency. */
    const val BASS_CUTOFF_HZ = 60.0

    const val BASS_NATURAL = 0
    const val BASS_PURE = 1
    const val BASS_SUBWOOFER = 2
    const val BASS_DYNAMIC = 3

    const val CLARITY_NATURAL = 0
    const val CLARITY_OZONE = 1
    const val CLARITY_XHIFI = 2

    private class Cx(val re: Double, val im: Double) {
        operator fun plus(o: Cx) = Cx(re + o.re, im + o.im)
        operator fun minus(o: Cx) = Cx(re - o.re, im - o.im)
        operator fun times(o: Cx) = Cx(re * o.re - im * o.im, re * o.im + im * o.re)
        operator fun times(k: Double) = Cx(re * k, im * k)
        operator fun div(o: Cx): Cx {
            val d = o.re * o.re + o.im * o.im
            return Cx((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d)
        }
        fun abs() = sqrt(re * re + im * im)
    }

    private class Biquad(
        val b0: Double, val b1: Double, val b2: Double,
        val a0: Double, val a1: Double, val a2: Double
    ) {
        fun at(f: Double): Cx {
            val w = 2.0 * PI * f / FS
            val z1 = Cx(cos(w), -sin(w))
            val z2 = z1 * z1
            val num = Cx(b0, 0.0) + z1 * b1 + z2 * b2
            val den = Cx(a0, 0.0) + z1 * a1 + z2 * a2
            return num / den
        }
    }

    private fun lowPass(fc: Double, q: Double): Biquad {
        val w = 2.0 * PI * fc / FS
        val c = cos(w)
        val alpha = sin(w) / (2.0 * q)
        return Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + alpha, -2 * c, 1 - alpha)
    }

    private fun peak(gainDb: Double, fc: Double, bwOct: Double): Biquad {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * fc / FS
        val s = sin(w)
        val c = cos(w)
        val alpha = s * sinh(ln(2.0) / 2.0 * bwOct * w / s)
        return Biquad(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a)
    }

    private fun highShelf(gainDb: Double, fc: Double): Biquad {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * fc / FS
        val c = cos(w)
        val t = sin(w) * sqrt(2.0 * a)
        return Biquad(
            a * ((a + 1) + (a - 1) * c + t),
            -2 * a * ((a - 1) + (a + 1) * c),
            a * ((a + 1) + (a - 1) * c - t),
            (a + 1) - (a - 1) * c + t,
            2 * ((a - 1) - (a + 1) * c),
            (a + 1) - (a - 1) * c - t
        )
    }

    private fun highPass(fc: Double, q: Double): Biquad {
        val w = 2.0 * PI * fc / FS
        val c = cos(w)
        val alpha = sin(w) / (2.0 * q)
        return Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha)
    }

    private fun bandPass(fc: Double, q: Double): Biquad {
        val w = 2.0 * PI * fc / FS
        val s = sin(w)
        val alpha = s / (2.0 * q)
        return Biquad(s / 2, 0.0, -s / 2, 1 + alpha, -2 * cos(w), 1 - alpha)
    }

    private class Iir1(val b0: Double, val b1: Double, val a1: Double) {
        fun at(f: Double): Cx {
            val z1 = zInv(f, 1)
            return (Cx(b0, 0.0) + z1 * b1) / (Cx(1.0, 0.0) - z1 * a1)
        }
    }

    private fun iirLp(fc: Double): Iir1 {
        val t = tan(PI * fc / FS)
        return Iir1(t / (1 + t), t / (1 + t), (1 - t) / (1 + t))
    }

    private fun iirHp(fc: Double): Iir1 {
        val t = tan(PI * fc / FS)
        val b0 = 1.0 / (1 + t)
        return Iir1(b0, -b0, (1 - t) / (1 + t))
    }

    private fun zInv(f: Double, n: Int): Cx {
        val w = 2.0 * PI * f / FS * n
        return Cx(cos(w), -sin(w))
    }

    private fun cube(c: Cx): Cx = c * c * c

    private fun toDb(m: Double): Double = if (m <= 1e-9) -60.0 else 20.0 * log10(m)

    /** Smooth log-frequency Gaussian bell (always >= 0, zero phase cancellation). */
    private fun logBell(f: Double, centerHz: Double, widthOct: Double): Double {
        val dist = log2(f / centerHz) / widthOct
        return exp(-0.5 * dist * dist)
    }

    /** Smooth low-shelf transition (1.0 below cutoffHz, rolls smoothly toward 0.0 above). */
    private fun lowShelfWeight(f: Double, cutoffHz: Double, slope: Double = 2.2): Double {
        val ratio = (f / cutoffHz).pow(slope)
        return 1.0 / (1.0 + ratio)
    }

    /** Magnitude response |H_LP(f)| of a 2nd-order low-pass biquad (zero phase cancellation). */
    private fun lowPassMagnitude(f: Double, cutoffHz: Double, q: Double = 0.707): Double {
        return lowPass(cutoffHz, q).at(f).abs()
    }

    /**
     * Exact 4-pole cascaded one-pole low-pass magnitude response from PolesFilter.cpp:
     * H(f) = (a / (1 - (1 - a) * z^-1))^4 where a = fc * pi / Fs.
     */
    private fun polesFilterLowMag(f: Double, cutoffHz: Double): Double {
        val a = (cutoffHz * PI / FS).coerceIn(0.0001, 0.99)
        val z1 = zInv(f, 1)
        val onePole = Cx(a, 0.0) / (Cx(1.0, 0.0) - z1 * (1.0 - a))
        val m = onePole.abs()
        return m * m * m * m
    }

    /**
     * PassFilter.cpp output conditioning (10 Hz 1st-order HPF + 18 kHz 3rd-order Butterworth LPF).
     * Gently tames harsh ultrasonic hiss above 18 kHz when heavy ViPER processing is active.
     */
    private fun passFilterDb(f: Double): Double {
        val hp = iirHp(10.0).at(f).abs()
        val lpOrder3 = 1.0 / sqrt(1.0 + (f / 18000.0).pow(6.0))
        return toDb(hp * lpOrder3).coerceIn(-6.0, 0.0)
    }

    /**
     * Exact ViPERFX_RE-rewrite-continued bass & dynamic filter responses mapped to Dolby's 20-band GEQ:
     * - BASS_NATURAL (0): ViPERBass.cpp NATURAL_BASS — `x + bassFactor * BiquadLP(fc, Q=0.53)`
     * - BASS_PURE (1): ViPERBass.cpp PURE_BASS_PLUS — Polyphase-aligned in-phase `BiquadLP(fc, Q=0.53)`
     * - BASS_SUBWOOFER (2): Subwoofer.cpp — 44 Hz peak (bw=0.75) + 80 Hz peak (bw=0.20) + 380 Hz LPF (Q=0.6)
     * - BASS_DYNAMIC (3): DynamicBass.cpp + PolesFilter.cpp — 55 Hz resonant LPF (Q = qPeak/666 + 0.5)
     *   combined with 4-pole 160 Hz / 8000 Hz (X) and 40 Hz / 80 Hz (Y) crossover bands.
     */
    fun bassGains(
        curve: Int,
        level: Int,
        freqs: List<Int>,
        cutoffHz: Double = BASS_CUTOFF_HZ,
    ): IntArray {
        if (level <= 0) return IntArray(freqs.size)
        val mix = level.coerceIn(0, 100) / 100.0
        val clampedCurve = curve.coerceIn(0, 3)
        val fc = cutoffHz.coerceIn(15.0, 150.0)
        val bassFactor = mix * MAX_BASS_FACTOR

        val naturalLp = if (clampedCurve == BASS_NATURAL || clampedCurve == BASS_PURE) {
            lowPass(fc, 0.53)
        } else {
            null
        }

        val subRatio = (fc / BASS_CUTOFF_HZ).pow(0.45)
        val subGainLin = 1.0 + mix * (MAX_BASS_FACTOR * 2.5 - 1.0)
        val subPeak1 = if (clampedCurve == BASS_SUBWOOFER) {
            peak(20.0 * log10(subGainLin), 44.0 * subRatio, 0.75)
        } else {
            null
        }
        val subPeak2 = if (clampedCurve == BASS_SUBWOOFER) {
            val lowerDb = mix * (20.0 * log10((subGainLin / 8.0).coerceAtLeast(0.125)))
            peak(lowerDb, 80.0 * subRatio, 0.20)
        } else {
            null
        }
        val subLp = if (clampedCurve == BASS_SUBWOOFER) {
            lowPass((380.0 * subRatio).coerceIn(220.0, 560.0), 0.6)
        } else {
            null
        }

        val dynResLp = if (clampedCurve == BASS_DYNAMIC) {
            val dynBassGain = 1.0 + mix * 8.0
            val qPeak = (((dynBassGain - 1.0) / 20.0) * 1600.0).coerceIn(0.0, 1600.0)
            lowPass(55.0, qPeak / 666.0 + 0.5)
        } else {
            null
        }

        return IntArray(freqs.size) { i ->
            val f = freqs[i].toDouble()
            val gainDb = when (clampedCurve) {
                BASS_NATURAL -> {
                    val h = Cx(1.0, 0.0) + naturalLp!!.at(f) * bassFactor
                    toDb(h.abs())
                }
                BASS_PURE -> {
                    val mag = 1.0 + bassFactor * naturalLp!!.at(f).abs()
                    toDb(mag)
                }
                BASS_DYNAMIC -> {
                    val res55 = dynResLp!!.at(f).abs()
                    val xLow = polesFilterLowMag(f, 160.0)
                    val ySub = polesFilterLowMag(f, 40.0)
                    val yMid = (polesFilterLowMag(f, 80.0) - ySub).coerceAtLeast(0.0)
                    val xHigh = (1.0 - polesFilterLowMag(f, 8000.0)).coerceAtLeast(0.0)
                    val mag = 1.0 + mix * (
                        1.35 * res55 +
                            0.95 * xLow * (0.5 * ySub + 1.0 * yMid + 0.35) +
                            0.18 * xHigh
                    )
                    toDb(mag)
                }
                else -> {
                    val delta = (subPeak1!!.at(f) * subPeak2!!.at(f)) - Cx(1.0, 0.0)
                    val h = Cx(1.0, 0.0) + subLp!!.at(f) * delta * 1.2
                    toDb(h.abs())
                }
            }
            (gainDb * 10.0).roundToInt().coerceIn(-MAX_GAIN, MAX_GAIN)
        }
    }

    /** SpeakerCorrection.cpp: 80 Hz HPF + 13.5 kHz LPF + 420 Hz BPF (Q=3.88). */
    fun speakerCorrectionGains(level: Int, freqs: List<Int>): IntArray {
        if (level <= 0) return IntArray(freqs.size)
        val scale = level / 100.0
        val hp = highPass(80.0, 1.0)
        val lp = lowPass(13500.0, 1.0)
        val bp = bandPass(420.0, 3.88)
        return IntArray(freqs.size) {
            val f = freqs[it].toDouble()
            val h = hp.at(f) * lp.at(f) * (Cx(1.0, 0.0) + bp.at(f))
            (toDb(h.abs()) * scale * 10.0).roundToInt().coerceIn(-MAX_GAIN, MAX_GAIN)
        }
    }

    /**
     * ViPERClarity.cpp (Natural / OZone+ / XHiFi) + SpectrumExtend.cpp (7600 Hz HPF / 18 kHz LPF air lift).
     */
    fun clarityGains(mode: Int, level: Int, freqs: List<Int>): IntArray {
        if (level <= 0) return IntArray(freqs.size)
        val mix = level.coerceIn(0, 100) / 100.0
        val gain = mix * MAX_CLARITY_GAIN
        val specHp = highPass(7600.0, 0.717)
        val specLp = lowPass(18000.0, 0.717)

        val db = when (mode) {
            CLARITY_OZONE -> {
                val shelf = highShelf(20.0 * log10(1.0 + gain), 8250.0)
                DoubleArray(freqs.size) {
                    val f = freqs[it].toDouble()
                    val air = 1.8 * mix * specHp.at(f).abs() * specLp.at(f).abs()
                    toDb(shelf.at(f).abs()) + air
                }
            }
            CLARITY_XHIFI -> {
                val g = 1.0 + gain
                val lp = iirLp(120.0)
                val hpLow = iirHp(120.0)
                val hpHigh = iirHp(1200.0)
                val lpHigh = iirLp(1200.0)
                val delayBp = (FS / 400.0).toInt()
                val delayLp = (FS / 200.0).toInt()
                DoubleArray(freqs.size) {
                    val f = freqs[it].toDouble()
                    val low = lp.at(f) * zInv(f, delayLp)
                    val band = cube(hpLow.at(f)) * cube(lpHigh.at(f)) * zInv(f, delayBp)
                    val high = cube(hpHigh.at(f))
                    val withGain = low + band * g + high * (1.2 * g)
                    val flat = low + band + high * 1.2
                    val air = 1.5 * mix * specHp.at(f).abs() * specLp.at(f).abs()
                    toDb(withGain.abs() / flat.abs()) + air
                }
            }
            else -> {
                val smooth = iirLp(FS / 2.0 - 1000.0)
                DoubleArray(freqs.size) {
                    val f = freqs[it].toDouble()
                    val sharpen = Cx(1.0, 0.0) + (Cx(1.0, 0.0) - zInv(f, 1)) * gain
                    val air = 1.5 * mix * specHp.at(f).abs() * specLp.at(f).abs()
                    toDb((sharpen * smooth.at(f)).abs()) + air
                }
            }
        }
        return IntArray(db.size) { (db[it] * 10.0).roundToInt().coerceIn(-MAX_GAIN, MAX_GAIN) }
    }

    /**
     * 3D Stereo / Surround spatial contour (paired with Dolby Virtualizer + STEREO_WIDENING_AMOUNT).
     */
    fun surroundGains(widening: Int, depth: Int, freqs: List<Int>): IntArray {
        val w = widening.coerceIn(0, 100) / 100.0
        val d = depth.coerceIn(0, 100) / 100.0
        if (w <= 0.0 && d <= 0.0) return IntArray(freqs.size)
        return IntArray(freqs.size) { i ->
            val f = freqs[i].toDouble()
            val wideAir = 5.0 * w * (1.0 - lowShelfWeight(f, 4200.0, slope = 2.0))
            val wideCenter = -2.2 * w * logBell(f, 950.0, 0.75)

            val depthRoomLow = 5.2 * d * logBell(f, 110.0, 0.95)
            val depthStageRecess = -4.8 * d * logBell(f, 2400.0, 0.75)
            val depthHallAir = 5.0 * d * logBell(f, 10500.0, 0.85)

            val totalDb = wideAir + wideCenter + depthRoomLow + depthStageRecess + depthHallAir
            (totalDb * 10.0).roundToInt().coerceIn(-MAX_GAIN, MAX_GAIN)
        }
    }

    /**
     * Maps ViPER Bass (mode + gain) and Dynamic System strength into a single shared QCOM
     * BassBoost proxy strength (0..1000) with distinct curve scaling across modes.
     */
    fun computeQcomBassStrength(bassLevel: Int, bassCurve: Int, dynamicLevel: Int): Int {
        val bLvl = bassLevel.coerceIn(0, 100)
        val dLvl = dynamicLevel.coerceIn(0, 100)
        val bassContrib = if (bLvl > 0) {
            val scale = when (bassCurve.coerceIn(0, 2)) {
                BASS_NATURAL -> 7.5
                BASS_PURE -> 8.8
                else -> 10.0
            }
            (bLvl * scale) / 1000.0
        } else {
            0.0
        }
        val dynContrib = if (dLvl > 0) (dLvl * 7.5) / 1000.0 else 0.0
        if (bassContrib <= 0.0 && dynContrib <= 0.0) return 0
        val blended = 1.0 - (1.0 - bassContrib.coerceIn(0.0, 1.0)) * (1.0 - dynContrib.coerceIn(0.0, 1.0))
        return (blended * 1000.0).roundToInt().coerceIn(0, 1000)
    }

    /**
     * Maps 3D Stereo (widening + depth) into QCOM Virtualizer proxy strength (0..1000).
     */
    fun computeQcomVirtualizerStrength(
        surroundEnabled: Boolean,
        surroundWidening: Int,
        surroundDepth: Int,
    ): Int {
        if (!surroundEnabled) return 0
        val w = surroundWidening.coerceIn(0, 100)
        val d = surroundDepth.coerceIn(0, 100)
        return (150 + (w * 500 / 100) + (d * 350 / 100)).coerceIn(0, 1000)
    }

    fun computeEffectiveGeq(
        baseGeq: IntArray,
        freqs: List<Int>,
        bassLevel: Int,
        bassCurve: Int,
        bassCutoffHz: Int,
        dynamicLevel: Int,
        clarityLevel: Int,
        clarityMode: Int,
        speakerLevel: Int,
        surroundEnabled: Boolean,
        surroundWidening: Int,
        surroundDepth: Int,
        midLevel: Int = 0,
        @Suppress("UNUSED_PARAMETER") qcomBassStrength: Int = 0,
        qcomVirtActive: Boolean = false,
    ): IntArray {
        val result = IntArray(freqs.size) { i ->
            if (i < baseGeq.size) baseGeq[i] else 0
        }
        val bass = if (bassLevel > 0) bassGains(bassCurve, bassLevel, freqs, bassCutoffHz.toDouble()) else null
        val dynamic = if (dynamicLevel > 0) bassGains(BASS_DYNAMIC, dynamicLevel, freqs, BASS_CUTOFF_HZ) else null
        val clarity = if (clarityLevel > 0) clarityGains(clarityMode, clarityLevel, freqs) else null
        val speaker = if (speakerLevel > 0) speakerCorrectionGains(speakerLevel, freqs) else null
        val surround = if (surroundEnabled) surroundGains(surroundWidening, surroundDepth, freqs) else null
        val midGain = if (midLevel > 0) (midLevel.coerceIn(0, 100) * 1.3f).roundToInt() else 0
        val anyViperOn = bass != null || dynamic != null || clarity != null || speaker != null || surround != null

        val surroundScale = if (qcomVirtActive) 0.95 else 1.0

        for (i in result.indices) {
            val baseVal = result[i]
            var bassDelta = 0
            if (bass != null && i < bass.size) bassDelta += bass[i]
            if (dynamic != null && i < dynamic.size) bassDelta += dynamic[i]

            var sum = baseVal + bassDelta
            if (clarity != null && i < clarity.size) sum += clarity[i]
            if (speaker != null && i < speaker.size) sum += speaker[i]
            if (surround != null && i < surround.size) sum += (surround[i] * surroundScale).roundToInt()
            if (midGain > 0 && i in 5..13) sum += midGain
            if (anyViperOn) {
                sum += (passFilterDb(freqs[i].toDouble()) * 10.0).roundToInt()
            }
            result[i] = softClamp(sum)
        }
        return result
    }

    /**
     * Smooth tanh soft-knee limiter above +-10.0 dB (+-100), approaching +-14.0 dB (+-140).
     */
    private fun softClamp(value: Int): Int {
        val absVal = kotlin.math.abs(value).toDouble()
        if (absVal <= 100.0) return value
        val sign = if (value > 0) 1.0 else -1.0
        val headroom = 40.0
        val compressed = 100.0 + headroom * tanh((absVal - 100.0) / headroom)
        return (sign * compressed).roundToInt().coerceIn(-MAX_GAIN, MAX_GAIN)
    }
}