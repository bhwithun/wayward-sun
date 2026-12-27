package com.brian.solwidget.ui.components

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.brian.solwidget.data.ChartLayers
import com.brian.solwidget.data.DayTotals
import com.brian.solwidget.data.DayTempRange
import com.brian.solwidget.data.DteTou
import com.brian.solwidget.data.EcobeeBand
import com.brian.solwidget.data.EcobeeMark
import com.brian.solwidget.data.EcobeeSample
import com.brian.solwidget.data.ForecastSnapshot
import com.brian.solwidget.data.HOUSE_BUCKET
import com.brian.solwidget.data.HOUSE_HOUR
import com.brian.solwidget.data.HOUSE_SCALE_MAX_KW
import com.brian.solwidget.data.HouseSample
import com.brian.solwidget.data.houseClippedSamples
import com.brian.solwidget.data.houseDetailIsHalfHour
import com.brian.solwidget.data.housePlotSamples
import com.brian.solwidget.data.houseStepRuns
import com.brian.solwidget.data.PowerPoint
import com.brian.solwidget.data.SolarDayLabels
import com.brian.solwidget.data.SunTimes
import com.brian.solwidget.data.WeatherPoint
import com.brian.solwidget.data.EcobeeFill
import com.brian.solwidget.data.ecobeeFillPieces
import com.brian.solwidget.data.ecobeeLinePieces
import com.brian.solwidget.data.HvacRun
import com.brian.solwidget.data.HvacSource
import com.brian.solwidget.data.hvacRuns
import com.brian.solwidget.data.forecastStrokes
import com.brian.solwidget.data.formatTempBound
import com.brian.solwidget.data.prepareEcobee
import com.brian.solwidget.data.sharedFahrenheitRange
import com.brian.solwidget.data.temperatureGrid
import com.brian.solwidget.data.dayTempRanges
import com.brian.solwidget.data.isNight
import com.brian.solwidget.data.liveStroke
import com.brian.solwidget.data.sunEventFractions
import com.brian.solwidget.ui.theme.SolColors
import com.brian.solwidget.util.Formatters
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val DayLabel = DateTimeFormatter.ofPattern("EEE d")

private const val TEMP_STROKE_DP = 1.6f
private const val NIGHT_ALPHA = 0.3f
private const val NIGHT_DASH_ON_DP = 9f
private const val NIGHT_DASH_OFF_DP = 7f
private const val BITMAP_PX_PER_DP = 2.75f
private const val COOLING_FILL_ALPHA = 0.40f
private const val HEATING_FILL_ALPHA = 0.50f
private const val HOUSE_TEMP_DP = 1.5f
private const val FREEZE_F = 32.0
private const val WIDGET_DAY_LABEL_FULL = 40f
private const val WIDGET_DAY_LABEL_MIN = 18f

/** Lifts hour labels so the day kWh keeps the same baseline as the week columns. */
private const val HOUR_AXIS_KWH_LIFT = 36f

/** A one-day range still labels a complete day total, same as the week columns. */
internal fun dayKwhOnHourAxis(
    totals: Map<LocalDate, DayTotals>,
    from: Instant?,
    to: Instant?,
    zone: ZoneId
): Boolean {
    if (from == null || to == null || !to.isAfter(from)) return false
    var day = from.atZone(zone).toLocalDate()
    val last = to.minusMillis(1).atZone(zone).toLocalDate()
    while (!day.isAfter(last)) {
        if (totals[day]?.complete == true) return true
        day = day.plusDays(1)
    }
    return false
}

internal data class WidgetRateWash(val fillAlpha: Int, val edgeAlpha: Int)

/** Buy/sell wash. House use on the widget uses the same values as the app and the website. */
internal fun widgetRateWash(houseOn: Boolean): WidgetRateWash =
    if (houseOn) WidgetRateWash(fillAlpha = 0x1A, edgeAlpha = 0x59) else WidgetRateWash(0x33, 0x8C)

internal data class WidgetDayColumn(val center: Float, val widthAtFullSize: Float)

internal data class WidgetDayLabelPlan(val textSize: Float, val visible: List<Int>)

/**
 * Shrink the day column until every label fits. A column that still overflows at the
 * minimum size is left out, so a partial day on the edge is not clipped.
 */
internal fun planWidgetDayLabels(
    columns: List<WidgetDayColumn>,
    left: Float,
    right: Float,
    fullSize: Float = WIDGET_DAY_LABEL_FULL,
    minSize: Float = WIDGET_DAY_LABEL_MIN
): WidgetDayLabelPlan {
    if (columns.isEmpty() || fullSize <= 0f) return WidgetDayLabelPlan(fullSize, emptyList())
    var size = fullSize
    while (size > minSize) {
        if (columns.indices.all { fitsWidgetColumn(columns[it], size, fullSize, left, right) }) {
            return WidgetDayLabelPlan(size, columns.indices.toList())
        }
        size -= 1f
    }
    val visible = columns.indices.filter { fitsWidgetColumn(columns[it], minSize, fullSize, left, right) }
    return WidgetDayLabelPlan(minSize, visible)
}

/** Days whose noon sits inside `[from, to)`. A partial edge day with no noon is unlabeled. */
internal fun daysWithNoonInRange(from: Instant, to: Instant, zone: ZoneId): List<LocalDate> {
    if (!to.isAfter(from)) return emptyList()
    val dates = ArrayList<LocalDate>()
    var day = from.atZone(zone).toLocalDate()
    val last = to.minusMillis(1).atZone(zone).toLocalDate()
    while (!day.isAfter(last) && dates.size < 400) {
        val noon = day.atTime(12, 0).atZone(zone).toInstant()
        if (!noon.isBefore(from) && noon.isBefore(to)) dates.add(day)
        day = day.plusDays(1)
    }
    return dates
}

/**
 * Epoch millis for the chart domain. Double, not Float: Float rounds midnight off by seconds
 * and the closing half-hour then fails the `(start, end]` check.
 */
internal fun chartDomainMillis(from: Instant, to: Instant): Pair<Double, Double> =
    from.toEpochMilli().toDouble() to to.toEpochMilli().toDouble()

/**
 * Drop time that belongs to a day with no label. A labeled day that the range
 * only partly covers stays clipped to the original instants.
 */
internal fun croppedWidgetRange(
    from: Instant,
    to: Instant,
    labeledDays: List<LocalDate>,
    zone: ZoneId
): Pair<Instant, Instant> {
    if (labeledDays.isEmpty() || !to.isAfter(from)) return from to to
    val ordered = labeledDays.sorted()
    val dayStart = ordered.first().atStartOfDay(zone).toInstant()
    val dayEnd = ordered.last().plusDays(1).atStartOfDay(zone).toInstant()
    val cropFrom = if (dayStart.isAfter(from)) dayStart else from
    val cropTo = if (dayEnd.isBefore(to)) dayEnd else to
    return if (cropTo.isAfter(cropFrom)) cropFrom to cropTo else from to to
}

private fun widgetAxis(
    startInstant: Instant,
    endInstant: Instant,
    rangeFrom: Instant?,
    rangeTo: Instant?,
    zone: ZoneId,
    left: Float,
    right: Float,
    points: List<PowerPoint>,
    weather: List<WeatherPoint>,
    layers: ChartLayers
): Pair<Instant, Instant> {
    if (rangeFrom == null || rangeTo == null) return startInstant to endInstant
    val candidates = daysWithNoonInRange(rangeFrom, rangeTo, zone)
    if (candidates.isEmpty()) return startInstant to endInstant
    val dayTotals = if (layers.power) {
        SolarDayLabels.summaries(points, zone).associateBy { it.date }
    } else {
        emptyMap()
    }
    val tempRanges = if (layers.temperature) dayTempRanges(weather, zone) else emptyMap()
    val measure = Paint().apply {
        textSize = WIDGET_DAY_LABEL_FULL
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    val span = (rangeTo.toEpochMilli() - rangeFrom.toEpochMilli()).toFloat().coerceAtLeast(1f)
    val plotW = (right - left).coerceAtLeast(1f)
    fun xOf(time: Instant) = left + ((time.toEpochMilli() - rangeFrom.toEpochMilli()) / span) * plotW
    val columns = candidates.map { day ->
        val name = DayLabel.format(day.atStartOfDay(zone))
        val kwh = dayTotals[day]?.takeIf { it.complete }?.let { Formatters.kwh(it.energyKwh) }
        val temps = tempRanges[day]?.let { compactTemp(it) }
        WidgetDayColumn(
            xOf(day.atTime(12, 0).atZone(zone).toInstant()),
            listOfNotNull(name, kwh, temps).maxOf { measure.measureText(it) }
        )
    }
    val kept = planWidgetDayLabels(columns, left, right).visible.map { candidates[it] }
    return croppedWidgetRange(rangeFrom, rangeTo, kept, zone)
}

private fun fitsWidgetColumn(
    column: WidgetDayColumn,
    size: Float,
    fullSize: Float,
    left: Float,
    right: Float
): Boolean {
    val half = column.widthAtFullSize * (size / fullSize) / 2f
    return column.center - half >= left && column.center + half <= right
}

private enum class AxisUnits { NONE, SOLAR, TEMP, PRECIP, RATES }

private fun axisUnits(layers: ChartLayers, labelRates: Boolean): AxisUnits {
    val labeled = buildList {
        if (layers.power || layers.house) add(AxisUnits.SOLAR)
        if (layers.degrees) add(AxisUnits.TEMP)
        if (layers.precipitation) add(AxisUnits.PRECIP)
        if (labelRates && layers.rates) add(AxisUnits.RATES)
    }
    return labeled.singleOrNull() ?: AxisUnits.NONE
}

@Composable
fun PowerChart(
    points: List<PowerPoint>,
    now: Instant,
    modifier: Modifier = Modifier,
    capacityKw: Double = ForecastSnapshot.SYSTEM_CAPACITY_KW,
    weather: List<WeatherPoint> = emptyList(),
    rangeFrom: Instant? = null,
    rangeTo: Instant? = null,
    layers: ChartLayers = ChartLayers(),
    sunDays: List<SunTimes> = emptyList(),
    isDemo: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
    ecobee: List<EcobeeSample> = emptyList(),
    house: List<HouseSample> = emptyList()
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        if (points.size < 2 && weather.size < 2 && !layers.rates && ecobee.size < 2 && house.isEmpty()) return@Canvas

        val units = axisUnits(layers, labelRates = true)
        val showTempLabels = layers.degrees
        val left = if (showTempLabels || units != AxisUnits.NONE) 52.dp.toPx() else 12.dp.toPx()
        val right = size.width - 12.dp.toPx()
        val dayBaseline = 16.dp.toPx()
        val laneHeight = if (layers.hvac) 9.dp.toPx() else 0f
        val laneGap = if (layers.hvac) 4.dp.toPx() else 0f
        val hourAxis = rangeFrom != null && rangeTo != null &&
            Duration.between(rangeFrom, rangeTo).toHours() in 20..30
        val dayTotals = if (layers.power) {
            SolarDayLabels.summaries(points, zone).associateBy { it.date }
        } else {
            emptyMap()
        }
        val showHourKwh = hourAxis && dayKwhOnHourAxis(dayTotals, rangeFrom, rangeTo, zone)
        val top = 28.dp.toPx() + laneHeight + laneGap
        val bottom = size.height - when {
            hourAxis && showHourKwh -> HOUR_AXIS_KWH_LIFT + 28f
            hourAxis -> 22.dp.toPx()
            layers.power || units == AxisUnits.SOLAR -> 28.dp.toPx()
            else -> 12.dp.toPx()
        }
        val laneTop = top - laneGap - laneHeight
        val width = (right - left).coerceAtLeast(1f)
        val height = (bottom - top).coerceAtLeast(1f)

        val startInstant = rangeFrom ?: points.firstOrNull()?.periodEnd
            ?: weather.firstOrNull()?.time ?: ecobee.firstOrNull()?.at
            ?: house.minByOrNull { it.periodEnd }?.periodEnd
        val endInstant = rangeTo ?: points.lastOrNull()?.periodEnd
            ?: weather.lastOrNull()?.time ?: ecobee.lastOrNull()?.at
            ?: house.maxByOrNull { it.periodEnd }?.periodEnd
        if (startInstant == null || endInstant == null) return@Canvas
        // Float32 epoch millis are ~10s coarse here, which drops a period_end
        // that lands exactly on midnight. Double keeps that instant.
        val (minTime, maxTime) = chartDomainMillis(startInstant, endInstant)
        val span = (maxTime - minTime).coerceAtLeast(1.0)
        val solarMax = ForecastSnapshot.SOLAR_MAX_KW

        fun xOf(time: Instant): Float =
            left + (((time.toEpochMilli() - minTime) / span) * width).toFloat()

        fun yOf(kw: Double): Float =
            bottom - ((kw / solarMax).toFloat().coerceIn(0f, 1f) * height)

        val gridPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#E8EEF7")
            textSize = 28f
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val kwhPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#F5C542")
            textSize = 26f
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val unitPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.parseColor("#E8EEF7")
            textSize = 30f
            isAntiAlias = true
        }

        val native = drawContext.canvas.nativeCanvas
        val from = Instant.ofEpochMilli(minTime.toLong())
        val to = Instant.ofEpochMilli(maxTime.toLong())
        val outdoorForScale = if (layers.temperature) {
            weather.filter { !it.time.isBefore(from) && it.time.isBefore(to) }.map { it.tempF }
        } else {
            emptyList()
        }
        val rawTemps = sharedFahrenheitRange(
            outdoorForScale,
            if (layers.ecobee) ecobee.filter { !it.at.isAfter(now) } else emptyList(),
            from,
            to,
            scaleToData = layers.ecobee,
            pad = !layers.ecobee
        )
        val tempGrid = temperatureGrid(rawTemps.first, rawTemps.second, snapEnds = layers.ecobee)
        val tempMin = tempGrid.min
        val tempMax = tempGrid.max
        val tempSpan = (tempMax - tempMin).takeIf { it > 0.0 } ?: 1.0
        fun yOfTemp(temp: Double): Float =
            bottom - (((temp - tempMin) / tempSpan).toFloat().coerceIn(0f, 1f) * height)
        fun yOfPop(pop: Double): Float =
            bottom - ((pop / ForecastSnapshot.PRECIP_MAX).toFloat().coerceIn(0f, 1f) * height)
        fun yOfRate(cents: Double): Float =
            bottom - (((cents - ForecastSnapshot.RATE_MIN_CENTS) /
                (ForecastSnapshot.RATE_MAX_CENTS - ForecastSnapshot.RATE_MIN_CENTS))
                .toFloat().coerceIn(0f, 1f) * height)

        if (layers.rates) {
            val bands = DteTou.bands(from, to)
            if (layers.buy) drawRateArea(bands, ::xOf, ::yOfRate, SolColors.Buy, quiet = layers.house) { it.cents }
            if (layers.sell) drawRateArea(bands, ::xOf, ::yOfRate, SolColors.Sell, quiet = layers.house) { it.sellCents }
        }

        if (layers.precipitation && weather.size >= 2) {
            val barWidth = (width / weather.size.toFloat()) * 0.65f
            weather.forEach { point ->
                val pop = point.popPercent ?: return@forEach
                if (pop <= 0.0) return@forEach
                val x = xOf(point.time)
                if (x in left..right) {
                    drawRect(
                        color = SolColors.Precip,
                        topLeft = Offset(x - barWidth / 2f, yOfPop(pop)),
                        size = Size(barWidth, bottom - yOfPop(pop))
                    )
                }
            }
        }

        if (showTempLabels) {
            for (tick in tempGrid.ticks) {
                val y = yOfTemp(tick)
                drawLine(SolColors.Grid, Offset(left, y), Offset(right, y), strokeWidth = 1.dp.toPx())
                val labelY = when {
                    abs(tick - tempMax) < 0.01 -> top + 16f
                    abs(tick - tempMin) < 0.01 -> bottom + 6f
                    else -> y + 8f
                }
                native.drawText(formatTempBound(tick), 6f, labelY, unitPaint)
            }
        } else {
            for (step in 0..2) {
                val kw = solarMax * step / 2.0
                val y = yOf(kw)
                drawLine(SolColors.Grid, Offset(left, y), Offset(right, y), strokeWidth = 1.dp.toPx())
            }
        }
        when (units) {
            AxisUnits.SOLAR -> {
                native.drawText("8 kW", 8f, top + 16f, unitPaint)
                native.drawText("4 kW", 8f, yOf(4.0) + 8f, unitPaint)
                native.drawText("0 kW", 8f, bottom + 6f, unitPaint)
            }
            AxisUnits.TEMP -> Unit
            AxisUnits.PRECIP -> {
                native.drawText("100%", 8f, top + 16f, unitPaint)
                native.drawText("50%", 8f, yOfPop(50.0) + 8f, unitPaint)
                native.drawText("0%", 8f, bottom + 6f, unitPaint)
            }
            AxisUnits.RATES -> {
                for (cents in 0..40 step 10) {
                    val y = when (cents) {
                        40 -> top + 16f
                        0 -> bottom + 6f
                        else -> yOfRate(cents.toDouble())
                    }
                    native.drawText("$cents¢", 8f, y, unitPaint)
                }
            }
            AxisUnits.NONE -> Unit
        }

        if (layers.degrees) {
            drawFreezeReference(native, ::yOfTemp, left, right, tempMin, tempMax)
        }

        val ecobeeRuns = if (layers.ecobee) {
            prepareEcobee(ecobee, from, to, width.toInt().coerceAtLeast(1), now = now)
        } else {
            emptyList()
        }
        if (ecobeeRuns.isNotEmpty()) {
            drawEcobeeFills(ecobeeRuns, ::xOf, ::yOfTemp)
        }

        if (layers.solcast) {
            val (past, future) = forecastStrokes(points, now)
            drawSeries(past, ::xOf, ::yOf, SolColors.Forecast, dotted = isDemo, alpha = 0.5f, breakGaps = true)
            drawSeries(future, ::xOf, ::yOf, SolColors.Forecast, dotted = isDemo, breakGaps = true)
        }
        if (layers.enphase) {
            drawSeries(liveStroke(points), ::xOf, ::yOf, SolColors.Live, dotted = isDemo)
        }
        if (layers.house) {
            drawHouseLine(house, from, to, zone, ::xOf, ::yOf)
        }

        if (layers.temperature && weather.size >= 2) {
            drawTempLine(weather, ::xOf, ::yOfTemp, sunDays)
        }
        if (ecobeeRuns.isNotEmpty()) {
            drawEcobeeLines(ecobeeRuns, ::xOf, ::yOfTemp)
        }

        if (!now.isBefore(startInstant) && now.isBefore(endInstant)) {
            val nowX = xOf(now)
            drawLine(
                color = SolColors.Now,
                start = Offset(nowX, top),
                end = Offset(nowX, bottom),
                strokeWidth = 2.dp.toPx()
            )
        }

        val firstDay = Instant.ofEpochMilli(minTime.toLong()).atZone(zone).toLocalDate()
        val lastDay = Instant.ofEpochMilli(maxTime.toLong()).minusSeconds(1).atZone(zone).toLocalDate()
        var day = firstDay
        while (!day.isAfter(lastDay)) {
            val midnight = day.atStartOfDay(zone).toInstant()
            val noon = day.atTime(12, 0).atZone(zone).toInstant()
            val midnightX = xOf(midnight)
            if (midnightX in left..right) {
                drawLine(
                    SolColors.Grid,
                    Offset(midnightX, top),
                    Offset(midnightX, bottom),
                    strokeWidth = 1.dp.toPx()
                )
            }
            val label = DayLabel.format(day.atStartOfDay(zone))
            val labelX = xOf(noon)
            if (labelX in left..right) {
                if (!hourAxis) {
                    native.drawText(label, labelX, dayBaseline, gridPaint)
                }
                if (layers.power) {
                    val totals = dayTotals[day]
                    if (totals?.complete == true) {
                        native.drawText(
                            Formatters.kwh(totals.energyKwh),
                            labelX,
                            size.height - 6f,
                            kwhPaint
                        )
                    }
                }
            }
            day = day.plusDays(1)
        }
        if (hourAxis) {
            val hourLabelY = if (showHourKwh) size.height - 6f - HOUR_AXIS_KWH_LIFT else size.height - 8f
            drawHourAxis(native, rangeFrom, rangeTo, zone, ::xOf, left, right, top, bottom, hourLabelY)
        }

        if (isDemo) {
            drawDemoWatermark(native, left, top, right, bottom)
        }
        if (layers.hvac) {
            val trackRight = when {
                now.isBefore(startInstant) -> left
                !now.isBefore(endInstant) -> right
                else -> xOf(now)
            }
            drawRuntimeLane(
                hvacRuns(ecobee, from, to, now),
                ::xOf,
                left,
                trackRight,
                right,
                laneTop,
                laneHeight
            )
            if (!now.isBefore(startInstant) && now.isBefore(endInstant)) {
                drawLine(
                    color = SolColors.Now,
                    start = Offset(xOf(now), laneTop),
                    end = Offset(xOf(now), top),
                    strokeWidth = 2.dp.toPx()
                )
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHourAxis(
    canvas: AndroidCanvas,
    from: Instant,
    to: Instant,
    zone: ZoneId,
    xOf: (Instant) -> Float,
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    labelY: Float
) {
    val paint = Paint().apply {
        color = android.graphics.Color.parseColor("#E8EEF7")
        textSize = 22f
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    var cursor = from.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
    if (cursor.isBefore(from)) cursor = cursor.plus(Duration.ofHours(3))
    while (cursor.isBefore(to)) {
        val hour = cursor.atZone(zone).hour
        if (hour % 3 == 0) {
            val x = xOf(cursor)
            if (x in left..right) {
                drawLine(SolColors.Grid, Offset(x, top), Offset(x, bottom), strokeWidth = 1.dp.toPx())
                if (x > left + 28f && x < right - 28f) {
                    canvas.drawText(hourClock(hour), x, labelY, paint)
                }
            }
        }
        cursor = cursor.plus(Duration.ofHours(3))
    }
}

private fun hourClock(hour: Int): String = when (hour) {
    0 -> "12a"
    12 -> "12p"
    in 1..11 -> "${hour}a"
    else -> "${hour - 12}p"
}

private fun compactTemp(range: DayTempRange): String =
    if (range.lowF == range.highF) "${range.lowF}" else "${range.lowF}-${range.highF}"

private fun drawTempRangeLabel(
    canvas: AndroidCanvas,
    range: DayTempRange,
    centerX: Float,
    baselineY: Float,
    textSize: Float,
    compact: Boolean = false
) {
    fun paint(color: Int) = Paint().apply {
        this.color = color
        this.textSize = textSize
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    val text = if (!compact) range.label else compactTemp(range)
    canvas.widgetText(text, centerX, baselineY, paint(SolColors.Ink.toArgb()))
}

private fun drawDemoWatermark(
    canvas: AndroidCanvas,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float
) {
    val cx = (left + right) / 2f
    val cy = (top + bottom) / 2f
    val width = (right - left).coerceAtLeast(1f)
    val paint = Paint().apply {
        color = 0xFFE8EEF7.toInt()
        alpha = 58
        textSize = (width * 0.16f).coerceIn(40f, 92f)
        isFakeBoldText = true
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }
    canvas.save()
    canvas.rotate(-22f, cx, cy)
    canvas.drawText("DEMO DATA", cx, cy + paint.textSize * 0.35f, paint)
    canvas.restore()
}

private fun contiguousSeries(series: List<PowerPoint>): List<List<PowerPoint>> {
    if (series.isEmpty()) return emptyList()
    val runs = ArrayList<List<PowerPoint>>()
    val current = ArrayList<PowerPoint>()
    for (point in series) {
        val previous = current.lastOrNull()
        if (previous != null && Duration.between(previous.periodEnd, point.periodEnd) > SolarDayLabels.MAX_GAP) {
            runs.add(current.toList())
            current.clear()
        }
        current.add(point)
    }
    if (current.isNotEmpty()) runs.add(current.toList())
    return runs
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHouseLine(
    samples: List<HouseSample>,
    from: Instant,
    to: Instant,
    zone: ZoneId,
    xOf: (Instant) -> Float,
    yOf: (Double) -> Float
) {
    val plotted = housePlotSamples(samples, from, to, zone)
    val bucket = if (houseDetailIsHalfHour(from, to)) HOUSE_BUCKET else HOUSE_HOUR
    val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    for (run in houseStepRuns(plotted, bucket)) {
        if (run.size < 2) continue
        val path = ComposePath()
        run.forEachIndexed { index, vertex ->
            val x = xOf(vertex.at)
            val y = yOf(vertex.kw)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, SolColors.House, style = stroke)
    }
    val capY = yOf(HOUSE_SCALE_MAX_KW)
    val half = 4.5.dp.toPx()
    val rise = 7.dp.toPx()
    for (sample in houseClippedSamples(plotted)) {
        val x = xOf(sample.periodEnd.minus(bucket.dividedBy(2)))
        val cap = ComposePath()
        cap.moveTo(x, capY - rise)
        cap.lineTo(x - half, capY)
        cap.lineTo(x + half, capY)
        cap.close()
        drawPath(cap, SolColors.House)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSeries(
    series: List<PowerPoint>,
    xOf: (Instant) -> Float,
    yOf: (Double) -> Float,
    color: Color,
    dotted: Boolean = false,
    alpha: Float = 1f,
    breakGaps: Boolean = false
) {
    if (breakGaps) {
        contiguousSeries(series).forEach { run ->
            drawSeries(run, xOf, yOf, color, dotted, alpha, breakGaps = false)
        }
        return
    }
    if (series.size < 2) return
    val line = ComposePath()
    val fill = ComposePath()
    series.forEachIndexed { index, point ->
        val x = xOf(point.periodEnd)
        val y = yOf(point.kw)
        if (index == 0) {
            line.moveTo(x, y)
            fill.moveTo(x, yOf(0.0))
            fill.lineTo(x, y)
        } else {
            line.lineTo(x, y)
            fill.lineTo(x, y)
        }
    }
    fill.lineTo(xOf(series.last().periodEnd), yOf(0.0))
    fill.close()
    if (!dotted) {
        drawPath(
            path = fill,
            brush = Brush.verticalGradient(
                colors = listOf(color.copy(alpha = 0.35f * alpha), color.copy(alpha = 0.02f * alpha))
            )
        )
    }
    val strokeW = 3.dp.toPx()
    drawPath(
        path = line,
        color = color.copy(alpha = alpha),
        style = Stroke(
            width = strokeW,
            cap = StrokeCap.Round,
            pathEffect = if (dotted) {
                PathEffect.dashPathEffect(floatArrayOf(strokeW, strokeW * 1.8f), 0f)
            } else {
                null
            }
        )
    )
}

private fun coreTempColor(night: Boolean): Color =
    if (night) SolColors.Temp.copy(alpha = NIGHT_ALPHA) else SolColors.Temp

private fun coreTempArgb(night: Boolean): Int {
    val a = if (night) (0xFF * NIGHT_ALPHA).toInt().coerceIn(0, 0xFF) else 0xFF
    return (SolColors.Temp.toArgb() and 0x00FFFFFF) or (a shl 24)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFreezeReference(
    native: android.graphics.Canvas,
    yOfTemp: (Double) -> Float,
    left: Float,
    right: Float,
    tempMin: Double,
    tempMax: Double
) {
    if (!(tempMin < FREEZE_F && tempMax > FREEZE_F)) return
    val y = yOfTemp(FREEZE_F)
    drawLine(
        color = Color.White.copy(alpha = 0.25f),
        start = Offset(left, y),
        end = Offset(right, y),
        strokeWidth = 1.dp.toPx(),
        cap = StrokeCap.Round,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(1.5.dp.toPx(), 3.dp.toPx()))
    )
    val text = "32°"
    val label = android.graphics.Paint().apply {
        color = 0xEBFFFFFF.toInt()
        textSize = 22f
        isAntiAlias = true
        textAlign = android.graphics.Paint.Align.LEFT
    }
    val textWidth = label.measureText(text)
    val boxLeft = left + 6f
    val boxTop = y - 18f
    drawRoundRect(
        color = Color(0xFF0B1220).copy(alpha = 0.88f),
        topLeft = Offset(boxLeft, boxTop),
        size = Size(textWidth + 12f, 20f),
        cornerRadius = CornerRadius(4f, 4f)
    )
    native.drawText(text, boxLeft + 6f, y - 3f, label)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTempLine(
    weather: List<WeatherPoint>,
    xOf: (Instant) -> Float,
    yOfTemp: (Double) -> Float,
    sunDays: List<SunTimes>
) {
    val stroke = TEMP_STROKE_DP.dp.toPx()
    val nightDash = PathEffect.dashPathEffect(
        floatArrayOf(NIGHT_DASH_ON_DP.dp.toPx(), NIGHT_DASH_OFF_DP.dp.toPx()),
        0f
    )
    for (i in 0 until weather.lastIndex) {
        val a = weather[i]
        val b = weather[i + 1]
        val x1 = xOf(a.time)
        val y1 = yOfTemp(a.tempF)
        val x2 = xOf(b.time)
        val y2 = yOfTemp(b.tempF)
        val splits = (listOf(0f, 1f) + sunEventFractions(a.time, b.time, sunDays)).distinct().sorted()
        for (s in 0 until splits.lastIndex) {
            val t0 = splits[s]
            val t1 = splits[s + 1]
            val midT = (t0 + t1) / 2f
            val midMillis = a.time.toEpochMilli() +
                ((b.time.toEpochMilli() - a.time.toEpochMilli()) * midT).toLong()
            val night = isNight(Instant.ofEpochMilli(midMillis), sunDays)
            val start = Offset(x1 + (x2 - x1) * t0, y1 + (y2 - y1) * t0)
            val end = Offset(x1 + (x2 - x1) * t1, y1 + (y2 - y1) * t1)
            drawLine(
                color = coreTempColor(night),
                start = start,
                end = end,
                strokeWidth = stroke,
                cap = if (night) StrokeCap.Butt else StrokeCap.Round,
                pathEffect = if (night) nightDash else null
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRuntimeLane(
    runs: List<HvacRun>,
    xOf: (Instant) -> Float,
    left: Float,
    trackRight: Float,
    right: Float,
    laneTop: Float,
    laneHeight: Float
) {
    if (laneHeight < 1f || right <= left) return
    val trackEnd = trackRight.coerceIn(left, right)
    if (trackEnd - left >= 1f) {
        val trackRadius = CornerRadius(laneHeight / 2f, laneHeight / 2f)
        drawRoundRect(
            color = Color.White.copy(alpha = 0.08f),
            topLeft = Offset(left, laneTop),
            size = Size(trackEnd - left, laneHeight),
            cornerRadius = trackRadius
        )
    }
    for (run in runs) {
        val x1 = xOf(run.start).coerceIn(left, right)
        val x2 = xOf(run.end).coerceIn(left, right)
        val span = x2 - x1
        if (span < 1f) continue
        val radius = min(laneHeight / 2f, span / 2f)
        val color = when (run.source) {
            HvacSource.HEAT_PUMP -> SolColors.HeatPump
            HvacSource.AUX -> SolColors.AuxHeat
            HvacSource.COOL -> SolColors.CoolRun
        }
        drawRoundRect(
            color = color,
            topLeft = Offset(x1, laneTop),
            size = Size(span, laneHeight),
            cornerRadius = CornerRadius(radius, radius)
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRateArea(
    bands: List<DteTou.Band>,
    xOf: (Instant) -> Float,
    yOf: (Double) -> Float,
    color: Color,
    quiet: Boolean = false,
    centsOf: (DteTou.Period) -> Double
) {
    if (bands.isEmpty()) return
    val baseline = yOf(ForecastSnapshot.RATE_MIN_CENTS)
    val ceiling = yOf(ForecastSnapshot.RATE_MAX_CENTS)
    val path = ComposePath()
    val edge = ComposePath()
    path.moveTo(xOf(bands.first().start), baseline)
    bands.forEachIndexed { index, band ->
        val y = yOf(centsOf(band.period))
        val x1 = xOf(band.start)
        val x2 = xOf(band.end)
        path.lineTo(x1, y)
        path.lineTo(x2, y)
        if (index == 0) edge.moveTo(x1, y) else edge.lineTo(x1, y)
        edge.lineTo(x2, y)
    }
    path.lineTo(xOf(bands.last().end), baseline)
    path.close()
    val fillAlpha = if (quiet) 0.10f else 0.20f
    val edgeAlpha = if (quiet) 0.35f else 0.55f
    drawPath(
        path,
        Brush.verticalGradient(
            colors = listOf(color.copy(alpha = fillAlpha), Color.Transparent),
            startY = ceiling,
            endY = baseline
        )
    )
    drawPath(
        edge,
        color.copy(alpha = edgeAlpha),
        style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Butt)
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawEcobeeFills(
    runs: List<List<EcobeeMark>>,
    xOf: (Instant) -> Float,
    yOfTemp: (Double) -> Float
) {
    for (run in runs) {
        for (piece in ecobeeFillPieces(run)) {
            val path = ComposePath()
            piece.points.forEachIndexed { index, vertex ->
                val x = xOf(vertex.at)
                val y = yOfTemp(vertex.indoorF)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            for (vertex in piece.points.asReversed()) {
                path.lineTo(xOf(vertex.at), yOfTemp(vertex.setF ?: vertex.indoorF))
            }
            path.close()
            val cooling = piece.fill == EcobeeFill.COOLING
            val color = if (cooling) SolColors.CoolGap else SolColors.HeatGap
            drawPath(path, color.copy(alpha = if (cooling) COOLING_FILL_ALPHA else HEATING_FILL_ALPHA))
        }
    }
}

/** House-temp line color: amber below the setpoint, blue above it, neutral while on target. */
private fun houseTempColor(band: EcobeeBand): Color = when (band) {
    EcobeeBand.COOLING -> SolColors.CoolGap
    EcobeeBand.HEATING -> SolColors.HeatGap
    EcobeeBand.DEADBAND -> SolColors.HouseTempOnTarget
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawEcobeeLines(
    runs: List<List<EcobeeMark>>,
    xOf: (Instant) -> Float,
    yOfTemp: (Double) -> Float
) {
    // The house-temp line is 1.5dp and drawn first, so the 1dp setpoint hairline
    // covers it wherever the house sits on target.
    val stroke = Stroke(width = HOUSE_TEMP_DP.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val hairline = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Butt)
    for (run in runs) {
        for (piece in ecobeeLinePieces(run)) {
            val color = houseTempColor(piece.band)
            if (piece.points.size == 1) {
                val only = piece.points[0]
                drawCircle(color, radius = HOUSE_TEMP_DP.dp.toPx() / 2f, center = Offset(xOf(only.at), yOfTemp(only.indoorF)))
                continue
            }
            val path = ComposePath()
            piece.points.forEachIndexed { index, vertex ->
                val x = xOf(vertex.at)
                val y = yOfTemp(vertex.indoorF)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color, style = stroke)
        }
        val setpoint = ComposePath()
        var drawing = false
        for (mark in run) {
            val set = mark.setF
            if (set == null) {
                drawing = false
                continue
            }
            val x = xOf(mark.at)
            val y = yOfTemp(set)
            if (!drawing) {
                setpoint.moveTo(x, y)
                drawing = true
            } else {
                setpoint.lineTo(x, y)
            }
        }
        drawPath(setpoint, SolColors.Setpoint, style = hairline)
    }
}

// Widget chart halo, so labels and lines stay legible on any wallpaper.
// A single soft shadow (the spec's 0 1px 3px, black at 60%) left light labels washed
// out on a white wallpaper, so each label and line is drawn over stacked blurred black
// copies: one tight dark outline (blur 1dp, drawn twice) and one soft shadow
// (blur 3dp, 1dp down). Over a dark wallpaper the black copies barely show.
private const val WIDGET_SHADOW = 0x99000000.toInt()
private const val WIDGET_HALO = 0xE6000000.toInt()
private const val WIDGET_SHADOW_BLUR = 3f * BITMAP_PX_PER_DP
private const val WIDGET_HALO_BLUR = 1f * BITMAP_PX_PER_DP
private const val WIDGET_SHADOW_DY = 1f * BITMAP_PX_PER_DP

private fun Paint.widgetHalo(color: Int, blur: Float) = Paint(this).apply {
    clearShadowLayer()
    this.color = color
    maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
}

private fun AndroidCanvas.widgetText(text: String, x: Float, y: Float, paint: Paint) {
    val soft = paint.widgetHalo(WIDGET_SHADOW, WIDGET_SHADOW_BLUR)
    val tight = paint.widgetHalo(WIDGET_HALO, WIDGET_HALO_BLUR)
    drawText(text, x, y + WIDGET_SHADOW_DY, soft)
    drawText(text, x, y, tight)
    drawText(text, x, y, tight)
    drawText(text, x, y, paint)
}

private fun AndroidCanvas.widgetLine(x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint) {
    val soft = paint.widgetHalo(WIDGET_SHADOW, WIDGET_SHADOW_BLUR)
    val tight = paint.widgetHalo(WIDGET_HALO, WIDGET_HALO_BLUR)
    drawLine(x1, y1 + WIDGET_SHADOW_DY, x2, y2 + WIDGET_SHADOW_DY, soft)
    drawLine(x1, y1, x2, y2, tight)
    drawLine(x1, y1, x2, y2, tight)
    drawLine(x1, y1, x2, y2, paint)
}

private fun AndroidCanvas.widgetPath(path: Path, paint: Paint) {
    val soft = paint.widgetHalo(WIDGET_SHADOW, WIDGET_SHADOW_BLUR)
    val tight = paint.widgetHalo(WIDGET_HALO, WIDGET_HALO_BLUR)
    save()
    translate(0f, WIDGET_SHADOW_DY)
    drawPath(path, soft)
    restore()
    drawPath(path, tight)
    drawPath(path, tight)
    drawPath(path, paint)
}

object ChartBitmapRenderer {
    fun render(
        points: List<PowerPoint>,
        now: Instant,
        width: Int,
        height: Int,
        capacityKw: Double = ForecastSnapshot.SYSTEM_CAPACITY_KW,
        rangeFrom: Instant? = null,
        rangeTo: Instant? = null,
        weather: List<WeatherPoint> = emptyList(),
        layers: ChartLayers = ChartLayers(),
        sunDays: List<SunTimes> = emptyList(),
        isDemo: Boolean = false,
        ecobee: List<EcobeeSample> = emptyList(),
        house: List<HouseSample> = emptyList()
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width.coerceAtLeast(8), height.coerceAtLeast(8), Bitmap.Config.ARGB_8888)
        if (points.size < 2 && weather.size < 2 && !layers.rates && ecobee.size < 2 && house.isEmpty()) return bitmap
        val canvas = AndroidCanvas(bitmap)
        canvas.drawColor(0x00152136)

        val units = axisUnits(layers, labelRates = false)
        val showTempLabels = layers.degrees
        val left = if (showTempLabels || units != AxisUnits.NONE) 52f else 8f
        val right = width - 8f
        val dayBaseline = 36f
        val tempBaseline = 84f
        val top = if (layers.temperature) 100f else 52f
        val bottom = height - if (layers.power) 52f else 8f
        val chartW = (right - left).coerceAtLeast(1f)
        val chartH = (bottom - top).coerceAtLeast(1f)
        val startInstant = rangeFrom ?: points.firstOrNull()?.periodEnd
            ?: weather.firstOrNull()?.time ?: ecobee.firstOrNull()?.at
            ?: house.minByOrNull { it.periodEnd }?.periodEnd
        val endInstant = rangeTo ?: points.lastOrNull()?.periodEnd
            ?: weather.lastOrNull()?.time ?: ecobee.lastOrNull()?.at
            ?: house.maxByOrNull { it.periodEnd }?.periodEnd
        if (startInstant == null || endInstant == null) return bitmap
        val zone = ZoneId.systemDefault()
        val (axisFrom, axisTo) = widgetAxis(startInstant, endInstant, rangeFrom, rangeTo, zone, left, right, points, weather, layers)
        val (minTime, maxTime) = chartDomainMillis(axisFrom, axisTo)
        val span = (maxTime - minTime).coerceAtLeast(1.0)
        val solarMax = ForecastSnapshot.SOLAR_MAX_KW

        fun xOf(time: Instant) = left + (((time.toEpochMilli() - minTime) / span) * chartW).toFloat()
        fun yOf(kw: Double) = bottom - ((kw / solarMax).toFloat().coerceIn(0f, 1f) * chartH)

        val from = Instant.ofEpochMilli(minTime.toLong())
        val to = Instant.ofEpochMilli(maxTime.toLong())
        val outdoorForScale = if (layers.temperature) {
            weather.filter { !it.time.isBefore(from) && it.time.isBefore(to) }.map { it.tempF }
        } else {
            emptyList()
        }
        val rawTemps = sharedFahrenheitRange(
            outdoorForScale,
            if (layers.ecobee) ecobee.filter { !it.at.isAfter(now) } else emptyList(),
            from,
            to,
            scaleToData = layers.ecobee,
            pad = !layers.ecobee
        )
        val tempGrid = temperatureGrid(rawTemps.first, rawTemps.second, snapEnds = layers.ecobee, padTop = true)
        val tempMin = tempGrid.min
        val tempMax = tempGrid.max
        val tempSpan = (tempMax - tempMin).takeIf { it > 0.0 } ?: 1.0

        fun yOfTemp(temp: Double) =
            bottom - (((temp - tempMin) / tempSpan).toFloat().coerceIn(0f, 1f) * chartH)
        fun yOfPop(pop: Double) =
            bottom - ((pop / ForecastSnapshot.PRECIP_MAX).toFloat().coerceIn(0f, 1f) * chartH)
        fun yOfRate(cents: Double) =
            bottom - (((cents - ForecastSnapshot.RATE_MIN_CENTS) /
                (ForecastSnapshot.RATE_MAX_CENTS - ForecastSnapshot.RATE_MIN_CENTS))
                .toFloat().coerceIn(0f, 1f) * chartH)

        if (layers.rates) {
            val bands = DteTou.bands(from, to)
            if (layers.buy) {
                drawAndroidRateArea(canvas, bands, ::xOf, ::yOfRate, 0xFFE57FD8.toInt(), quiet = layers.house) { it.cents }
            }
            if (layers.sell) {
                drawAndroidRateArea(canvas, bands, ::xOf, ::yOfRate, 0xFF7BD88F.toInt(), quiet = layers.house) { it.sellCents }
            }
        }

        if (layers.precipitation && weather.size >= 2) {
            val barWidth = (chartW / weather.size.toFloat()) * 0.65f
            val precipPaint = Paint().apply {
                color = 0x664DD0C8
                isAntiAlias = false
            }
            weather.forEach { point ->
                val pop = point.popPercent ?: return@forEach
                if (pop <= 0.0) return@forEach
                val x = xOf(point.time)
                if (x in left..right) {
                    canvas.drawRect(x - barWidth / 2f, yOfPop(pop), x + barWidth / 2f, bottom, precipPaint)
                }
            }
        }

        val grid = Paint().apply {
            color = 0x40FFFFFF
            strokeWidth = 1.5f
            isAntiAlias = true
        }
        if (!showTempLabels) {
            for (step in 0..2) {
                val y = yOf(solarMax * step / 2.0)
                canvas.drawLine(left, y, right, y, grid)
            }
        }

        val unitPaint = Paint().apply {
            color = 0xFFE8EEF7.toInt()
            textSize = 26f
            isAntiAlias = true
        }
        // °F axis labels: near-white, medium weight, same halo as the day labels.
        val tempLabelPaint = Paint(unitPaint).apply {
            color = 0xFFF3EFE6.toInt()
            typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(Typeface.DEFAULT, 500, false)
            } else {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        }
        if (showTempLabels) {
            for (tick in tempGrid.ticks) {
                val y = yOfTemp(tick)
                canvas.drawLine(left, y, right, y, grid)
                val labelY = when {
                    abs(tick - tempMax) < 0.01 -> top + 16f
                    abs(tick - tempMin) < 0.01 -> bottom
                    else -> y + 8f
                }
                canvas.widgetText(formatTempBound(tick), 2f, labelY, tempLabelPaint)
            }
        }
        when (units) {
            AxisUnits.SOLAR -> {
                canvas.widgetText("8 kW", 2f, top + 16f, unitPaint)
                canvas.widgetText("4 kW", 2f, yOf(4.0) + 8f, unitPaint)
                canvas.widgetText("0 kW", 2f, bottom, unitPaint)
            }
            AxisUnits.TEMP -> Unit
            AxisUnits.PRECIP -> {
                canvas.widgetText("100%", 2f, top + 16f, unitPaint)
                canvas.widgetText("50%", 2f, yOfPop(50.0) + 8f, unitPaint)
                canvas.widgetText("0%", 2f, bottom, unitPaint)
            }
            AxisUnits.RATES, AxisUnits.NONE -> Unit
        }

        val dayTotals = if (layers.power) {
            SolarDayLabels.summaries(points, zone).associateBy { it.date }
        } else {
            emptyMap()
        }
        val tempRanges = if (layers.temperature) dayTempRanges(weather, zone) else emptyMap()
        val day = Instant.ofEpochMilli(minTime.toLong()).atZone(zone).toLocalDate()
        val lastDay = Instant.ofEpochMilli(maxTime.toLong()).minusSeconds(1).atZone(zone).toLocalDate()
        val measure = Paint().apply {
            textSize = WIDGET_DAY_LABEL_FULL
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
        }
        val columns = ArrayList<WidgetDayColumn>()
        val columnDays = ArrayList<LocalDate>()
        var cursor = day
        while (!cursor.isAfter(lastDay)) {
            val midnightX = xOf(cursor.atStartOfDay(zone).toInstant())
            if (midnightX in left..right) {
                canvas.drawLine(midnightX, top, midnightX, bottom, grid)
            }
            val labelX = xOf(cursor.atTime(12, 0).atZone(zone).toInstant())
            if (labelX in left..right) {
                val name = DayLabel.format(cursor.atStartOfDay(zone))
                val kwh = dayTotals[cursor]?.takeIf { it.complete }?.let { Formatters.kwh(it.energyKwh) }
                val temps = tempRanges[cursor]?.let { compactTemp(it) }
                val width = listOfNotNull(name, kwh, temps).maxOf { measure.measureText(it) }
                columns.add(WidgetDayColumn(labelX, width))
                columnDays.add(cursor)
            }
            cursor = cursor.plusDays(1)
        }
        val labelPlan = planWidgetDayLabels(columns, left, right)
        val dayPaint = Paint().apply {
            color = 0xFFE8EEF7.toInt()
            textSize = labelPlan.textSize
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
        }
        val kwhPaint = Paint().apply {
            color = 0xFFF5C542.toInt()
            textSize = labelPlan.textSize
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
        }
        for (index in labelPlan.visible) {
            val shown = columnDays[index]
            val labelX = columns[index].center
            canvas.widgetText(DayLabel.format(shown.atStartOfDay(zone)), labelX, dayBaseline, dayPaint)
            if (layers.power) {
                val totals = dayTotals[shown]
                if (totals?.complete == true) {
                    canvas.widgetText(Formatters.kwh(totals.energyKwh), labelX, height - 8f, kwhPaint)
                }
            }
            val temps = tempRanges[shown]
            if (temps != null) {
                drawTempRangeLabel(canvas, temps, labelX, tempBaseline, labelPlan.textSize, compact = true)
            }
        }

        if (layers.degrees) {
            drawAndroidFreezeReference(canvas, ::yOfTemp, left, right, tempMin, tempMax)
        }

        val ecobeeRuns = if (layers.ecobee) {
            prepareEcobee(ecobee, from, to, chartW.toInt().coerceAtLeast(1), now = now)
        } else {
            emptyList()
        }
        if (ecobeeRuns.isNotEmpty()) {
            drawAndroidEcobeeFills(canvas, ecobeeRuns, ::xOf, ::yOfTemp)
        }

        if (layers.solcast) {
            val (past, future) = forecastStrokes(points, now)
            drawAndroidSeries(canvas, past, ::xOf, ::yOf, 0xFFF5C542.toInt(), bottom, dotted = isDemo, alpha = 0.5f, breakGaps = true)
            drawAndroidSeries(canvas, future, ::xOf, ::yOf, 0xFFF5C542.toInt(), bottom, dotted = isDemo, breakGaps = true)
        }
        if (layers.enphase) {
            drawAndroidSeries(canvas, liveStroke(points), ::xOf, ::yOf, 0xFF2EE6A6.toInt(), bottom, dotted = isDemo)
        }
        if (layers.house) {
            drawAndroidHouseLine(canvas, house, from, to, zone, ::xOf, ::yOf)
        }

        if (layers.temperature && weather.size >= 2) {
            drawAndroidTempLine(canvas, weather, ::xOf, ::yOfTemp, sunDays)
        }
        if (ecobeeRuns.isNotEmpty()) {
            drawAndroidEcobeeLines(canvas, ecobeeRuns, ::xOf, ::yOfTemp)
        }

        val nowPaint = Paint().apply {
            color = 0x99FFFFFF.toInt()
            strokeWidth = 3f
            isAntiAlias = true
        }
        val nowX = xOf(now).coerceIn(left, right)
        canvas.widgetLine(nowX, top, nowX, bottom, nowPaint)
        if (isDemo) {
            drawDemoWatermark(canvas, left, top, right, bottom)
        }
        return bitmap
    }

    private fun drawAndroidHouseLine(
        canvas: AndroidCanvas,
        samples: List<HouseSample>,
        from: Instant,
        to: Instant,
        zone: ZoneId,
        xOf: (Instant) -> Float,
        yOf: (Double) -> Float
    ) {
        val plotted = housePlotSamples(samples, from, to, zone)
        val bucket = if (houseDetailIsHalfHour(from, to)) HOUSE_BUCKET else HOUSE_HOUR
        val paint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * BITMAP_PX_PER_DP
            color = 0xFFB39DDB.toInt()
            strokeCap = Paint.Cap.BUTT
            strokeJoin = Paint.Join.MITER
        }
        for (run in houseStepRuns(plotted, bucket)) {
            if (run.size < 2) continue
            val path = Path()
            run.forEachIndexed { index, vertex ->
                val x = xOf(vertex.at)
                val y = yOf(vertex.kw)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.widgetPath(path, paint)
        }
        val capPaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.FILL
            color = 0xFFB39DDB.toInt()
        }
        val capY = yOf(HOUSE_SCALE_MAX_KW)
        val half = 4.5f * BITMAP_PX_PER_DP
        val rise = 7f * BITMAP_PX_PER_DP
        for (sample in houseClippedSamples(plotted)) {
            val x = xOf(sample.periodEnd.minus(bucket.dividedBy(2)))
            val cap = Path()
            cap.moveTo(x, capY - rise)
            cap.lineTo(x - half, capY)
            cap.lineTo(x + half, capY)
            cap.close()
            canvas.drawPath(cap, capPaint)
        }
    }

    private fun drawAndroidSeries(
        canvas: AndroidCanvas,
        series: List<PowerPoint>,
        xOf: (Instant) -> Float,
        yOf: (Double) -> Float,
        color: Int,
        baseline: Float,
        dotted: Boolean = false,
        alpha: Float = 1f,
        breakGaps: Boolean = false
    ) {
        if (breakGaps) {
            contiguousSeries(series).forEach { run ->
                drawAndroidSeries(canvas, run, xOf, yOf, color, baseline, dotted, alpha, breakGaps = false)
            }
            return
        }
        if (series.size < 2) return
        val linePath = Path()
        val fillPath = Path()
        series.forEachIndexed { index, point ->
            val x = xOf(point.periodEnd)
            val y = yOf(point.kw)
            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, baseline)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(xOf(series.last().periodEnd), baseline)
        fillPath.close()

        if (!dotted) {
            val fillPaint = Paint().apply {
                isAntiAlias = true
                style = Paint.Style.FILL
                val wash = (0x59 * alpha).toInt().coerceIn(0, 255)
                shader = LinearGradient(
                    0f, 0f, 0f, baseline,
                    color and 0x00FFFFFF or (wash shl 24),
                    color and 0x00FFFFFF,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawPath(fillPath, fillPaint)
        }
        val linePaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            this.color = color
            this.alpha = (255f * alpha).toInt().coerceIn(0, 255)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            if (dotted) {
                pathEffect = DashPathEffect(floatArrayOf(3.5f, 7f), 0f)
            }
        }
        canvas.widgetPath(linePath, linePaint)
    }

    private fun drawAndroidRateArea(
        canvas: AndroidCanvas,
        bands: List<DteTou.Band>,
        xOf: (Instant) -> Float,
        yOf: (Double) -> Float,
        color: Int,
        quiet: Boolean = false,
        centsOf: (DteTou.Period) -> Double
    ) {
        if (bands.isEmpty()) return
        val baseline = yOf(ForecastSnapshot.RATE_MIN_CENTS)
        val ceiling = yOf(ForecastSnapshot.RATE_MAX_CENTS)
        val path = Path()
        val edge = Path()
        path.moveTo(xOf(bands.first().start), baseline)
        bands.forEachIndexed { index, band ->
            val y = yOf(centsOf(band.period))
            val x1 = xOf(band.start)
            val x2 = xOf(band.end)
            path.lineTo(x1, y)
            path.lineTo(x2, y)
            if (index == 0) edge.moveTo(x1, y) else edge.lineTo(x1, y)
            edge.lineTo(x2, y)
        }
        path.lineTo(xOf(bands.last().end), baseline)
        path.close()
        val rgb = color and 0x00FFFFFF
        val wash = widgetRateWash(quiet)
        val fill = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.FILL
            shader = LinearGradient(
                0f,
                ceiling,
                0f,
                baseline,
                rgb or (wash.fillAlpha shl 24),
                rgb,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(path, fill)
        val edgePaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = 2f
            this.color = rgb or (wash.edgeAlpha shl 24)
            strokeCap = Paint.Cap.BUTT
            strokeJoin = Paint.Join.MITER
        }
        canvas.drawPath(edge, edgePaint)
    }

    private fun drawAndroidTempLine(
        canvas: AndroidCanvas,
        weather: List<WeatherPoint>,
        xOf: (Instant) -> Float,
        yOfTemp: (Double) -> Float,
        sunDays: List<SunTimes>
    ) {
        val stroke = TEMP_STROKE_DP * BITMAP_PX_PER_DP
        val paint = Paint().apply {
            strokeWidth = stroke
            isAntiAlias = true
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        val nightDash = DashPathEffect(
            floatArrayOf(NIGHT_DASH_ON_DP * BITMAP_PX_PER_DP, NIGHT_DASH_OFF_DP * BITMAP_PX_PER_DP),
            0f
        )
        for (i in 0 until weather.lastIndex) {
            val a = weather[i]
            val b = weather[i + 1]
            val x1 = xOf(a.time)
            val y1 = yOfTemp(a.tempF)
            val x2 = xOf(b.time)
            val y2 = yOfTemp(b.tempF)
            val splits = (listOf(0f, 1f) + sunEventFractions(a.time, b.time, sunDays)).distinct().sorted()
            for (s in 0 until splits.lastIndex) {
                val t0 = splits[s]
                val t1 = splits[s + 1]
                val midT = (t0 + t1) / 2f
                val midMillis = a.time.toEpochMilli() +
                    ((b.time.toEpochMilli() - a.time.toEpochMilli()) * midT).toLong()
                val night = isNight(Instant.ofEpochMilli(midMillis), sunDays)
                val xStart = x1 + (x2 - x1) * t0
                val yStart = y1 + (y2 - y1) * t0
                val xEnd = x1 + (x2 - x1) * t1
                val yEnd = y1 + (y2 - y1) * t1
                paint.color = coreTempArgb(night)
                paint.strokeWidth = stroke
                paint.strokeCap = if (night) Paint.Cap.BUTT else Paint.Cap.ROUND
                paint.pathEffect = if (night) nightDash else null
                canvas.widgetLine(xStart, yStart, xEnd, yEnd, paint)
            }
        }
    }

    private fun drawAndroidFreezeReference(
        canvas: AndroidCanvas,
        yOfTemp: (Double) -> Float,
        left: Float,
        right: Float,
        tempMin: Double,
        tempMax: Double
    ) {
        if (!(tempMin < FREEZE_F && tempMax > FREEZE_F)) return
        val y = yOfTemp(FREEZE_F)
        val line = Paint().apply {
            color = 0x40FFFFFF
            strokeWidth = BITMAP_PX_PER_DP
            isAntiAlias = true
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(1.5f * BITMAP_PX_PER_DP, 3f * BITMAP_PX_PER_DP), 0f)
        }
        canvas.drawLine(left, y, right, y, line)
        val label = Paint().apply {
            color = 0x40FFFFFF
            textSize = 22f
            isAntiAlias = true
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText("32°", right - 4f, y - 6f, label)
    }

    private fun drawAndroidEcobeeFills(
        canvas: AndroidCanvas,
        runs: List<List<EcobeeMark>>,
        xOf: (Instant) -> Float,
        yOfTemp: (Double) -> Float
    ) {
        val paint = Paint().apply {
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        for (run in runs) {
            for (piece in ecobeeFillPieces(run)) {
                val path = Path()
                piece.points.forEachIndexed { index, vertex ->
                    val x = xOf(vertex.at)
                    val y = yOfTemp(vertex.indoorF)
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                for (vertex in piece.points.asReversed()) {
                    path.lineTo(xOf(vertex.at), yOfTemp(vertex.setF ?: vertex.indoorF))
                }
                path.close()
                val cooling = piece.fill == EcobeeFill.COOLING
                val rgb = if (cooling) 0x004DA3FF else 0x00FF9800
                val alpha = (255f * (if (cooling) COOLING_FILL_ALPHA else HEATING_FILL_ALPHA)).toInt().coerceIn(0, 255)
                paint.color = rgb or (alpha shl 24)
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun drawAndroidEcobeeLines(
        canvas: AndroidCanvas,
        runs: List<List<EcobeeMark>>,
        xOf: (Instant) -> Float,
        yOfTemp: (Double) -> Float
    ) {
        // House-temp line (1.5dp) first, then the 1dp setpoint hairline on top.
        val edge = Paint().apply {
            style = Paint.Style.STROKE
            isAntiAlias = true
            strokeWidth = HOUSE_TEMP_DP * BITMAP_PX_PER_DP
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dot = Paint().apply {
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        val setpoint = Paint().apply {
            style = Paint.Style.STROKE
            isAntiAlias = true
            color = SolColors.Setpoint.toArgb()
            strokeWidth = 1f * BITMAP_PX_PER_DP
            strokeCap = Paint.Cap.BUTT
        }
        for (run in runs) {
            for (piece in ecobeeLinePieces(run)) {
                val color = houseTempColor(piece.band).toArgb()
                if (piece.points.size == 1) {
                    val only = piece.points[0]
                    dot.color = color
                    canvas.drawCircle(xOf(only.at), yOfTemp(only.indoorF), HOUSE_TEMP_DP * BITMAP_PX_PER_DP / 2f, dot)
                    continue
                }
                edge.color = color
                val path = Path()
                piece.points.forEachIndexed { index, vertex ->
                    val x = xOf(vertex.at)
                    val y = yOfTemp(vertex.indoorF)
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                canvas.widgetPath(path, edge)
            }
            val path = Path()
            var drawing = false
            for (mark in run) {
                val set = mark.setF
                if (set == null) {
                    drawing = false
                    continue
                }
                val x = xOf(mark.at)
                val y = yOfTemp(set)
                if (!drawing) {
                    path.moveTo(x, y)
                    drawing = true
                } else {
                    path.lineTo(x, y)
                }
            }
            canvas.widgetPath(path, setpoint)
        }
    }
}
