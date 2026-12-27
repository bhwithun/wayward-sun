package com.brian.solwidget.ui

import android.graphics.Bitmap
import android.os.Looper
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.brian.solwidget.ScreenshotActivity
import com.brian.solwidget.data.ChartLayers
import com.brian.solwidget.data.EcobeeSample
import com.brian.solwidget.data.hvacPresence
import com.brian.solwidget.ui.components.ChartBitmapRenderer
import com.brian.solwidget.ui.components.PowerChart
import com.brian.solwidget.ui.screens.LegendCard
import com.brian.solwidget.ui.screens.LegendModel
import com.brian.solwidget.ui.theme.SolColors
import com.brian.solwidget.ui.theme.SolWidgetTheme
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.math.sin
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Visual check for the house-temp line and HVAC fill spec. Writes PNGs for review. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w411dp-h914dp-420dpi")
class HouseTempLineScreenshotTest {
    private val zone: ZoneId = ZoneId.of("America/Detroit")
    private val out = File(System.getenv("HOUSE_TEMP_SHOTS") ?: "/workspace/wayward-sun-temp-spec/shots").apply { mkdirs() }

    private val layers = ChartLayers(
        temperature = false,
        buy = false,
        sell = false,
        precipitation = false,
        solcast = false,
        enphase = false,
        ecobee = true,
        hvac = true
    )

    @Test
    fun winterFireplaceAndSummerCooling() {
        capture(1200, 1500, "android-history-winter-summer.png") {
            SolWidgetTheme {
                Column(Modifier.fillMaxSize().background(SolColors.Navy).padding(16.dp)) {
                    Text("Winter day · fireplace in the evening", color = SolColors.Ink, fontSize = 16.sp)
                    Box(Modifier.fillMaxWidth().height(250.dp).background(SolColors.Panel)) {
                        PowerChart(points = emptyList(), now = winterEnd, weather = emptyList(), rangeFrom = winterStart, rangeTo = winterEnd, layers = layers, zone = zone, ecobee = winter())
                    }
                    Text("Summer day · air conditioning", color = SolColors.Ink, fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp))
                    Box(Modifier.fillMaxWidth().height(250.dp).background(SolColors.Panel)) {
                        PowerChart(points = emptyList(), now = summerEnd, weather = emptyList(), rangeFrom = summerStart, rangeTo = summerEnd, layers = layers, zone = zone, ecobee = summer())
                    }
                }
            }
        }
    }

    @Test
    fun expandedWinterAndSummer() {
        capture(2200, 1000, "android-expanded-winter.png") {
            SolWidgetTheme {
                Box(Modifier.fillMaxSize().background(SolColors.Panel)) {
                    PowerChart(points = emptyList(), now = winterEnd, weather = emptyList(), rangeFrom = winterStart, rangeTo = winterEnd, layers = layers, zone = zone, ecobee = winter())
                }
            }
        }
        capture(2200, 1000, "android-expanded-summer.png") {
            SolWidgetTheme {
                Box(Modifier.fillMaxSize().background(SolColors.Panel)) {
                    PowerChart(points = emptyList(), now = summerEnd, weather = emptyList(), rangeFrom = summerStart, rangeTo = summerEnd, layers = layers, zone = zone, ecobee = summer())
                }
            }
        }
    }

    @Test
    fun widgetWinterAndSummer() {
        for ((name, data, from, to) in listOf(
            Quad("android-widget-winter.png", winter(), winterStart, winterEnd),
            Quad("android-widget-summer.png", summer(), summerStart, summerEnd)
        )) {
            val chart = ChartBitmapRenderer.render(
                points = emptyList(),
                now = to,
                width = 1080,
                height = 520,
                rangeFrom = from,
                rangeTo = to,
                weather = emptyList(),
                layers = layers,
                ecobee = data
            )
            capture(1140, 600, name) {
                SolWidgetTheme {
                    Box(Modifier.fillMaxSize().background(SolColors.Navy).padding(12.dp)) {
                        Image(bitmap = chart.asImageBitmap(), contentDescription = name, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    @Test
    fun legendPopup() {
        val runtime = hvacPresence(winter() + summer(), winterStart, summerEnd)
        capture(900, 420, "android-legend.png") {
            SolWidgetTheme {
                Box(Modifier.fillMaxSize().background(SolColors.Navy).padding(24.dp)) {
                    LegendCard(
                        LegendModel(
                            layers = layers,
                            showHeatPump = runtime.heatPump,
                            showGasAux = runtime.aux,
                            showCoolRun = runtime.cool
                        )
                    )
                }
            }
        }
    }

    private data class Quad(val name: String, val data: List<EcobeeSample>, val from: Instant, val to: Instant)

    private val winterStart: Instant = Instant.parse("2026-01-15T05:00:00Z") // midnight ET
    private val winterEnd: Instant = winterStart.plusSeconds(24 * 3600)
    private val summerStart: Instant = Instant.parse("2026-07-15T04:00:00Z")
    private val summerEnd: Instant = summerStart.plusSeconds(24 * 3600)

    /** Heat mode, heat setpoint 66 overnight then 70. Heat runs until the fireplace lifts the room after 3 PM. */
    private fun winter(): List<EcobeeSample> = List(24 * 12 + 1) { index ->
        val h = index / 12.0
        val set = if (h < 7.0 || h >= 22.0) 66.0 else 70.0
        val indoor = when {
            h < 7.0 -> 65.6 + 0.2 * sin(h * 3.0)
            h < 15.0 -> 69.6 + 0.25 * sin(h * 2.0)
            h < 19.0 -> 70.0 + 4.0 * sin((h - 15.0) / 4.0 * Math.PI)
            h < 21.5 -> 70.0 - 0.2
            else -> 66.0 - 1.2 * sin((h - 21.5) / 2.5 * Math.PI).coerceAtLeast(0.0) - 0.3
        }
        val heating = indoor < set - 0.05 && !(h >= 21.5 && h < 22.6)
        EcobeeSample(
            at = winterStart.plusSeconds(index * 300L),
            indoorF = indoor,
            coolSetF = 76.0,
            heatSetF = set,
            heatPumpSec = if (heating && h < 5.0) 240 else 0,
            auxHeatSec = if (heating && h >= 5.0) 200 else 0,
            coolSec = 0,
            fanSec = if (heating) 0 else 300,
            systemSetting = "heat"
        )
    }

    /** Cool mode, setpoint 76 overnight then 78. AC cycles midday and runs in the evening; night drifts below with AC off. */
    private fun summer(): List<EcobeeSample> = List(24 * 12 + 1) { index ->
        val h = index / 12.0
        val set = if (h < 8.0 || h >= 22.0) 76.0 else 78.0
        val indoor = when {
            h < 8.0 -> 75.8 - 1.8 * sin(h / 8.0 * Math.PI)
            h < 17.5 -> 78.0 + 0.9 * sin((h - 10.0) * 2.2) * (if (h > 10.0) 1.0 else 0.3)
            h < 21.0 -> 78.0 + 2.0 * sin((h - 17.5) / 3.5 * Math.PI)
            else -> 76.0 + 0.6 * sin(h)
        }
        val cooling = indoor > set + 0.05
        EcobeeSample(
            at = summerStart.plusSeconds(index * 300L),
            indoorF = indoor,
            coolSetF = set,
            heatSetF = 66.0,
            heatPumpSec = 0,
            auxHeatSec = 0,
            coolSec = if (cooling) 220 else 0,
            fanSec = if (cooling) 0 else 300,
            systemSetting = "cool"
        )
    }

    private fun capture(width: Int, height: Int, name: String, content: @Composable () -> Unit) {
        val activity = Robolectric.buildActivity(ScreenshotActivity::class.java).setup().get()
        val composeView = ComposeView(activity)
        activity.setContentView(composeView, FrameLayout.LayoutParams(width, height))
        composeView.setContent { content() }
        repeat(2) {
            composeView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            composeView.layout(0, 0, width, height)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        composeView.draw(android.graphics.Canvas(bitmap))
        File(out, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        composeView.disposeComposition()
        activity.finish()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}
