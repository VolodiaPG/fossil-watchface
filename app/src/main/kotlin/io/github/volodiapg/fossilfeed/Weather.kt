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
import java.text.Normalizer
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Reads the current weather observed at the phone's location from Météo-France, which updates it every few minutes. */
object Weather {
    private class Place(val latitude: Double, val longitude: Double)

    private const val PREFS = "weather"
    private const val LOCATION_TIMEOUT_S = 20L
    private const val LOCATION_FRESH_MS = 30 * 60 * 1000L
    private const val MAX_AGE_S = 60 * 60L

    // The service behind Météo-France's own app. The token is the same for everyone: Home Assistant's Météo-France
    // integration uses it too (github.com/hacf-fr/meteofrance-api). It is not a private key.
    private const val OBSERVATION_URL = "https://webservice.meteofrance.com/v2/observation"
    private const val PUBLIC_TOKEN = "__Wj7dVSTjV9YGu1guveLyDq0g7S7TfTjaHBTPTpO0kj8__"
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
     * unknown, or when Météo-France cannot be reached or has no recent observation there.
     */
    fun read(ctx: Context, nowMs: Long): JSONObject? {
        if (!hasLocationPermission(ctx)) return null
        val place = place(ctx, nowMs) ?: throw IOException("location unknown, open the app with location turned on")
        val body = Http.get(
            "$OBSERVATION_URL?lat=${place.latitude}&lon=${place.longitude}&lang=fr&token=$PUBLIC_TOKEN", "Météo-France"
        )
        val observed = JSONObject(body).optJSONObject("properties")?.optJSONObject("gridded")
            ?: throw IOException("Météo-France has no observation here")
        if (nowMs / 1000 - Instant.parse(observed.getString("time")).epochSecond > MAX_AGE_S) {
            throw IOException("Météo-France has no recent observation here")
        }
        return JSONObject()
            .put("temp", observed.getDouble("T").roundToInt())
            .put("cond", icon(observed.getString("weather_description"), night = observed.getString("weather_icon").endsWith("n")))
            // valid for 3 to 6 hours, in steps, so that unchanged weather does not look new every push
            .put("until", (nowMs / 1000 / VALID_BLOCK_S + 2) * VALID_BLOCK_S)
    }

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

    /** The watch's icon number (the conditions list in widget_weather.js) for Météo-France's description of the weather. */
    internal fun icon(description: String, night: Boolean): Int {
        val text = Normalizer.normalize(description.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        fun has(vararg words: String) = words.any { it in text }
        return when {
            has("orage", "grele") -> 8                // thunderstorm, hail
            has("neige", "flocon") -> 6               // snow, also mixed with rain
            has("pluie", "averse", "bruine") -> 5     // rain, showers, drizzle
            has("voile", "eclaircie") -> if (night) 4 else 3
            has("ensoleille", "claire") -> if (night) 1 else 0
            else -> 2                                 // overcast, fog
        }
    }
}
