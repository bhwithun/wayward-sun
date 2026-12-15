package com.brian.solwidget.data

import android.content.Context
import java.time.Duration
import kotlin.math.abs
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class WeatherRepository private constructor(context: Context) {

    private val storage = AppStorage(context.applicationContext)
    private val api = OpenMeteoApi()
    private val mutex = Mutex()

    suspend fun loadSnapshot(): WeatherSnapshot = mutex.withLock { snapshotFromCache() }

    /**
     * Weather is always for Brian's home (48154, Livonia MI). Any place saved by
     * older versions is ignored, so the location can't point somewhere else.
     * The saved coordinates are only kept as a tag of where the cached weather came from.
     */
    suspend fun refresh(force: Boolean = false): WeatherSnapshot = mutex.withLock {
        val cacheIsHome = cacheIsForHome()
        val last = storage.weatherFetchAt().takeIf { it > 0L }?.let { Instant.ofEpochMilli(it) }
        if (!force && cacheIsHome && last != null && Duration.between(last, Instant.now()) < MIN_AGE) {
            val cached = storage.cachedWeather()
            if (cached != null && sunDays(cached).isNotEmpty()) {
                return@withLock snapshotFromCache()
            }
        }
        withContext(Dispatchers.IO) {
            try {
                val (json, points) = api.fetchHourly(HOME_LATITUDE, HOME_LONGITUDE)
                storage.savePlace(HOME_ZIP, HOME_LABEL, HOME_LATITUDE, HOME_LONGITUDE)
                storage.saveWeatherCache(json, Instant.now().toEpochMilli())
                WeatherSnapshot(
                    HOME_PLACE,
                    points,
                    Instant.now(),
                    errorMessage = null,
                    sunDays = sunDays(json)
                )
            } catch (error: Exception) {
                snapshotFromCache().copy(
                    errorMessage = error.message ?: "Unable to load weather."
                )
            }
        }
    }

    /** Cached weather counts only if it was fetched for the home coordinates. */
    private suspend fun cacheIsForHome(): Boolean {
        val lat = storage.placeLatOnce() ?: return false
        val lng = storage.placeLngOnce() ?: return false
        return abs(lat - HOME_LATITUDE) < 0.01 && abs(lng - HOME_LONGITUDE) < 0.01
    }

    private suspend fun snapshotFromCache(): WeatherSnapshot {
        val home = cacheIsForHome()
        val json = if (home) storage.cachedWeather() else null
        val fetched = if (home) storage.weatherFetchAt().takeIf { it > 0L }?.let { Instant.ofEpochMilli(it) } else null
        val points = json?.let { api.parseHourly(it) }.orEmpty()
        return WeatherSnapshot(
            HOME_PLACE,
            points,
            fetched,
            errorMessage = null,
            sunDays = sunDays(json)
        )
    }

    private fun sunDays(json: String?): List<SunTimes> =
        json?.let { api.parseDailySun(it) }.orEmpty()

    companion object {
        /** Fixed home weather location: 48154, Livonia, Michigan. */
        const val HOME_ZIP = "48154"
        const val HOME_LABEL = "Livonia, Michigan, United States"
        const val HOME_LATITUDE = 42.36837
        const val HOME_LONGITUDE = -83.35271
        val HOME_PLACE = GeoPlace(HOME_ZIP, HOME_LABEL, HOME_LATITUDE, HOME_LONGITUDE)

        val MIN_AGE: Duration = Duration.ofHours(1)

        @Volatile
        private var instance: WeatherRepository? = null

        fun get(context: Context): WeatherRepository =
            instance ?: synchronized(this) {
                instance ?: WeatherRepository(context.applicationContext).also { instance = it }
            }
    }
}
