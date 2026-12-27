package com.brian.solwidget.data

import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToLong

/**
 * Where an indoor sample sits relative to the setpoint that applies at that moment.
 * HEATING: below the setpoint. COOLING: above it. The house-temp line itself is
 * always white; the band only decides which fill can appear while the HVAC corrects.
 * DEADBAND: on the setpoint, between the auto setpoints, or no setpoint to compare.
 */
enum class EcobeeBand { DEADBAND, COOLING, HEATING }

/** Fill drawn between the house-temp line and the setpoint while the HVAC corrects a deviation. */
enum class EcobeeFill { NONE, HEATING, COOLING }

data class EcobeeSample(
    val at: Instant,
    val indoorF: Double,
    val coolSetF: Double?,
    val heatSetF: Double?,
    val heatPumpSec: Int? = null,
    val auxHeatSec: Int? = null,
    val coolSec: Int? = null,
    val fanSec: Int? = null,
    val outdoorF: Double? = null,
    /** Thermostat System Setting: heat, cool, or auto. Off and unknown stay null. */
    val systemSetting: String? = null
)

/**
 * One drawable sample. [setF] is the cool setpoint when indoor is above it, the
 * heat setpoint when indoor is below it, and in the deadband the setpoint closer
 * to indoor. It is null only when both setpoints are missing.
 */
data class EcobeeMark(
    val at: Instant,
    val indoorF: Double,
    val setF: Double?,
    val band: EcobeeBand,
    /** Heat pump or aux heat ran in this sample. Fan-only and missing runtime are false. */
    val heatOn: Boolean = false,
    /** Cooling ran in this sample. */
    val coolOn: Boolean = false
) {
    /**
     * Active heating fills amber, active cooling fills blue. A deviation the HVAC is
     * not correcting (off, fan-only, running on the other side, or unknown runtime)
     * stays hollow.
     */
    val fill: EcobeeFill
        get() = when {
            band == EcobeeBand.HEATING && heatOn -> EcobeeFill.HEATING
            band == EcobeeBand.COOLING && coolOn -> EcobeeFill.COOLING
            else -> EcobeeFill.NONE
        }
}

/** A hole longer than this breaks the line and the fill. Fifteen minutes stays connected. */
val ECOBEE_GAP: Duration = Duration.ofMinutes(15)

/**
 * System Setting heat draws only the heat setpoint, and cool draws only the cool
 * setpoint, so a wood stove cannot jump the line onto the unused setpoint.
 * Auto, off, and unknown keep the older rule: cool is checked first. Above the
 * cool setpoint is above. Below the heat setpoint is below. Between them, or
 * level with a setpoint, the indoor line is on target. The drawn setpoint is the
 * one that decided the band, or the closer one in the deadband. A tie uses the
 * cool setpoint. "Off" arrives as null.
 *
 * The band says which side of the setpoint indoor is on. In heat mode indoor above
 * the heat setpoint (a fireplace, say) is COOLING, and in cool mode indoor below
 * the cool setpoint is HEATING. Whether the gap is
 * filled depends on the HVAC runtime; see [EcobeeMark.fill].
 */
fun EcobeeSample.classify(): EcobeeMark {
    val cool = coolSetF?.takeIf { it.isFinite() }
    val heat = heatSetF?.takeIf { it.isFinite() }
    val heatOn = (heatPumpSec ?: 0) > 0 || (auxHeatSec ?: 0) > 0
    val coolOn = (coolSec ?: 0) > 0
    fun mark(setF: Double?, band: EcobeeBand) = EcobeeMark(at, indoorF, setF, band, heatOn, coolOn)
    when (parseSystemSetting(systemSetting)) {
        "heat" -> {
            val band = when {
                heat == null -> EcobeeBand.DEADBAND
                indoorF < heat -> EcobeeBand.HEATING
                indoorF > heat -> EcobeeBand.COOLING
                else -> EcobeeBand.DEADBAND
            }
            return mark(heat, band)
        }
        "cool" -> {
            val band = when {
                cool == null -> EcobeeBand.DEADBAND
                indoorF > cool -> EcobeeBand.COOLING
                indoorF < cool -> EcobeeBand.HEATING
                else -> EcobeeBand.DEADBAND
            }
            return mark(cool, band)
        }
    }
    return when {
        cool != null && indoorF > cool -> mark(cool, EcobeeBand.COOLING)
        heat != null && indoorF < heat -> mark(heat, EcobeeBand.HEATING)
        else -> mark(closerSetpoint(indoorF, cool, heat), EcobeeBand.DEADBAND)
    }
}

/** Heat, cool, and auto are settings. Blank, off, and anything else are unknown. */
fun parseSystemSetting(raw: String?): String? {
    val text = raw?.trim()?.lowercase() ?: return null
    return if (text == "heat" || text == "cool" || text == "auto") text else null
}

private fun closerSetpoint(indoor: Double, cool: Double?, heat: Double?): Double? {
    if (cool == null) return heat
    if (heat == null) return cool
    return if (abs(indoor - cool) <= abs(indoor - heat)) cool else heat
}

/** A setpoint cell from an Ecobee export. Blank and "off" are not a temperature. */
fun parseEcobeeSetpoint(raw: String?): Double? {
    val text = raw?.trim()?.lowercase() ?: return null
    if (text.isEmpty() || text == "off" || text == "null" || text == "nan") return null
    return text.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/** A point on the drawn house-temp / setpoint geometry. Crossings sit between samples. */
data class EcobeeVertex(
    val at: Instant,
    val indoorF: Double,
    val setF: Double?,
    val band: EcobeeBand,
    val fill: EcobeeFill
) {
    /** Indoor is level with the drawn setpoint, so a fill can close onto it here. */
    val onSetpoint: Boolean
        get() = band == EcobeeBand.DEADBAND && setF != null && abs(indoorF - setF) < 1e-9
}

/** A stretch of the house-temp line on one side of the setpoint. [band] DEADBAND is on target. */
data class EcobeeLinePiece(val band: EcobeeBand, val points: List<EcobeeVertex>)

/** A filled area between the house-temp line and the setpoint. */
data class EcobeeFillPiece(val fill: EcobeeFill, val points: List<EcobeeVertex>)

private fun EcobeeMark.vertex() = EcobeeVertex(at, indoorF, setF, band, fill)

/**
 * Marks of one gap-free run, with a vertex inserted wherever the indoor line
 * crosses its setpoint, so fills split exactly at the crossing.
 * The crossing is where the straight indoor segment meets the straight setpoint segment.
 */
fun ecobeeVertices(run: List<EcobeeMark>): List<EcobeeVertex> {
    if (run.isEmpty()) return emptyList()
    val out = ArrayList<EcobeeVertex>(run.size + 4)
    out.add(run[0].vertex())
    for (index in 1 until run.size) {
        val a = run[index - 1]
        val b = run[index]
        val aSet = a.setF
        val bSet = b.setF
        if (aSet != null && bSet != null) {
            val da = a.indoorF - aSet
            val db = b.indoorF - bSet
            if ((da < 0 && db > 0) || (da > 0 && db < 0)) {
                val f = da / (da - db)
                val millis = a.at.toEpochMilli() + (b.at.toEpochMilli() - a.at.toEpochMilli()) * f
                val whole = floor(millis).toLong()
                val at = Instant.ofEpochMilli(whole).plusNanos(((millis - whole) * 1_000_000.0).roundToLong())
                val level = aSet + (bSet - aSet) * f
                out.add(EcobeeVertex(at, level, level, EcobeeBand.DEADBAND, EcobeeFill.NONE))
            }
        }
        out.add(b.vertex())
    }
    return out
}

private fun edgeBand(a: EcobeeVertex, b: EcobeeVertex): EcobeeBand = when {
    a.band == EcobeeBand.COOLING || b.band == EcobeeBand.COOLING -> EcobeeBand.COOLING
    a.band == EcobeeBand.HEATING || b.band == EcobeeBand.HEATING -> EcobeeBand.HEATING
    else -> EcobeeBand.DEADBAND
}

/**
 * The house-temp line for one run, split by side of the setpoint. The drawn line is
 * white throughout. Every indoor sample is drawn,
 * including single-sample deviations and on-target stretches. Pieces of different
 * sides share the crossing vertex so the line stays continuous.
 */
fun ecobeeLinePieces(run: List<EcobeeMark>): List<EcobeeLinePiece> {
    val vertices = ecobeeVertices(run)
    if (vertices.isEmpty()) return emptyList()
    if (vertices.size == 1) return listOf(EcobeeLinePiece(vertices[0].band, vertices))
    val pieces = ArrayList<EcobeeLinePiece>()
    var band = edgeBand(vertices[0], vertices[1])
    var points = arrayListOf(vertices[0], vertices[1])
    for (index in 2 until vertices.size) {
        val next = edgeBand(vertices[index - 1], vertices[index])
        if (next == band) {
            points.add(vertices[index])
        } else {
            pieces.add(EcobeeLinePiece(band, points))
            band = next
            points = arrayListOf(vertices[index - 1], vertices[index])
        }
    }
    pieces.add(EcobeeLinePiece(band, points))
    return pieces
}

/**
 * Fill along the edge between two vertices: both ends actively correcting the same
 * way, or one end correcting and the other level with the setpoint (a crossing).
 * An edge into an idle sample is not filled, so a fill never smears across idle time.
 */
private fun edgeFill(a: EcobeeVertex, b: EcobeeVertex): EcobeeFill = when {
    a.fill != EcobeeFill.NONE && a.fill == b.fill -> a.fill
    a.fill != EcobeeFill.NONE && b.onSetpoint -> a.fill
    b.fill != EcobeeFill.NONE && a.onSetpoint -> b.fill
    else -> EcobeeFill.NONE
}

/**
 * Filled areas for one run. Fills split where the indoor line crosses the setpoint
 * and where active heating or cooling starts or stops. A lone active sample has no
 * width and draws no fill; its line still shows the deviation.
 */
fun ecobeeFillPieces(run: List<EcobeeMark>): List<EcobeeFillPiece> {
    val vertices = ecobeeVertices(run)
    if (vertices.size < 2) return emptyList()
    val pieces = ArrayList<EcobeeFillPiece>()
    var fill = EcobeeFill.NONE
    var points = ArrayList<EcobeeVertex>()
    for (index in 1 until vertices.size) {
        val edge = edgeFill(vertices[index - 1], vertices[index])
        if (edge != EcobeeFill.NONE && edge == fill) {
            points.add(vertices[index])
            continue
        }
        if (fill != EcobeeFill.NONE) pieces.add(EcobeeFillPiece(fill, points))
        fill = edge
        points = if (edge != EcobeeFill.NONE) arrayListOf(vertices[index - 1], vertices[index]) else ArrayList()
    }
    if (fill != EcobeeFill.NONE) pieces.add(EcobeeFillPiece(fill, points))
    return pieces
}

/** Contiguous cooling or heating stretches. Deadband splits them. Kept for band-only callers. */
fun ecobeeFillSegments(run: List<EcobeeMark>): List<List<EcobeeMark>> {
    if (run.isEmpty()) return emptyList()
    val segments = ArrayList<List<EcobeeMark>>()
    var index = 0
    while (index < run.size) {
        val band = run[index].band
        var end = index + 1
        while (end < run.size && run[end].band == band) end++
        if (band != EcobeeBand.DEADBAND && end - index >= 2) {
            segments.add(run.subList(index, end).toList())
        }
        index = end
    }
    return segments
}

/**
 * Samples inside [from, to), split wherever a raw gap is longer than [gap],
 * then reduced to one mark per horizontal pixel. The gap split happens before
 * the pixel buckets, so a hole is never bridged by downsampling.
 */
fun prepareEcobee(
    samples: List<EcobeeSample>,
    from: Instant,
    to: Instant,
    plotWidthPx: Int,
    gap: Duration = ECOBEE_GAP,
    now: Instant? = null
): List<List<EcobeeMark>> {
    val end = if (now != null && now.isBefore(to)) now else to
    if (plotWidthPx < 1 || !end.isAfter(from)) return emptyList()
    val window = samples.asSequence()
        .filter { sample ->
            sample.indoorF.isFinite() &&
                !sample.at.isBefore(from) &&
                sample.at.isBefore(to) &&
                (now == null || !sample.at.isAfter(now))
        }
        .sortedBy { it.at }
        .toList()
    if (window.isEmpty()) return emptyList()
    val span = end.toEpochMilli() - from.toEpochMilli()
    val runs = ArrayList<List<EcobeeSample>>()
    val current = ArrayList<EcobeeSample>()
    for (sample in window) {
        val previous = current.lastOrNull()
        if (previous != null && Duration.between(previous.at, sample.at) > gap) {
            runs.add(current.toList())
            current.clear()
        }
        current.add(sample)
    }
    if (current.isNotEmpty()) runs.add(current.toList())
    return runs.map { downsampleEcobee(it, from, span, plotWidthPx) }
}

/**
 * One mark per pixel column. The sample furthest from its drawn setpoint wins,
 * so a short excursion (above the setpoint in heat mode, below it in cool mode)
 * survives downsampling. Equal distances keep the later sample.
 */
fun downsampleEcobee(
    run: List<EcobeeSample>,
    from: Instant,
    spanMillis: Long,
    plotWidthPx: Int
): List<EcobeeMark> {
    if (run.isEmpty() || plotWidthPx < 1 || spanMillis <= 0L) return emptyList()
    val buckets = LinkedHashMap<Int, EcobeeMark>(minOf(plotWidthPx, run.size))
    for (sample in run) {
        val mark = sample.classify()
        val px = (((mark.at.toEpochMilli() - from.toEpochMilli()).toDouble() / spanMillis) * plotWidthPx)
            .toInt()
            .coerceIn(0, plotWidthPx - 1)
        val existing = buckets[px]
        buckets[px] = if (existing == null || gapScore(mark) >= gapScore(existing)) mark else existing
    }
    return buckets.values.toList()
}

private fun gapScore(mark: EcobeeMark): Double {
    val set = mark.setF ?: return 0.0
    return abs(mark.indoorF - set)
}

/**
 * Fixed −20–100°F until Ecobee is on. Then the axis is the union of the outdoor
 * temperatures passed in (already limited to the visible window) and the indoor
 * line plus both setpoints.
 */
fun sharedFahrenheitRange(
    outdoorF: List<Double>,
    indoor: List<EcobeeSample>,
    from: Instant,
    to: Instant,
    scaleToData: Boolean,
    pad: Boolean = true
): Pair<Double, Double> {
    if (!scaleToData) return ForecastSnapshot.TEMP_MIN_F to ForecastSnapshot.TEMP_MAX_F
    val values = ArrayList<Double>()
    for (temp in outdoorF) if (temp.isFinite()) values.add(temp)
    for (sample in indoor) {
        if (!sample.indoorF.isFinite() || sample.at.isBefore(from) || !sample.at.isBefore(to)) continue
        values.add(sample.indoorF)
        sample.coolSetF?.takeIf { it.isFinite() }?.let { values.add(it) }
        sample.heatSetF?.takeIf { it.isFinite() }?.let { values.add(it) }
    }
    if (values.isEmpty()) return ForecastSnapshot.TEMP_MIN_F to ForecastSnapshot.TEMP_MAX_F
    var lo = values.min()
    var hi = values.max()
    if (hi - lo < 6.0) {
        val mid = (lo + hi) / 2.0
        lo = mid - 3.0
        hi = mid + 3.0
    }
    if (!pad) return lo to hi
    val margin = ((hi - lo) * 0.08).coerceAtLeast(0.5)
    return (lo - margin) to (hi + margin)
}

fun formatTempBound(value: Double): String = "${round(value).toInt()}°F"

/** Consumers Energy gas furnace, about 60 cents per runtime hour. */
const val GAS_AUX_DOLLARS_PER_HOUR = 0.60

/** The equipment that owns a timeline segment. Aux wins a slot that also ran the heat pump. */
enum class HvacSource { HEAT_PUMP, AUX, COOL }

data class HvacRun(
    val start: Instant,
    val end: Instant,
    val source: HvacSource
)

data class HvacPresence(
    val heatPump: Boolean,
    val aux: Boolean,
    val cool: Boolean
)

data class HvacSummary(
    val heatPumpHours: Double,
    val auxHours: Double,
    val coolHours: Double,
    val fanHours: Double
) {
    val gasCostDollars: Double get() = auxHours * GAS_AUX_DOLLARS_PER_HOUR
}

fun hvacSummary(samples: List<EcobeeSample>, from: Instant, to: Instant, now: Instant? = null): HvacSummary {
    var heat = 0.0
    var aux = 0.0
    var cool = 0.0
    var fan = 0.0
    for (sample in samples) {
        if (sample.at.isBefore(from) || !sample.at.isBefore(to)) continue
        if (now != null && sample.at.isAfter(now)) continue
        heat += sample.heatPumpSec ?: 0
        aux += sample.auxHeatSec ?: 0
        cool += sample.coolSec ?: 0
        fan += sample.fanSec ?: 0
    }
    return HvacSummary(heat / 3600.0, aux / 3600.0, cool / 3600.0, fan / 3600.0)
}

fun hvacSummaryLabel(summary: HvacSummary, dollarsPerHour: Double = GAS_AUX_DOLLARS_PER_HOUR): String {
    val parts = ArrayList<String>()
    if (summary.heatPumpHours >= 0.05) parts.add("Heat pump ${hours(summary.heatPumpHours)}")
    if (summary.auxHours >= 0.05) parts.add("Aux heat ${hours(summary.auxHours)}")
    if (summary.coolHours >= 0.05) parts.add("Cool ${hours(summary.coolHours)}")
    if (summary.auxHours >= 0.05) parts.add("Gas ≈ ${money(summary.auxHours * dollarsPerHour)}")
    return parts.joinToString(" · ")
}

private fun hours(value: Double): String = String.format("%.1f h", value)

private fun money(value: Double): String = String.format("$%.2f", value)

/** Which equipment ran in the window, including a source that lost an overlap slot. */
fun hvacPresence(samples: List<EcobeeSample>, from: Instant, to: Instant, now: Instant? = null): HvacPresence {
    var heat = false
    var aux = false
    var cool = false
    for (sample in samples) {
        if (sample.at.isBefore(from) || !sample.at.isBefore(to)) continue
        if (now != null && sample.at.isAfter(now)) continue
        if ((sample.heatPumpSec ?: 0) > 0) heat = true
        if ((sample.auxHeatSec ?: 0) > 0) aux = true
        if ((sample.coolSec ?: 0) > 0) cool = true
    }
    return HvacPresence(heat, aux, cool)
}

/** Aux covers a slot that also ran the heat pump. Cooling never shares a slot with heat in this data. */
fun hvacSource(sample: EcobeeSample): HvacSource? = when {
    (sample.auxHeatSec ?: 0) > 0 -> HvacSource.AUX
    (sample.coolSec ?: 0) > 0 -> HvacSource.COOL
    (sample.heatPumpSec ?: 0) > 0 -> HvacSource.HEAT_PUMP
    else -> null
}

/**
 * Contiguous samples of one source, as one timeline segment.
 * A slot with no runtime, or a hole longer than [ECOBEE_GAP], breaks the segment.
 */
fun hvacRuns(samples: List<EcobeeSample>, from: Instant, to: Instant, now: Instant? = null): List<HvacRun> {
    val window = samples.filter { sample ->
        !sample.at.isBefore(from) && sample.at.isBefore(to) && (now == null || !sample.at.isAfter(now))
    }.sortedBy { it.at }
    if (window.isEmpty()) return emptyList()
    val runs = ArrayList<HvacRun>()
    var start: Instant? = null
    var end = Instant.EPOCH
    var source: HvacSource? = null
    fun flush() {
        val opened = start ?: return
        val kind = source ?: return
        if (end.isAfter(opened)) runs.add(HvacRun(opened, end, kind))
        start = null
        source = null
    }
    for (index in window.indices) {
        val sample = window[index]
        val previous = window.getOrNull(index - 1)
        val next = window.getOrNull(index + 1)
        val slotSec = when {
            next != null -> Duration.between(sample.at, next.at).seconds.toDouble().coerceIn(60.0, 20 * 60.0)
            else -> 300.0
        }
        val nextSource = hvacSource(sample)
        val gap = previous != null && Duration.between(previous.at, sample.at) > ECOBEE_GAP
        if (gap || nextSource == null || nextSource != source) flush()
        if (nextSource == null) continue
        if (start == null) {
            start = sample.at
            source = nextSource
        }
        end = sample.at.plusMillis((slotSec * 1000.0).toLong())
    }
    flush()
    return runs
}

fun ecobeeFillPresence(
    samples: List<EcobeeSample>,
    from: Instant,
    to: Instant,
    now: Instant? = null
): Pair<Boolean, Boolean> {
    var tooWarm = false
    var tooCool = false
    for (sample in samples) {
        if (sample.at.isBefore(from) || !sample.at.isBefore(to)) continue
        if (now != null && sample.at.isAfter(now)) continue
        when (sample.classify().band) {
            EcobeeBand.COOLING -> tooWarm = true
            EcobeeBand.HEATING -> tooCool = true
            EcobeeBand.DEADBAND -> Unit
        }
    }
    return tooWarm to tooCool
}

data class TemperatureGrid(
    val min: Double,
    val max: Double,
    val step: Double,
    val ticks: List<Double>
)

/**
 * Horizontal °F lines land on a round step. When the axis is fitted to the data,
 * the step is the one whose snapped range just covers the values without jumping
 * to a much wider scale. A tick within 3° of freezing is omitted so the dotted
 * 32° line keeps that label.
 */
fun temperatureGrid(
    dataMin: Double,
    dataMax: Double,
    snapEnds: Boolean,
    padTop: Boolean = false
): TemperatureGrid {
    var lo = dataMin
    var hi = dataMax
    if (hi - lo < 1.0) {
        lo -= 5.0
        hi += 5.0
    }
    val step = if (snapEnds) {
        val fit = tightestTempFit(lo, hi, padTop)
        lo = fit.min
        hi = fit.max
        fit.step
    } else {
        chooseTempStep(hi - lo)
    }
    val ticks = ArrayList<Double>()
    fun add(value: Double) {
        if (value < lo - 1e-6 || value > hi + 1e-6) return
        if (abs(value - 32.0) <= 3.0) return
        if (ticks.any { abs(it - value) < 0.01 }) return
        ticks.add(value)
    }
    add(lo)
    add(hi)
    var tick = ceil(lo / step - 1e-9) * step
    while (tick <= hi + 1e-6) {
        add(tick)
        tick += step
    }
    ticks.sort()
    return TemperatureGrid(lo, hi, step, ticks)
}

private data class TempFit(val step: Double, val min: Double, val max: Double)

/**
 * Smallest snapped range whose step still leaves a readable number of intervals.
 * [padTop] keeps the widget's extra step when the data sits on that top line.
 */
private fun tightestTempFit(dataMin: Double, dataMax: Double, padTop: Boolean): TempFit {
    val steps = doubleArrayOf(5.0, 10.0, 20.0, 25.0, 50.0, 100.0)
    val fits = steps.map { step ->
        val lo = floor(dataMin / step) * step
        var hi = ceil(dataMax / step) * step
        if (hi <= lo) hi = lo + step
        TempFit(step, lo, hi)
    }
    val readable = fits.filter { fit ->
        val intervals = (fit.max - fit.min) / fit.step
        intervals in 2.0..6.0
    }
    val fit = (readable.ifEmpty { fits }).minWith(compareBy({ it.max - it.min }, { -it.step }))
    return if (padTop && dataMax >= fit.max - 0.05) fit.copy(max = fit.max + fit.step) else fit
}

fun chooseTempStep(span: Double): Double {
    val options = doubleArrayOf(5.0, 10.0, 20.0, 50.0, 100.0)
    return options.minBy { step ->
        val intervals = span / step
        when {
            intervals < 2.0 -> 10.0 + (2.0 - intervals)
            intervals > 6.0 -> 10.0 + (intervals - 6.0)
            else -> abs(intervals - 3.0)
        }
    }
}
