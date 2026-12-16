/*
 * SPDX-FileCopyrightText: 2026 Rhythm contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.djmix

import com.google.gson.JsonArray
import com.google.gson.JsonParser

/**
 * An executable mix: songs placed on one output clock, with every move written as a sample-timed
 * event or an automation lane. Produced by the lab (`rdj.transition_plan/1`) or by the planner on
 * the phone. Nothing in it is a description for a person; see docs/DJ_MIX_ENGINE.md.
 */
class DjPlan(
    val sampleRate: Int,
    /** Length of the mix in output frames. */
    val length: Long,
    val decks: List<DeckSpec>,
    val master: MasterSpec = MasterSpec(),
) {
    /** One song's appearance in the mix. A song that plays twice is two decks. */
    class DeckSpec(
        val id: String,
        val trackId: String,
        /** "full", or one separated stem ("vocals") when the phone has it. */
        val stem: String = "full",
        /** Playback speed, pitch kept. The deck reads a source already stretched by this. */
        val stretch: Double = 1.0,
        val trim: Double = 1.0,
        val echoSamples: Int = 0,
        val echoFeedback: Double = 0.5,
        val reverbSeconds: Double = 2.0,
        val events: List<DeckEvent>,
        val lanes: Map<DeckParam, Lane>,
    )

    /** [src] and [length] are frames of the original song, before stretching. */
    class DeckEvent(val at: Long, val op: Op, val src: Double = 0.0, val length: Double = 0.0, val repeats: Int = -1)

    enum class Op { STOP, PLAY, JUMP, LOOP, RELEASE }

    class MasterSpec(val ceiling: Double = 0.891, val lookahead: Int = 220, val release: Double = 0.0002, val limiter: Boolean = true)

    companion object {
        const val SCHEMA_MAJOR = "rdj.transition_plan/1"

        /** @throws IllegalArgumentException when the plan cannot be executed as written. */
        fun fromJson(text: String): DjPlan {
            val o = JsonParser.parseString(text).asJsonObject
            val schema = o.get("schema")?.asString ?: SCHEMA_MAJOR
            require(schema == SCHEMA_MAJOR || schema.startsWith("$SCHEMA_MAJOR.")) { "unsupported plan schema $schema" }
            require((o.get("blockSize")?.asInt ?: DeckProcessor.BLOCK) == DeckProcessor.BLOCK) { "unsupported block size" }
            val rate = o.get("sampleRate").asInt
            val events = o.getAsJsonArray("events").map { it.asJsonObject }
            val lanes = o.getAsJsonArray("lanes").map { it.asJsonObject }
            val decks = o.getAsJsonArray("decks").map { d ->
                val deck = d.asJsonObject
                val id = deck.get("id").asString
                val fx = deck.getAsJsonObject("fx")
                DeckSpec(
                    id = id,
                    trackId = deck.get("trackId")?.asString ?: id,
                    stem = deck.get("stem")?.asString ?: "full",
                    stretch = deck.get("stretch")?.asDouble ?: 1.0,
                    trim = deck.get("trim")?.asDouble ?: 1.0,
                    echoSamples = fx?.get("echoSamples")?.asInt ?: (rate / 4),
                    echoFeedback = fx?.get("echoFeedback")?.asDouble ?: 0.5,
                    reverbSeconds = fx?.get("reverbSeconds")?.asDouble ?: 2.0,
                    events = events.filter { it.get("deck").asString == id }.map { e ->
                        DeckEvent(
                            at = e.get("at").asLong,
                            op = Op.valueOf(e.get("op").asString.uppercase()),
                            src = e.get("src")?.asDouble ?: 0.0,
                            length = e.get("length")?.asDouble ?: 0.0,
                            repeats = e.get("repeats")?.asInt ?: -1,
                        )
                    }.sortedBy { it.at },
                    lanes = lanes.filter { it.get("deck").asString == id }.associate { l ->
                        val param = requireNotNull(DeckParam.byKey[l.get("param").asString]) { "unknown parameter ${l.get("param")}" }
                        param to Lane(param, l.getAsJsonArray("points").map { it.asJsonArray.toPoint() })
                    },
                )
            }
            val m = o.getAsJsonObject("master")
            val defaults = MasterSpec()
            return DjPlan(
                rate, o.get("length").asLong, decks,
                if (m == null) defaults else MasterSpec(
                    m.get("ceiling")?.asDouble ?: defaults.ceiling,
                    m.get("lookahead")?.asInt ?: defaults.lookahead,
                    m.get("release")?.asDouble ?: defaults.release,
                    m.get("limiter")?.asBoolean ?: true,
                ),
            ).also { it.validate() }
        }

        private fun JsonArray.toPoint() = Lane.Point(
            this[0].asLong, this[1].asDouble,
            if (size() > 2) Lane.Curve.valueOf(this[2].asString.uppercase()) else Lane.Curve.LINEAR,
        )
    }

    /** Hard limits: a plan that breaks one is refused, not repaired. */
    fun validate() {
        require(sampleRate in 8_000..192_000) { "sample rate $sampleRate" }
        require(length > 0) { "empty plan" }
        require(decks.map { it.id }.toSet().size == decks.size) { "duplicate deck id" }
        for (d in decks) {
            require(d.stretch in 0.5..2.0) { "${d.id}: stretch ${d.stretch}" }
            require(d.echoFeedback in 0.0..0.95) { "${d.id}: echo feedback ${d.echoFeedback}" }
            require(d.events.firstOrNull()?.op == Op.PLAY) { "${d.id}: does not start with a play event" }
            for (e in d.events) {
                require(e.at >= 0 && e.src >= 0.0) { "${d.id}: negative position" }
                if (e.op == Op.LOOP) require(e.length >= DeckProcessor.declick(sampleRate)) { "${d.id}: loop of ${e.length} frames" }
            }
        }
        for (d in decks) {
            require(d.trim.isFinite() && d.trim >= 0) { "${d.id}: trim ${d.trim}" }
        }
        // a release outside 0..1 makes the limiter's gain run away instead of returning to 1
        require(master.ceiling in 0.1..1.0 && master.lookahead in 1..sampleRate && master.release in 0.0..1.0) { "limiter settings" }
    }
}

enum class DeckParam(val key: String, val default: Double, val logScale: Boolean = false) {
    GAIN("gain", 0.0),
    LOW("low", 1.0),
    MID("mid", 1.0),
    HIGH("high", 1.0),
    HPF("hpf", 10.0, logScale = true),
    LPF("lpf", 22_000.0, logScale = true),
    ECHO_SEND("echoSend", 0.0),
    REVERB_SEND("reverbSend", 0.0),
    DRY("dry", 1.0),
    RATE("rate", 1.0);

    companion object {
        val byKey = entries.associateBy { it.key }
    }
}

/** Automation of one parameter. A point's curve shapes the way to that point from the one before. */
class Lane(param: DeckParam, points: List<Point>) {
    class Point(val at: Long, val value: Double, val curve: Curve = Curve.LINEAR)
    enum class Curve { LINEAR, HOLD, SMOOTH, SINE, COSINE }

    private val log = param.logScale
    private val at: LongArray
    private val v: DoubleArray
    private val c: Array<Curve>
    private var i = 0

    init {
        require(points.isNotEmpty()) { "empty lane for ${param.key}" }
        require(points.all { it.value.isFinite() }) { "${param.key} is not a number" }
        val sorted = points.sortedBy { it.at }
        at = LongArray(sorted.size) { sorted[it].at }
        v = DoubleArray(sorted.size) { if (log) kotlin.math.ln(maxOf(sorted[it].value, 1e-9)) else sorted[it].value }
        c = Array(sorted.size) { sorted[it].curve }
    }

    /** Smallest value the lane ever takes; every curve stays between its points. */
    val lowest: Double get() = out(v.min())

    /** Value at output frame [t]. Cheap when [t] only grows; any order is allowed. */
    fun at(t: Long): Double {
        if (t < at[0]) return out(v[0])
        val last = at.size - 1
        if (t >= at[last]) return out(v[last])
        if (t < at[i]) i = 0
        while (t >= at[i + 1]) i++
        var x = (t - at[i]).toDouble() / (at[i + 1] - at[i])
        x = when (c[i + 1]) {
            Curve.LINEAR -> x
            Curve.HOLD -> 0.0
            Curve.SMOOTH -> x * x * (3 - 2 * x)
            Curve.SINE -> kotlin.math.sin(x * Math.PI / 2)
            Curve.COSINE -> 1 - kotlin.math.cos(x * Math.PI / 2)
        }
        return out(v[i] + (v[i + 1] - v[i]) * x)
    }

    private fun out(x: Double) = if (log) kotlin.math.exp(x) else x
}
