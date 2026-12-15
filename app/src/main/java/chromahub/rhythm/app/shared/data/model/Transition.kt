/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.data.model

/**
 * Defines transition modes for crossfade between tracks.
 */
enum class TransitionMode {
    /** No transition — default gap behavior */
    NONE,
    /** Overlap crossfade — both tracks play simultaneously during transition */
    OVERLAP
}

/**
 * Volume curve shapes for crossfade transitions.
 */
enum class Curve {
    /** Linear volume ramp */
    LINEAR,
    /** Exponential curve — slow rise, fast finish */
    EXP,
    /** Logarithmic curve — fast rise, slow finish */
    LOG,
    /** S-curve (sigmoid) — smooth start and end */
    S_CURVE,
    /** Equal power curve (sine/cosine) — constant acoustic energy without loudness dip */
    EQUAL_POWER
}

/**
 * Settings for a crossfade transition.
 *
 * @param mode The transition mode (NONE or OVERLAP)
 * @param durationMs Duration of the crossfade in milliseconds
 * @param curveIn Volume curve for the incoming (new) track
 * @param curveOut Volume curve for the outgoing (current) track
 */
data class TransitionSettings(
    val mode: TransitionMode = TransitionMode.OVERLAP,
    val durationMs: Int = 6000,
    val curveIn: Curve = Curve.EQUAL_POWER,
    val curveOut: Curve = Curve.EQUAL_POWER,
    val isManualSkip: Boolean = false,
    val isSkipPrevious: Boolean = false,
    val tempoRatio: Float = 1.0f,
    val useBassSwap: Boolean = false,
    /**
     * Layered blend: the incoming song comes up in the first quarter, both play together through
     * the middle, and the outgoing song leaves in the last quarter. The bass and the top end are
     * each given to one song at a time so the two do not pile up.
     */
    val layered: Boolean = false,
    /** Layered blends: the outgoing song keeps the bass (and/or the top end) until the last quarter. */
    val lowsFromOutgoing: Boolean = false,
    val highsFromOutgoing: Boolean = false,
    /** Effect the outgoing song is played out through (plain and bass-swap blends only). */
    val fx: BlendFx = BlendFx.NONE,
    /** One beat of the outgoing song in milliseconds: the echo repeats in time with it. */
    val fxBeatMs: Float = 500f,
    /**
     * Mashup blend: a layered blend in which the outgoing song keeps the bass and drums under the
     * incoming song's top end until the last quarter, so the incoming drop lands with its own bass.
     */
    val mashup: Boolean = false
)

/** An effect a blend can use to carry one song into the next. */
enum class BlendFx {
    NONE,
    /** Echo out: the outgoing song is fed into a tempo-synced echo, then cut, and leaves as its repeats. */
    ECHO,
    /** Reverb wash: the outgoing song dissolves into reverb while the incoming one comes out of it. */
    REVERB,
    /** Low swap: both songs play, and the bass changes hands in one move at the middle. */
    LOW_SWAP,
    /** Band by band: the highs change hands first, then the mids, then the lows. */
    BAND_SWAP,
    /** Filter out: the outgoing song is thinned from the bottom up, lows then mids, and leaves as its highs. */
    FILTER_OUT;

    /** True for the blends done on the three-band isolator. */
    val isBandBlend: Boolean get() = this == LOW_SWAP || this == BAND_SWAP || this == FILTER_OUT
}
