package io.github.volodiapg.fossilfeed

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Reads the current weather at the phone's location: the sky from Open-Meteo (Météo-France models, no account needed), the
 * temperature and whether it rains from the nearest Météo-France station when a key is set. Stations do not report the sky.
 */
object Weather {
    private class Place(val latitude: Double, val longitude: Double)

    private const val PREFS = "weather"
    private const val LOCATION_TIMEOUT_S = 20L
    private const val LOCATION_FRESH_MS = 30 * 60 * 1000L
    private const val CLOUDY = 2
    private const val RAIN = 5
    private const val SNOW = 6
    private const val STORM = 8
    private const val VALID_BLOCK_S = 3 * 60 * 60L

    fun hasLocationPermission(ctx: Context): Boolean = granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Without it the scheduled pushes cannot locate the phone and use the place where the app was last open. */
    fun hasBackgroundLocationPermission(ctx: Context): Boolean =
        hasLocationPermission(ctx) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    private fun granted(ctx: Context, permission: String): Boolean =
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /**
     * What the watch's weather widget expects: temp in °C, cond (its icon number) and until, the Unix seconds after which
     * the watch stops showing it. Null when the location is not allowed: the feature is off. Throws when the location is
     * unknown or Open-Meteo cannot be reached or answers an error.
     */
    fun read(ctx: Context, nowMs: Long): JSONObject? {
        if (!hasLocationPermission(ctx)) return null
        val place = place(ctx, nowMs) ?: throw IOException("location unknown, open the app with location turned on")
        val current = JSONObject(
            Http.get(
                "https://api.open-meteo.com/v1/forecast?latitude=${place.latitude}&longitude=${place.longitude}" +
                    "&current=temperature_2m,weather_code,is_day&models=meteofrance_seamless", "Open-Meteo"
            )
        ).getJSONObject("current")
        val station = station(ctx, place, nowMs)
        val sky = icon(current.getInt("weather_code"), current.getInt("is_day") == 1)
        return JSONObject()
            .put("temp", station?.temp ?: current.getDouble("temperature_2m").roundToInt())
            .put("cond", measured(sky, station?.raining))
            // valid for 3 to 6 hours, in steps, so that unchanged weather does not look new every push
            .put("until", (nowMs / 1000 / VALID_BLOCK_S + 2) * VALID_BLOCK_S)
    }

    /** The nearest station's values; null without a Météo-France key or when that fails: then only the model is used. */
    private fun station(ctx: Context, place: Place, nowMs: Long): MeteoFrance.Reading? {
        var source = "Open-Meteo"
        val reading = try {
            MeteoFrance.read(ctx, place.latitude, place.longitude, nowMs)
        } catch (e: Exception) {
            source += " (station: ${e.message ?: e.javaClass.simpleName})"
            null
        }
        if (reading != null) source = "station ${reading.station}"
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("source", source).apply()
        return reading
    }

    /** Where the last temperature came from, and why not from a station when that failed. */
    fun source(ctx: Context): String = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("source", "").orEmpty()

    /** Where the phone is, rounded to about 1 km; the last one is kept for when the phone cannot be located. */
    private fun place(ctx: Context, nowMs: Long): Place? {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val text = locate(ctx, nowMs)?.let { String.format(Locale.ROOT, "%.2f,%.2f", it.latitude, it.longitude) }
            ?.also { prefs.edit().putString("place", it).apply() }
            ?: prefs.getString("place", null) ?: return null
        val (latitude, longitude) = text.split(',').map { it.toDouble() }
        return Place(latitude, longitude)
    }

    /** The newest location the phone already has; a new one is asked for only when that is missing or old. */
    private fun locate(ctx: Context, nowMs: Long): Location? {
        val manager = ctx.getSystemService(LocationManager::class.java)
        val providers = manager.getProviders(true)
        val known = providers.mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time }
        if (known != null && nowMs - known.time < LOCATION_FRESH_MS) return known
        val provider = listOf("fused", "network", "gps").firstOrNull { it in providers }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || provider == null) return known

        var current: Location? = null
        val done = CountDownLatch(1)
        val cancel = CancellationSignal()
        manager.getCurrentLocation(provider, cancel, { it.run() }) { location ->
            current = location
            done.countDown()
        }
        if (!done.await(LOCATION_TIMEOUT_S, TimeUnit.SECONDS)) cancel.cancel()
        return current ?: known
    }

    /** The model often shows rain where none falls, or none where it rains: the station's gauge decides when there is one. */
    internal fun measured(icon: Int, raining: Boolean?): Int {
        val wet = icon == RAIN || icon == SNOW || icon == STORM
        return when {
            raining == true && !wet -> RAIN
            raining == false && wet -> CLOUDY
            else -> icon
        }
    }

    /** The watch's icon number (the conditions list in widget_weather.js) for a WMO weather code. */
    internal fun icon(code: Int, day: Boolean): Int = when (code) {
        0, 1 -> if (day) 0 else 1
        2 -> if (day) 3 else 4
        in 51..67, in 80..82 -> RAIN   // drizzle, rain, showers
        in 71..77, 85, 86 -> SNOW      // snow
        in 95..99 -> STORM             // thunderstorm
        else -> CLOUDY                 // overcast, fog
    }
}
