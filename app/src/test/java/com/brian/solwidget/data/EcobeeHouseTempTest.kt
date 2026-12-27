package com.brian.solwidget.data

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EcobeeHouseTempTest {
    private val t0: Instant = Instant.parse("2026-01-15T05:00:00Z")

    private fun at(
        index: Int,
        indoor: Double,
        setting: String?,
        heatPump: Int? = null,
        aux: Int? = null,
        cool: Int? = null,
        fan: Int? = null,
        heatSet: Double? = 68.0,
        coolSet: Double? = 76.0
    ) = EcobeeSample(
        at = t0.plusSeconds(index * 300L),
        indoorF = indoor,
        coolSetF = coolSet,
        heatSetF = heatSet,
        heatPumpSec = heatPump,
        auxHeatSec = aux,
        coolSec = cool,
        fanSec = fan,
        systemSetting = setting
    )

    private fun List<EcobeeSample>.marks() = map { it.classify() }

    @Test
    fun heatModeAboveSetpointIsCoolingBandAndHollow() {
        val mark = at(0, 73.5, "heat", heatPump = 0, aux = 0, cool = 0).classify()
        assertEquals(EcobeeBand.COOLING, mark.band)
        assertEquals(68.0, mark.setF!!, 0.0)
        assertEquals(EcobeeFill.NONE, mark.fill)
        val run = listOf(at(0, 72.0, "heat"), at(1, 73.5, "heat"), at(2, 74.0, "heat")).marks()
        assertEquals(listOf(EcobeeBand.COOLING), ecobeeLinePieces(run).map { it.band })
        assertTrue(ecobeeFillPieces(run).isEmpty())
    }

    @Test
    fun coolModeBelowSetpointIsHeatingBandAndHollow() {
        val mark = at(0, 72.0, "cool", cool = 0).classify()
        assertEquals(EcobeeBand.HEATING, mark.band)
        assertEquals(76.0, mark.setF!!, 0.0)
        assertEquals(EcobeeFill.NONE, mark.fill)
        val run = listOf(at(0, 72.0, "cool"), at(1, 71.5, "cool"), at(2, 72.0, "cool")).marks()
        assertEquals(listOf(EcobeeBand.HEATING), ecobeeLinePieces(run).map { it.band })
        assertTrue(ecobeeFillPieces(run).isEmpty())
    }

    @Test
    fun activeHeatingBelowSetpointIsHeatingBandAndAmberFill() {
        for (mark in listOf(at(0, 66.5, "heat", heatPump = 120).classify(), at(0, 66.5, "heat", aux = 300).classify())) {
            assertEquals(EcobeeBand.HEATING, mark.band)
            assertEquals(EcobeeFill.HEATING, mark.fill)
        }
        val run = (0..2).map { at(it, 66.5, "heat", heatPump = 200) }.marks()
        val fills = ecobeeFillPieces(run)
        assertEquals(1, fills.size)
        assertEquals(EcobeeFill.HEATING, fills[0].fill)
        assertEquals(3, fills[0].points.size)
    }

    @Test
    fun activeCoolingAboveSetpointIsCoolingBandAndBlueFill() {
        val mark = at(0, 78.0, "cool", cool = 240).classify()
        assertEquals(EcobeeBand.COOLING, mark.band)
        assertEquals(EcobeeFill.COOLING, mark.fill)
        val fills = ecobeeFillPieces((0..2).map { at(it, 78.0, "cool", cool = 240) }.marks())
        assertEquals(1, fills.size)
        assertEquals(EcobeeFill.COOLING, fills[0].fill)
    }

    @Test
    fun fanOnlyOppositeSideAndNullRuntimeStayHollow() {
        assertEquals(EcobeeFill.NONE, at(0, 66.0, "heat", heatPump = 0, aux = 0, fan = 300).classify().fill)
        assertEquals(EcobeeFill.NONE, at(0, 72.0, "heat", heatPump = 300).classify().fill)
        assertEquals(EcobeeFill.NONE, at(0, 72.0, "cool", cool = 300).classify().fill)
        assertEquals(EcobeeFill.NONE, at(0, 66.0, "heat").classify().fill)
        assertEquals(EcobeeFill.NONE, at(0, 78.0, "cool").classify().fill)
        val idle = (0..2).map { at(it, 66.0, "heat", fan = 300) }.marks()
        assertTrue(ecobeeFillPieces(idle).isEmpty())
        assertEquals(listOf(EcobeeBand.HEATING), ecobeeLinePieces(idle).map { it.band })
    }

    @Test
    fun setpointCrossingSplitsLineAndFill() {
        val run = listOf(
            at(0, 66.0, "heat", heatPump = 300),
            at(1, 67.0, "heat", heatPump = 300),
            at(2, 70.0, "heat"),
            at(3, 72.0, "heat")
        ).marks()
        val lines = ecobeeLinePieces(run)
        assertEquals(listOf(EcobeeBand.HEATING, EcobeeBand.COOLING), lines.map { it.band })
        val belowEnd = lines[0].points.last()
        val aboveStart = lines[1].points.first()
        assertEquals(belowEnd, aboveStart)
        assertEquals(68.0, belowEnd.indoorF, 1e-9)
        assertEquals(68.0, belowEnd.setF!!, 1e-9)
        // 67 -> 70 crosses 68 one third of the way from sample 1 to sample 2.
        val expected = t0.plusSeconds(300).toEpochMilli() + 100_000.0
        assertEquals(expected, belowEnd.at.toEpochMilli().toDouble(), 1.0)
        val fills = ecobeeFillPieces(run)
        assertEquals(1, fills.size)
        assertEquals(EcobeeFill.HEATING, fills[0].fill)
        assertEquals(belowEnd.at, fills[0].points.last().at)
    }

    @Test
    fun heatingStartAndStopSplitTheFill() {
        val run = listOf(
            at(0, 66.0, "heat", heatPump = 0),
            at(1, 66.0, "heat", heatPump = 0),
            at(2, 66.2, "heat", heatPump = 300),
            at(3, 66.8, "heat", aux = 300),
            at(4, 67.2, "heat", heatPump = 0),
            at(5, 67.4, "heat", fan = 300)
        ).marks()
        val fills = ecobeeFillPieces(run)
        assertEquals(1, fills.size)
        assertEquals(EcobeeFill.HEATING, fills[0].fill)
        assertEquals(listOf(t0.plusSeconds(600), t0.plusSeconds(900)), fills[0].points.map { it.at })
        assertEquals(listOf(EcobeeBand.HEATING), ecobeeLinePieces(run).map { it.band })
    }

    @Test
    fun coolingStartAndStopSplitTheFill() {
        val run = listOf(
            at(0, 78.0, "cool", cool = 300),
            at(1, 78.5, "cool", cool = 0),
            at(2, 79.0, "cool", cool = 120),
            at(3, 78.2, "cool", cool = 120)
        ).marks()
        val fills = ecobeeFillPieces(run)
        assertEquals(listOf(listOf(t0.plusSeconds(600), t0.plusSeconds(900))), fills.map { piece -> piece.points.map { it.at } })
    }

    @Test
    fun autoModeBandsFollowBothSetpoints() {
        assertEquals(EcobeeBand.HEATING, at(0, 66.0, "auto").classify().band)
        assertEquals(EcobeeBand.COOLING, at(0, 78.0, "auto").classify().band)
        assertEquals(EcobeeBand.DEADBAND, at(0, 72.0, "auto").classify().band)
        val run = listOf(at(0, 66.0, "auto", heatPump = 300), at(1, 72.0, "auto"), at(2, 78.0, "auto", cool = 300)).marks()
        assertEquals(listOf(EcobeeBand.HEATING, EcobeeBand.DEADBAND, EcobeeBand.COOLING), ecobeeLinePieces(run).map { it.band })
        val fills = ecobeeFillPieces(run)
        assertEquals(listOf(EcobeeFill.COOLING), fills.map { it.fill })
        assertEquals(76.0, fills[0].points.first().indoorF, 1e-9)
    }

    @Test
    fun gapsOverFifteenMinutesBreakTheLine() {
        val samples = listOf(
            at(0, 72.0, "heat"),
            at(0, 73.0, "heat").copy(at = t0.plus(ECOBEE_GAP)),
            at(0, 74.0, "heat").copy(at = t0.plus(ECOBEE_GAP).plus(Duration.ofMinutes(16)))
        )
        val runs = prepareEcobee(samples, t0, t0.plusSeconds(3600), plotWidthPx = 600)
        assertEquals(listOf(2, 1), runs.map { it.size })
    }

    @Test
    fun singleSampleDeviationIsKept() {
        val samples = listOf(at(0, 68.0, "heat"), at(1, 68.0, "heat"), at(2, 73.0, "heat"), at(3, 68.0, "heat"), at(4, 68.0, "heat"))
        val run = prepareEcobee(samples, t0, t0.plusSeconds(3600), plotWidthPx = 600).single()
        val lines = ecobeeLinePieces(run)
        assertEquals(listOf(EcobeeBand.DEADBAND, EcobeeBand.COOLING, EcobeeBand.DEADBAND), lines.map { it.band })
        assertTrue(lines[1].points.any { it.indoorF == 73.0 })
        assertEquals(68.0, lines[1].points.first().indoorF, 1e-9)
        assertEquals(68.0, lines[1].points.last().indoorF, 1e-9)
    }

    @Test
    fun loneSampleRunIsADrawablePoint() {
        val lines = ecobeeLinePieces(listOf(at(0, 72.0, "heat")).marks())
        assertEquals(1, lines.size)
        assertEquals(1, lines[0].points.size)
        assertEquals(EcobeeBand.COOLING, lines[0].band)
    }

    @Test
    fun pixelColumnKeepsTheSampleFurthestFromTheSetpoint() {
        val samples = listOf(
            at(0, 67.5, "heat", heatPump = 300),
            at(0, 73.0, "heat").copy(at = t0.plusSeconds(60)),
            at(0, 68.0, "heat").copy(at = t0.plusSeconds(120))
        )
        val run = prepareEcobee(samples, t0, t0.plusSeconds(3600), plotWidthPx = 1).single()
        assertEquals(1, run.size)
        assertEquals(73.0, run[0].indoorF, 0.0)
        assertEquals(EcobeeBand.COOLING, run[0].band)
    }

    @Test
    fun downsamplingKeepsTheKeptSamplesRuntime() {
        val samples = listOf(
            at(0, 66.0, "heat", heatPump = 0).copy(at = t0.plusSeconds(1)),
            at(0, 64.0, "heat", heatPump = 300).copy(at = t0.plusSeconds(2))
        )
        val run = prepareEcobee(samples, t0, t0.plusSeconds(3600), plotWidthPx = 1).single()
        assertEquals(64.0, run[0].indoorF, 0.0)
        assertEquals(EcobeeFill.HEATING, run[0].fill)
    }
}
