package io.github.volodiapg.fossilfeed

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject

/** Reads the next calendar events, the next alarm and the weather, and hands them to Gadgetbridge for the watchface. */
object Pusher {
    private const val GADGETBRIDGE = "nodomain.freeyourgadget.gadgetbridge"
    private const val ACTION_PUSH_CONFIG = "$GADGETBRIDGE.Q_PUSH_CONFIG"
    private const val MAX_EVENTS = 4

    // Text that fits the watch: the location is one line, title and description share up to three lines
    // (about 20 characters a line). Longer text loses words in the middle for " ... ", so its start and end stay readable.
    private const val MAX_LOCATION = 20
    private const val MAX_TITLE = 26
    private const val MAX_DESC = 21

    // Gadgetbridge drops a push while the watch is disconnected and does not report it: an unchanged one is sent again hourly
    private const val RESEND_AFTER_MS = 60 * 60 * 1000L
    private const val PRINT_END_DRIFT_S = 120L

    private const val PRINTER_KEY = "widgetDistance._.config.printer"
    private const val WEATHER_KEY = "widgetWeather._.config.weather"

    private const val PREFS = "fossilfeed"

    fun hasCalendarPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** The JSON the watchface expects; times are Unix seconds, alarm is 0 when none is set. */
    fun payload(ctx: Context, nowMs: Long = System.currentTimeMillis()): String =
        payloadOf(events(ctx, nowMs), nextAlarmSeconds(ctx), printEnd(ctx, nowMs), weather(ctx, nowMs))

    /** Home Assistant is optional and may be unreachable: then the key is left out and the watch keeps its last value. */
    private fun printEnd(ctx: Context, nowMs: Long): Long? = try {
        steadyPrintEnd(ctx, HomeAssistant.printEnd(ctx, nowMs)).also { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("haError").apply() }
    } catch (e: Exception) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("haError", e.message ?: e.javaClass.simpleName).apply()
        null
    }

    /** When the weather cannot be read, the last sent one is repeated while it is valid, so a short outage changes nothing. */
    private fun weather(ctx: Context, nowMs: Long): JSONObject? = try {
        Weather.read(ctx, nowMs).also { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("weatherError").apply() }
    } catch (e: Exception) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("weatherError", e.message ?: e.javaClass.simpleName).apply()
        lastSent(ctx)?.optJSONObject(WEATHER_KEY)?.takeIf { it.optLong("until") * 1000 > nowMs }
    }

    /** The values in the last sent payload; null before the first one. */
    private fun lastSent(ctx: Context): JSONObject? = try {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("last", null)
            ?.let { JSONObject(it).getJSONObject("res").getJSONObject("set") }
    } catch (e: Exception) {
        null
    }

    /**
     * Home Assistant counts whole minutes left, so the print end moves by a minute or two between pushes. Within
     * [PRINT_END_DRIFT_S] of the one in the last sent payload, that one is kept, so the payload is equal and nothing is sent.
     */
    private fun steadyPrintEnd(ctx: Context, end: Long?): Long? {
        if (end == null || end <= 0L) return end
        val last = lastSent(ctx)?.optLong(PRINTER_KEY, 0L) ?: 0L
        return if (last > 0L && kotlin.math.abs(end - last) <= PRINT_END_DRIFT_S) last else end
    }

    private fun payloadOf(events: JSONArray, alarmSeconds: Long, printEnd: Long? = null, weather: JSONObject? = null): String {
        val set = JSONObject()
            .put("widgetEvent._.config.events", events)
            .put("widgetEvent._.config.alarm", alarmSeconds)
        if (printEnd != null) set.put(PRINTER_KEY, printEnd)
        if (weather != null) set.put(WEATHER_KEY, weather)
        return JSONObject().put("res", JSONObject().put("set", set)).toString()
    }

    /** Sends one event with the longest text the watch face is meant to show, to check the layout on the watch. */
    fun pushTest(ctx: Context): String {
        val start = System.currentTimeMillis() / 1000 + 5 * 60
        val event = event(
            "Quarterly planning review meeting", "Conference room Alpha", "Bring the slides and the laptop charger",
            start, start + 3600
        )
        ctx.sendBroadcast(Intent(ACTION_PUSH_CONFIG).setPackage(GADGETBRIDGE).putExtra("EXTRA_CONFIG_JSON", payloadOf(JSONArray().put(event), 0L)))
        return "Sent the longest-text test event"
    }

    /** Sends the payload unless it is the one already sent recently. Returns a one-line status for the screen. */
    fun push(ctx: Context, force: Boolean): String {
        if (!hasCalendarPermission(ctx)) return "Calendar permission missing"
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val json = payload(ctx, now)
        val unchanged = json == prefs.getString("last", null) && now - prefs.getLong("lastAt", 0) < RESEND_AFTER_MS
        val status = if (unchanged && !force) {
            "Nothing new to send"
        } else {
            ctx.sendBroadcast(Intent(ACTION_PUSH_CONFIG).setPackage(GADGETBRIDGE).putExtra("EXTRA_CONFIG_JSON", json))
            prefs.edit().putString("last", json).putLong("lastAt", now).apply()
            "Sent ${json.length} bytes"
        }
        val haError = prefs.getString("haError", null)?.let { " (Home Assistant: $it)" }.orEmpty()
        val weatherError = prefs.getString("weatherError", null)?.let { " (Weather: $it)" }.orEmpty()
        val line = "${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(now)}: $status$haError$weatherError"
        prefs.edit().putString("status", line).apply()
        return line
    }

    fun lastStatus(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("status", "Not sent yet") ?: "Not sent yet"

    /** The last temperature sent to the watch, for the screen; null when the last payload had no weather. */
    fun lastTemperature(ctx: Context): Int? = lastSent(ctx)?.optJSONObject(WEATHER_KEY)?.optInt("temp")

    fun gadgetbridgeInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(GADGETBRIDGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun nextAlarmSeconds(ctx: Context): Long =
        ctx.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime?.div(1000) ?: 0L

    /** Running or upcoming timed events in the next 24 hours; the watchface keeps only the ones starting today. */
    private fun events(ctx: Context, nowMs: Long): JSONArray {
        val out = JSONArray()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
        )
        CalendarContract.Instances.query(ctx.contentResolver, projection, nowMs, nowMs + 24 * 60 * 60 * 1000L)?.use { c ->
            val rows = ArrayList<JSONObject>()
            while (c.moveToNext()) {
                if (c.getInt(5) == 1) continue  // all-day events have no time to show
                rows.add(event(c.getString(0), c.getString(1), c.getString(2), c.getLong(3) / 1000, c.getLong(4) / 1000))
            }
            rows.sortBy { it.getLong("start") }
            rows.take(MAX_EVENTS).forEach { out.put(it) }
        }
        return out
    }

    private fun event(title: String?, location: String?, desc: String?, startSeconds: Long, endSeconds: Long): JSONObject =
        JSONObject()
            .put("title", fit(title, MAX_TITLE))
            .put("location", fit(location, MAX_LOCATION))
            .put("desc", fit(desc, MAX_DESC))
            .put("start", startSeconds)
            .put("end", endSeconds)

    /**
     * Plain ASCII, whitespace collapsed, shortened to [max] characters by dropping words in the middle for " ... ".
     * The watch drops a whole update that contains a non-ASCII character, so accents are removed here.
     */
    internal fun fit(text: String?, max: Int): String {
        val clean = ascii(text ?: "").replace(Regex("\\s+"), " ").trim()
        if (clean.length <= max) return clean
        // keep whole words from both ends: "Bring the ... charger". A single long word is cut by characters instead.
        val keep = max - 5  // room for " ... "
        val headMax = (keep + 1) / 2
        val tailMax = keep - headMax
        val words = clean.split(" ")
        var head = ""
        for (w in words) {
            val next = if (head.isEmpty()) w else "$head $w"
            if (next.length > headMax) break
            head = next
        }
        var tail = ""
        for (w in words.asReversed()) {
            val next = if (tail.isEmpty()) w else "$w $tail"
            if (next.length > tailMax) break
            tail = next
        }
        if (head.isEmpty()) head = clean.take(headMax)
        if (tail.isEmpty()) tail = clean.takeLast(tailMax)
        return "$head ... $tail"
    }

    private val replacements = mapOf(
        '\u2018' to "'", '\u2019' to "'", '\u201C' to "\"", '\u201D' to "\"", '\u2013' to "-", '\u2014' to "-",
        '\u2026' to "...", '\u00A0' to " ", '\u0153' to "oe", '\u0152' to "OE", '\u00E6' to "ae", '\u00C6' to "AE",
        '\u00DF' to "ss", '\u20AC' to "EUR",
    )

    private fun ascii(text: String): String {
        val unaccented = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return buildString {
            for (ch in unaccented) {
                when {
                    ch.code < 128 -> append(ch)
                    replacements.containsKey(ch) -> append(replacements[ch])
                    else -> append('?')
                }
            }
        }
    }
}
