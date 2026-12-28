package io.github.volodiapg.fossilfeed

import android.content.Context
import android.location.Location
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.math.roundToInt

/** Reads the measured temperature and rain at the nearest Météo-France station (portail-api.meteofrance.fr, API DPObs v2, needs a key). */
object MeteoFrance {
    /** raining is null when the station has no rain gauge. */
    class Reading(val temp: Int, val raining: Boolean?, val station: String)

    private class Station(val id: String, val name: String, val metres: Float)

    private const val BASE = "https://public-api.meteofrance.fr/public/DPObs/v2"
    private const val PREFS = "meteofrance"
    private const val LIST_FILE = "meteofrance-stations.csv"
    private const val LIST_VALID_MS = 30 * 24 * 60 * 60 * 1000L
    private const val MAX_DISTANCE_M = 30_000f
    private const val MAX_STATIONS = 3  // some stations report nothing: then the next nearest one is asked
    private const val MAX_AGE_S = 60 * 60L
    private const val KELVIN = 273.15

    fun key(ctx: Context): String = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("key", "").orEmpty()

    /** Copying the long key from the portal often adds line breaks: they are dropped. */
    fun saveKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("key", key.replace(Regex("\\s+"), "")).apply()
    }

    /** Null when no key is set: the feature is off. Throws when the key is refused or no near station has a recent temperature. */
    fun read(ctx: Context, latitude: Double, longitude: Double, nowMs: Long): Reading? {
        val key = key(ctx)
        if (key.isEmpty()) return null
        if (key.split('.').size != 3) throw IOException("the key is incomplete, copy it again")
        val near = nearest(stations(ctx, key, nowMs), latitude, longitude)
        if (near.isEmpty()) throw IOException("no station within ${(MAX_DISTANCE_M / 1000).roundToInt()} km")
        var error: IOException? = null
        for (station in near) {
            try {
                return observed(station, key, nowMs) ?: continue
            } catch (e: IOException) {
                error = e
            }
        }
        throw error ?: IOException("no recent temperature at the nearest stations")
    }

    /** The latest 6-minute observation; null when the station sent no temperature within the last hour. */
    private fun observed(station: Station, key: String, nowMs: Long): Reading? {
        val body = Http.get("$BASE/station/infrahoraire-6m?id_station=${station.id}&format=json", "Météo-France", mapOf("apikey" to key))
        val latest = JSONArray(body).optJSONObject(0) ?: return null
        if (latest.isNull("t") || nowMs / 1000 - Instant.parse(latest.getString("validity_time")).epochSecond > MAX_AGE_S) return null
        val raining = if (latest.isNull("rr_per")) null else latest.getDouble("rr_per") > 0
        return Reading((latest.getDouble("t") - KELVIN).roundToInt(), raining, station.name)
    }

    private fun nearest(csv: String, latitude: Double, longitude: Double): List<Station> {
        val distance = FloatArray(1)
        return csv.lineSequence().drop(1).mapNotNull { line ->
            // Id_station;Id_omm;Nom_usuel;Latitude;Longitude;Altitude;Date_ouverture;Pack
            val cells = line.split(';')
            val lat = cells.getOrNull(3)?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = cells.getOrNull(4)?.toDoubleOrNull() ?: return@mapNotNull null
            Location.distanceBetween(latitude, longitude, lat, lon, distance)
            if (distance[0] <= MAX_DISTANCE_M) Station(cells[0], cells[2], distance[0]) else null
        }.sortedBy { it.metres }.take(MAX_STATIONS).toList()
    }

    /** The list of all stations, kept for a month; an older copy is used when a new one cannot be read. */
    private fun stations(ctx: Context, key: String, nowMs: Long): String {
        val file = File(ctx.cacheDir, LIST_FILE)
        if (file.exists() && nowMs - file.lastModified() < LIST_VALID_MS) return file.readText()
        return try {
            Http.get("$BASE/liste-stations", "Météo-France", mapOf("apikey" to key), Charsets.ISO_8859_1).also {
                if (!it.startsWith("Id_station;")) throw IOException("Météo-France sent an unknown station list")
                file.writeText(it)
            }
        } catch (e: IOException) {
            if (file.exists()) file.readText() else throw e
        }
    }
}
