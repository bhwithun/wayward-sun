package com.brian.solwidget.data

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import org.json.JSONObject

class HistoryApi {
    /**
     * One America/Detroit day. Sent as from/to, which every server version
     * accepts, so this works before and after the web change that adds `day=`.
     */
    fun fetchDay(baseUrl: String, day: LocalDate): HistoryPage =
        fetch(
            baseUrl,
            day.atStartOfDay(DetroitCalendar.ZONE).toInstant(),
            day.plusDays(1).atStartOfDay(DetroitCalendar.ZONE).toInstant()
        )

    fun fetch(baseUrl: String, from: Instant, to: Instant): HistoryPage {
        val fromEncoded = URLEncoder.encode(from.toString(), Charsets.UTF_8.name())
        val toEncoded = URLEncoder.encode(to.toString(), Charsets.UTF_8.name())
        val root = JSONObject(get("${baseUrl.trimEnd('/')}/history?from=$fromEncoded&to=$toEncoded"))
        if (root.has("error") && !root.has("points")) {
            throw IllegalStateException(root.optString("error", "History request failed."))
        }
        val pointsJson = root.optJSONArray("points")
        val points = buildList {
            if (pointsJson != null) {
                for (index in 0 until pointsJson.length()) {
                    val row = pointsJson.optJSONObject(index) ?: continue
                    val periodEnd = row.optString("periodEnd").takeIf { it.isNotBlank() }
                        ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                        ?: continue
                    add(
                        HistoryInterval(
                            periodEnd = periodEnd,
                            actualKw = row.optionalDouble("actualKw"),
                            forecastKw = row.optionalDouble("forecastKw"),
                            periodHours = row.optionalDouble("periodHours") ?: 0.5,
                            tempF = row.optionalDouble("tempF"),
                            precipPct = row.optionalDouble("precipPct")
                        )
                    )
                }
            }
        }
        val sunJson = root.optJSONArray("sun")
        val sun = buildList {
            if (sunJson != null) {
                for (index in 0 until sunJson.length()) {
                    val row = sunJson.optJSONObject(index) ?: continue
                    val date = row.optString("date").takeIf { it.isNotBlank() }
                        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                        ?: continue
                    val sunrise = row.optString("sunrise").let { runCatching { Instant.parse(it) }.getOrNull() }
                        ?: continue
                    val sunset = row.optString("sunset").let { runCatching { Instant.parse(it) }.getOrNull() }
                        ?: continue
                    add(SunTimes(date, sunrise, sunset))
                }
            }
        }
        val ecobeeJson = root.optJSONArray("ecobee")
        val ecobee = buildList {
            if (ecobeeJson != null) {
                for (index in 0 until ecobeeJson.length()) {
                    val row = ecobeeJson.optJSONObject(index) ?: continue
                    val at = row.optString("t").takeIf { it.isNotBlank() }
                        ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                        ?: continue
                    val indoor = row.optionalDouble("indoorF") ?: continue
                    add(
                        EcobeeSample(
                            at = at,
                            indoorF = indoor,
                            coolSetF = row.optionalDouble("coolF"),
                            heatSetF = row.optionalDouble("heatF"),
                            heatPumpSec = row.optionalInt("heatPumpSec"),
                            auxHeatSec = row.optionalInt("auxHeatSec"),
                            coolSec = row.optionalInt("coolSec"),
                            fanSec = row.optionalInt("fanSec"),
                            outdoorF = row.optionalDouble("outdoorF"),
                            systemSetting = row.optString("systemSetting").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        }
        val house = parseHouse(root.optJSONArray("house"))
        val houseDays = parseHouseDays(root.optJSONArray("houseDays"))
        return HistoryPage(
            from = from,
            to = to,
            points = points,
            sun = sun,
            ecobee = ecobee,
            house = house,
            houseDays = houseDays
        )
    }

    private fun get(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 45_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "WaywardSun/2.0 (Android)")
        }
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val message = runCatching {
                    JSONObject(body).optString("error").takeIf { it.isNotBlank() }
                }.getOrNull() ?: "History request failed (HTTP $code)."
                throw IllegalStateException(message)
            }
            body
        } finally {
            connection.disconnect()
        }
    }
}

private fun parseHouse(houseJson: org.json.JSONArray?): List<HouseSample> = buildList {
    if (houseJson == null) return@buildList
    for (index in 0 until houseJson.length()) {
        val row = houseJson.optJSONObject(index) ?: continue
        val periodEnd = row.optString("t").takeIf { it.isNotBlank() }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: continue
        val homeKw = row.optionalDouble("homeKw") ?: continue
        add(HouseSample(periodEnd, homeKw))
    }
}

private fun parseHouseDays(daysJson: org.json.JSONArray?): List<HouseDay> = buildList {
    if (daysJson == null) return@buildList
    for (index in 0 until daysJson.length()) {
        val row = daysJson.optJSONObject(index) ?: continue
        val day = row.optString("day").takeIf { it.isNotBlank() }
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: continue
        val homeKwh = row.optionalDouble("homeKwh") ?: continue
        val fromSolarKwh = row.optionalDouble("fromSolarKwh") ?: 0.0
        add(
            HouseDay(
                day = day,
                homeKwh = homeKwh,
                fromSolarKwh = fromSolarKwh,
                hasHalfHour = row.optBoolean("hasHalfHour", false)
            )
        )
    }
}

private fun JSONObject.optionalInt(name: String): Int? {
    if (!has(name) || isNull(name)) return null
    return optInt(name)
}

private fun JSONObject.optionalDouble(name: String): Double? {
    if (!has(name) || isNull(name)) return null
    val value = optDouble(name, Double.NaN)
    return value.takeIf { !it.isNaN() }
}
