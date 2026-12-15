/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player.automix

import chromahub.rhythm.app.infrastructure.audio.dsp.ParameterGlide
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The two send effects a deck can be played out through during a blend: a tempo-synced echo and
 * a small room reverb. Both are fed by a send level, so their tails keep ringing after the send
 * (or the dry signal) is taken away, which is what lets a song leave as its own echo.
 *
 * Works on interleaved samples in place and touches the first two channels only. Buffers are
 * allocated the first time an effect is asked for, so a deck that never uses one costs nothing.
 * The setters may be called from any thread; [process] runs on the audio thread.
 */
class DeckFx {
    private var fs = 48_000

    private val echoSend = ParameterGlide(0.0, glideSeconds = 0.06)
    private val dry = ParameterGlide(1.0, glideSeconds = 0.04)
    private val reverbSend = ParameterGlide(0.0, glideSeconds = 0.2)

    @Volatile private var echoSendTarget = 0.0
    @Volatile private var dryTarget = 1.0
    @Volatile private var reverbSendTarget = 0.0
    @Volatile private var echoMs = 375.0
    @Volatile private var resetAsked = false

    /** Samples processed since the last moment anything was being sent or held back. */
    private var quietFrames = Long.MAX_VALUE / 2
    @Volatile private var ringing = false

    private var echoBuf: Array<DoubleArray>? = null
    private var echoPos = 0
    private val echoLp = DoubleArray(2)

    private var combs: Array<Array<DoubleArray>>? = null
    private var combPos: Array<IntArray>? = null
    private var combLp: Array<DoubleArray>? = null
    private var allpass: Array<Array<DoubleArray>>? = null
    private var allpassPos: Array<IntArray>? = null

    /** True while an effect is on or its tail is still audible: the deck must not be bypassed. */
    val active: Boolean
        get() = echoSendTarget > 0.0 || reverbSendTarget > 0.0 || dryTarget < 1.0 || ringing

    fun configure(sampleRate: Int) {
        if (sampleRate == fs) return
        fs = sampleRate.coerceAtLeast(8_000)
        echoBuf = null
        combs = null
    }

    /** Echo repeat time. Takes effect the next time the echo starts from silence. */
    fun setEchoTime(ms: Float) {
        echoMs = ms.toDouble().coerceIn(60.0, MAX_ECHO_MS)
    }

    /** How much of the deck is fed into the echo, 0..1. */
    fun setEchoSend(level: Float) {
        echoSendTarget = level.toDouble().coerceIn(0.0, 1.0)
    }

    /** How much of the deck is fed into the reverb, 0..1. */
    fun setReverbSend(level: Float) {
        reverbSendTarget = level.toDouble().coerceIn(0.0, 1.0)
    }

    /** Level of the deck's own (unprocessed) signal, 0..1. At 0 only the effect tails are heard. */
    fun setDry(level: Float) {
        dryTarget = level.toDouble().coerceIn(0.0, 1.0)
    }

    /** Back to a clean deck at once, dropping any tail. */
    fun reset() {
        echoSendTarget = 0.0
        reverbSendTarget = 0.0
        dryTarget = 1.0
        ringing = false
        resetAsked = true
    }

    fun process(samples: DoubleArray, sampleCount: Int, channelCount: Int) {
        val ch = channelCount.coerceAtLeast(1)
        val fxCh = minOf(ch, 2)
        if (resetAsked) {
            resetAsked = false
            clear()
        }
        val wantEcho = echoSendTarget > 0.0
        val wantReverb = reverbSendTarget > 0.0
        if (wantEcho || wantReverb || dryTarget < 1.0) {
            quietFrames = 0
            ringing = true
        }
        if (!ringing) return
        if (echoBuf == null) allocate()
        echoSend.setTarget(echoSendTarget)
        reverbSend.setTarget(reverbSendTarget)
        dry.setTarget(dryTarget)

        val eb = echoBuf!!
        val size = eb[0].size
        val delay = (echoMs * fs / 1000.0).roundToInt().coerceIn(1, size - 1)
        val cb = combs!!
        val cp = combPos!!
        val cl = combLp!!
        val ab = allpass!!
        val ap = allpassPos!!

        var i = 0
        while (i + ch <= sampleCount) {
            val send = echoSend.next()
            val rSend = reverbSend.next()
            val d = dry.next()
            for (c in 0 until fxCh) {
                val x = samples[i + c]

                // echo: one repeat per delay time, each quieter and a little darker than the last
                var read = echoPos - delay
                if (read < 0) read += size
                val tap = eb[c][read]
                echoLp[c] += ECHO_DAMP * (tap - echoLp[c])
                eb[c][echoPos] = x * send + echoLp[c] * ECHO_FEEDBACK

                // reverb: four damped combs in parallel, then two all-passes to thicken the tail
                val rin = x * rSend * REVERB_IN
                var wet = 0.0
                for (k in 0 until COMBS) {
                    val line = cb[c][k]
                    val p = cp[c][k]
                    val out = line[p]
                    cl[c][k] = out * (1.0 - REVERB_DAMP) + cl[c][k] * REVERB_DAMP
                    line[p] = rin + cl[c][k] * REVERB_FEEDBACK
                    cp[c][k] = if (p + 1 >= line.size) 0 else p + 1
                    wet += out
                }
                for (k in 0 until ALLPASSES) {
                    val line = ab[c][k]
                    val p = ap[c][k]
                    val buffered = line[p]
                    val out = buffered - wet
                    line[p] = wet + buffered * 0.5
                    ap[c][k] = if (p + 1 >= line.size) 0 else p + 1
                    wet = out
                }

                samples[i + c] = x * d + tap * ECHO_WET + wet * REVERB_WET
            }
            echoPos = if (echoPos + 1 >= size) 0 else echoPos + 1
            i += ch
        }

        // once nothing is being sent, let the tails ring out, then go back to costing nothing
        if (!wantEcho && !wantReverb && dryTarget >= 1.0) {
            quietFrames += sampleCount / ch
            if (quietFrames > fs * TAIL_SECONDS) {
                ringing = false
                clear()
            }
        }
    }

    private fun allocate() {
        val scale = fs / 44_100.0
        echoBuf = Array(2) { DoubleArray((fs * (MAX_ECHO_MS + 50.0) / 1000.0).toInt()) }
        combs = Array(2) { c -> Array(COMBS) { k -> DoubleArray(((COMB_LENGTHS[k] + c * STEREO_SPREAD) * scale).toInt().coerceAtLeast(8)) } }
        combPos = Array(2) { IntArray(COMBS) }
        combLp = Array(2) { DoubleArray(COMBS) }
        allpass = Array(2) { c -> Array(ALLPASSES) { k -> DoubleArray(((ALLPASS_LENGTHS[k] + c * STEREO_SPREAD) * scale).toInt().coerceAtLeast(8)) } }
        allpassPos = Array(2) { IntArray(ALLPASSES) }
        echoPos = 0
    }

    private fun clear() {
        echoBuf?.forEach { it.fill(0.0) }
        combs?.forEach { c -> c.forEach { it.fill(0.0) } }
        allpass?.forEach { c -> c.forEach { it.fill(0.0) } }
        combLp?.forEach { it.fill(0.0) }
        echoLp.fill(0.0)
        echoSend.snapTo(echoSendTarget)
        reverbSend.snapTo(reverbSendTarget)
        dry.snapTo(dryTarget)
        if (abs(dryTarget - 1.0) < 1e-9 && echoSendTarget == 0.0 && reverbSendTarget == 0.0) quietFrames = Long.MAX_VALUE / 2
    }

    private companion object {
        const val MAX_ECHO_MS = 1_000.0
        const val ECHO_FEEDBACK = 0.55
        const val ECHO_DAMP = 0.5
        const val ECHO_WET = 0.85
        const val COMBS = 4
        const val ALLPASSES = 2
        val COMB_LENGTHS = intArrayOf(1116, 1277, 1422, 1557)
        val ALLPASS_LENGTHS = intArrayOf(556, 225)
        const val STEREO_SPREAD = 23
        const val REVERB_IN = 0.06
        const val REVERB_FEEDBACK = 0.86
        const val REVERB_DAMP = 0.3
        const val REVERB_WET = 1.0
        const val TAIL_SECONDS = 5L
    }
}
